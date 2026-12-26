# Device Simulator 模拟端角色、内外联配对与协议实验室重构设计方案

**状态**：待评审（仅设计方案，未修改业务代码、冻结契约或运行配置）  
**主干基线**：`lunasaw/device-simulator` `origin/master` `885b342`（Merge PR #28）  
**核实参考分支**：`test/lan-connectivity-20261226` `697bb9a`（含 `v2.allowPrivate=true` 默认开启、局域网/通配 `bindIp`、外部 GB 直连 `address`/`password` 增量）  
**契约基线**：`DS2 2.0.0-rc.3`（`docs/contracts/product-v1/`）  
**锁定 SDK**：`Sip-Proxy 1.8.12`、`Onvif-Proxy 0.1.4`

---

## 1. 背景与源码只读核实结论

### 1.1 需求背景
在真实联调与协议测试中，用户希望 `device-simulator` 具备更灵活、低限制的本地/外部连接与调试能力：
1. **模拟端同时支持本地和外部连接，角色定义不过度限制**：例如本地模拟设备可对接外部上级平台（如 Voglander），外部真实设备/外部下级平台也可对接本模拟器的本地国标上级。
2. **本地国标上级（`LOCAL GB_UPPER`）即配即用、可观测入站 Case**：创建与编辑本地 `GB_UPPER` 时，可在界面配置 SIP 编码（`gbId`）、域（`realm`）、监听/通告地址、端口、传输协议与鉴权密码等；启用后即具备真实国标上级能力，允许其他本地/外部设备或下级向它注册，并在界面看到对应的注册列表与入站交互 Case。
3. **协议实验室统一“设备”概念并兼容外部设备与上下级场景**：目前新建会话固定选择“模拟设备 + 通道 + `GB_UPPER` / `ONVIF_CLIENT`”，需要兼容外部设备、本地下级平台、外部下级平台与动态注册设备。
4. **澄清并修正 `GB_LOWER`（国标下级平台）的语义、建链路径与实验室交互错误**：明确外部 `GB_LOWER` 与本地 `GB_LOWER` 的职责，解决从 `GB_LOWER` 点击「协议调试」后被错配为「演示国标球机 ↔ 下级平台」且左右界面按上级渲染的问题。

### 1.2 源码核实一：“演示国标球机 ↔ 下级平台”为何出现且与上级界面相同？

通过只读排查前后端源码，**确认当前协议实验室将任意传入的 `PEER` 一律按上级/客户端（`GB_UPPER` / `ONVIF_CLIENT`）处理，未按 `role` 与 `source` 区分方向与控制边界**。完整调用链如下：

```mermaid
flowchart LR
    A["PeersView.vue:591<br/>点击 GB_LOWER 协议调试"] --> B["跳转 /lab?peerId=下级ID<br/>（不带 deviceId/role）"]
    B --> C["ProtocolLabView.vue:295<br/>qDeviceId 为空回退 devices[0]<br/>（演示国标球机）"]
    C --> D["labContract.ts:201<br/>buildLabPair 固定拼装<br/>DEVICE(球机) -> PEER(下级)"]
    D --> E["LabService.java:1284<br/>validatePair 仅拦 DEVICE<->DEVICE<br/>直接放行"]
    E --> F["ProtocolLabView.vue:999<br/>左=设备侧 / 右=上级操作按钮<br/>与 GB_UPPER 完全一致"]
```

在该错误会话中，点击界面按钮触发的真实后端路径与隐藏缺陷如下：

| 界面操作 | 实际触发的源码路径 | 实际结果与缺陷 |
|---|---|---|
| 左侧「发送注册」 | `ProtocolLabView.vue` → `bindingIdFor(activeDevice, activePeerId)` | 找不到绑定（`DeviceConfigDrawer` 只允许设备绑定 `GB_UPPER`），提示「该设备尚未绑定 GB28181 上级」。 |
| 右侧「目录/能力查询」 | `LabService.query()` → `LoopbackPeerProtocolGateway.queryPeerDetailed()` 查 `upperRuntimes.get(peerId)` 为 `null` → 落入 `LabService.java:287-325` `else if` 分支 | **静默内存兜底造假**：未发送任何 SIP 报文，直接读本地设备内存通道并向时间线写入 `CONFIRMED` 记录。 |
| 右侧「云台控制」 | `LabService.remotePtz()` → `sendRemotePtz()` 返回 `false` → 落入 `LabService.java:368-371` | **静默内存兜底造假**：未发送 SIP `DeviceControl`，直接修改本地内存 PTZ 姿态并记 `CONFIRMED`。 |
| 右侧「发起点播」 | `LoopbackMediaSessionGateway.runGbRtpSession()` 查 `registry.upperController(peerId)` 为 `null` | 返回 `UNREACHABLE: 本地 GB28181 设备或上级测试端未就绪`。 |
| 对 `EXTERNAL GB_UPPER` 点右侧查询/点播 | `upperRuntimes.get(peerId)` 为 `null`；`play` 落入 `runUnobservableExternal()` | **违背诚实观测原则**：查询落入内存假结果；点播返回硬编码假发包计数 `(16 packets, 22400 bytes)`（见 `LoopbackMediaSessionGateway.java:101-108`），违背 `protocols.md`「禁止由模拟设备代上级发送邀请」红线。 |

### 1.3 源码核实二：外部/本地 `GB_LOWER` 的真实含义、上级归属与现状断层

源码与契约中，`GB_LOWER` 按 `source` 存在两种截然不同的业务含义：

