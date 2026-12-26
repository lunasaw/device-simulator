# DS2 测试端角色模型、本地上级/下级能力与协议实验室配对重构方案

> **状态**：方案待评审（设计建议，不视为已批准或已实现）  
> **代码基线**：`lunasaw/device-simulator` `master` `885b342416025d8eb6377cb67d80e4b18d7448b7`  
> **分支**：`docs/ds2-peer-roles-and-lab-pairing-design`  
> **契约基线**：`DS2 2.0.0-rc.3`（[`docs/contracts/product-v1/`](../../contracts/product-v1/README.md)，本方案 PR 不改动已冻结契约与 `SHA256SUMS`）  
> **锁定 SDK**：`Sip-Proxy 1.8.12`（`gb28181-common` / `client` / `server` / `sip-common`）、`Onvif-Proxy 0.1.4`（`onvif-client` / `onvif-server`）

---

## 1. 背景与只读源码核实结论

### 1.1 触发问题：为什么会出现「演示国标球机 ↔ 下级平台」且双栏与上级一致？

经对 `master`（`885b342416025d8eb6377cb67d80e4b18d7448b7`）前后端与契约只读核实，当前协议实验室将所有进入的对端 `PEER` 都按“主控端（`GB_UPPER` / `ONVIF_CLIENT`）”处理，没有区分 `GB_LOWER`、`GB_DEVICE` / `ONVIF_DEVICE` 与 `EXTERNAL` 来源。完整问题链路如下：

