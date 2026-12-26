# Device Simulator 模拟端角色、内外联配对与协议实验室重构设计方案

> **状态**：核心决策已拍板（2026-12-26，进入「`697bb9a` 精选整理 → Phase 0 契约 PR」前锁定基线；本 PR 仅更新方案文档，不修改冻结契约与业务代码）
> - **主干基线**：`lunasaw/device-simulator` `master` `cc58ef6081e3db8d388484c6805b35b1ddd33208`（代码等价 `885b342416025d8eb6377cb67d80e4b18d7448b7`）
> - **待精选合入参考分支**：`test/lan-connectivity-20261226` `697bb9acac239e8b04b57e681db71f74ada6ab85`（须精选整理局域网 `bindIp`/`advertisedIp` 与外部直连能力，**禁止全量合并**，详见第 10 节决策 5）
> - **契约基线**：`DS2 2.0.0-rc.3`（[`docs/contracts/product-v1/`](../../contracts/product-v1/README.md)，55/55 `SHA256SUMS` 零改动）
> - **锁定 SDK**：`Sip-Proxy 1.8.12`（`gb28181-common` / `client` / `server` / `sip-common`）、`Onvif-Proxy 0.1.4`（`onvif-client` / `onvif-server`）；可选外部媒体引擎：ZLMediaKit（ZLM，默认关闭以保单进程离线零依赖）

---

## 1. 背景与源码只读核实结论

### 1.1 需求背景

在真实联调与协议测试中，`device-simulator` 需要提供更灵活、低限制且诚实可观测的本地/外部连接与调试能力：

1. **模拟端同时支持本地和外部连接，角色定义不过度限制**：本地模拟设备/下级可对接外部上级平台（如 Voglander），外部真实设备/外部下级平台也可对接本模拟器的本地国标上级。
2. **本地国标上级（`LOCAL GB_UPPER`）即配即用、可观测入站 Case**：创建与编辑本地 `GB_UPPER` 时，可在界面配置 SIP 编码（`gbId`）、域（`realm`）、监听/通告地址、端口、传输协议与鉴权配置等；启用后即具备真实国标上级能力，允许本地/外部设备或下级向它注册，并在界面实时看到注册列表与入站交互 Case。
3. **协议实验室统一“设备”概念并兼容外部设备与上下级场景**：现有新建会话弹窗写死「模拟设备 + 通道 + `GB_UPPER` / `ONVIF_CLIENT`」，需要兼容外部设备、本地下级平台、外部下级平台与动态注册设备。
4. **澄清并修正 `GB_LOWER`（国标下级平台）的语义、建链路径与实验室交互错误**：明确外部 `GB_LOWER` 与本地 `GB_LOWER` 的职责，根治从 `GB_LOWER` 点击「协议调试」被错配为「演示国标球机 ↔ 下级平台」且左右栏按上级渲染的问题。

### 1.2 源码核实一：“演示国标球机 ↔ 下级平台”错配链路与伪造观测缺陷

经对 `master`（`885b342416025d8eb6377cb67d80e4b18d7448b7`）只读排查，**当前协议实验室将所有进入的对端 `PEER` 一律按主控端（`GB_UPPER` / `ONVIF_CLIENT`）处理，未按 `role` 与 `source` 区分方向与控制边界**：

```mermaid
flowchart LR
    A["PeersView.vue:L534-L542<br/>点击 GB_LOWER 协议调试"] --> B["跳转 /lab?peerId=下级ID<br/>（不带 deviceId/role）"]
    B --> C["ProtocolLabView.vue:L293-L309<br/>qDeviceId 为空回退 devices[0]<br/>（演示国标球机）"]
    C --> D["labContract.ts:L201-L208<br/>buildLabPair 固定拼装<br/>DEVICE(球机) -> PEER(下级)"]
    D --> E["LabService.java:L1264-L1269<br/>validatePair 仅拦 DEVICE<->DEVICE<br/>直接放行"]
    E --> F["ProtocolLabView.vue:L999-L1197<br/>左=设备侧 / 右=上级操作按钮<br/>与 GB_UPPER 完全一致"]
```

在该错误会话（或 `EXTERNAL GB_UPPER` 会话）中，点击按钮触发的真实后端路径与隐藏缺陷如下（行号均已核实至 `master` `885b3424`）：