| 组合 | 契约设计语义 | 对应上级是谁 | 当前源码实现与实际限制 |
|---|---|---|---|
| **`EXTERNAL` + `GB_LOWER`**（外部协议目标中的 `GB_LOWER`） | 代表**外部真实的国标下级平台（级联子域）**，由外部下级自行向本模拟器的 `LOCAL GB_UPPER` 注册并接受查询/点播（见 `docs/contracts/product-v1/protocols.md`、`models.py:330-333`）。 | 本模拟器的 **`LOCAL GB_UPPER`**。 | 1. **UI 文案误导**：`PeersView.vue:719` 选 `EXTERNAL` 时下拉仍显示「国标**模拟**下级平台（GB_LOWER）」；<br>2. **运行时零消费**：可保存配置，但 `LoopbackPeerProtocolGateway`、`LabService`、`PeerService.registrations`/`relations` 均未对接它。 |
| **`LOCAL` + `GB_LOWER`**（本地模拟测试端中的 `GB_LOWER`） | 模拟一台**国标级联下级平台**：向下汇聚本场景选定设备的通道（`sharedSources: [{channelId, deviceId, sourceChannelId}]`），向上注册到 1 个或多个 `GB_UPPER`（`uppers: [{peerId, ...}]`）（见 `V2Application.java:553-568` `CASCADE` 模板）。 | 配置在 `GB_LOWER.uppers[].peerId` 中的 **`GB_UPPER`**（可以是本地 `GB_UPPER`，也可以是外部平台如 Voglander）。 | 1. **底层半成品**：`LocalGbLowerRuntime`（`LoopbackPeerProtocolGateway.java:891-1154`）仅实现随机 UDP 端口绑定、`lowerRegistration` 发 `REGISTER` + `Keepalive`、以及收到 `Query Catalog` 时按 `sharedSources` 应答；<br>2. **UI 不可配不可控**：`PeersView.vue` 不能配置 `gbId` / `uppers` / `sharedSources`，无编辑入口，前端从未调用 `lowerRegistration`；<br>3. **无法连外部上级**：`registerUpper()` 仅查 `registry.peer(upperPeerId)`（内存里的本地已启动 Peer），不解析 `EXTERNAL GB_UPPER` 的 `address`/`password`/`targetRef`；<br>4. **级联能力缺失**：`handleInbound()` 未实现 `DeviceInfo`/`DeviceStatus`/`RecordInfo`/`DeviceControl(PTZ)`/`INVITE`/`ACK`/`BYE`；<br>5. **无法在实验室建会话**：实验室前端弹窗只允许选 `DEVICE + GB_UPPER`，后端 `LabService` 写死了 `extractKindId(pair, "DEVICE")` 与 `extractKindId(pair, "PEER")`。 |

**关键结论**：当测试端是下级（`GB_LOWER`）时，在国标级联交互中它承担的是**被上级查询/点播、主动向上级注册的“设备/下级侧（被管端）”**，上级必须由一个 **`GB_UPPER`**（本地或外部）承担：
- `LOCAL GB_LOWER ↔ LOCAL GB_UPPER`：本地级联自环，本端 `LOCAL GB_UPPER` 承担上级（双端可控可观测）。
- `LOCAL GB_LOWER ↔ EXTERNAL GB_UPPER`（如 Voglander）：本端模拟下级向外部上级注册，外部平台承担上级（本端控下级注册/共享/报警，观测外部上级发来的查询与点播）。
- `EXTERNAL GB_LOWER ↔ LOCAL GB_UPPER`：外部下级向本端 `LOCAL GB_UPPER` 注册，本端 `LOCAL GB_UPPER` 承担上级（本端发起目录查询、点播外部下级通道、云台控制）。

---

## 2. 当前实现 vs 期望能力全景对比

| 维度 | 当前实现（含 `697bb9a` 现状） | 期望目标 |
|---|---|---|
| **角色与来源边界** | 「模拟设备（`DEVICE`）」与「测试端（`PEER`）」强割裂；外部设备塞在测试端且无法进实验室；`GB_LOWER` 在外部模式下仍叫「模拟下级平台」。 | **来源（`LOCAL`/`EXTERNAL`）与协议角色（`role`）正交解耦**：角色只表达协议职责，来源只决定本地可控性，取消无谓的角色与连接限制。 |
| **本地 `GB_UPPER` 配置** | 新建仅支持「名称 + 本地监听端口」；OpenAPI 对 `LOCAL GB_UPPER` 无 `realm` / 明文 `password` / `transport`；`realm` 硬编码 `3402000000`，仅监听 UDP；前端无编辑（`configurePeer`）与删除入口。 | 创建与编辑界面可配 `gbId`、`realm`、`bindIp`、`advertisedIp`、`sipPort`、`transport`（UDP/TCP）、明文 `password` 或 `credentialRef`、`version`、`responsePolicy` 与接入策略。 |
| **本地 `GB_UPPER` 上级能力与 Case 展示** | `LocalGbUpperRuntime` 收到外部 `REGISTER`/`Keepalive`/`Alarm` 只写入内存 Map，既不进 `TimelineService`，也不在 `GET /peers/{peerId}/registrations` 或 `PeerState` 暴露，界面完全看不到。 | 启用后即作为真实国标上级接受任意本地/外部设备与下级注册；界面实时呈现**已注册列表（含未预先建档的动态注册外部设备）**与**入站信令/心跳/报警 Case 流**，并支持一键拉目录或进入协议实验室调试。 |
| **本地设备对接外部上级（如 Voglander）** | `697bb9a` 已支持建 `EXTERNAL GB_UPPER`（`gbId`/`ip`/`port`/`password`）并让设备绑定；但 `GbDeviceRuntime` 硬编码 UDP 忽略 `TCP`；`bindIp=0.0.0.0` 未配 `advertisedIp` 时回退 `127.0.0.1`；外部上级发来的 `Query`/`INVITE`/`PTZ`/`BYE` 不落时间线与会话列表；实验室右栏未切外部只读态。 | 完整支持 UDP/TCP 与局域网 `advertisedIp`；外部上级入站查询/点播/云台/停播实时进入时间线与活动会话；实验室对端侧诚实呈现外部只读观测态（禁止伪造按钮）。 |
| **本地 `GB_LOWER` 级联** | 后端仅半成品（不支持外部上级、仅应答 Catalog）；前端不可配不可控，点「协议调试」被错配成「设备 ↔ 下级」。 | 前端可配 `gbId`、多上级（含本地与外部 `GB_UPPER`）、`sharedSources` 与注册/心跳控制；后端支持连接外部上级并补齐级联查询、点播、云台代理；实验室可与 `GB_UPPER` 正常配对调试。 |
| **协议实验室新建与交互** | 弹窗写死「模拟设备 + 通道 + `GB_UPPER`/`ONVIF_CLIENT`」；左右栏固定「左=本地模拟设备，右=本地上级」；后端假设配对必为 `DEVICE + PEER`。 | 弹窗将左侧统称为**「设备」**（分组涵括本地模拟设备、本地下级、外部设备/下级、上级动态注册设备），自动过滤合法对端；支持 `DEVICE↔PEER` 与 `PEER↔PEER`；左右双栏按**「设备/下级侧（被管端）」 ↔ 「上级/客户端侧（主控端）」**随角色和来源自适应渲染。 |