1. **入口未带角色与方向**：[`PeersView.vue`](../../../web/src/views/peers/PeersView.vue#L534-L542) 中，点击任意测试端卡片上的「协议调试」，均无条件跳转 `/lab?peerId=<id>`（不区分角色，也不传被管端标识）。
2. **实验室静默拼错配对**：[`ProtocolLabView.vue`](../../../web/src/views/lab/ProtocolLabView.vue#L293-L309) 检测到路由缺失 `deviceId` 时，直接回退选取场景第一台设备 `workspaceStore.devices[0]`，再经 [`labContract.ts`](../../../web/src/views/lab/labContract.ts#L201-L208) 的 `buildLabPair()` 拼出 `{ protocol: 'GB28181', initiator: DEVICE(演示国标球机), responder: PEER(下级平台), channelId: 'C1' }`。
3. **后端配对校验漏放行**：[`LabService.java`](../../../src/main/java/io/github/lunasaw/devicesimulator/v2/lab/LabService.java#L1264-L1269) 的 `validatePair()` 仅拦截 `DEVICE ↔ DEVICE`，未校验 `PEER.role` 与双 `EXTERNAL` 组合，因此 `openLab` 正常创建标签。
4. **左右双栏硬编码为「本地模拟设备 ↔ 本地测试上级」**：[`ProtocolLabView.vue`](../../../web/src/views/lab/ProtocolLabView.vue#L999-L1197) 左栏固定为设备侧（发送注册/报警/断流），右栏固定为对端侧（目录查询/发起点播/验证首包超时/停播释放），既未按 `GB_LOWER` 切换，也未对 `EXTERNAL` 对端切换只读观测态。
5. **点按钮后的真实行为与伪造观测缺陷**：
   - **查询静默伪造 `CONFIRMED`**：[`LoopbackPeerProtocolGateway.java`](../../../src/main/java/io/github/lunasaw/devicesimulator/v2/adapter/LoopbackPeerProtocolGateway.java#L180-L199) 的 `queryPeerDetailed()` 查 `upperRuntimes.get(peerId)` 为 `null`（对 `GB_LOWER` 或 `EXTERNAL GB_UPPER` 皆如此）返回 `null`，[`LabService.java`](../../../src/main/java/io/github/lunasaw/devicesimulator/v2/lab/LabService.java#L299-L368) 随即落入本地内存兜底分支，直接读内存设备状态并写入一条伪造的 `CONFIRMED` 时间线（实际零 SIP 报文）。
   - **云台控制静默伪造 `CONFIRMED`**：[`LabService.java`](../../../src/main/java/io/github/lunasaw/devicesimulator/v2/lab/LabService.java#L425-L435) 在 `sendRemotePtz()` 返回 `false` 时，直接调用 `physical.applyPtzCommand()` 改写本地内存姿态并记为 `CONFIRMED`。
   - **外部点播伪造发包计数**：[`LoopbackMediaSessionGateway.java`](../../../src/main/java/io/github/lunasaw/devicesimulator/v2/adapter/LoopbackMediaSessionGateway.java#L96-L103) 的 `runUnobservableExternal()` 固定返回 `Observation.receiverUnobservable(16, 22400)`，违背 [`protocols.md`](../../contracts/product-v1/protocols.md#L7-L13)「诚实观测、禁止伪造计数与代外部平台点播」的硬约束。
   - **外部设备跨机收流受阻**：[`LoopbackMediaSessionGateway.java`](../../../src/main/java/io/github/lunasaw/devicesimulator/v2/adapter/LoopbackMediaSessionGateway.java#L105-L129) 不仅强要求 `registry.gbDevice(ctx.deviceId()) != null`（导致本地 `GB_UPPER` 无法点播外部已注册设备/下级），且 L123 硬编码 `rxSocket` 绑定 `127.0.0.1:0`——即使 [`LocalGbUpperRuntime.inviteLive()`](../../../src/main/java/io/github/lunasaw/devicesimulator/v2/adapter/LoopbackPeerProtocolGateway.java#L691-L700) 在 SDP 中通告了 `advertisedIp`，局域网外部设备发往 `<advertisedIp>:<localRtpPort>` 的 RTP 流也会被 `127.0.0.1` 套接字拒收。

### 1.2 「国标下级平台（`GB_LOWER`）」语义与现状断层

必须将 `source=LOCAL` 与 `source=EXTERNAL` 严格分开理解：

| 类型 | 协议与契约语义 | 谁承担上级 | 当前 `master`（`885b342`）实际状态与断层 |
|---|---|---|---|
| **外部 `GB_LOWER`**<br>（`source=EXTERNAL, role=GB_LOWER`） | 代表外部真实国标下级平台（级联子域），由外部自行向本模拟器 `LOCAL GB_UPPER` 注册；模拟器仅保存外部引用（见 [`protocols.md`](../../contracts/product-v1/protocols.md#L10-L11)、[`models.py`](../../contracts/product-v1/models.py#L328-L329)）。 | 本模拟器的 `LOCAL GB_UPPER`。 | 1. **UI 文案误导**：[`PeersView.vue`](../../../web/src/views/peers/PeersView.vue#L668-L670) 在 `EXTERNAL` 下仍称“国标**模拟**下级平台（GB_LOWER）”，且下拉缺少 `GB_DEVICE` 与 `ONVIF_DEVICE`。<br>2. **运行时未接线**：可保存配置，但 `LoopbackPeerProtocolGateway` / `LabService` / `PeerService.registrations` 均未消费。 |
| **本地 `GB_LOWER`**<br>（`source=LOCAL, role=GB_LOWER`） | 模拟国标级联下级平台：向下聚合本场景选定设备通道（`sharedSources`），向上注册到 1 个或多个 `GB_UPPER`（`uppers`，支持本地与外部）（见 [`V2Application.java`](../../../src/main/java/io/github/lunasaw/devicesimulator/v2/V2Application.java#L553-L568) `CASCADE` 模板）。 | 配置在 `uppers[].peerId` 中的本地或外部 `GB_UPPER`（如 Voglander）。 | 1. **UI 不可配、不可控**：创建弹窗不能配 `gbId` / `uppers` / `sharedSources`，无编辑（`configurePeer`）与删除（`deletePeer`）入口，前端未接 [`lowerRegistration`](../../../src/main/java/io/github/lunasaw/devicesimulator/v2/peer/PeerService.java#L339-L395)。<br>2. **契约小缺口**：[`LocalGbLowerRuntime`](../../../src/main/java/io/github/lunasaw/devicesimulator/v2/adapter/LoopbackPeerProtocolGateway.java#L1125-L1134) 读取 `ss.path("gbId")`，但 [`models.py`](../../contracts/product-v1/models.py#L326) 的 `sharedSources` Schema 漏写了可选 `gbId_` 字段。<br>3. **无法连接外部上级**：[`registerUpper()`](../../../src/main/java/io/github/lunasaw/devicesimulator/v2/adapter/LoopbackPeerProtocolGateway.java#L964-L977) 仅查 `registry.peer(upperPeerId)`，不解析 `EXTERNAL GB_UPPER`。<br>4. **仅应答 Catalog**：[`handleInbound()`](../../../src/main/java/io/github/lunasaw/devicesimulator/v2/adapter/LoopbackPeerProtocolGateway.java#L1114-L1142) 未实现 `DeviceInfo` / `DeviceStatus` / `RecordInfo` / `PTZ` / `INVITE` / `BYE`。<br>5. **实验室无法配对**：后端 `LabService` 写死 `extractKindId(pair, "DEVICE")` 与 `"PEER"`，不支持 `PEER(GB_LOWER) ↔ PEER(GB_UPPER)`。 |

### 1.3 本地 `GB_UPPER` 与外部对接现状核实

1. **配置与表单缺失**：[`models.py`](../../contracts/product-v1/models.py#L155-L161) 的 `DS2Network` 虽已支持 `bindIp`、`advertisedIp`、`sipPort`、`transport`，但 [`PeersView.vue`](../../../web/src/views/peers/PeersView.vue#L651-L687) 新建 `LOCAL GB_UPPER` 仅能填“名称 + 端口”，无 `gbId` / `realm` / `bindIp` / `advertisedIp` / `transport` / 鉴权凭据 / `responsePolicy` 表单，也无编辑和删除按钮。
2. **后端硬编码与状态黑盒**：
   - [`LocalGbUpperRuntime`](../../../src/main/java/io/github/lunasaw/devicesimulator/v2/adapter/LoopbackPeerProtocolGateway.java#L311-L469) 已支持 `bindIp` 与 `advertisedIp`，但 `DEFAULT_REALM = "3402000000"` 硬编码（L422），只建 UDP 监听（L344–L347），未消费 `responsePolicy`；
   - `handleRegister()` / `handleMessage()` 收到的 `REGISTER`（401/200/403/Expires=0）、`Keepalive`、`Alarm` 仅改写内部 `registrations` Map 和计数器，**既不写入 `TimelineService`，也未回流至 [`PeerService.registrations()`](../../../src/main/java/io/github/lunasaw/devicesimulator/v2/peer/PeerService.java#L457-L485)**（后者只遍历本地 `devices.listDevices()`），导致外部设备成功注册到本地上级后，界面完全看不到注册条目和入站 Case。
3. **本地模拟设备对接外部上级（如 Voglander）观测缺失**：[`GbDeviceRuntime.handleInboundRequest()`](../../../src/main/java/io/github/lunasaw/devicesimulator/v2/adapter/LoopbackDeviceProtocolGateway.java#L888-L940) 处理外部上级发来的 `Catalog` / `DeviceInfo` / `DeviceStatus` / `RecordInfo` / `DeviceControl(PTZ)` / `INVITE` / `ACK` / `BYE` / `INFO` 时未回调写入 `TimelineService` 和活动会话，且当前仍固定 UDP 传输。

---

## 2. 现状 vs 目标能力对比

| 维度 | 当前 `master`（`885b342`） | 重构目标 |
|---|---|---|
| **角色与来源概念** | “模拟设备（`DEVICE`）”与“测试端（`PEER`）”强割裂；UI 角色名混入“模拟”二字；下拉缺 `GB_DEVICE`/`ONVIF_DEVICE`。 | 正交拆解「**协议角色**（表达协议方向）」与「**来源**（`LOCAL` 可控 / `EXTERNAL` 只读观测）」，UI 角色文案统一去歧义。 |
| **本地 `GB_UPPER` 配置与观测** | 新建仅填名称+端口，无编辑/删除；`realm` 硬编码、未接 `responsePolicy`、仅 UDP；外部注册与入站信令界面完全不可见。 | 支持完整配置与热更新（`gbId`/`realm`/`bindIp`/`advertisedIp`/`sipPort`/`transport`/凭据与鉴权策略/`responsePolicy`）；启用后实时展示已注册设备（含外部动态注册）与入站 Case，并可直接发起上级调试。 |
| **本地设备/下级连外部上级（如 Voglander）** | `GbDeviceRuntime` 仅 UDP，外部入站命令与点播不入时间线/会话；实验室右栏仍渲染伪造查询/点播按钮。 | 暴露 `advertisedIp`（本机网卡下拉）并按阶段补齐 SIP TCP；外部上级发来的查询、点播、云台、停播实时写入时间线与外部入站会话；实验室对端诚实呈现外部观测态。 |
| **本地 `GB_LOWER` 级联** | 后端半成品（不解析外部上级、仅应答 Catalog）；前端无配置/无 `lowerRegistration` 入口；点调试错配成“设备 ↔ 下级”。 | 支持配置 `gbId`、多上级（本地+外部）与 `sharedSources`（含共享编码），接通注册/注销/心跳控制，补齐查询/云台/点播代理，在实验室作为被管侧与 `GB_UPPER` 配对。 |
| **协议实验室配对与界面** | 弹窗固定“模拟设备 + 通道 + `GB_UPPER`/`ONVIF_CLIENT`”；后端写死 `DEVICE + PEER`；双栏硬编码为双本地可控态；缺失路由时静默伪造 `CONFIRMED`。 | 弹窗将左侧统称「**设备**」（分组涵盖本地模拟设备、本地下级、外部设备/下级、动态注册设备），自动推导合法对端；后端按 `managedSide ↔ controllerSide` 抽象，支持 `DEVICE↔PEER` 与 `PEER↔PEER`；双栏按角色与来源自适应，零伪造响应。 |

---

## 3. 目标概念模型与配对矩阵

### 3.1 正交模型：来源（`source`）× 协议角色（`role`）

```mermaid
flowchart LR
    subgraph Managed["左侧：被管端（设备 / 下级侧）"]
        D_LOC["LOCAL 设备<br/>kind=DEVICE (IPC/NVR)"]
        L_LOC["LOCAL 下级平台<br/>PEER · GB_LOWER"]
        D_EXT["EXTERNAL 设备/下级<br/>PEER · GB_DEVICE / GB_LOWER / ONVIF_DEVICE"]
        D_DYN["动态入站设备<br/>LOCAL GB_UPPER 实时注册表"]
    end

    subgraph Controller["右侧：主控端（上级 / 客户端侧）"]
        U_LOC["LOCAL 上级 / 客户端<br/>PEER · GB_UPPER / ONVIF_CLIENT<br/>（可控、可主动发包与收流解码）"]
        U_EXT["EXTERNAL 上级 / 客户端<br/>PEER · GB_UPPER / ONVIF_CLIENT<br/>（只读观测，禁止伪造发起）"]
    end

    D_LOC -->|"C1 自环"| U_LOC
    D_LOC -->|"C2 对接外部上级"| U_EXT
    L_LOC -->|"C4 本地级联自环"| U_LOC
    L_LOC -->|"C5 本地级联连外部上级"| U_EXT
    D_EXT -->|"C3 / C6 外部连本地上级"| U_LOC
    D_DYN -->|"C3 / C6 动态注册即调试"| U_LOC
```

1. **来源（`source`）决定控制权边界**：
   - `LOCAL`（本地模拟）：由 `device-simulator` 托管进程与套接字，支持启停、改配置、注入故障、主动发协议包、完整收发观测。
   - `EXTERNAL`（外部接入）：由外部系统（Voglander、实体 IPC/NVR、外部压测器或外部下级平台）运行；模拟器只保存连接与身份信息，**不启停、不注入故障、不冒充外部侧发命令**，但完整记录跨网交互证据。
   - **动态入站注册（`origin = DYNAMIC_EXTERNAL`）**：未预先建档的外部设备/下级向 `LOCAL GB_UPPER` 发起 `REGISTER` 且鉴权通过后，直接出现在该上级的「已注册设备」中，可直接进入实验室调试，也支持一键保存为场景内 `EXTERNAL GB_DEVICE` / `GB_LOWER` 引用。
2. **协议角色（`role`）只表达协议方向，UI 文案去掉“模拟”二字**：
   - GB28181：`国标设备（GB_DEVICE）`、`国标下级平台（GB_LOWER）`、`国标上级平台（GB_UPPER）`；
   - ONVIF：`ONVIF 设备（ONVIF_DEVICE）`、`ONVIF 客户端（ONVIF_CLIENT）`；
   - 归属统一通过独立的「来源：`本地模拟` / `外部接入`」标签表达。

### 3.2 合法配对矩阵（C1–C8）与拦截规则

实验室双方抽象为 **被管端（`managedSide`，左栏）** 与 **主控端（`controllerSide`，右栏）**，遵循 [`protocols.md`](../../contracts/product-v1/protocols.md#L15) 既有的 `Pair.initiator` / `Pair.responder` 方向约定：
- **GB28181**：`initiator = managedSide`（设备或下级），`responder = controllerSide`（`GB_UPPER`）；
- **ONVIF**：`initiator = controllerSide`（`ONVIF_CLIENT`），`responder = managedSide`（设备）。

| 场景 | 左侧：被管端 | 右侧：主控端 | 通道来源 | 左侧动作 | 右侧动作 |
|---|---|---|---|---|---|
| **C1（GB 自环）** | `DEVICE` | `LOCAL GB_UPPER` | 设备通道 | 注册/注销/心跳、报警、断流、本地画面 | 查询（目录/信息/状态/录像/位置）、点播/回放/对讲、云台、停播、实收画面 |
| **C2（本地设备连 Voglander）** | `DEVICE` | `EXTERNAL GB_UPPER` | 设备通道 | 注册/注销/心跳、报警、断流、本地画面 | **外部只读观测态**：展示外部上级入站查询/点播/云台时间线与活动会话 + 外部链接 + 人工标注（禁用主动发包按钮） |
| **C3（外部设备连本地上级）** | `EXTERNAL GB_DEVICE` 或动态注册条目 | `LOCAL GB_UPPER` | 上级 `Catalog` 查回或手填 20 位通道码 | **外部只读观测态**：展示 `gbId`、源 `IP:Port`、注册/心跳状态、入站报警 + 人工标注 | 真实向注册地址发起查询、点播/回放（真实收 RTP 解码）、云台、停播 |
| **C4（本地级联自环）** | `LOCAL GB_LOWER` | `LOCAL GB_UPPER` | `sharedSources` 共享通道 | 下级注册/注销/心跳（`lowerRegistration`）、共享通道映射、报警 | 查询共享目录/设备信息、点播共享通道、云台、实收画面 |
| **C5（本地下级连 Voglander）** | `LOCAL GB_LOWER` | `EXTERNAL GB_UPPER` | `sharedSources` 共享通道 | 下级注册/注销/心跳、共享通道映射、报警 | **外部只读观测态**：记录外部上级级联查询/点播/云台 + 人工标注 |
| **C6（外部下级连本地上级）** | `EXTERNAL GB_LOWER` 或动态注册条目 | `LOCAL GB_UPPER` | 上级 `Catalog` 查回的共享通道码 | **外部只读观测态**：下级注册/心跳与共享目录概览 | 查目录/信息/状态、点播外部下级通道、云台、实收画面 |
| **C7 / C8（ONVIF）** | `DEVICE` 或 `EXTERNAL ONVIF_DEVICE` | `LOCAL` 或 `EXTERNAL ONVIF_CLIENT` | Profile / 通道 | `LOCAL` 可控 / `EXTERNAL` 只读 | `LOCAL` 主动发现/SOAP/RTSP/PTZ/事件订阅；`EXTERNAL` 被动观测 |

**统一拦截的非法组合**（`LabService.validatePair()` 返回 `422 ROLE_MISMATCH` 及可读原因）：
1. **同向配对**：`DEVICE ↔ DEVICE`、`DEVICE ↔ GB_LOWER`、`GB_LOWER ↔ GB_LOWER`、`GB_UPPER ↔ GB_UPPER`、`GB_DEVICE ↔ GB_DEVICE`、`ONVIF_CLIENT ↔ ONVIF_CLIENT`、`ONVIF_DEVICE ↔ ONVIF_DEVICE`。
2. **协议不匹配**：GB28181 协议下出现 ONVIF 角色，或 ONVIF 协议下出现 GB 角色。
3. **双外部配对**：`EXTERNAL ↔ EXTERNAL`（双方均不在本模拟器托管边界内，无观测抓手）。

---

## 4. 契约先行：`/sim/v2` 控制面增量方案（拟 `2.0.0-rc.4`）

遵循本仓「契约先行」与向后兼容原则：本方案 PR 仅定设计；待评审确认后，先单独提交 `docs/contracts/product-v1/` 修订 PR（更新 `models.py` / `operations.py` / `examples.py` / `protocols.md` / `domain.md`、重新生成 `openapi.json` / `mock.json` / `SHA256SUMS` 并同步 Apifox 项目 `6629203` 模块 `9078889` 评审），再分阶段编码实现。

### 4.1 已存在于 `2.0.0-rc.3`、无需改契约即可直接接通的能力

| 契约定义（`2.0.0-rc.3`） | 现状 | 改造动作 |
|---|---|---|
| `DS2Network.{bindIp, advertisedIp, sipPort, transport}` | 已在 `models.py:L155-L161` 定义 | 前端设备/测试端/设置表单补齐 `advertisedIp` 与 `transport`，后端真正消费 `transport` 与 `advertisedIp`。 |
| `PeerConfig(LOCAL GB_UPPER)` 的 `gbId` / `version` / `responsePolicy` / `credentialRef` | 已在 `models.py:L324` 定义 | 前端表单开放配置；后端 `LocalGbUpperRuntime` 真实生效 `responsePolicy`。 |
| `PeerConfig(LOCAL GB_LOWER)` 的 `gbId` / `sharedSources` / `uppers` | 已在 `models.py:L325-L326` 定义 | 前端新建/编辑表单补齐配置。 |
| `configurePeer`、`deletePeer`、`lowerRegistration`、`registrations` | 后端 M4 路由已实现 | 前端 `PeersView` 接通编辑、删除、下级注册控制与注册表展示。 |
| `PeerConfig(EXTERNAL)` 的 `GB_DEVICE` / `ONVIF_DEVICE` | 已在 `models.py:L328-L331` 定义 | 前端 `PeersView` 角色下拉补齐并按来源过滤角色选项。 |

### 4.2 需在下一契约版本（`2.0.0-rc.4`）新增的向后兼容可选字段

| 对象 / 操作 | 新增可选字段或规则 | 兼容说明 |
|---|---|---|
| `PeerConfig`（`LOCAL GB_UPPER` / `LOCAL GB_LOWER`） | 新增可选 `realm`（默认取 `gbId` 前 10 位）、`authMode`（`DIGEST` 默认 / `NONE` 免鉴权）、`password`（可选本地联调密码，优先于默认凭据，日志与导出强制脱敏，与 `credentialRef` 互斥或明确优先级）、`acceptDynamicRegistration`（布尔，默认 `true`，仅 `LOCAL GB_UPPER`）。 | 全为可选字段，旧客户端忽略且既有 `2.0.0-rc.3` 样例 100% 合法。 |
| `PeerConfig`（`LOCAL GB_LOWER`）`sharedSources[]` | 补齐可选 `gbId`（20 位国标对外共享编码，与后端 `LoopbackPeerProtocolGateway:L1128` 对齐）。 | 补正 `2.0.0-rc.3` Schema 漏字段。 |
| `DS2Registration`（`GET /peers/{peerId}/registrations`） | 新增可选 `origin`（`LOCAL_DEVICE` / `LOCAL_LOWER` / `EXTERNAL_PEER` / `DYNAMIC_EXTERNAL`）、`deviceGbId`、`remoteAddress`（`ip:port`）、`transport`（`UDP` / `TCP`）、`expiresAt`、`lastHeartbeatAt`。 | `target` 对动态注册条目采用稳定引用（如 `kind=PEER` 临时/纳管引用或新增可选 `DYNAMIC_DEVICE`，待第 8 节确认）。 |
| `DS2Pair` 与 `openLab` | 明确允许 `PEER ↔ PEER`（`GB_LOWER ↔ GB_UPPER`、`EXTERNAL GB_DEVICE ↔ LOCAL GB_UPPER`）；当被管端为动态注册外部设备时允许携带 `deviceGbId`（或先自动/手动映射为场景内外部引用）；`channelId` 对外部被管端可省略，查回 `Catalog` 后可在会话内动态切换。 | 保持既有 `DEVICE ↔ PEER` 格式 100% 不变。 |
| `DS2Session` | 新增可选 `direction` / `initiatedBy`（`LOCAL_CONTROLLER` / `EXTERNAL_INBOUND`），区分本端主动点播与外部上级（如 Voglander）打入的真实拉流会话。 | 仅新增可选只读字段。 |

---

## 5. 后端运行时与协议网关改造设计

### 5.1 `LocalGbUpperRuntime`（本地国标上级完整化）

1. **配置生效**：
   - `realm`：优先读取 `activeConfig.realm`，缺省取 `serverId.substring(0, 10)`，不再硬编码 `3402000000`。
   - **鉴权与应答策略**：
     - `responsePolicy=REJECT_AUTH`：直接回 `403 Forbidden`；
     - `responsePolicy=REJECT_BUSY`：对 `INVITE` / `MESSAGE` 返回 `486 Busy Here`；
     - `authMode=NONE`：跳过 401 质询直接登记并回 `200 OK`；
     - `authMode=DIGEST`（默认）：走 401 Digest 校验，密码按 `password` > `credentialRef` > 默认凭据解析。
   - **传输与网络**：UDP 监听保留 `bindIp:sipPort` 并在 SIP Via/Contact 与 SDP `o=/c=` 使用 `advertisedIp`；TCP 按第 8 节决策分期支持（若启用，为每个 `LOCAL GB_UPPER` 同步支持 `ServerSocket` 入站 SIP TCP 连接与基于 `Content-Length` 的帧解析）。
2. **注册表与入站 Case 全量回流**：
   - 扩展 `PeerProtocolGateway`（仅通过 `default` 方法保持已有 Mock 单测二进制与源码兼容）：
     - `List<RegisteredClientView> registeredClients(String peerId)`：返回 `LocalGbUpperRuntime.registrations` 实时快照（含 `deviceGbId`、`host`、`port`、`transport`、`expiresAtMs`、`lastHeartbeatMs`、`authenticated`）。
     - `setInboundObserver(PeerInboundObserver observer)`：当 `LocalGbUpperRuntime` 收到 `REGISTER`（含 401/200/403/注销）、`Keepalive`、`Alarm Notify`、`Catalog/DeviceInfo Response` 时，回调写入 `TimelineService`（附脱敏 SIP 原文、`peerId`、`deviceGbId` 及匹配到的 `labId`），使测试端详情抽屉与协议实验室均可即时观测。
3. **`PeerService.registrations()` 与 `PeerService.relations()` 补齐**：
   - `registrations(sceneId, peerId)`（`GB_UPPER` 分支）：合并三类来源——本场景已绑定的 `DEVICE`、本场景绑定该上级的 `LOCAL GB_LOWER`、以及 `LocalGbUpperRuntime.registeredClients(peerId)` 中尚未匹配到本地对象的外部设备/下级（按 `gbId` 关联场景内 `EXTERNAL GB_DEVICE`/`GB_LOWER`，未匹配到则标为 `DYNAMIC_EXTERNAL`）。
   - `relations(sceneId, ...)`：补充 `LOCAL GB_LOWER → GB_UPPER` 级联边，以及已向 `LOCAL GB_UPPER` 注册的 `EXTERNAL GB_DEVICE / GB_LOWER → LOCAL GB_UPPER` 拓扑边，使「连接关系图」真实反映全拓扑。

### 5.2 `LabService`（角色方向解耦与零伪造红线）

1. **抽象 `LabEndpoints`（`managedSide` / `controllerSide`）**：
   - 替换 [`extractKindId(pair, "DEVICE")`](../../../src/main/java/io/github/lunasaw/devicesimulator/v2/lab/LabService.java#L1295-L1313) 的硬编码逻辑，新增统一解析方法 `resolveSides(sceneId, pair)`，返回：
     - `managed`: `{ target, source(LOCAL|EXTERNAL), role(GB_DEVICE|GB_LOWER|ONVIF_DEVICE), localDeviceId?, peerId?, deviceGbId? }`
     - `controller`: `{ target, source(LOCAL|EXTERNAL), role(GB_UPPER|ONVIF_CLIENT), peerId }`
2. **严格 `validatePair()`**：按第 3.2 节拦截全部同向、跨协议与双 `EXTERNAL` 组合，并校验目标存在于当前场景。
3. **彻底删除内存伪造兜底**：
   - 当 `controller.source == EXTERNAL` 时，`query` / `play` / `remotePtz` / `remoteDevice` / `subscribe` 在预检阶段直接返回 `422 ROLE_MISMATCH`（提示“外部对端不可由本模拟器代发主动命令，请在外部平台发起操作并在本端观测”）。
   - 当网关处于 `loopback` 模式且 `queryPeerDetailed` 返回 `null` 或 `sendRemotePtz` 返回 `false` 时，**禁止回退读取/修改本地设备内存并写 `CONFIRMED`**，必须如实返回 `FAILED`（`UNREACHABLE` / `TIMEOUT` / `PEER_REJECTED`）并保留原始 `issue`。（注：仅在默认隔离 `mock` 网关模式下保留无套接字确定性单测响应，不破坏既有 13 个控制面单测。）
4. **支持外部通道切换与动态查询**：
   - 当 `managed.source == EXTERNAL` 时，允许 `query(CATALOG)` 无预设 `channelId` 发起，查询返回通道列表后，允许 `play` / `remotePtz` 在请求体或会话参数中指定具体 `channelGbId`。

### 5.3 `LoopbackMediaSessionGateway`（跨机收流与外部设备真实点播）

1. **解耦 `registry.gbDevice(deviceId)` 强假设**：
   - 在 [`runGbRtpSession()`](../../../src/main/java/io/github/lunasaw/devicesimulator/v2/adapter/LoopbackMediaSessionGateway.java#L105-L143) 中，仅要求 `controller`（`registry.upperController(peerId)`）就绪；被管端目标优先从本地设备/本地下级取 `deviceGbId` 与 `channelGbId`，若为外部设备/外部下级则直接使用 `ctx.targetDeviceGbId()` 与 `ctx.targetChannelGbId()`（由 `LocalGbUpperRuntime` 查注册表定位远端 `host:port`）。
2. **修复 RTP 接收套接字绑定地址（关键跨机修复）**：
   - L123 的 `rxSocket` 不再硬编码 `127.0.0.1:0`，改为绑定到所属 `LocalGbUpperRuntime.bindIp`（默认 `127.0.0.1`，当上级配置 `0.0.0.0` 或局域网网卡 IP 时绑定对应 IPv4 地址），与 SDP `c=IN IP4 <advertisedIp>` 保持一致，确保局域网外部设备/下级发出的 PS/RTP 流能够真实送达并被 `PsRtpDemuxer` 解码校验。
3. **移除外部点播假计数**：
   - 删除 [`runUnobservableExternal()`](../../../src/main/java/io/github/lunasaw/devicesimulator/v2/adapter/LoopbackMediaSessionGateway.java#L96-L103) 中的硬编码 `(16, 22400)`；外部上级点播本地设备不再通过主动 `play` 伪造，而是由 `GbDeviceRuntime` / `LocalGbLowerRuntime` 收到真实入站 `INVITE + ACK` 并开始发流后，上报真实发送包数与字节数（`receiverObservation = UNAVAILABLE`，省略 `receiver` 字段，绝不补零）。

### 5.4 `GbDeviceRuntime` & `LocalGbLowerRuntime`（外部上级闭环与级联补齐）

1. **`GbDeviceRuntime` 入站观测闭环**：
   - 在 [`handleInboundRequest()`](../../../src/main/java/io/github/lunasaw/devicesimulator/v2/adapter/LoopbackDeviceProtocolGateway.java#L888-L940) 为 `Query`、`DeviceControl`、`INVITE`、`ACK`、`BYE`、`CANCEL`、`INFO` 增加入站观测回调：
     - 写入 `TimelineService`（携带脱敏 SIP 原文、匹配该设备与对应 `EXTERNAL GB_UPPER` 的 `labId`）；
     - 收到 `INVITE` + `ACK` 开始推流时，同步在 `LabService` 登记/更新 `EXTERNAL_INBOUND` 活动会话（真实统计发包与字节数），收到 `BYE` 时置为 `RELEASED`，使对接 Voglander 时实验室可直接观测每一次点播与停播。
   - 按传输配置补齐 SIP TCP（遵循第 8 节决策，保持 UDP 默认行为与回环测试零回归）。
2. **`LocalGbLowerRuntime` 级联完整闭环**：
   - **支持连接外部上级**：[`registerUpper()`](../../../src/main/java/io/github/lunasaw/devicesimulator/v2/adapter/LoopbackPeerProtocolGateway.java#L964-L977) 复用与 `GbDeviceRuntime` 一致的上级目标解析能力（先查 `registry.peer(upperPeerId)`，若为 `EXTERNAL GB_UPPER` 则经 `DeploymentPolicy` 解析 `targetRef` 的 `host:port`、`gbId`、`realm`、`transport` 与凭据），使本地 `GB_LOWER` 可向外部 Voglander 注册与保活。
   - **补齐级联入站命令代理**：[`handleInbound()`](../../../src/main/java/io/github/lunasaw/devicesimulator/v2/adapter/LoopbackPeerProtocolGateway.java#L1114-L1142) 在 `Catalog` 基础上补齐：
     - `DeviceInfo` / `DeviceStatus`：返回下级平台自身身份与在线状态；
     - `RecordInfo`：按 `sharedSources` 映射查询源设备对应通道的模拟录像段；
     - `DeviceControl(PTZ)`：校验通道属于当前上级授权的 `sharedSources` 后，转发至对应源设备通道的 `PhysicalStateService`；未共享通道返回 `403`；
     - `INVITE` / `ACK` / `BYE` / `INFO`：校验被点播的对外共享编码是否在当前绑定的 `sharedSources` 内（严禁跨绑定泄露），合法时复用源设备通道的 `SyntheticMediaCodec` 媒体流按协商 SDP 发往上级，独立维护对话与租约并在 `BYE` 时精准释放。

---

## 6. 前端页面与交互重构设计

### 6.1 「测试端」页面（`PeersView.vue`）

1. **新建 / 编辑统一抽屉（接通 `configurePeer` 与 `deletePeer`）**：
   - 先选「来源：`本地模拟` / `外部接入`」，再按来源动态过滤「协议角色」：
     - `LOCAL`：`国标上级平台（GB_UPPER）`、`国标下级平台（GB_LOWER）`、`ONVIF 客户端（ONVIF_CLIENT）`；
     - `EXTERNAL`：`国标上级平台（GB_UPPER）`、`国标下级平台（GB_LOWER）`、`国标设备（GB_DEVICE）`、`ONVIF 设备（ONVIF_DEVICE）`、`ONVIF 客户端（ONVIF_CLIENT）`。
   - **`LOCAL GB_UPPER` 完整配置项**：名称、`gbId`（留空自动分配）、`realm`（默认取 `gbId` 前 10 位）、`bindIp`（继承全局/`127.0.0.1`/`0.0.0.0`/网卡 IP）、`advertisedIp`（提供本机局域网 IP 快捷选单，并在 `bindIp=0.0.0.0` 时显式提示跨机必填局域网 IP）、`sipPort`、`transport`、鉴权方式（`DIGEST` 密码或 `credentialRef` / `NONE`）、`responsePolicy`、`autoStart`。
   - **`LOCAL GB_LOWER` 完整配置项**：名称、`gbId`、网络配置、级联上级多选（`uppers`，可选场景内本地或外部 `GB_UPPER` 并配绑定参数）、共享源通道选择器（`sharedSources`，勾选场景内设备通道并可自定义 20 位共享编码）。
   - 卡片操作区新增「配置」「删除（遵循预览→二次确认）」；对 `LOCAL GB_LOWER` 卡片/抽屉接通「注册 / 注销 / 暂停心跳 / 恢复心跳（`lowerRegistration`）」。
2. **本地 `GB_UPPER` 详情抽屉（「已注册设备」与「入站 Case」可见性）**：
   - **连接信息卡**：展示一键复制的 `SIP ID`、`SIP 域 (realm)`、`监听地址`、`通告地址 (advertisedIp:port)`、`传输`、`鉴权模式`（密码默认掩码，不进日志），便于外部设备/下级直接对照配置。
   - **已注册设备/下级列表**：调用增强后的 `GET /peers/{peerId}/registrations`，展示本地设备、本地 `GB_LOWER` 与外部动态注册设备（标注来源标签、源 `IP:Port`、到期时间、最近心跳、状态），每行提供快捷按钮：「进入协议实验室调试」「刷新目录」「保存为外部设备引用（仅动态条目）」。
   - **入站 Case 流**：按 `peerId` 过滤展示 `TimelineService` 的实时入站记录（`REGISTER` 401/200/403/注销、`Keepalive`、`Alarm`、`Catalog Response`），即便尚未进入实验室也能立刻看到外部设备打上来的实包与状态。
3. **修复「协议调试」入口跳转**：
   - 点 `GB_UPPER`：若仅有 1 台已注册设备/下级则直接打开该配对；否则带 `controllerPeerId=<id>&openModal=1` 进入实验室并弹出预填右栏的配对弹窗。
   - 点 `GB_LOWER`：带 `managedKind=PEER&managedId=<id>`；若唯一绑定 1 个上级直接打开 `下级 ↔ 该上级`，否则弹预填左栏的配对弹窗。
   - 点 `EXTERNAL GB_DEVICE` / `ONVIF_DEVICE`：预填左栏，右侧仅列出可选的本地 `GB_UPPER` / `ONVIF_CLIENT`。

### 6.2 「协议实验室」页面（`ProtocolLabView.vue` & `labContract.ts`）

1. **「新建配对会话」弹窗：统一左侧称谓为「设备」**：
   - 步骤 1：选择协议（`GB28181` / `ONVIF`）。
   - 步骤 2：选择**设备（左侧·被管端）**，分组下拉：
     - `本地模拟设备`（`DEVICE`）
     - `本地下级平台`（`LOCAL GB_LOWER`，仅 GB28181）
     - `外部设备 / 下级`（`EXTERNAL GB_DEVICE` / `GB_LOWER` 或 `ONVIF_DEVICE`）
     - `本地上级已动态注册设备`（实时拉取运行中 `LOCAL GB_UPPER` 注册表，仅 GB28181）
   - 通道选择：本地设备/本地下级列出已配置通道；外部设备/下级默认“待查目录（支持手填 20 位通道编码或进实验室后点「查询目录」回填）”。
   - 步骤 3：选择**对端（右侧·主控端）**——GB28181 显示「国标上级（`GB_UPPER`）」，ONVIF 显示「ONVIF 客户端（`ONVIF_CLIENT`）」，根据左侧来源自动过滤合法对端（左侧为 `EXTERNAL` 时仅展示 `LOCAL` 主控端，防止双外部组合）。
2. **左右双栏按角色与来源自适应渲染**：
   - **左栏（设备 / 下级侧）**：
     - `LOCAL DEVICE`：本地预览 + 注册/注销/心跳、报警、断流、本地 PTZ；
     - `LOCAL GB_LOWER`：共享通道列表（可选源通道预览）+ `lowerRegistration`（向上级注册/注销/心跳控制）；
     - `EXTERNAL`（外部设备/下级/动态注册）：**外部只读观测面板**（展示 `gbId`、源 `IP:Port`、在线与心跳、目录查回通道切换器 + 人工步骤标注框），不渲染本地预览/发送注册/断流按钮。
   - **右栏（上级 / 客户端侧）**：
     - `LOCAL GB_UPPER` / `ONVIF_CLIENT`：实收画面预览 + 查目录/信息/状态/录像、点播/回放/对讲、停播、云台、事件订阅；
     - `EXTERNAL GB_UPPER` / `ONVIF_CLIENT`（如 Voglander）：**外部平台只读观测面板**——展示外部连接信息、脱敏外部诊断链接（若有）、实时收到的外部入站会话列表（含实发包/字节）与人工步骤标注框；**隐藏/禁用“目录查询/发起点播/验证首包超时/远端云台”等伪造按钮**，并明确提示在外部平台操作后于本端时间线核对实收证据。

---

## 7. 分阶段实施计划与独立 Mock 契约验收标准

> 遵守本仓「Mock 契约验收优先」原则：各阶段均以隔离 Mock / 回环单测与前端 Vitest 契约单测签收，不将离线契约通过写成实机、性能或外部平台兼容性结论；真实跨机 Voglander / 实体摄像机联调仅在另行明确授权后执行。

| 阶段 | 范围与核心交付 | 关键改动位置 | 独立验证与验收用例（含正反例与回收） |
|---|---|---|---|
| **Phase 0：契约先行** | 按第 8 节拍板结论修订 `docs/contracts/product-v1/`（升级至 `2.0.0-rc.4`）并同步 Apifox 项目 `6629203` 模块 `9078889` 评审与锁定摘要。 | `docs/contracts/product-v1/{models,operations,examples}.py`, `protocols.md`, `domain.md`, `openapi.json`, `mock.json`, `SHA256SUMS` | `python3 build.py && python3 verify.py --oas && python3 check_apifox.py && sha256sum -c SHA256SUMS` 全绿。 |
| **Phase 1：止血 + 本地 `GB_UPPER` 完整化** | ① `LabService.validatePair()` 拦截同向/双外部组合，移除 `query`/`remotePtz`/`runUnobservableExternal` 假响应；<br>② `LocalGbUpperRuntime` 生效 `realm`/`responsePolicy`/`authMode`/`password`，注册表与入站 SIP 回流 `PeerService.registrations` 与 `TimelineService`；<br>③ `PeersView` 补齐角色文案、编辑/删除、`LOCAL GB_UPPER` 完整配置表单及「已注册设备 + 入站 Case」抽屉。 | `LabService.java`, `PeerService.java`, `LoopbackPeerProtocolGateway.java`, `LoopbackMediaSessionGateway.java`, `PeersView.vue` | 后端 JUnit：非法配对返回 `422 ROLE_MISMATCH`；外部上级调用 `query`/`play` 拒绝而非伪造 `CONFIRMED`；自定义 `realm`/`responsePolicy=REJECT_AUTH`/`authMode=NONE` 实测；未建档外部客户端发 `REGISTER`+`Keepalive`+`Alarm` 出现在 `registrations` 与 `timeline`。<br>前端 Vitest：`PeersView` 表单校验、角色去歧义、入口跳转断言。 |
| **Phase 2：实验室统一设备模型 + 外部双向闭环** | ① `LabService` 重构为 `managedSide ↔ controllerSide`，支持 `PEER ↔ PEER`；<br>② `LoopbackMediaSessionGateway` RTP `rxSocket` 跟随 `bindIp`、支持 `LOCAL GB_UPPER` 真实查询/点播/云台外部已注册设备并收流解码；<br>③ `GbDeviceRuntime` 外部上级入站命令与点播全写时间线与 `EXTERNAL_INBOUND` 会话（含按需 SIP TCP）；<br>④ `ProtocolLabView` / `labContract.ts` 统一“设备”分组弹窗与双栏自适应只读态。 | `LabService.java`, `LoopbackMediaSessionGateway.java`, `LoopbackDeviceProtocolGateway.java`, `LoopbackPeerProtocolGateway.java`, `ProtocolLabView.vue`, `labContract.ts` | 后端 JUnit：`LOCAL GB_UPPER` 向独立回环模拟外部设备发起 `Catalog` + `INVITE`（非 `127.0.0.1` 绑定能力验证）+ 实收解码 + `BYE` 释放；模拟外部上级向本地 `DEVICE` 发 `Catalog`/`PTZ`/`INVITE`/`BYE` 核对时间线与会话终态和端口归零。<br>前端 Vitest：`labContract.ts` 配对合法矩阵、`ProtocolLabView` C1–C8 面板显隐与外部端按钮禁用断言。 |
| **Phase 3：`LOCAL GB_LOWER` 级联完整闭环** | ① `PeersView` 补齐 `LOCAL GB_LOWER` 的 `uppers` / `sharedSources` 配置与 `lowerRegistration` 按钮；<br>② `LocalGbLowerRuntime` 支持连接 `EXTERNAL GB_UPPER`，补齐 `DeviceInfo`/`DeviceStatus`/`RecordInfo`/`PTZ`/`INVITE`/`BYE` 共享映射代理；<br>③ `PeerService.relations()` 补齐级联与外部注册拓扑边。 | `LoopbackPeerProtocolGateway.java`, `PeerService.java`, `PeersView.vue`, `ProtocolLabView.vue` | 后端 JUnit：`LOCAL GB_LOWER ↔ LOCAL GB_UPPER` 全链路（注册、查共享目录、点播共享通道实收解码、拒绝未共享通道 `403`、PTZ 转发、停播释放）；`LOCAL GB_LOWER` 解析 `EXTERNAL GB_UPPER` 发起 `REGISTER`。<br>前端 Vitest：级联配置、`lowerRegistration` 调用与关系图拓扑渲染断言。 |

---

## 8. 待确认决策项（PR 评审拍板）

以下 5 项决策在方案评审确认后，即进入 **Phase 0（契约修订）** 与后续分阶段开发；每项均已给出推荐默认值：

1. **本地 `GB_UPPER` 鉴权密码与动态注册接入策略**：
   - **推荐**：表单支持直接配置明文密码（本地配置持久化，日志与导出强制脱敏）或选用 `credentialRef`，并提供「免鉴权（`authMode=NONE`）」选项；默认 `acceptDynamicRegistration=true`（通过鉴权的任意外部设备可直接注册并出现在已注册列表，无需先手工建档）。
2. **动态注册外部设备的展示与纳管位置**：
   - **推荐（选项 A）**：实时展示在「测试端 → 该 `GB_UPPER` 详情抽屉 → 已注册设备与入站 Case」，同时在协议实验室「新建配对会话 → 设备」分组下拉中直接可选，并提供“一键保存为外部设备引用”按钮（避免污染本地模拟设备列表）。
   - **备选（选项 B）**：同时在「设备管理」页面自动生成只读外部设备条目。
3. **跨机/外部联调的传输协议范围（UDP vs TCP）**：
   - **推荐**：Phase 1–2 先确保 **SIP UDP + `advertisedIp` + 非 `127.0.0.1` RTP 监听** 跨机全链路打通；若当前即有对接 Voglander SIP TCP 联调需求，则在 Phase 2 同步补齐 GB28181 SIP over TCP（以及后续媒体 TCP 主动/被动）。
4. **阶段落地优先级**：
   - **推荐**：按 **Phase 0 → Phase 1 → Phase 2 → Phase 3** 顺序分 PR 交付（先解决当前错配/假结果与 `LOCAL GB_UPPER` 可见性、再打通外部双向闭环、最后补全 `LOCAL GB_LOWER` 级联全代理）；若当前急需 `GB_LOWER` 级联点播，可将 Phase 3 前置与 Phase 2 并行。
5. **契约版本与 Apifox 同步节奏**：
   - **推荐**：在 Phase 0 独立提交 `DS2 2.0.0-rc.4` 契约 PR（更新 `docs/contracts/product-v1/` 与 Apifox 模块 `9078889` Mock 并锁定 `SHA256SUMS`），严格遵循「契约 PR 与生产实现 PR 分离」流程。

---

## 9. 源码与契约依据索引（基线 `885b342416025d8eb6377cb67d80e4b18d7448b7`）

- 前端测试端与角色表单：[`PeersView.vue:L502-L543`](../../../web/src/views/peers/PeersView.vue#L502-L543)（卡片信息与「协议调试」跳转）、[`PeersView.vue:L651-L687`](../../../web/src/views/peers/PeersView.vue#L651-L687)（新建弹窗角色与字段）
- 前端协议实验室与配对构造：[`ProtocolLabView.vue:L286-L310`](../../../web/src/views/lab/ProtocolLabView.vue#L286-L310)（路由回退 `devices[0]`）、[`ProtocolLabView.vue:L1273-L1311`](../../../web/src/views/lab/ProtocolLabView.vue#L1273-L1311)（新建配对弹窗）、[`labContract.ts:L186-L216`](../../../web/src/views/lab/labContract.ts#L186-L216)（`buildLabPair`）
- 后端实验室与伪造兜底：[`LabService.java:L283-L381`](../../../src/main/java/io/github/lunasaw/devicesimulator/v2/lab/LabService.java#L283-L381)（`query` 内存兜底）、[`LabService.java:L403-L443`](../../../src/main/java/io/github/lunasaw/devicesimulator/v2/lab/LabService.java#L403-L443)（`remotePtz` 内存兜底）、[`LabService.java:L1264-L1313`](../../../src/main/java/io/github/lunasaw/devicesimulator/v2/lab/LabService.java#L1264-L1313)（`validatePair` 与 `extractKindId`）
- 后端测试端与媒体网关：[`PeerService.java:L339-L395`](../../../src/main/java/io/github/lunasaw/devicesimulator/v2/peer/PeerService.java#L339-L395)（`lowerRegistration`）、[`PeerService.java:L457-L485`](../../../src/main/java/io/github/lunasaw/devicesimulator/v2/peer/PeerService.java#L457-L485)（`registrations`）、[`PeerService.java:L518-L575`](../../../src/main/java/io/github/lunasaw/devicesimulator/v2/peer/PeerService.java#L518-L575)（`relations`）、[`LoopbackPeerProtocolGateway.java:L77-L199`](../../../src/main/java/io/github/lunasaw/devicesimulator/v2/adapter/LoopbackPeerProtocolGateway.java#L77-L199)、[`LocalGbUpperRuntime`](../../../src/main/java/io/github/lunasaw/devicesimulator/v2/adapter/LoopbackPeerProtocolGateway.java#L311-L469)、[`LocalGbLowerRuntime`](../../../src/main/java/io/github/lunasaw/devicesimulator/v2/adapter/LoopbackPeerProtocolGateway.java#L900-L1154)、[`LoopbackDeviceProtocolGateway.java:L888-L940`](../../../src/main/java/io/github/lunasaw/devicesimulator/v2/adapter/LoopbackDeviceProtocolGateway.java#L888-L940)、[`LoopbackMediaSessionGateway.java:L96-L143`](../../../src/main/java/io/github/lunasaw/devicesimulator/v2/adapter/LoopbackMediaSessionGateway.java#L96-L143)
- 契约与既有规范：[`models.py:L78-L109`](../../contracts/product-v1/models.py#L78-L109)、[`models.py:L155-L161`](../../contracts/product-v1/models.py#L155-L161)、[`models.py:L318-L355`](../../contracts/product-v1/models.py#L318-L355)、[`protocols.md:L5-L20`](../../contracts/product-v1/protocols.md#L5-L20)