| 界面操作 | 实际触发的源码路径 | 实际结果与缺陷 |
|---|---|---|
| 左侧「发送注册」 | [`ProtocolLabView.vue`](../../../web/src/views/lab/ProtocolLabView.vue) → `bindingIdFor(activeDevice, activePeerId)` | 找不到绑定（`DeviceConfigDrawer` 仅允许设备绑定 `GB_UPPER`），报错「该设备尚未绑定 GB28181 上级」。 |
| 右侧「目录/能力查询」 | [`LabService.java:L299-L368`](../../../src/main/java/io/github/lunasaw/devicesimulator/v2/lab/LabService.java#L299-L368) → [`LoopbackPeerProtocolGateway.java:L180-L199`](../../../src/main/java/io/github/lunasaw/devicesimulator/v2/adapter/LoopbackPeerProtocolGateway.java#L180-L199) 查 `upperRuntimes.get(peerId)` 为 `null` | **静默内存兜底造假**：未发送任何 SIP 报文，直接读本地设备内存通道并向时间线写入 `CONFIRMED` 记录。 |
| 右侧「云台控制」 | [`LabService.java:L425-L435`](../../../src/main/java/io/github/lunasaw/devicesimulator/v2/lab/LabService.java#L425-L435) → `sendRemotePtz()` 返回 `false` | **静默内存兜底造假**：未发送 SIP `DeviceControl`，直接修改本地内存 PTZ 姿态并记 `CONFIRMED`。 |
| 右侧「发起点播」 | [`LoopbackMediaSessionGateway.java:L105-L111`](../../../src/main/java/io/github/lunasaw/devicesimulator/v2/adapter/LoopbackMediaSessionGateway.java#L105-L111) 查 `registry.upperController(peerId)` 为 `null` | 返回 `UNREACHABLE: 本地 GB28181 设备或上级测试端未就绪`；且同文件 L108 强要求 `registry.gbDevice(ctx.deviceId()) != null`，阻断对外部已注册设备的真实点播。 |
| 跨机收外部 RTP 流 | [`LoopbackMediaSessionGateway.java:L121-L129`](../../../src/main/java/io/github/lunasaw/devicesimulator/v2/adapter/LoopbackMediaSessionGateway.java#L121-L129) | **硬编码绑定 `127.0.0.1:0`**：即便 [`LocalGbUpperRuntime.inviteLive()`](../../../src/main/java/io/github/lunasaw/devicesimulator/v2/adapter/LoopbackPeerProtocolGateway.java#L691-L700) 在 SDP `o=/c=` 通告了 `advertisedIp`，局域网外部设备发往 `<advertisedIp>:<localRtpPort>` 的 PS/RTP 流仍会被 `127.0.0.1` 套接字拒收。 |
| 对 `EXTERNAL GB_UPPER` 点查询/点播 | `upperRuntimes.get(peerId)` 为 `null`；点播落入 [`LoopbackMediaSessionGateway.java:L96-L103`](../../../src/main/java/io/github/lunasaw/devicesimulator/v2/adapter/LoopbackMediaSessionGateway.java#L96-L103) `runUnobservableExternal()` | **违背诚实观测原则**：查询落入内存假结果；点播返回硬编码假发包计数 `(16 packets, 22400 bytes)`，违背 [`protocols.md`](../../contracts/product-v1/protocols.md#L7-L13)「禁止由模拟设备代上级发送邀请与伪造计数」红线。 |

### 1.3 源码核实二：外部/本地 `GB_LOWER` 的真实含义、上级归属与现状断层

源码与契约中，`GB_LOWER` 按 `source` 存在两种截然不同的业务含义：

| 组合 | 契约设计语义 | 对应上级是谁 | 当前 `master`（`885b3424`）实际状态与断层 |
|---|---|---|---|
| **`EXTERNAL` + `GB_LOWER`**（外部目标中的 `GB_LOWER`） | 代表**外部真实的国标下级平台（级联子域）**，由外部下级自行向本模拟器的 `LOCAL GB_UPPER` 注册并接受查询/点播（见 [`protocols.md:L10-L11`](../../contracts/product-v1/protocols.md#L10-L11)、[`models.py:L328-L329`](../../contracts/product-v1/models.py#L328-L329)）。 | 本模拟器的 **`LOCAL GB_UPPER`**。 | 1. **UI 文案误导与角色缺失**：[`PeersView.vue:L666-L672`](../../../web/src/views/peers/PeersView.vue#L666-L672) 在 `EXTERNAL` 下仍显示「国标**模拟**下级平台（GB_LOWER）」，且角色下拉缺少 `GB_DEVICE` 与 `ONVIF_DEVICE`；<br>2. **运行时零消费**：可保存配置，但 `LoopbackPeerProtocolGateway`、`LabService`、`PeerService.registrations`/`relations` 均未消费。 |
| **`LOCAL` + `GB_LOWER`**（本地模拟中的 `GB_LOWER`） | 模拟一台**国标级联下级平台**：向下汇聚本场景选定设备的通道（`sharedSources`），向上注册到 1 个或多个 `GB_UPPER`（`uppers`）（见 [`V2Application.java:L553-L568`](../../../src/main/java/io/github/lunasaw/devicesimulator/v2/V2Application.java#L553-L568) `CASCADE` 模板）。 | 配置在 `GB_LOWER.uppers[].peerId` 中的 **`GB_UPPER`**（本地 `GB_UPPER` 或外部平台如 Voglander）。 | 1. **底层半成品**：[`LocalGbLowerRuntime`](../../../src/main/java/io/github/lunasaw/devicesimulator/v2/adapter/LoopbackPeerProtocolGateway.java#L900-L1154) 仅实现随机 UDP 端口 `0` 绑定、`lowerRegistration` 发 `REGISTER` + `Keepalive` 及 `Query Catalog` 应答；<br>2. **Schema 漏字段**：[`LocalGbLowerRuntime:L1128`](../../../src/main/java/io/github/lunasaw/devicesimulator/v2/adapter/LoopbackPeerProtocolGateway.java#L1128) 读取了 `ss.path("gbId")`，但 [`models.py:L326`](../../contracts/product-v1/models.py#L326) 的 `sharedSources` Schema 漏定义了可选 `gbId_`；<br>3. **UI 不可配不可控**：[`PeersView.vue`](../../../web/src/views/peers/PeersView.vue) 不能配置 `gbId` / `uppers` / `sharedSources`，无编辑（`configurePeer`）/删除（`deletePeer`）入口，前端未调用 [`lowerRegistration`](../../../src/main/java/io/github/lunasaw/devicesimulator/v2/peer/PeerService.java#L339-L395)；<br>4. **无法连外部上级**：[`registerUpper()`](../../../src/main/java/io/github/lunasaw/devicesimulator/v2/adapter/LoopbackPeerProtocolGateway.java#L964-L977) 仅查 `registry.peer(upperPeerId)`，不解析 `EXTERNAL GB_UPPER`；<br>5. **级联能力缺失**：[`handleInbound()`](../../../src/main/java/io/github/lunasaw/devicesimulator/v2/adapter/LoopbackPeerProtocolGateway.java#L1114-L1142) 未实现 `DeviceInfo`/`DeviceStatus`/`RecordInfo`/`DeviceControl(PTZ)`/`INVITE`/`ACK`/`BYE`；<br>6. **无法在实验室建会话**：后端 `LabService` 写死 `extractKindId(pair, "DEVICE")` 与 `"PEER"`。 |

**关键结论**：当测试端是下级（`GB_LOWER`）时，在国标级联交互中它承担的是**被上级查询/点播、主动向上级注册的“设备/下级侧（被管端）”**，上级必须由一个 **`GB_UPPER`**（本地或外部）承担：
- `LOCAL GB_LOWER ↔ LOCAL GB_UPPER`：本地级联自环（双端可控可观测）。
- `LOCAL GB_LOWER ↔ EXTERNAL GB_UPPER`（如 Voglander）：本端控下级注册/共享/报警，观测外部上级发来的级联查询与点播。
- `EXTERNAL GB_LOWER ↔ LOCAL GB_UPPER`：外部下级向本地上级注册，本端 `LOCAL GB_UPPER` 发起目录查询、点播外部下级通道与云台控制。

### 1.4 源码核实三：`LOCAL GB_UPPER` 与外部设备对接的其他缺口

- [`LocalGbUpperRuntime`](../../../src/main/java/io/github/lunasaw/devicesimulator/v2/adapter/LoopbackPeerProtocolGateway.java#L311-L469) 已支持 `bindIp` 与 `advertisedIp`（由 `232914b` 引入），但仍硬编码 `DEFAULT_REALM = "3402000000"`（L422）、只监听 UDP（L344–L347）、**未消费配置中的 `responsePolicy`**；
- `handleRegister()` / `handleMessage()` 收到的 `REGISTER`（401/200/403/注销）、`Keepalive`、`Alarm` 仅改写内存 Map 与计数器，**既不写入 `TimelineService`，也不回流至 [`PeerService.registrations()`](../../../src/main/java/io/github/lunasaw/devicesimulator/v2/peer/PeerService.java#L457-L485)**（后者仅遍历本地 `devices.listDevices()`）；
- [`GbDeviceRuntime.handleInboundRequest()`](../../../src/main/java/io/github/lunasaw/devicesimulator/v2/adapter/LoopbackDeviceProtocolGateway.java#L888-L940) 处理外部上级发来的 `Query`/`DeviceControl`/`INVITE`/`ACK`/`BYE`/`INFO` 时未回调写入 `TimelineService` 和活动会话，且当前仍固定 UDP 传输。

---

## 2. 当前实现 vs 期望能力全景对比

| 维度 | 当前 `master`（`885b3424`）现状 | 重构目标 |
|---|---|---|
| **角色与来源边界** | 「模拟设备（`DEVICE`）」与「测试端（`PEER`）」强割裂；下拉缺 `GB_DEVICE`/`ONVIF_DEVICE`；外部 `GB_LOWER` 仍称「模拟下级平台」。 | **来源（`LOCAL`/`EXTERNAL`）与协议角色（`role`）正交解耦**：角色只表达协议职责，来源只决定本地可控性；UI 文案去掉误导性的“模拟”前缀。 |
| **本地 `GB_UPPER` 配置** | 新建仅支持「名称 + 监听端口」；前端无编辑（`configurePeer`）/删除（`deletePeer`）；`realm` 硬编码、未消费 `responsePolicy`、仅 UDP。 | 创建与编辑界面可配 `gbId`、`realm`、`bindIp`、`advertisedIp`、`sipPort`、`transport`、鉴权模式与凭据、`version`、`responsePolicy` 与注册准入策略。 |
| **本地 `GB_UPPER` 上级能力与 Case 展示** | 外部 `REGISTER`/`Keepalive`/`Alarm` 只进内部 Map，不进 `TimelineService` 也不在 `registrations` 暴露，界面完全不可见。 | 启用后作为真实国标上级接受本地/外部设备与下级注册；界面实时呈现**已注册列表（含动态外部注册）**与**入站信令/心跳/报警 Case 流**，支持一键查目录或进入实验室调试。 |
| **本地设备连外部上级（如 Voglander）** | `master` 外部目标仅走 `targetRef`（直连 `address`/`password` 尚在未合入的 `697bb9a`）；设备端固定 UDP；外部入站命令与点播不入时间线/会话；实验室右栏未切外部只读态。 | 暴露局域网 `advertisedIp` 并按分期补齐直连目标与 SIP TCP；外部入站查询/点播/云台/停播实时进入时间线与 `EXTERNAL_INBOUND` 活动会话；实验室对端侧诚实呈现外部只读观测态（禁止伪造按钮）。 |
| **本地 `GB_LOWER` 级联** | 后端半成品（不支持外部上级、仅应答 Catalog）；`models.py` 漏 `sharedSources[].gbId`；前端不可配不可控，点「协议调试」错配为「设备 ↔ 下级」。 | 前端可配 `gbId`、多上级（本地+外部）、`sharedSources`（含对外共享编码）与 `lowerRegistration`；后端支持连外部上级并补齐级联查询、点播、云台代理；实验室可与 `GB_UPPER` 正常配对。 |
| **协议实验室新建与交互** | 弹窗写死「模拟设备 + 通道 + `GB_UPPER`/`ONVIF_CLIENT`」；左右栏固定双本地可控态；后端假设配对必为 `DEVICE + PEER`；缺路由时静默造假。 | 弹窗将左侧统称**「设备」**（分组涵括本地模拟设备、本地下级、外部设备/下级、动态注册设备），自动过滤合法对端；支持 `DEVICE↔PEER` 与 `PEER↔PEER`；双栏按角色与来源自适应，零伪造响应。 |

---

## 3. 目标概念模型：来源、协议角色与动态注册

### 3.1 两个正交维度

1. **来源（`source`）——决定控制权限与观测边界**
   - `LOCAL`（本地模拟）：由 `device-simulator` 托管进程与监听端口，支持启停、修改配置、故障注入、主动发送本侧协议报文与完整收发观测。
   - `EXTERNAL`（外部连接）：运行在外部主机或进程（如 Voglander、实体 IPC/NVR、外部平台），模拟器仅保存连接与身份信息，**禁止本地启停、故障注入或代发外部侧命令**，但真实记录跨网交互报文与媒体证据。
   - **动态入站外部客户端（`origin = DYNAMIC_EXTERNAL`）**：当未在场景内预先建档的外部国标设备或下级向 `LOCAL GB_UPPER` 发起 `REGISTER` 并通过鉴权时，实时出现在本地上级的已注册列表中，可直接查目录或进入协议实验室调试，并支持一键“保存为场景外部引用”。

2. **协议角色（`role`）——只定义协议方向与职责**

| 协议 | 归属侧（实验室视角） | 角色枚举 | 统一 UI 称谓 | `LOCAL` 含义 | `EXTERNAL` 含义 |
|---|---|---|---|---|---|
| GB28181 | 设备 / 下级侧（被管端） | `GB_DEVICE` | 国标设备（IPC/NVR） | 场景内模拟设备（`kind=DEVICE`） | 外部国标设备（手工配置或动态注册） |
| GB28181 | 设备 / 下级侧（被管端） | `GB_LOWER` | 国标下级平台 | 模拟器聚合通道的本地级联下级 | 外部真实国标下级平台 |
| GB28181 | 上级 / 客户端侧（主控端） | `GB_UPPER` | 国标上级平台 | 模拟器托管的本地国标上级服务 | 外部国标上级平台（如 Voglander） |
| ONVIF | 设备 / 下级侧（被管端） | `ONVIF_DEVICE` | ONVIF 设备 | 场景内模拟设备（`kind=DEVICE`） | 外部 ONVIF 设备（地址或获准目标） |
| ONVIF | 上级 / 客户端侧（主控端） | `ONVIF_CLIENT` | ONVIF 客户端 | 模拟器托管的本地 ONVIF 客户端 | 外部 ONVIF 客户端引用（被动观测） |

> **术语原则**：所有角色显示名不再夹杂“模拟”字样，归属统一由独立的「来源：本地模拟 / 外部连接」徽标区分；协议实验室将左侧被管端统称为**「设备」**（下拉内用分组区分本地设备、本地下级、外部设备/下级与动态注册设备）。

### 3.2 安全与部署边界（严格遵守 `AGENTS.md`）

- **默认回环与部署授权红线**：默认运行时与单元测试严格维持回环与合成数据，不私自放开私网/外网目标。如后续吸收试验分支 `697bb9a` 的局域网 `bindIp`、外部直连地址、`v2.allowPrivate` 或本方案的明文密码 / `registrationPolicy=OPEN`，必须受 `DeploymentPolicy` 显式部署开关/授权范围控制（默认隔离环境保持受限，禁止静默绕过授权边界）。
- **凭据脱敏红线**：明文 `password` 仅落本地受保护配置，日志（`LogRingBuffer`）、时间线 SIP 原文（`LoopbackSipSupport.redactSipMessage`）、历史提取（`extract`）与导出报告强制脱敏，绝不输出明文凭据。
- **Mock 单测零回归红线**：`V2Application` 默认隔离 `mock` 网关模式下既有 13 个控制面单测保持无套接字确定性行为；真实协议错误阻断与零伪造策略在 `loopback` 适配器模式及 `EXTERNAL` 角色预检中严格生效。

---

## 4. 配对关系与方向矩阵

### 4.1 统一配对抽象

后端 `LabService` 与前端 `ProtocolLabView` 不再假设 `pair` 必为一侧 `kind=DEVICE`、一侧 `kind=PEER`，改为遵循 [`protocols.md:L15`](../../contracts/product-v1/protocols.md#L15) 的方向约定统一解析：
- **`managedSide`（左栏：设备 / 下级侧）**：协议上的被查询/被点播方。
  - GB28181 下对应 `pair.initiator`（向上级发注册/保活/报警），可为 `DEVICE`、`PEER(GB_DEVICE)` 或 `PEER(GB_LOWER)`。
  - ONVIF 下对应 `pair.responder`，可为 `DEVICE` 或 `PEER(ONVIF_DEVICE)`。
- **`controllerSide`（右栏：上级 / 客户端侧）**：协议上的主动查询/点播/控制方。
  - GB28181 下对应 `pair.responder`，必须为 `PEER(GB_UPPER)`。
  - ONVIF 下对应 `pair.initiator`，必须为 `PEER(ONVIF_CLIENT)`。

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
    L1 <-->|"C1"| R1
    L1 <-->|"C2"| R2
    L2 <-->|"C4"| R1
    L2 <-->|"C5"| R2
    L3 <-->|"C3 / C6"| R1
    L4 <-->|"C3 / C6"| R1
    L1 <-->|"C7"| R3
    L1 <-->|"C8"| R4
    L3 <-->|"C7"| R3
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

1. **同向配对**：`DEVICE ↔ DEVICE`、`DEVICE ↔ GB_LOWER`、`GB_LOWER ↔ GB_LOWER`、`GB_UPPER ↔ GB_UPPER`、`GB_DEVICE ↔ GB_DEVICE`、`GB_DEVICE ↔ GB_LOWER`、`ONVIF_CLIENT ↔ ONVIF_CLIENT`、`ONVIF_DEVICE ↔ ONVIF_DEVICE` → 返回 `422 ROLE_MISMATCH` 并给出明确指引。
2. **双外部配对**：`EXTERNAL ↔ EXTERNAL` → 返回 `422 ROLE_MISMATCH`（「至少一侧须为本地模拟实体，否则模拟器无法收发或观测协议流量」）。
3. **跨协议配对**：`GB28181` 会话中混入 ONVIF 角色或 `ONVIF` 会话中混入 GB 角色 → 返回 `422 ROLE_MISMATCH`。

---

## 5. 契约先行：`/sim/v2` 控制面增量规划（拟 `2.0.0-rc.4`）

严格遵循本仓「**契约 PR 与生产实现 PR 分离**」规则：待第 10 节拍板后，先独立提交 **Phase 0 契约 PR**，更新 `docs/contracts/product-v1/`（`models.py` / `operations.py` / `examples.py` / `protocols.md` / `domain.md`）、重新生成 `openapi.json` / `mock.json` / `SHA256SUMS` 并同步 Apifox 项目 `6629203` 模块 `9078889` 评审锁摘要，再进入 Phase 1–3 编码。

### 5.1 已存在于 `DS2 2.0.0-rc.3`（无需改契约即可接通）

- `DS2Network.{bindIp, advertisedIp, sipPort, transport}`（[`models.py:L155-L161`](../../contracts/product-v1/models.py#L155-L161)）；
- `PeerConfig(LOCAL GB_UPPER)` 的 `gbId` / `version` / `responsePolicy` / `credentialRef` / `autoStart`（[`models.py:L324`](../../contracts/product-v1/models.py#L324)）；
- `PeerConfig(LOCAL GB_LOWER)` 的 `gbId` / `sharedSources` / `uppers`（[`models.py:L325-L326`](../../contracts/product-v1/models.py#L325-L326)）；
- `PeerConfig(EXTERNAL)` 的 `GB_DEVICE` / `ONVIF_DEVICE` 角色（[`models.py:L328-L331`](../../contracts/product-v1/models.py#L328-L331)）；
- M4 路由：`configurePeer`、`deletePeer`、`lowerRegistration`、`registrations`。

### 5.2 拟在 `DS2 2.0.0-rc.4` 新增的向后兼容可选字段

所有新增字段均可选，既有 `2.0.0-rc.3` 样例与 138 ops 100% 向后兼容：

| 模型 / 接口 | 拟新增可选字段或修订 | 说明 |
|---|---|---|
| `DS2PeerConfig`（`LOCAL GB_UPPER`） | `realm`（默认 `gbId` 前 10 位）、`authMode`（`DIGEST` / `NONE`；填密码走 `DIGEST`，留空可走 `NONE`）、`password`（可选明文密码，优先级高于 `credentialRef`，强制脱敏）、`registrationPolicy`（默认 `OPEN` 允许所有设备注册，可选 `ALLOWLIST`） | 已由决策 D1 锁定；`transport` 复用 `network.transport`。 |
| `DS2PeerConfig`（`LOCAL GB_LOWER`） | `realm`、补正 `sharedSources[].gbId`（20 位可选对外共享编码，修复 `2.0.0-rc.3` 与 `LocalGbLowerRuntime:L1128` 不一致） | 支持 `network.sipPort` 固定端口绑定（不再强制绑定 `0`）。 |
| `DS2PeerConfig`（`EXTERNAL GB_*`） | 承接前置基线精选 PR（自 `697bb9a` 精选，受 `DeploymentPolicy` 显式授权控制），在 `2.0.0-rc.4` 正式纳入直连 `address(ip, port)` 与可选 `password`（与 `targetRef` 二选一）；对被动注册的 `EXTERNAL GB_DEVICE` / `GB_LOWER` 允许 `address` 留空仅凭 `gbId` 匹配。 | 已由决策 D5 锁定；先完成基线精选再在 Phase 0 冻结契约。 |
| `DS2PeerState` & `DS2Registration` | `PeerState` 真实回填 `registeredCount`、`channelCount`、`lastHeartbeatAt`、`lastSeenAt` 及实际监听/通告地址；`Registration` 扩展只读观测字段 `origin`（`LOCAL_DEVICE \| LOCAL_LOWER \| EXTERNAL_PEER \| DYNAMIC_EXTERNAL`）、`deviceGbId`、`remoteAddress`（`ip:port`）、`transport`、`expiresAt`、`lastHeartbeatAt`、`alarmCount`、`catalogChannels`（可选缓存）。 | 合并呈现本地设备、本地 `GB_LOWER`、已建档外部目标及动态入站注册客户端。 |
| `DS2Target` / `DS2Pair`（动态注册进实验室） | **已选定方案 A**：对动态注册设备点「进入协议实验室」时，自动以 `source=EXTERNAL, role=GB_DEVICE`（或 `GB_LOWER`）生成或复用带 `origin=DYNAMIC` 标记的 `PEER` 引用，再以标准 `PEER ↔ PEER` 打开 `Lab`（未点「保存为外部引用」前不污染设备与测试端主列表），**无需新增 `DS2Target.kind` 枚举**；`channelId` 对外部被管端可省略。 | 已由决策 D2 锁定，无缝复用 `DS2Pair`/`Timeline`/`Extract`/`Report` 全链路。 |
| `DS2Session` & `play` | `Session` 新增可选只读 `initiatedBy`（`LOCAL_CONTROLLER` / `EXTERNAL_INBOUND`）与 `mediaEngine`（`BUILTIN` / `ZLM`）；`play` 的媒体 `transport` 在启用 ZLM 媒体引擎时扩展支持 `TCP_PASSIVE` / `TCP_ACTIVE`（内置引擎模式仅支持 `UDP`，选 TCP 明确返回 `422 UNSUPPORTED`）。 | 已由决策 D3 锁定，向后兼容既有会话字段与单进程零依赖默认模式。 |

---

## 6. 协议运行时与观测闭环设计

### 6.1 本地 `GB_UPPER` 真实上级运行时（`LocalGbUpperRuntime`）

1. **可配置域、鉴权与应答策略**：
   - 启动时读取 `activeConfig.realm`（缺省 `serverId.substring(0, 10)`）、`responsePolicy`（`REJECT_AUTH` 直接回 `403`，`REJECT_BUSY` 回 `486`）、`authMode`（`NONE` 跳过 401 直接 200 OK，`DIGEST` 按 `password > credentialRef > 默认凭据` 校验 Digest）。
   - 监听按 `network.bindIp` / `network.sipPort` 绑定并在 Via/Contact/SDP 使用 `advertisedIp`；SIP TCP 监听按第 10 节决策同期或分期补齐。
2. **注册表暴露、过期清理与入站 Case 回流**：
   - `PeerProtocolGateway` 通过 `default` 方法扩展 `listUpperRegistrations(peerId)` 与 `setUpperEventObserver(...)`（保证既有 Mock 单测零改动兼容）。
   - `LocalGbUpperRuntime.registrations` 维护 `deviceGbId`、`remoteHost`、`remotePort`、`transport`、`registeredAt`、`expiresAtMs`、`lastHeartbeatMs`、`authenticated`、`alarmCount`，定期扫描超期条目置为 `EXPIRED`。
   - `handleRegister()`（初始请求、401 质询、200 成功、403 拒绝、Expires=0 注销）与 `handleMessage()`（`Keepalive`、`Alarm`、`Catalog`/`DeviceInfo` 响应）全部通过观察者回调写入 `TimelineService`（附脱敏 SIP 原文、`peerId`、`deviceGbId` 及匹配到的 `labId`）。
   - `PeerService.registrations()` 合并返回本地设备、本地 `GB_LOWER` 与外部/动态注册客户端；`PeerService.relations()` 补齐 `GB_LOWER → GB_UPPER` 及 `EXTERNAL(已注册) → LOCAL GB_UPPER` 拓扑边。
3. **本地 `GB_UPPER` 面向外部设备/下级的主动查询、控制与真实收流解码**：
   - `LoopbackPeerProtocolGateway.resolveGbId()` 扩展支持：本地 `DEVICE` → 本地 `GB_LOWER` → 场景 `EXTERNAL GB_DEVICE / GB_LOWER`（读 `activeConfig.gbId`）。
   - `LocalGbUpperRuntime.executeQueryDetailed()` / `sendPtz()` / `sendReboot()` / `inviteLive()` 统一从 `registrations.get(targetGbId)` 读取远端真实 `host:port`，不再要求目标存在于 `registry.gbDevices`。
   - `LoopbackMediaSessionGateway.runGbRtpSession()`：
     - 解除 `registry.gbDevice(ctx.deviceId()) != null` 硬前提；
     - 外部设备优先取实验室选中/输入的 `channelGbId`（为空回退 `deviceGbId`）；
     - **修复 RTP 接收 Socket 绑定地址**：从硬编码 `127.0.0.1:0` 改为绑定 `upper.bindIp`（默认仍为 `127.0.0.1`，跨机局域网场景下与 SDP `c=IN IP4 <advertisedIp>` 配套），真实接收远端 PS/RTP 流并走统一解复用、首帧解码与 fMP4 预览管线。

### 6.2 本地模拟设备对接外部上级（`GbDeviceRuntime` & `LabService`）

1. **彻底移除 `LabService` 与媒体网关伪造兜底**：
   - `controllerSide.source == EXTERNAL` 时，`LabService.query / play / remotePtz / remoteDevice / subscribe` 预检直接返回 `422 ROLE_MISMATCH`。
   - `loopback` 适配器模式下，网关返回 `null` 或 `false` 时禁止回退读/改本地内存并写 `CONFIRMED`，必须如实返回 `FAILED`（`UNREACHABLE` / `TIMEOUT` / `PEER_REJECTED`）及原始 `issue`。
   - 删除 `LoopbackMediaSessionGateway.runUnobservableExternal()` 硬编码 `(16, 22400)` 假计数。
2. **外部上级入站指令与推流全可观测**：
   - `GbDeviceRuntime.handleInboundRequest()` 收到外部上级发来的 `Query`（`Catalog`/`DeviceInfo`/`DeviceStatus`/`RecordInfo`/`PresetQuery`/`MobilePosition`）、`DeviceControl`（`PTZ`/`TeleBoot`）、`INVITE`、`ACK`、`BYE`、`CANCEL`、`INFO`、`SUBSCRIBE` 时，回调写入 `TimelineService`（脱敏 SIP 原文、`bindingId`、匹配 `labId`）。
   - 收到外部上级 `INVITE` + `ACK` 建立推流后，向 `LabService` 登记 `initiatedBy = EXTERNAL_INBOUND` 活动会话，真实上报发送包数/字节数/码率（`receiverObservation = UNAVAILABLE`，省略 `receiver` 字段，绝不补零），收到 `BYE` 后置 `RELEASED`。
3. **跨机网络可达性与 TCP 传输**：
   - 前端在设备/测试端/设置表单暴露 `advertisedIp`（提供本机网卡 IP 下拉建议），`bindIp=0.0.0.0` 跨机通信时提示配置可达的 `advertisedIp`；
   - 按 `network.transport` / `upper.transport` 分期补齐真实 SIP TCP 客户端与服务端（首期若暂未支持 TCP，则明确校验并提示不支持，严禁“配置了 TCP 实际静默发 UDP”）。

### 6.3 本地 `GB_LOWER` 级联完整化（`LocalGbLowerRuntime`）

1. **支持绑定外部 `GB_UPPER`**：`registerUpper()` 抽取并复用与 `GbDeviceRuntime` 一致的上级解析器，同时支持本地已启动 `GB_UPPER` 与已授权 `EXTERNAL GB_UPPER`。
2. **支持固定端口与对外 `advertisedIp`**：若配置了 `network.sipPort` 则绑定指定端口并登记至 `ResourceRegistry`。
3. **补齐级联入站协议代理**：在 `Catalog` 基础上补齐 `DeviceInfo`、`DeviceStatus`、`RecordInfo`、`DeviceControl(PTZ)`、`INVITE/ACK/BYE/INFO`，严格按当前绑定的 `sharedSources` 过滤授权（未共享通道返回 `403`，严禁跨绑定泄露），复用源设备通道合成媒体与物理状态并独立管理对话租约。
4. **全链路事件入时间线**：`lowerRegistration` 与上级下发的级联查询/控制/点播统一记录到 `TimelineService`。

### 6.4 可选 ZLMediaKit（ZLM）双模媒体引擎设计（媒体面 vs 信令面边界）

针对跨机/真机 GB28181 联调中常见的 **RTP over TCP（主动/被动）收流、H.264/H.265 PS 解复用与浏览器低延迟预览** 诉求，采用**可选外挂 ZLM 的双模媒体架构**，并严格划清信令面与媒体面边界：

| 平面 | 责任归属 | ZLM 能否解决 | 落地策略 |
|---|---|---|---|
| **SIP 信令面**（`REGISTER` / `Keepalive` / `Catalog` / `INVITE` / `BYE` / `PTZ`） | `device-simulator` 自身协议栈（`Sip-Proxy 1.8.12` + `LocalGbUpperRuntime` / `GbDeviceRuntime` / `LocalGbLowerRuntime`） | **不能**（ZLM 为纯流媒体服务器，不处理 GB28181 SIP 信令） | Phase 1–2 先保 **SIP UDP + `advertisedIp`** 跨机闭环；**SIP over TCP** 在 Phase 3 于 Java SIP 层补齐（此前前端选 SIP TCP 明确拦截提示，禁止静默发 UDP）。 |
| **GB28181 媒体面**（PS/RTP UDP、TCP 被动 `TCP/RTP/AVP`、TCP 主动、多编码解复用与 fMP4/FLV/RTSP 预览） | `MediaSessionGateway` + `PreviewStreamGateway` 双模适配器 | **可以彻底解决**（通过 ZLM `openRtpServer` `tcp_mode=0/1/2` + `getRtpInfo` / `getMediaInfo` + 内置转封装流） | 保持默认零依赖内置引擎，同时支持通过配置开启可选 ZLM 媒体引擎（Phase 2 接入）。 |

1. **双模切换与离线零依赖红线**：
   - **默认内置模式（`v2.media.engine=builtin`）**：单 Java 17 进程运行，不依赖任何外部 ZLM 容器；覆盖回环/局域网 UDP PS/RTP 收发与解码，保障 Maven 单测、离线 Mock 契约与现有 CI `build.yml` 零外部重依赖。
   - **可选 ZLM 模式（`v2.media.engine=zlm`，显式配置 `v2.zlm.apiUrl`、`v2.zlm.secret`、`v2.zlm.mediaIp` 或通过可选 Docker Compose profile 启停）**：
     - 当 `LOCAL GB_UPPER` 发起 `play`（支持 `UDP` / `TCP_PASSIVE` / `TCP_ACTIVE` 媒体传输模式）时，调用 ZLM `openRtpServer`（`tcp_mode=0` UDP / `1` TCP 被动 / `2` TCP 主动，按会话隔离 `stream_id`）获取实际媒体监听端口；
     - 将 ZLM 的 `mediaIp:rtpPort`（及 `a=setup:passive|active`）写入 `INVITE` SDP 发往外部设备或本地设备；
     - 在观测窗口内轮询 ZLM `getRtpInfo` / `getMediaInfo`（或接收 ZLM Hook 回调）以获取真实 `FIRST_PACKET` / `DECODE`（轨道编解码与帧率/字节统计），严禁在 ZLM 未收流时伪造成功；
     - 预览拉流直接复用 ZLM 产出的 fMP4/HTTP-FLV/RTSP 地址（经同源代理或按部署策略透出）；
     - `stopSession` / `BYE` / 会话超时 / 实例关闭时，幂等调用 ZLM `closeRtpServer` 回收端口并核对清理结果。
2. **契约与测试隔离**：ZLM REST 客户端通过可替换 SPI（`ZlmMediaBridge`）封装，Phase 2 验收以**隔离 Mock HTTP 桩**覆盖 `openRtpServer` 成功、端口占用、收流超时、ZLM 不可达与 `closeRtpServer` 回收；真实 ZLM 容器与真机推流联调另按授权执行，不混入默认离线单测。

---

## 7. 前端交互与界面改造方案

### 7.1 「测试端」页面（`PeersView.vue` & 新增 `PeerConfigDrawer.vue`）

1. **新建与编辑统一抽屉（接通 `configurePeer` 与 `deletePeer`）**：
   - 先选「来源：`本地模拟（LOCAL）` / `外部连接（EXTERNAL）`」，再按来源过滤「协议角色」（去掉误导性的“模拟”前缀）：
     - `LOCAL`：`国标上级平台（GB_UPPER）`、`国标下级平台（GB_LOWER）`、`ONVIF 客户端（ONVIF_CLIENT）`；
     - `EXTERNAL`：`国标上级平台（GB_UPPER）`、`国标下级平台（GB_LOWER）`、`国标设备（GB_DEVICE）`、`ONVIF 设备（ONVIF_DEVICE）`、`ONVIF 客户端（ONVIF_CLIENT）`。
   - **`LOCAL GB_UPPER` 表单**：名称、`gbId`（留空自动分配）、`realm`（默认 `gbId` 前 10 位）、`bindIp`、`advertisedIp`（下拉列本机网卡 IP）、`sipPort`、`transport`、鉴权模式（`DIGEST` / `NONE`）、密码或 `credentialRef`、`version`、`responsePolicy`、`registrationPolicy`、`autoStart`。
   - **`LOCAL GB_LOWER` 表单**：名称、`gbId`、`realm`、网络配置、`uppers`（多选当前场景本地/外部 `GB_UPPER`）、`sharedSources`（勾选场景设备通道并可自定义 20 位共享编码）。
   - **`EXTERNAL` 目标表单**：支持获准 `targetRef`（及 `2.0.0-rc.4` 批准后的直连参数）；被动注册的 `EXTERNAL GB_DEVICE` / `GB_LOWER` 允许地址留空，仅填 `gbId` 匹配。
2. **卡片操作、`LOCAL GB_UPPER` 双 Tab 抽屉与 `LOCAL GB_LOWER` 控制**：
   - 卡片通用操作：`启停`（仅 `LOCAL`）、`配置`（打开编辑抽屉）、`删除`（预览引用检查 + 二次确认）、`协议调试`（智能跳转）。
   - **`LOCAL GB_UPPER` 专属能力**：
     - 连接信息一键复制卡（`SIP ID / 域 / 通告IP:端口 / 传输 / 鉴权模式`，密码默认掩码）；
     - 实时徽标：`已注册 N 台` + `最近心跳时间`；
     - 「查看注册与 Case」双 Tab 抽屉：
       1. **已注册客户端列表**：列明 `deviceGbId`、来源标签（本地设备 / 本地下级 / 外部动态注册）、远端 `IP:Port`、注册与心跳状态、目录通道数；行内提供「查询目录」「进入协议实验室」「保存为外部引用（动态条目）」。
       2. **入站 Case 时间线**：实时展示打到本上级的 `REGISTER / 401 / 200 / 403 / Keepalive / Alarm / Query Response`，支持展开脱敏 SIP 原文。
   - **`LOCAL GB_LOWER` 专属能力**：卡片展示各上级绑定状态（`peer.status.bindings`），行内提供「注册 / 注销 / 暂停心跳 / 恢复心跳」（接通 `lowerRegistration`）。

### 7.2 「测试端 → 协议调试」智能入口规则

修复 [`PeersView.vue:L534-L542`](../../../web/src/views/peers/PeersView.vue#L534-L542) 无条件跳 `/lab?peerId=xxx` 导致的错配：
- 点击 **`GB_UPPER`**：仅有 1 台关联/已注册设备或下级时直接打开对应会话；0 台或多台时跳 `/lab?openModal=1&controllerPeerId=<id>`，弹出预填右侧的配对弹窗。
- 点击 **`GB_LOWER`**：唯一绑定 `uppers[0]` 时直接打开 `下级平台 ↔ 该上级`；多个或未绑定上级时跳 `/lab?openModal=1&managedPeerId=<id>`，预填左侧并引导选择或快速准备上级。
- 点击 **`EXTERNAL GB_DEVICE` / `ONVIF_DEVICE`**：跳 `/lab?openModal=1&managedPeerId=<id>`，预填左侧，右侧仅列合法本地主控端。

### 7.3 「协议实验室」页面（`ProtocolLabView.vue` & `labContract.ts`）

1. **「新建配对会话」弹窗重构**：
   - 字段 1：**协议**（`GB28181` / `ONVIF`）。
   - 字段 2：**设备（左侧·被管端）**，使用 `<a-select-opt-group>` 分组：
     - `本地模拟设备`（`DEVICE`）
     - `本地国标下级平台`（`LOCAL GB_LOWER`，仅 GB28181）
     - `外部设备 / 外部下级`（`EXTERNAL GB_DEVICE` / `GB_LOWER` 或 `ONVIF_DEVICE`）
     - `本地上级已动态注册设备`（拉取运行中 `LOCAL GB_UPPER` 实时注册表，仅 GB28181）
   - 字段 3：**通道**：本地设备/下级展示已配置通道下拉；外部设备/下级默认“待查目录（支持手填 20 位通道编码或进实验室后点「查询目录」回填）”。
   - 字段 4：**对端（右侧·主控端）**：GB28181 显示「国标上级（`GB_UPPER`）」，ONVIF 显示「ONVIF 客户端（`ONVIF_CLIENT`）」，按左侧来源自动过滤合法组合（左侧为 `EXTERNAL` 时仅展示 `LOCAL` 主控端）。
2. **左右双栏自适应渲染**：
   - **左栏（设备 / 下级侧）**：
     - `DEVICE (LOCAL)`：本地画面预览 + `发送注册 / 触发报警 / 模拟断流 / 云台`。
     - `GB_LOWER (LOCAL)`：共享通道列表（支持查看源通道预览）+ `lowerRegistration`（注册 / 注销 / 暂停·恢复心跳）+ 报警触发。
     - `EXTERNAL GB_DEVICE / GB_LOWER / ONVIF_DEVICE`：**外部只读观测卡片**（`gbId`、源 `IP:Port`、注册与心跳状态、由右侧「查询目录」刷出的通道切换器 + 人工步骤标注）；隐藏本地预览、注册按钮与故障注入按钮。
   - **右栏（上级 / 客户端侧）**：
     - `GB_UPPER (LOCAL)` / `ONVIF_CLIENT (LOCAL)`：接收画面预览 + `目录/设备信息/状态/录像查询`、`发起点播/回放`、`停播释放`、`云台控制`、`订阅拉取`。
     - `GB_UPPER (EXTERNAL)` / `ONVIF_CLIENT (EXTERNAL)`（如 Voglander）：**外部平台观测面板**——展示外部目标地址/编码/传输、脱敏外部诊断链接（若有）、**实时收到的 `EXTERNAL_INBOUND` 入站推流会话与发包统计**、以及人工步骤标注框；**隐藏/禁用“目录查询 / 发起点播 / 验证首包超时 / 远端云台”等伪造按钮**，提示用户在外部平台发起操作并在下方时间线核对实收证据。
3. **系统设置与设备网络补充**：在 `SettingsView`、`DeviceCreateDrawer`、`DeviceConfigDrawer` 与 `PeerConfigDrawer` 同步暴露 `advertisedIp`（提供本机局域网 IPv4 快捷选单）。

---

## 8. 分阶段实施路线与独立 Mock 契约验收矩阵

遵循本仓「**基线清理 → 契约先行 + 契约/实现 PR 分离 → Mock 契约验收优先**」规范，按已拍板顺序分阶段独立提 PR 推进；所有离线契约验收结论仅覆盖 Mock/回环范围，真实 Voglander、ZLM 容器或实体摄像机跨机联调另按授权执行：

| 阶段 | 核心交付范围 | 独立验收用例与门禁（含正反例与释放） |
|---|---|---|
| **前置：基线精选整理 PR（`697bb9a` 清理合入 `master`）** | 从 `test/lan-connectivity-20261226`（`697bb9a`）**仅精选**局域网/通配 `bindIp`、`advertisedIp` 与外部 GB 直连相关改动合入 `master`；将 `v2.allowPrivate` 恢复为显式部署开关（不默认放开）；**严禁带入** `697bb9a` 中误删的 9 个旧 `onvif/*` 源码与 5 个测试文件、本地调试脚本（`scripts/offline-settings.xml` 等）以及未同步契约校验的 `openapi.json` 修改。 | `mvn -B verify`、`pnpm --dir web test:unit && pnpm --dir web build` 与 `docs/contracts/product-v1/SHA256SUMS` 全绿；既有 ONVIF 能力与单测零缺失。 |
| **Phase 0：契约先行 PR（`DS2 2.0.0-rc.4`）** | 基于整理后的新 `master` 更新 `docs/contracts/product-v1/`（`models.py` / `operations.py` / `examples.py` / `protocols.md` / `domain.md`），补齐 `LOCAL GB_UPPER` 配置（`realm`/`password`/`authMode`/`registrationPolicy`）、`sharedSources[].gbId`、外部直连参数、`Registration` 观测字段、`PEER↔PEER` 配对规则、媒体传输模式（含 `TCP_PASSIVE`/`TCP_ACTIVE`）与 `Session.initiatedBy`；同步 Apifox 项目 `6629203` 模块 `9078889` 评审并锁定 `SHA256SUMS`。 | `python3 build.py && python3 verify.py --oas && python3 check_apifox.py && sha256sum -c SHA256SUMS` 全绿；本阶段不改生产代码。 |
| **Phase 1：止血修复 + 本地 `GB_UPPER` 完整化** | ① 修复 `LabService.validatePair()` 与内存假兜底（拦截同向/双外部，禁止 `EXTERNAL` 端伪造查询/云台/发包）；<br>② `LocalGbUpperRuntime` 生效 `realm`/`responsePolicy`/`authMode`/`password`（明文密码可选、留空支持 `NONE` 免鉴权、默认 `registrationPolicy=OPEN` 允许任意设备注册），注册表与入站 SIP Case 实时回流 `PeerService` 与 `TimelineService`；<br>③ 前端 `PeersView` + `PeerConfigDrawer` 补齐角色文案、新建/编辑/删除、`LOCAL GB_UPPER` 完整配置及「已注册设备与入站 Case」双 Tab 抽屉。 | 后端 JUnit：非法配对返回 `422 ROLE_MISMATCH`；外部上级调 `query`/`play`/`remotePtz` 返回 `422` 零伪造；自定义 `realm`/`REJECT_AUTH`/明文密码/`authMode=NONE` 实测；未建档外部客户端发 `REGISTER/401/200/403/Keepalive/Alarm` 实时出现在 `registrations` 与 `timeline`。<br>前端 Vitest：`PeersView` / `PeerConfigDrawer` 表单校验、角色去歧义、智能跳转断言。 |
| **Phase 2：实验室统一“设备”模型 + 外部双向闭环 + 可选 ZLM 媒体引擎** | ① 重构 `LabService` 为 `managedSide ↔ controllerSide`，支持 `PEER↔PEER` 与动态注册复用 `PEER(origin=DYNAMIC)`（未点击“保存为外部引用”前不污染设备与测试端主列表）；<br>② `LoopbackMediaSessionGateway` 解除 `registry.gbDevice` 强假设并修复内置 RTP `rxSocket` 绑定 `upper.bindIp`，支持 `LOCAL GB_UPPER` 对外部已注册设备查询、点播收流解码、云台与停播；<br>③ 接入**可选 ZLM 媒体引擎模式（`v2.media.engine=zlm`，默认 `builtin`）**，通过 `ZlmMediaBridge` 支持媒体面 UDP / TCP 被动 / TCP 主动收流、状态观测与 `closeRtpServer` 回收；<br>④ `GbDeviceRuntime` 补齐外部上级入站命令/点播时间线与 `EXTERNAL_INBOUND` 活动会话；前端全表单暴露 `advertisedIp`；<br>⑤ `ProtocolLabView` 弹窗统一“设备”分组选择，左右栏按角色/来源自适应切换。 | 后端 JUnit：`LOCAL GB_UPPER ↔ 外部模拟设备` 全链路（内置 UDP + ZLM Mock 桩覆盖 `openRtpServer` UDP/TCP_PASSIVE/TCP_ACTIVE、超时、不可达与 `closeRtpServer` 回收）；`外部模拟上级 ↔ LOCAL DEVICE`（`Catalog`/`PTZ`/`INVITE`/`BYE` 时间线与会话终态）。<br>前端 Vitest：`labContract.ts` 配对矩阵、`ProtocolLabView` C1–C8 显隐与外部端按钮禁用断言。 |
| **Phase 3：`LOCAL GB_LOWER` 级联完整闭环 + SIP over TCP** | ① 前端补齐 `LOCAL GB_LOWER` 的 `uppers` / `sharedSources` 配置与 `lowerRegistration` 按钮；<br>② `LocalGbLowerRuntime` 支持连接 `EXTERNAL GB_UPPER`，补齐 `DeviceInfo`/`DeviceStatus`/`RecordInfo`/`PTZ`/`INVITE`/`ACK`/`BYE` 共享映射代理；<br>③ `PeerService.relations()` 补齐级联与外部注册关系边；<br>④ 在 Java SIP 协议层补齐 GB28181 **SIP over TCP** 客户端与服务端信令监听。 | 后端 JUnit：`LOCAL GB_LOWER ↔ LOCAL GB_UPPER`（注册、查共享目录、点播共享通道实收解码、未共享通道 `403`、PTZ 转发、停播释放）；`LOCAL GB_LOWER` 连外部上级发 `REGISTER`；GB28181 SIP TCP 建链/注册/心跳/查询/点播回环契约测试。<br>前端 Vitest：级联配置、`lowerRegistration` 与关系图拓扑断言。 |

---

## 9. 源码与契约依据索引（已对齐 `master` `885b342416025d8eb6377cb67d80e4b18d7448b7`）

- **前端测试端与表单**：
  - [`web/src/views/peers/PeersView.vue`](../../../web/src/views/peers/PeersView.vue#L502-L543)（卡片监听展示与「协议调试」无条件跳转 L534–L542）
  - [`web/src/views/peers/PeersView.vue`](../../../web/src/views/peers/PeersView.vue#L651-L687)（新建弹窗角色选项与文案）
  - [`web/src/components/DeviceConfigDrawer.vue`](../../../web/src/components/DeviceConfigDrawer.vue) / [`web/src/components/DeviceCreateDrawer.vue`](../../../web/src/components/DeviceCreateDrawer.vue)（仅筛选 `GB_UPPER` 绑定）
- **前端协议实验室**：
  - [`web/src/views/lab/ProtocolLabView.vue`](../../../web/src/views/lab/ProtocolLabView.vue#L286-L310)（路由回退 `devices[0]`）
  - [`web/src/views/lab/ProtocolLabView.vue`](../../../web/src/views/lab/ProtocolLabView.vue#L999-L1197)（左右双栏硬编码）
  - [`web/src/views/lab/ProtocolLabView.vue`](../../../web/src/views/lab/ProtocolLabView.vue#L1273-L1311)（新建配对弹窗）
  - [`web/src/views/lab/labContract.ts`](../../../web/src/views/lab/labContract.ts#L186-L216)（`peerRoleForProtocol` / `buildLabPair`）
- **后端实验室、测试端与网关**：
  - [`LabService.java:L283-L381`](../../../src/main/java/io/github/lunasaw/devicesimulator/v2/lab/LabService.java#L283-L381)（`query` 内存兜底）、[`LabService.java:L403-L443`](../../../src/main/java/io/github/lunasaw/devicesimulator/v2/lab/LabService.java#L403-L443)（`remotePtz` 内存兜底）、[`LabService.java:L1264-L1313`](../../../src/main/java/io/github/lunasaw/devicesimulator/v2/lab/LabService.java#L1264-L1313)（`validatePair` 与 `extractKindId`）
  - [`PeerService.java:L339-L395`](../../../src/main/java/io/github/lunasaw/devicesimulator/v2/peer/PeerService.java#L339-L395)（`lowerRegistration`）、[`PeerService.java:L457-L485`](../../../src/main/java/io/github/lunasaw/devicesimulator/v2/peer/PeerService.java#L457-L485)（`registrations`）、[`PeerService.java:L518-L575`](../../../src/main/java/io/github/lunasaw/devicesimulator/v2/peer/PeerService.java#L518-L575)（`relations`）
  - [`LoopbackPeerProtocolGateway.java:L77-L199`](../../../src/main/java/io/github/lunasaw/devicesimulator/v2/adapter/LoopbackPeerProtocolGateway.java#L77-L199)（`startPeer` / `queryPeerDetailed`）、[`L311-L469`](../../../src/main/java/io/github/lunasaw/devicesimulator/v2/adapter/LoopbackPeerProtocolGateway.java#L311-L469)（`LocalGbUpperRuntime`）、[`L672-L764`](../../../src/main/java/io/github/lunasaw/devicesimulator/v2/adapter/LoopbackPeerProtocolGateway.java#L672-L764)（`inviteLive`）、[`L900-L1154`](../../../src/main/java/io/github/lunasaw/devicesimulator/v2/adapter/LoopbackPeerProtocolGateway.java#L900-L1154)（`LocalGbLowerRuntime`）
  - [`LoopbackDeviceProtocolGateway.java:L888-L940`](../../../src/main/java/io/github/lunasaw/devicesimulator/v2/adapter/LoopbackDeviceProtocolGateway.java#L888-L940)（`handleInboundRequest`）
  - [`LoopbackMediaSessionGateway.java:L96-L143`](../../../src/main/java/io/github/lunasaw/devicesimulator/v2/adapter/LoopbackMediaSessionGateway.java#L96-L143)（`runUnobservableExternal` 与 `rxSocket` 硬编码 `127.0.0.1`）
- **策略、模板与冻结契约**：
  - [`DeploymentPolicy.java`](../../../src/main/java/io/github/lunasaw/devicesimulator/v2/runtime/DeploymentPolicy.java)、[`V2Application.java:L553-L568`](../../../src/main/java/io/github/lunasaw/devicesimulator/v2/V2Application.java#L553-L568)（`CASCADE`）
  - [`docs/contracts/product-v1/models.py`](../../contracts/product-v1/models.py#L155-L161)（`DS2Network`）、[`models.py:L318-L355`](../../contracts/product-v1/models.py#L318-L355)（`PeerConfig` / `PeerState` / `Registration` / `Pair` / `Lab`）
  - [`docs/contracts/product-v1/protocols.md`](../../contracts/product-v1/protocols.md#L5-L20)（角色方向与诚实观测边界）

---

## 10. 已拍板决策记录（2026-12-26）

| 编号 | 决策主题 | 最终结论 | 实施约束与关键细节 |
|---|---|---|---|
| **D1** | 本地 `GB_UPPER` 鉴权密码与准入策略 | **明文密码 + 全开放注册** | 界面直接支持明文 `password`（同时兼容 `credentialRef`）；`registrationPolicy` 默认 `OPEN`（允许所有设备直接注册）；填写密码走 `DIGEST` 校验、密码留空允许按 `authMode=NONE` 免鉴权直通；日志、时间线 SIP 原文与导出强制脱敏。 |
| **D2** | 动态注册外部设备的展示位置 | **选定选项 A（不污染设备主列表）** | 仅实时展示在「测试端 → 该 `GB_UPPER` 详情抽屉（已注册设备 + 入站 Case）」及「协议实验室 → 设备分组下拉」，按需点「保存为外部引用」才持久化为可见外部测试端；不自动写入「设备管理」主列表。 |
| **D3** | 跨机传输与媒体流方案（引入 ZLM） | **双模媒体引擎（内置 UDP + 可选外挂 ZLM）+ 信令面分期** | **媒体面**（Phase 2）：引入可选外挂 ZLMediaKit（`v2.media.engine=zlm`，默认 `builtin` 保单进程零依赖），经 `openRtpServer` 一次性承接媒体 UDP / TCP 被动 / TCP 主动收流、H.264/H.265 解复用与浏览器预览；**信令面**：ZLM 不处理 SIP 信令，Phase 1–2 先打通 SIP UDP + `advertisedIp`，GB28181 SIP over TCP 在 Phase 3 于 Java SIP 层补齐。 |
| **D4** | 实施阶段优先级 | **按顺序逐阶段独立 PR 推进** | 严格按「前置基线精选 PR → Phase 0（`DS2 2.0.0-rc.4` 契约 PR）→ Phase 1（本地 `GB_UPPER` + 止血）→ Phase 2（实验室统一设备 + 外部双向闭环 + 可选 ZLM）→ Phase 3（`LOCAL GB_LOWER` 级联全功能 + SIP TCP）」推进。 |
| **D5** | 与 `test/lan-connectivity-20261226`（`697bb9a`）衔接 | **精选整理合入 `master`，再开 Phase 0** | 经源码核查，`697bb9a` 包含误删 9 个旧 `onvif/*` 源码与 5 个测试文件及本地脚本，**禁止直接全量合并**；须精选其中局域网 `bindIp`/`advertisedIp` 与外部直连能力、恢复 `v2.allowPrivate` 为显式部署开关、保留旧 ONVIF 模块与测试，合入干净 `master` 后再提 Phase 0 契约 PR（`DS2 2.0.0-rc.4` + Apifox 模块 `9078889`）。 |