---

## 3. 目标概念模型：角色、来源与动态注册

### 3.1 两个正交维度

1. **来源（`source`）——决定控制权限与观测边界**
   - `LOCAL`（本地模拟）：由 `device-simulator` 托管进程与监听端口，支持启停、修改配置、故障注入、主动发送本侧协议报文与完整收发观测。
   - `EXTERNAL`（外部连接）：运行在外部主机或进程（如 Voglander、真实 IPC/NVR、外部平台），模拟器仅保存连接与身份信息，**禁止本地启停、故障注入或代发外部侧命令**，但真实记录跨网交互报文与媒体证据。
   - **动态入站外部客户端（`origin = DYNAMIC_EXTERNAL`）**：当一台未在场景内预先建档的外部国标设备或下级直接向本端 `LOCAL GB_UPPER` 发起 `REGISTER` 并通过鉴权时，无需预先手工创建 `Peer`，即在本地上级的注册表中实时可见，可直接发起目录查询或进入协议实验室调试，也支持一键“保存为场景外部引用”。

2. **协议角色（`role`）——只定义协议方向与职责**

| 协议 | 归属侧（实验室视角） | 角色枚举 | 统一 UI 称谓 | `LOCAL` 含义 | `EXTERNAL` 含义 |
|---|---|---|---|---|---|
| GB28181 | 设备 / 下级侧（被管端） | `GB_DEVICE` | 国标设备（IPC/NVR） | 场景内模拟设备（`kind=DEVICE`） | 外部国标设备（手工配置或动态注册） |
| GB28181 | 设备 / 下级侧（被管端） | `GB_LOWER` | 国标下级平台 | 模拟器聚合通道的本地级联下级 | 外部真实国标下级平台 |
| GB28181 | 上级 / 客户端侧（主控端） | `GB_UPPER` | 国标上级平台 | 模拟器托管的本地国标上级服务 | 外部国标上级平台（如 Voglander） |
| ONVIF | 设备 / 下级侧（被管端） | `ONVIF_DEVICE` | ONVIF 设备 | 场景内模拟设备（`kind=DEVICE`） | 外部 ONVIF 设备（IP/端口/路径或发现） |
| ONVIF | 上级 / 客户端侧（主控端） | `ONVIF_CLIENT` | ONVIF 客户端 | 模拟器托管的本地 ONVIF 客户端 | 外部 ONVIF 客户端引用（被动观测） |

> **术语原则**：所有角色显示名不再夹杂“模拟”字样，是否模拟统一由独立的「来源：本地模拟 / 外部连接」徽标区分；协议实验室将“被管端”统称为**「设备」**（下拉内以分组区分本地设备、本地下级、外部设备/下级与动态注册设备）。

---

## 4. 配对关系与方向矩阵

### 4.1 统一配对抽象
后端 `LabService` 与前端 `ProtocolLabView` 不再硬假设 `pair` 必须是一侧 `kind=DEVICE`、一侧 `kind=PEER`，改为统一解析：
- **`managedSide`（左栏：设备 / 下级侧）**：协议上的被查询/被点播方。
  - GB28181 下对应 `pair.initiator`（向上级发注册/保活/报警），可为 `DEVICE`、`PEER(GB_DEVICE)`、`PEER(GB_LOWER)` 或 `DYNAMIC_REG`（由 `peerId + gbId` 定位的动态注册客户端）。
  - ONVIF 下对应 `pair.responder`，可为 `DEVICE` 或 `PEER(ONVIF_DEVICE)`。
- **`controllerSide`（右栏：上级 / 客户端侧）**：协议上的主动查询/点播/控制方。
  - GB28181 下对应 `pair.responder`，必须是 `PEER(GB_UPPER)`。
  - ONVIF 下对应 `pair.initiator`，必须是 `PEER(ONVIF_CLIENT)`。

```mermaid
flowchart LR
    subgraph Left["左栏：设备 / 下级侧（managedSide）"]
        L1["本地模拟设备<br/>(DEVICE, LOCAL)"]
        L2["本地国标下级<br/>(PEER/GB_LOWER, LOCAL)"]
        L3["外部设备 / 外部下级<br/>(PEER/GB_DEVICE·GB_LOWER·ONVIF_DEVICE, EXTERNAL)"]
        L4["动态注册外部设备<br/>(LOCAL GB_UPPER 实时注册表)"]
    end
    subgraph Right["右栏：上级 / 客户端侧（controllerSide）"]
        R1["本地国标上级<br/>(PEER/GB_UPPER, LOCAL)"]
        R2["外部国标上级 / Voglander<br/>(PEER/GB_UPPER, EXTERNAL)"]
        R3["本地 ONVIF 客户端<br/>(PEER/ONVIF_CLIENT, LOCAL)"]
        R4["外部 ONVIF 客户端<br/>(PEER/ONVIF_CLIENT, EXTERNAL)"]
    end
    L1 <--> R1
    L1 <--> R2
    L2 <--> R1
    L2 <--> R2
    L3 <--> R1
    L4 <--> R1
    L1 <--> R3
    L1 <--> R4
    L3 <--> R3
```

### 4.2 合法组合矩阵（C1–C8）

| 场景 | 左侧（设备/下级侧） | 右侧（上级/客户端侧） | 通道获取方式 | 左侧能力 | 右侧能力 |
|---|---|---|---|---|---|
| **C1 本地设备自环** | `DEVICE`（LOCAL） | `GB_UPPER`（LOCAL） | 设备配置通道 | 注册/注销/心跳、报警、断流、本地画面 | 查目录/信息/状态/录像、点播/回放/对讲、云台、收流画面 |
| **C2 本地设备连外部上级（如 Voglander）** | `DEVICE`（LOCAL） | `GB_UPPER`（EXTERNAL） | 设备配置通道 | 注册/注销/心跳、报警、断流、本地画面 | **外部观测态**：实时呈现外部发来的查询/点播/云台时间线与推流会话 + 诊断链接 + 人工标注（**禁用伪造查询/点播**） |
| **C3 外部设备连本地上级** | `GB_DEVICE`（EXTERNAL / 动态注册） | `GB_UPPER`（LOCAL） | 上级 `Catalog` 查回或手填 20 位通道编码 | **外部观测态**：显示注册状态、源 `IP:Port`、心跳、入站报警、人工标注 | 真实向下发 `Catalog`/`DeviceInfo`/`Status`/`INVITE`/`PTZ`/`BYE`，收 RTP 解码出画 |
| **C4 本地级联自环** | `GB_LOWER`（LOCAL） | `GB_UPPER`（LOCAL） | 下级 `sharedSources` | `lowerRegistration`（注册/注销/心跳）、共享通道管理、报警转发 | 查下级目录/信息/状态、点播下级共享通道、云台、收流画面 |
| **C5 本地级联连外部上级（如 Voglander）** | `GB_LOWER`（LOCAL） | `GB_UPPER`（EXTERNAL） | 下级 `sharedSources` | `lowerRegistration`（注册/注销/心跳）、共享映射、报警 | **外部观测态**：展示外部上级级联查询/点播时间线与推流会话 + 人工标注 |
| **C6 外部下级连本地上级** | `GB_LOWER`（EXTERNAL / 动态注册） | `GB_UPPER`（LOCAL） | 上级 `Catalog` 查回或手填通道编码 | **外部观测态**：显示下级注册/心跳与已查目录列表 | 真实向下级发 `Catalog`/`DeviceInfo`/`INVITE`/`PTZ`/`BYE`，收 RTP 解码出画 |
| **C7 ONVIF 本地/外部设备 ↔ 本地客户端** | `DEVICE` 或 `ONVIF_DEVICE`（EXTERNAL） | `ONVIF_CLIENT`（LOCAL） | Profile / 通道 | `LOCAL` 可控 / `EXTERNAL` 只读 | 发现、GetServices/Profiles/StreamUri、RTSP 拉流解码、PTZ、PullPoint 订阅 |
| **C8 ONVIF 本地设备 ↔ 外部客户端** | `DEVICE`（LOCAL） | `ONVIF_CLIENT`（EXTERNAL） | 设备通道 | 设备启停、本地预览、报警、断流 | **外部观测态**：记录外部 SOAP/RTSP 访问时间线与人工标注 |

### 4.3 强校验拦截的非法组合（`LabService.validatePair`）
1. **同向配对**：`DEVICE ↔ DEVICE`、`DEVICE ↔ GB_LOWER`、`GB_LOWER ↔ GB_LOWER`、`GB_UPPER ↔ GB_UPPER`、`ONVIF_CLIENT ↔ ONVIF_CLIENT`、`GB_DEVICE ↔ GB_LOWER` → 返回 `422 ROLE_MISMATCH` 并给出明确指引（例如「下级平台需与国标上级 `GB_UPPER` 配对，不能与设备直连」）。
2. **双外部配对**：`EXTERNAL ↔ EXTERNAL` → 返回 `422 ROLE_MISMATCH`（「至少一侧须为本地模拟实体，否则模拟器无法收发或观测协议流量」）。
3. **跨协议配对**：如 `GB28181` 会话中混入 `ONVIF_CLIENT` / `ONVIF_DEVICE` → 返回 `422 ROLE_MISMATCH`。

---

## 5. 配置模型与契约增量规划

本设计坚持**向后兼容**原则：新增字段全部可选，未传时保持原有默认行为，不破坏现有 138 ops 契约测试与已有持久化数据。

### 5.1 `DS2PeerConfig` 增量字段设计

| 角色与来源 | 既有字段 | 建议新增/开放的可选字段 | 说明 |
|---|---|---|---|
| **`LOCAL` + `GB_UPPER`** | `name`, `source`, `role`, `network(mode, bindIp, advertisedIp, sipPort)`, `autoStart`, `credentialRef`, `gbId`, `version`, `responsePolicy` | `realm`（SIP 域，默认 `gbId` 前 10 位）<br>`password`（直接明文密码，与外部 GB 一致；优先级高于 `credentialRef`）<br>`authMode`（`DIGEST` / `NONE`，默认 `DIGEST`）<br>`transport`（`UDP` / `TCP`，默认 `UDP`）<br>`registrationPolicy`（`OPEN` 允许任意通过鉴权的设备动态注册 / `ALLOWLIST` 仅允许场景已登记对象，默认 `OPEN`） | 日志、时间线原文与导出一律继续脱敏，不泄露 `password`。 |
| **`LOCAL` + `GB_LOWER`** | `name`, `source`, `role`, `network`, `autoStart`, `credentialRef`, `gbId`, `version`, `responsePolicy`, `sharedSources`, `uppers` | `realm`、`transport`（支持 `UDP`/`TCP`）、`sharedSources[].gbId`（显式对外共享编码，留空按规则生成） | 支持 `network.sipPort` 固定端口绑定（不再强制绑定 `0`）。 |
| **`EXTERNAL` + `GB_UPPER` / `GB_LOWER` / `GB_DEVICE`** | （`697bb9a` 已支持）`targetRef` 或直连 `address(ip, port, transport)` + `gbId` + `version` + `realm` + `password` | 与 `697bb9a` 保持一致；明确合并到 `master` 契约时同步 `models.py` / `openapi.json` / `SHA256SUMS`。 | 外部 `GB_DEVICE` / `GB_LOWER` 的 `address` 可设为可选（当其主动向 `LOCAL GB_UPPER` 注册时，仅填 `gbId` + `password` 即可匹配动态源地址）。 |

### 5.2 `DS2PeerState`、`DS2Registration` 与 `DS2Target` 增量设计
- **`DS2PeerState`**（针对 `LOCAL GB_UPPER`）：真实回填已定义的 `registeredCount`、`channelCount`、`lastHeartbeatAt`、`lastSeenAt`，并补充实际生效监听地址 `listenAddress` / `advertisedAddress`（或沿用 `ports` 关联）。
- **`DS2Registration`**（`GET /sim/v2/scenes/{sceneId}/peers/{peerId}/registrations`）：
  - 除当前场景模拟设备外，同步返回：
    1. 向该 `GB_UPPER` 注册的本地 `GB_LOWER`；
    2. 向该 `GB_UPPER` 注册的外部设备 / 外部下级（含动态未建档客户端）。
  - 扩展只读观测字段：`origin`（`LOCAL_DEVICE | LOCAL_LOWER | EXTERNAL_PEER | DYNAMIC_EXTERNAL`）、`remoteAddress`（`ip:port`）、`transport`、`gbId`、`lastHeartbeatAt`、`expiresAt`、`alarmCount`、`catalogChannels`（可选缓存最近一次目录查询结果）。
- **`DS2Target` / `DS2Pair`**（支持动态注册外部设备进实验室）：
  - 方案 A（推荐，最轻侵入）：当用户直接对动态注册设备点「进入协议实验室」时，自动以 `source=EXTERNAL, role=GB_DEVICE`（或用户选择的 `GB_LOWER`）在场景中生成或复用一个带 `origin=DYNAMIC` 标记的 `PEER` 引用，再以标准 `PEER ↔ PEER` 打开 `Lab`，**无需新增 `DS2Target.kind` 枚举**，最大程度复用现有 `DS2Pair`、`Timeline`、`Extract`、`Report` 全链路！
  - 方案 B：扩展 `DS2Target.kind` 新增 `EXTERNAL_ENDPOINT`，改动面大（涉及全仓 `kind` 枚举校验与前端所有 Target 渲染），不建议首选。

---

## 6. 协议运行时与观测闭环设计

### 6.1 本地 `GB_UPPER` 真实上级运行时（`LocalGbUpperRuntime`）
1. **可配置鉴权与域**：
   - 启动时读取 `activeConfig.realm`（缺省取 `serverId.substring(0, 10)`）、`password`（优先明文 `password`，其次 `credentialRef`）、`authMode`（`NONE` 时跳过 401 直接 200 OK，`DIGEST` 时按配置 `realm` + `password` 校验 Digest）。
   - 支持配置 `transport = UDP | TCP`（首期补齐 UDP 全能力 + 视评审决定同期或二期落地 TCP 监听）。
2. **注册表对外暴露与过期清理**：
   - `PeerProtocolGateway` 新增 `listUpperRegistrations(peerId)` 与 `setUpperEventObserver(...)` 回调。
   - `LocalGbUpperRuntime.registrations` 记录每个已注册客户端的 `deviceGbId`、`remoteHost`、`remotePort`、`transport`、`registeredAt`、`expiresAtMs`、`lastHeartbeatMs`、`authenticated`、`alarmCount`；定期扫描过期条目，超期状态转为 `EXPIRED` 并推送事件。
3. **入站 SIP Case 实时落时间线**：
   - `handleRegister`（初始请求、401 质询、200 注册成功、403 鉴权失败、Expires=0 注销）、`handleMessage`（`Keepalive` 心跳、`Alarm` 报警通知、`Catalog`/`DeviceInfo` 响应）全部通过观察者写入 `TimelineService`（带脱敏 SIP 原文、`peerId`、匹配到的 `labId` 及 `deviceGbId`）。
   - `PeerService.relations()` 合并产出 `GB_LOWER → GB_UPPER` 及 `EXTERNAL(已注册) → LOCAL GB_UPPER` 的关系边。
4. **本地 `GB_UPPER` 面向外部设备/下级的主动操作**：
   - `LoopbackPeerProtocolGateway.resolveGbId()` 扩展支持：本地 `DEVICE` → 本地 `GB_LOWER` → 场景 `EXTERNAL GB_DEVICE / GB_LOWER`（读其 `activeConfig.gbId`）。
   - `LocalGbUpperRuntime.executeQueryDetailed()` / `sendPtz()` / `sendReboot()` / `inviteLive()` 统一通过 `registrations.get(targetGbId)` 获取远端真实 `host:port`（对于外部设备，只要已向本上级注册即可直接发 SIP，不要求存在于本地 `registry.gbDevices`！）。
   - `LoopbackMediaSessionGateway.runGbRtpSession()` 解除 `registry.gbDevice(ctx.deviceId()) != null` 的硬前置检查：
     - 解析目标设备 `gbId` 与目标通道 `channelGbId`（外部设备优先使用实验室当前选中或输入的 `channelGbId`，若为空回退 `deviceGbId`）；
     - 接收端 RTP Socket 绑定到 `upper.bindIp`（对接跨机外部设备时使用非 `127.0.0.1` 的 `bindIp`，SDP `o=/c=` 填 `upper.advertisedIp`），实收远端推来的 PS/RTP 流并走同一套真实解复用/首帧解码/fMP4 预览管线！

### 6.2 本地模拟设备对接外部上级（`GbDeviceRuntime`）
1. **移除 `LabService` 假兜底**：
   - 当 `controllerSide` 是 `EXTERNAL` 时，`LabService.query / play / remotePtz / remoteDevice` 明确返回 `422 ROLE_MISMATCH`（`外部上级不可由模拟器代发指令`），彻底杜绝内存假结果与假发包数。
2. **外部上级入站指令与推流全可观测**：
   - `GbDeviceRuntime.handleInboundRequest` 新增入站事件观察者回调：收到外部上级发来的 `Query`（`Catalog`/`DeviceInfo`/`DeviceStatus`/`RecordInfo`/`PresetQuery`/`MobilePosition`）、`DeviceControl`（`PTZ`/`TeleBoot`）、`INVITE`、`ACK`、`BYE`、`INFO`、`SUBSCRIBE` 时，全部记录到 `TimelineService`（附脱敏 SIP 原文、绑定 `bindingId`、自动关联同场景打开的 `labId`）。
   - 收到外部上级 `INVITE` 并建立推流 `ActiveMediaDialog` 时，同步向 `LabService` 登记一条 `source = EXTERNAL_INBOUND` 的活动会话（展示发送包数、字节数、码率与 `BYE` 释放状态），让用户在协议实验室中实时看见外部 Voglander 的点播与停播。
3. **跨机网络可达性与 TCP 传输**：
   - 保持 `697bb9a` 的局域网 `bindIp` 能力，在前端暴露 `advertisedIp`（提供本机网卡 IP 下拉建议），提示 `bindIp=0.0.0.0` 跨机通信时必须配置可达的 `advertisedIp`（否则 SDP/Contact 会回退 `127.0.0.1`）。
   - 依据 `upper.transport` / `peer.address.transport` 支持真实 SIP TCP 客户端连接（若列入二期则在首期 UI 明确提示并校验，避免“配了 TCP 实际静默发 UDP”）。

### 6.3 本地 `GB_LOWER` 级联完整化（`LocalGbLowerRuntime`）
1. **支持绑定外部 `GB_UPPER`**：`registerUpper()` 抽取并复用与 `GbDeviceRuntime.resolveUpperSession()` 一致的上级解析器，同时支持本地已启动 `GB_UPPER`、外部直连 `address + password` 与外部 `targetRef`。
2. **支持配置固定端口与对外 `advertisedIp`**：若配置了 `network.sipPort`，则绑定指定端口并登记到 `ResourceRegistry`。
3. **补齐级联入站协议响应**：除已有 `Catalog`（按 `sharedSources` 过滤并映射共享编码）外，补齐 `DeviceInfo`、`DeviceStatus`、`RecordInfo`、`DeviceControl(PTZ)` 与 `INVITE/ACK/BYE`（按 `sharedSources` 定位源模拟设备与源通道，由下级代为协商 SDP 并将源通道合成媒体推送至上级指定的 RTP 地址）。
4. **入站与注册事件入时间线**：`lowerRegistration` 及上级下发的级联查询/点播统一记录到 `TimelineService`。

---

## 7. 前端交互与界面方案

### 7.1 「测试端」页面（`PeersView.vue`）改造

1. **创建与编辑统一抽屉（新增 `PeerConfigDrawer.vue`，接通 `configurePeer` 与 `deletePeer`）**：
   - **来源单选**：`本地模拟（LOCAL）` / `外部连接（EXTERNAL）`。
   - **协议角色下拉（去除误导性的“模拟”前缀）**：
     - `国标上级平台（GB_UPPER）`
     - `国标下级平台（GB_LOWER）`
     - `国标设备（GB_DEVICE）`（`EXTERNAL` 可选；`LOCAL` 提示前往「设备」页创建）
     - `ONVIF 客户端（ONVIF_CLIENT）`
     - `ONVIF 设备（ONVIF_DEVICE）`（`EXTERNAL` 可选）
   - **按「来源 × 角色」动态渲染配置区**：
     - **`LOCAL GB_UPPER`**：名称、国标编码 `gbId`（20 位，留空自动生成）、域 `realm`（留空默认取 `gbId` 前 10 位）、监听地址 `bindIp`、对外通告地址 `advertisedIp`（下拉列本机网卡 IP）、SIP 端口 `sipPort`、传输协议 `UDP/TCP`、鉴权方式（`Digest` / `免鉴权`）、明文密码 `password`（或选已有 `credentialRef`）、协议版本、应答策略、注册准入策略（默认开放）。
     - **`LOCAL GB_LOWER`**：名称、`gbId`、监听/通告地址与端口、关联上级 `uppers`（多选当前场景本地/外部 `GB_UPPER`）、共享源通道 `sharedSources`（从场景设备勾选通道并可编辑对外共享编码）。
     - **`EXTERNAL` 国标目标（`GB_UPPER` / `GB_LOWER` / `GB_DEVICE`）**：沿用直连字段（`gbId`、`ip`、`port`、`transport`、`version`、`realm`、`password`）与获准别名 `targetRef` 二选一；其中 `EXTERNAL GB_DEVICE` / `GB_LOWER` 若为被动向本地上级注册，允许 `ip`/`port` 留空。
2. **卡片操作与 `GB_UPPER` 专属「已注册设备 & 入站 Case」抽屉/面板**：
   - 每张卡片提供：`启停`（仅 `LOCAL`）、`配置`（打开编辑抽屉）、`删除`（带引用检查预览）、`协议调试`（智能跳转，见 7.2）。
   - **`LOCAL GB_UPPER` 卡片**额外展示：
     - 一键复制连接信息（`SIP ID / 域 / 通告IP:端口 / 传输`）；
     - 实时徽标：`已注册 N 台` + `最近心跳时间`；
     - 「查看注册与 Case」入口：打开抽屉展示两个 Tab：
       1. **已注册客户端列表**：列明 `deviceGbId`、来源标签（本地设备 / 本地下级 / 外部动态注册）、远端 `IP:Port`、注册状态、心跳状态、已查目录通道数；行内操作提供「查询目录」「进入协议调试」「保存为外部引用」。
       2. **入站 Case 时间线**：实时轮询展示打到本上级的 `REGISTER / 401 / 200 / 403 / Keepalive / Alarm / Query Response` 记录，支持点开脱敏 SIP 原文。
   - **`LOCAL GB_LOWER` 卡片**额外展示：各上级绑定状态（`peer.status.bindings`），行内直接提供「注册 / 注销 / 暂停心跳 / 恢复心跳」按钮（接通 `lowerRegistration`）。

### 7.2 从「测试端」点击「协议调试」的智能入口规则
修复 `PeersView.vue:591` 无脑跳 `/lab?peerId=xxx` 导致错配的问题：
- 点击 **`GB_UPPER`** 的「协议调试」：
  - 若当前恰好只有 1 台关联/已注册设备（或下级），直接打开对应会话；
  - 若有 0 台或多台，跳 `/lab?openModal=1&controllerPeerId=<id>`，自动弹出预填了该 `GB_UPPER` 的新建会话弹窗，让用户选择要调试的设备/下级。
- 点击 **`GB_LOWER`** 的「协议调试」：
  - 若该下级配置了唯一 `uppers[0]`，直接打开 **`下级平台 ↔ 该上级`** 会话；
  - 若配置了多个上级或未配置上级，跳 `/lab?openModal=1&managedPeerId=<id>`，预填左侧为该下级，引导选择上级（无上级时提示先配置或一键快速准备本地上级）。
- 点击 **`EXTERNAL GB_DEVICE` / `ONVIF_DEVICE`** 的「协议调试」：
  - 跳 `/lab?openModal=1&managedPeerId=<id>`，预填左侧为该外部设备，右侧自动匹配唯一本地上级/客户端或供用户选择。

### 7.3 协议实验室（`ProtocolLabView.vue`）改造

1. **「新建配对会话」弹窗重构**：
   - 字段 1：**协议**（`GB28181` / `ONVIF`）。
   - 字段 2：**设备**（不再称“模拟设备”，带分组下拉 `<a-select-opt-group>`）：
     - 分组 1：`本地模拟设备`（`DEVICE`）
     - 分组 2：`本地下级平台`（`LOCAL GB_LOWER`，GB28181 时展示）
     - 分组 3：`外部设备 / 下级`（`EXTERNAL GB_DEVICE` / `EXTERNAL GB_LOWER` / `EXTERNAL ONVIF_DEVICE`）
     - 分组 4：`本地上级已动态注册设备`（GB28181 时从运行中 `LOCAL GB_UPPER` 实时拉取）
   - 字段 3：**通道**：
     - 选中本地模拟设备或本地下级时，展示对应通道下拉；
     - 选中外部设备/下级/动态注册设备时，切换为「可选/自动从目录获取（支持手填 20 位通道编码，留空进实验室后点「查询目录」自动回填可选通道）」。
   - 字段 4：**对端（上级 / 客户端）**：
     - GB28181 标为「国标上级（`GB_UPPER`）」，ONVIF 标为「ONVIF 客户端（`ONVIF_CLIENT`）」；
     - 当左侧为 `EXTERNAL` / 动态注册设备时，**仅展示 `LOCAL` 对端**（并在下方注明：外部设备只能与本地测试上级/客户端配对）；
     - 当左侧为 `LOCAL` 时，同时展示 `LOCAL` 与 `EXTERNAL` 对端，且留空仍支持快速配对自动准备本地对端。

2. **左右双栏界面自适应布局**：
   - **顶部标签标题**：按实际角色显示，例如 `GB28181 · 下级平台（本地下级） ↔ Voglander（外部上级）` 或 `GB28181 · 340200...0001（外部设备） ↔ 本地测试上级`。
   - **左栏（设备 / 下级侧）**：
     - `DEVICE (LOCAL)`：保留本地画面预览 + `发送注册 / 触发报警 / 模拟断流 / 云台`。
     - `GB_LOWER (LOCAL)`：显示下级共享通道列表（选中通道可看源画面预览）+ `向上级注册 / 注销 / 暂停·恢复心跳`（调用 `lowerRegistration`）+ 报警触发。
     - `EXTERNAL GB_DEVICE / GB_LOWER / ONVIF_DEVICE`：切换为**外部设备只读观测卡片**——展示 `gbId`、源 `IP:Port`、注册与心跳状态、由右侧「查询目录」刷出的通道切换器 + 人工步骤标注；隐藏本地预览、注册按钮与故障注入按钮。
   - **右栏（上级 / 客户端侧）**：
     - `GB_UPPER (LOCAL)` / `ONVIF_CLIENT (LOCAL)`：保留接收画面预览 + `目录/设备信息/状态/录像查询`、`发起点播/回放`、`停播释放`、`云台控制`、`订阅拉取`。当左侧是外部设备且目录查询返回通道列表时，自动填充通道选择器，支持点选任意通道发起点播与云台控制。
     - `GB_UPPER (EXTERNAL)` / `ONVIF_CLIENT (EXTERNAL)`（如 Voglander）：切换为**外部平台观测面板**——展示外部目标地址/编码/传输、外部诊断页链接（若有）、**从外部平台实时收到的入站活动推流会话与发包统计**、以及人工步骤标注框；**隐藏/禁用“目录查询 / 发起点播 / 验证首包超时”按钮**，提示「请在外部平台侧发起查询或点播，下方时间线将实时呈现收发报文与推流证据」。

3. **系统设置与设备网络补充**：
   - 在 `SettingsView`、`DeviceCreateDrawer`、`DeviceConfigDrawer` 与 `PeerConfigDrawer` 同步暴露 `advertisedIp`（支持从后端新增只读接口或运行中心读取本机局域网 IPv4 列表快速选择）。

---

## 8. 分阶段实施路线与验收策略

遵循本仓「契约先行 + Mock 契约验收为主」规范，建议分 3 个阶段独立提 PR 推进：

| 阶段 | 核心交付范围 | 契约与验收重点 |
|---|---|---|
| **阶段 1：止血修复 + 本地 `GB_UPPER` 完整化** | 1. 增量扩展 `DS2PeerConfig`（`LOCAL GB_UPPER` 的 `realm`/`password`/`authMode`/`transport`/`registrationPolicy`）与 `DS2Registration` 观测字段；<br>2. 前端 `PeersView` 补齐 `PeerConfigDrawer`（新建/编辑/删除）、`LOCAL GB_UPPER` 完整 SIP 表单及「已注册设备与入站 Case」抽屉；<br>3. `LocalGbUpperRuntime` 注册表、入站 SIP Case 实时回流 `PeerService` 与 `TimelineService`；<br>4. 修复 `LabService.validatePair()` 与内存假兜底（拦截 `DEVICE↔GB_LOWER` 与外部对端伪造响应）。 | 同步更新 `docs/contracts/product-v1/`（`models.py` / `openapi.json` / `SHA256SUMS`）；新增本地 `GB_UPPER` 外部客户端真实 SIP `REGISTER/401/200/403/Keepalive/Alarm` Mock/回环单测与 `PeersView` Vitest 单测。 |
| **阶段 2：实验室统一“设备”模型 + 外部设备/Voglander 双向闭环** | 1. 重构 `LabService` 与 `LoopbackMediaSessionGateway` 解耦 `DEVICE` 硬假设，支持 `PEER↔PEER` 与 `LOCAL GB_UPPER` 对外部已注册设备执行查询、点播收流解码、云台与停播；<br>2. `GbDeviceRuntime` 补齐外部上级入站命令/点播时间线与 `EXTERNAL_INBOUND` 活动会话；前端暴露 `advertisedIp`；<br>3. `ProtocolLabView` 弹窗统一“设备”分组选择，左右栏按角色/来源自适应切换，`PeersView` 智能跳转 `/lab`。 | 新增 `LOCAL GB_UPPER ↔ EXTERNAL GB_DEVICE` 与 `LOCAL DEVICE ↔ EXTERNAL GB_UPPER` 回环契约测试；Vitest 覆盖 `labContract` 与弹窗/左右栏状态矩阵。 |
| **阶段 3：`GB_LOWER` 级联完整闭环 + SIP TCP（按需）** | 1. 前端补齐 `LOCAL GB_LOWER` 的 `uppers` / `sharedSources` 配置与 `lowerRegistration` 操作；<br>2. `LocalGbLowerRuntime` 支持连接外部 `GB_UPPER` 并补齐 `DeviceInfo`/`DeviceStatus`/`RecordInfo`/`PTZ`/`INVITE`/`BYE` 级联代理；<br>3. 补齐 `PeerService.relations()` 的级联与外部注册关系边；<br>4. 按确认结论补齐 GB28181 SIP over TCP 客户端/服务端监听。 | 新增 `CASCADE`（本地与外部上级）完整级联回环契约测试与关系图单测。 |

---

## 9. 源码与契约依据索引

- **前端测试端与表单**：
  - `web/src/views/peers/PeersView.vue`（角色定义 L37-L50、建参逻辑 L228-L273、协议调试无条件跳转 L588-L597、创建弹窗与文案 L710-L772）
  - `web/src/components/DeviceConfigDrawer.vue`（L85-L87 仅筛选 `GB_UPPER`）
  - `web/src/components/DeviceCreateDrawer.vue`（L80-L82 仅筛选 `GB_UPPER`）
- **前端协议实验室**：
  - `web/src/views/lab/ProtocolLabView.vue`（路由回退拼错配对 L279-L310、双栏硬编码 L999-L1197、新建弹窗 L1291-L1325）
  - `web/src/views/lab/labContract.ts`（`peerRoleForProtocol` L186-L189、`buildLabPair` L201-L216）
- **后端实验室与网关**：
  - `src/main/java/io/github/lunasaw/devicesimulator/v2/lab/LabService.java`（`query` 内存兜底 L272-L325、`remotePtz` 内存兜底 L368-L371、`validatePair` 与 side 提取 L1284-L1328）
  - `src/main/java/io/github/lunasaw/devicesimulator/v2/peer/PeerService.java`（`lowerRegistration` L339-L388、`registrations` L457-L485、`relations` L519-L572、`toPeerView` L906-L935）
  - `src/main/java/io/github/lunasaw/devicesimulator/v2/adapter/LoopbackPeerProtocolGateway.java`（`startPeer` L80-L120、`queryPeerDetailed`/`resolveGbId` L177-L267、`LocalGbUpperRuntime` L309-L467、`LocalGbLowerRuntime` L891-L1154）
  - `src/main/java/io/github/lunasaw/devicesimulator/v2/adapter/LoopbackDeviceProtocolGateway.java`（`resolveUpperSession` L710-L776、硬编码 UDP L838-L875、`handleInboundRequest` L926-L1150）
  - `src/main/java/io/github/lunasaw/devicesimulator/v2/adapter/LoopbackMediaSessionGateway.java`（`runUnobservableExternal` L101-L108、`runGbRtpSession` L110-L118）
- **部署策略、场景模板与契约**：
  - `src/main/java/io/github/lunasaw/devicesimulator/v2/runtime/DeploymentPolicy.java`（`resolveAdvertisedIp` L251-L261）
  - `src/main/java/io/github/lunasaw/devicesimulator/v2/V2Application.java`（`CASCADE` 模板 L553-L568）
  - `docs/contracts/product-v1/models.py`（`PeerConfig`/`PeerState`/`Pair`/`Lab` L325-L359）
  - `docs/contracts/product-v1/protocols.md`（角色方向与诚实观测边界 L7-L19）

---

## 10. 待评审确认事项

在进入契约修订与编码实施前，建议确认以下 5 项设计取舍：

1. **本地 `GB_UPPER` 密码与准入默认策略**
   - 建议：支持界面直接填明文 `password`（持久化本地配置，日志/时间线/导出继续脱敏）或免鉴权开关；默认 `registrationPolicy=OPEN`（任意通过密码校验的外部设备均可直接注册并展示在界面）。
2. **动态注册外部设备的展示位置**
   - **选项 A（推荐）**：实时展示在「测试端 → 该 `GB_UPPER` 详情抽屉（已注册设备 + 入站 Case）」并自动出现在协议实验室「设备」下拉中，按需点击“保存为外部引用”；
   - **选项 B**：同时在「设备」主列表中自动生成只读外部设备条目。
3. **GB28181 SIP over TCP 的落地节奏**
   - 确认第一期是先保 **UDP + 局域网 `advertisedIp` 完整闭环**、TCP 放第三期，还是第一期即同步补齐设备端与本地上级的 SIP TCP 收发？
4. **分阶段优先级**
   - 确认是否按「阶段 1（本地 `GB_UPPER` + 止血）→ 阶段 2（实验室统一“设备” + 外部设备/Voglander 双向闭环）→ 阶段 3（`GB_LOWER` 级联全功能）」依次交付，还是希望把 `GB_LOWER` 级联提前到阶段 2？
5. **契约更新与主干基线对齐**
   - 确认后续实施 PR 是否基于当前 `test/lan-connectivity-20261226` 合入 `master` 后的最新基线，并按本仓「契约先行」规范同步更新 `docs/contracts/product-v1/` 与 `SHA256SUMS`。
