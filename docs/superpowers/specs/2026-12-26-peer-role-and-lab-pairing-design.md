# Device Simulator 模拟端角色、内外联配对与协议实验室重构设计方案

> **2026-12-26 审核修订稿**　保留 D1–D5 的产品选择，按 6 项 P1、4 项 P2 调整实施边界和验收条件。`rc.4` 字段、接口与阶段均为待评审设计。本次只改文档，未发布新契约或实现新功能。
>
> 复核基线为 `device-simulator/master@b29160d6de8804c589589bac3a1aa606840c85c9`，与原排查版本 `885b342` 仅有文档差异。试验分支 `test/lan-connectivity-20261226@697bb9acac239e8b04b57e681db71f74ada6ab85` 只作精选参考，禁止全量合并。
>
> 当前基线为 [DS2 2.0.0-rc.3](../../contracts/product-v1/README.md)，Sip-Proxy 1.8.12 和 Onvif-Proxy 0.1.4。ZLMediaKit（ZLM）是拟新增的可选媒体引擎，默认关闭。

## 先看结论

模拟器有 **5 个协议角色**。国标有设备、下级平台、上级平台 3 个角色，ONVIF 有设备、客户端 2 个角色。同一 IPC 或 NVR 可同时承担两种设备角色。操作人员从设备或测试端进入实验室，选定双方和通道，由有权的一侧发起动作，两端按实际收到的协议与媒体证据分别判定结果，最后按会话释放资源。

| 问题 | 经核对的答案 | 依据 |
| --- | --- | --- |
| 契约能表达哪些端 | 2 种来源 × 5 个角色，合计 10 种形态。2 种本地设备形态由 `DEVICE` 承载，另外 8 种由 `PEER` 承载（3 本地、5 外部） | [角色表](#roles) · [rc.3 模型](../../contracts/product-v1/models.py#L318-L332) |
| 能怎样配对 | 目标为 C1–C8 共 8 类。C7 拆成本地、外部设备两条路径后，共 9 条，国标 6 条、ONVIF 3 条 | [逐路核对](#pairs) |
| 设备能力验收了多少项 | 本次在 `b29160d` 复跑两轮设备 Mock 契约，每轮 **204/204** 通过。另有 3 条测试工具、4 条外部观察，登记总数 211 | [分类与证据](#inventory) · [本轮复核](#verification) |
| 整个控制面有多少操作 | `rc.3` 共 138 个 HTTP 操作，其中测试端 13 个、实验室 29 个。另按默认支持等级分为 125 个支持、13 个有条件支持，不能据此判断具体设备可执行的操作数 | [操作清单](../../contracts/product-v1/operations.md) · [可用性判据](#capability) |
| 这次确认到哪一步 | 主干有本地回环和部分对外路径。当前测试端创建页只有 3 种角色，外部接入与级联代理仍有缺口。9 条目标路径需逐条验收 | [主干逐路复测](#probe) · [执行顺序与验收](#acceptance) · [十项审核回查](#review) |

本文的“角色”均指协议参与方。[首期产品约定](../../product/device-simulator-prd.md#L34-L40)没有产品账号角色。Voglander 在 C2、C5 中作为外部国标上级，在 C8 中可作为外部 ONVIF 客户端。平台内部权限与业务功能不计入模拟器能力。

---

## 1. 需要解决的问题与主干证据

### 1.1 用户要完成的操作

- 本地设备或下级向外部上级注册，在实验室看到真实下发的命令、本地响应和发流证据。
- 在页面配置并启动本地上级，接收本地或外部设备、下级的注册，查看心跳、报警和入站记录，选定对象和通道后查询、控制或点播。
- 从任何一端进入实验室时保留对象身份和协议方向。下级与上级配对，ONVIF 客户端与设备配对。多个候选时由用户选择。
- 能解释一次操作由谁发出、哪一端有证据、哪一步失败或无法观察，关闭时只释放当前会话拥有的资源。

### 1.2 为什么点下级的「协议调试」会出现演示球机

当前入口只带 `peerId`。缺少设备参数时前端选中场景第一台设备和首个通道，后端未按双方角色完整校验。演示场景的首台设备是球机时，用户看到的就是“演示国标球机 ↔ 下级平台”。

```mermaid
flowchart TD
    A["PeersView · 点击下级的协议调试"] --> B["进入 /lab，只带下级 peerId"]
    B --> C["ProtocolLabView · 取第一台设备和首个通道"]
    C --> D["buildLabPair · 按国标设备与测试端组装"]
    D --> E["validatePair · 未拒绝设备与下级的组合"]
    E --> F["左栏显示球机，右栏显示上级操作"]
```

[入口](../../../web/src/views/peers/PeersView.vue#L534-L542)、[默认选择](../../../web/src/views/lab/ProtocolLabView.vue#L286-L310)、[组装配对](../../../web/src/views/lab/labContract.ts#L186-L216)和[服务端校验](../../../src/main/java/io/github/lunasaw/devicesimulator/v2/lab/LabService.java#L1264-L1269)分别决定这条路径。误配后，各操作的表现并不一致。

| 操作与条件 | 主干行为 | 影响 |
| --- | --- | --- |
| 设备向下级发注册 | [绑定表单](../../../web/src/components/DeviceConfigDrawer.vue)只允许选择国标上级，实验室找不到对应绑定 | 显示设备尚未绑定上级。应回到下级与上级的配对 |
| 本地设备存在，查询网关无对应上级 | [网关](../../../src/main/java/io/github/lunasaw/devicesimulator/v2/adapter/LoopbackPeerProtocolGateway.java#L180-L199)返回空，[查询服务](../../../src/main/java/io/github/lunasaw/devicesimulator/v2/lab/LabService.java#L299-L368)回读本地数据并记录 `CONFIRMED` | 即使没有实际 SIP 响应也可能显示目录或能力查询成功 |
| 通道已通过现有检查，云台命令未发出 | [云台服务](../../../src/main/java/io/github/lunasaw/devicesimulator/v2/lab/LabService.java#L403-L443)在网关返回 `false` 时仍可修改内存姿态并记确认 | 缺路由也可能改变物理状态。[通道检查](../../../src/main/java/io/github/lunasaw/devicesimulator/v2/domain/DeviceService.java#L1460-L1485)在找不到上级绑定时仍允许已有通道 |
| 本地上级或设备运行时缺失 | [国标接收路径](../../../src/main/java/io/github/lunasaw/devicesimulator/v2/adapter/LoopbackMediaSessionGateway.java#L105-L111)要求本地 `upperController` 和 `gbDevice` 同时存在 | 错配下级会报不可达，真实外部设备也不能直接复用这条接收路径 |
| 跨机接收 RTP | [SDP](../../../src/main/java/io/github/lunasaw/devicesimulator/v2/adapter/LoopbackPeerProtocolGateway.java#L691-L700)可通告 `advertisedIp`，但[接收套接字](../../../src/main/java/io/github/lunasaw/devicesimulator/v2/adapter/LoopbackMediaSessionGateway.java#L121-L129)固定绑定 `127.0.0.1` | 只改通告地址不能收到发往局域网地址的媒体 |
| 接收端被判定为不可观测 | [外部路径](../../../src/main/java/io/github/lunasaw/devicesimulator/v2/adapter/LoopbackMediaSessionGateway.java#L96-L103)在未报断网时返回固定 16 包、22,400 字节 | 固定值不能证明发送成功。按[协议约定](../../contracts/product-v1/protocols.md#L7-L15)禁止代外部上级发送邀请 |

### 1.3 下级平台怎样找到自己的上级

国标下级主动注册，接受上级查询、点播和控制。在实验室里它位于设备侧。设备是本地下级的通道来源，不能代替上级。

| 来源 | 上级归属与操作 | 主干缺口 |
| --- | --- | --- |
| 本地 `GB_LOWER` | [级联模板](../../../src/main/java/io/github/lunasaw/devicesimulator/v2/V2Application.java#L553-L568)通过 `sharedSources` 汇聚设备通道，通过 `uppers[].peerId` 选择一个或多个本地或外部上级 | [下级运行时](../../../src/main/java/io/github/lunasaw/devicesimulator/v2/adapter/LoopbackPeerProtocolGateway.java#L938-L977)绑定动态 UDP 端口，只查本地上级。可注册、保活和[应答目录](../../../src/main/java/io/github/lunasaw/devicesimulator/v2/adapter/LoopbackPeerProtocolGateway.java#L1114-L1142)，查询代理、云台和媒体转发待补 |
| 外部 `GB_LOWER` | 外部平台自行向选定的本地 `GB_UPPER` 注册。模拟器在该上级下按外部下级公布的编码查询或点播 | [契约](../../contracts/product-v1/models.py#L328-L329)允许建档。[注册查询](../../../src/main/java/io/github/lunasaw/devicesimulator/v2/peer/PeerService.java#L457-L485)主要从本地设备查找，外部租约尚不能直接驱动实验室 |

[下级目录生成](../../../src/main/java/io/github/lunasaw/devicesimulator/v2/adapter/LoopbackPeerProtocolGateway.java#L1128)读取 `sharedSources[].gbId`，[rc.3 模型](../../contracts/product-v1/models.py#L326)没有这个字段。前端还缺少上级和共享源编辑、[下级注册控制](../../../src/main/java/io/github/lunasaw/devicesimulator/v2/peer/PeerService.java#L339-L395)及对应的状态回读。

### 1.4 已收到报文为什么还看不到会话

[本地国标上级](../../../src/main/java/io/github/lunasaw/devicesimulator/v2/adapter/LoopbackPeerProtocolGateway.java#L311-L469)已读取 `bindIp / advertisedIp`，当前使用固定域、UDP 和内存注册表。入站注册、保活和报警没有完整同步到注册列表与时间线。设备侧[入站处理](../../../src/main/java/io/github/lunasaw/devicesimulator/v2/adapter/LoopbackDeviceProtocolGateway.java#L888-L940)可接收外部查询、控制、邀请和停播，但缺少可回查的入站操作与活动会话。收到报文、关联到对象、确认操作结果需要分别取证。

---

## 2. 当前实现与目标能力

| 维度 | 主干 `b29160d` | 目标 |
| --- | --- | --- |
| 测试端角色 | [创建弹窗](../../../web/src/views/peers/PeersView.vue#L660-L688)对两种来源都只列上级、下级和 ONVIF 客户端，外部下级仍带“模拟”字样 | 本地测试端 3 种，外部引用 5 种。两种本地设备角色仍从设备管理进入 |
| 上级配置与入站记录 | 页面主要填写名称与端口，未提供完整编辑、删除和注册策略，运行时未消费 `responsePolicy` | 支持配置身份、网络、鉴权、准入、应答与启停。可查看已注册对象及入站记录 |
| 接入外部上级 | 国标外部目标要求 `targetRef`，设备侧使用 SIP UDP，外部操作可观测性不完整 | 按阶段开放获准直连、入站会话与 SIP TCP。外部上级只读，查询和点播由外部平台发起 |
| 本地下级级联 | 有部分注册和目录处理，页面、授权及代理仍不完整 | 分上级映射通道、注册和授权，代理查询、点播与云台，隔离撤权和释放 |
| 协议实验室 | 页面主要组装 `DEVICE ↔ PEER`，缺少方向和目标校验 | 覆盖 `DEVICE ↔ PEER` 与 `PEER ↔ PEER`，按实际角色、来源、通道和证据决定可用动作 |

<a id="inventory"></a>

### 2.1 设备能力、控制面操作与通道标记

按 [capabilities.yaml](../../capabilities/capabilities.yaml) 的唯一 `id` 和 `track=设备` 统计，缺省归属为设备。下面列出的 26 组覆盖全部 204 项。跨协议共用设备状态和媒体资源，同一业务可能需要多项能力，不能将同一项重复分摊到各角色。

| 设备能力分类 | 数量 | 分组明细（按能力 ID 去重） |
| --- | ---: | --- |
| [GB28181](../../capabilities/gb28181-matrix.md) | **98** | 接入 11、信息与状态 5、目录 5、直播协商 16、回放 13、配置与远控 10、云台与预置位 15、事件与订阅 11、轨迹 4、广播与对讲 8 |
| [ONVIF](../../capabilities/onvif-matrix.md) | **64** | 发现与认证 10、设备服务 9、主辅流 12、录像回放 12、云台与预置位 12、事件订阅与拉取 9 |
| [媒体](../../capabilities/media-matrix.md) | **28** | 素材 6、会话 5、传输与时钟 5、归档 6、RTSP 3、音频 3 |
| [公共能力](../../capabilities/core-matrix.md) | **14** | 设备与通道配置 3、CLI / Web 与指标 8、故障 1、批量启停与稳定性 2 |

- **复跑范围**　2026-12-26 在 `b29160d` 的隔离副本上执行 [设备 Mock 脚本](../../../scripts/mock-contracts.sh)。两轮各 204/204，与 [12 月 19 日的归档](../../acceptance/full-204.md)逐项一致。另有 3 条工具（1 条部分实现、2 条已实现但未验证）、4 条外部观察，合计 27 个任务组。逐项查 [设备清单](../../capabilities/device-list.md)，跨仓业务查 [Voglander 映射](../../capabilities/voglander-mapping.md)。
- **控制面范围**　按 `rc.3` OpenAPI 的 13 个标签汇总，工作台 10、场景 8、模拟设备 40（设备树 16、通道与状态 17、模板 7）、测试端 13、实验室 29（信令与媒体 20、时间线与录制 9）、测试中心 25（批量 6、专项 8、报告 11）、运行中心 4、系统设置 9，合计 **138**。另有 374 条 Mock 规则。此处按接口标签统计，与[历史回归里程碑](../../acceptance/ds2-v2-mock-contracts.md)的代码模块分工分开。
- **单通道范围**　[ChannelConfig](../../contracts/product-v1/models.py#L251-L253) 有 8 种可选标记，分别为云台 `PTZ`、预置位 `PRESET`、巡航 `CRUISE`、扫描 `SCAN`、音频 `AUDIO`、事件 `EVENTS`、定位 `POSITION`、回放 `REPLAY`。实际设备可能只声明子集。
- **验收边界**　已有设备端证据不能证明新上级、级联代理、外部对端、信令 TCP 或 ZLM 全部可用。`2011`、ONVIF Profile M 维持未验证，`2016/2022`、S/T/G 逐协议动作核验。[版本与支持等级](../../contracts/product-v1/protocols.md#L21-L35)规定了所需证据。

<a id="capability"></a>

### 2.2 从目录到具体可执行动作

主干 [M1Routes](../../../src/main/java/io/github/lunasaw/devicesimulator/v2/runtime/M1Routes.java#L24-L28) 未向目录传入 `channelId / labId / protocol / profile / role`。[CapabilityCatalog.query](../../../src/main/java/io/github/lunasaw/devicesimulator/v2/runtime/CapabilityCatalog.java#L11-L69) 遍历 OpenAPI 操作。默认返回 125 个 `SUPPORTED`、13 个 `CONDITIONAL`，传入场景、设备和测试端 ID 并不收窄结果。因此无法据此计算每个角色可用的能力数，也不能判断某个上级现在能否点播指定通道。

13 个有条件支持的动作分别是 `registration / lowerRegistration`、`discover / query`、`remotePtz / remoteDevice`、`play / playbackControl / stopSession`、`subscribe / subscriptionControl`、`startPressure / checkCompatibility`。它们分布在多个模块，与按“测试端”标签统计的 13 个接口是两组不同的操作。两组只重合 `lowerRegistration` 和 `discover`。

目标是让 `capabilities`、页面按钮、CLI 和服务端执行前检查共用下列判据。无目标时列动作目录，选定目标后按 [查询参数](../../contracts/product-v1/operations.py#L50-L53) 核对场景归属、协议与方向、本侧控制权、部署授权、设备与绑定代次、通道授权、版本 / Profile、传输、媒体引擎和当前资源。`support` 描述实现等级，`available` 描述此刻能否执行，禁用时给 `reason` 和可检查条件。执行端重新检查，防止查询后权限或租约变化。

例如，同一台 NVR 只向上级甲共享通道 1，向乙共享通道 1 和 2。甲的目录不应出现通道 2，直接指定该通道操作返回 `403 NOT_SHARED`。乙在注册有效、通道在线且媒体就绪时可点播通道 2。若乙是外部上级，由乙在自己的界面发起点播。

---

## 3. 来源、协议角色与动态注册

<a id="roles"></a>

### 3.1 五个角色分别做什么

`role` 决定协议职责，`source` 决定谁能操作。下表分别说明本地已有能力、外部接入边界和适用路径。每条路径能否在当前版本走通，见[第 4.2 节](#pairs)。

| 协议角色 | 实验室位置 | 本地角色与已有能力 | 作为外部对象时 | 适用路径 |
| --- | --- | --- | --- | --- |
| 国标设备 `GB_DEVICE` | 左栏，被管 | IPC / NVR 向上级注册、保活、报事件，响应查询、控制和邀请，按协商发流 | 外部设备自行注册，本地上级按授权查控并接收媒体 | C1、C2、C3 |
| 国标下级平台 `GB_LOWER` | 左栏，被管 | 向上级注册、保活和应答共享目录。多上级授权、云台与媒体代理待补 | 外部下级自行注册并公布目录，操作目标是对应共享通道 | C4、C5、C6 |
| 国标上级平台 `GB_UPPER` | 右栏，主控 | 接收注册、保活和报警，发起查询、云台、点播和停播。外部注册关联待补 | 外部平台自行发起查询或点播，模拟器记录真实入站命令与本地响应 | C1、C2、C3、C4、C5、C6 |
| ONVIF 设备 `ONVIF_DEVICE` | 左栏，被管 | 提供设备与媒体服务、Profile、云台、事件和 RTSP 媒体 | 本地客户端访问获准服务和流地址，不能本地启停该设备 | C7a、C7b、C8 |
| ONVIF 客户端 `ONVIF_CLIENT` | 右栏，主控 | 发现设备、查服务和 Profile、发云台命令、订阅事件和拉流 | 外部客户端自行发起 SOAP / RTSP，模拟器仅记录设备侧事实 | C7a、C7b、C8 |

- **本地 `LOCAL`** 由模拟器运行。设备管理创建 IPC 或 NVR，按启用协议提供一种或两种设备角色。测试端管理创建另外三个本地角色。只开放目标支持且获准的启停、故障及本侧协议动作。
- **外部 `EXTERNAL`** 由外部设备或平台运行。模拟器维护本地引用、记录可见证据，不代发对方的命令。五种角色都能在契约中表达，当前页面尚缺两种外部设备的直接创建入口。
- **动态注册 `DYNAMIC_EXTERNAL`** 表示未预先建档的外部国标设备或下级的来源。确认角色后归入上述两类之一。IPC、NVR 是设备类型，动态、已保存是引用状态，均不增加角色数。

界面按角色命名，来源另用“本地模拟 / 外部连接”标记。实验室左栏统称“设备”，按本地设备、本地下级、外部设备或下级、动态注册分组。

[专项任务的角色规则](../../contracts/product-v1/domain.md#L96-L102)沿用这五种角色。国标设备和下级可主动注册、保活、上报位置或报警、重连。国标上级可发起查询、点播和停止。ONVIF 客户端可访问、查询、点播和停止，ONVIF 设备仅被动记录客户端访问。这些是 `pressure.role` 允许的动作范围，不能据此推算并发台数或吞吐量。

### 3.2 注册准入、凭据与部署范围

D1 保留可输入明文密码、默认 `registrationPolicy=OPEN` 的产品选择。部署策略先决定该监听和来源是否被允许，注册策略在允许范围内筛选身份，`authMode` 再决定认证方式。三个条件独立，任何一项拒绝均不得建立或刷新租约。

| 条件 | 目标行为 |
| --- | --- |
| 默认部署 | 管理面、协议监听和合成数据保持回环。跨机绑定、可达通告地址、外部目标、开放注册和免鉴权各受 `DeploymentPolicy` 许可。`v2.allowPrivate` 缺省关闭，`0.0.0.0` 仅用于获准的监听，不能作为通告或外联目标。 |
| 外联与入站 | 校验已授权的 SIP 来源及身份、目标别名或直连地址。逐次核对 SDP 媒体目的、主动 TCP 目标、ONVIF 发现/重定向/服务与 RTSP 地址。获准注册不自动授予控制、媒体转发或其他网络访问权。 |
| `OPEN` / `ALLOWLIST` | 前者在部署允许范围内接纳未建档身份，后者只接纳该上级准入清单中的身份。清单缺失或为空时不得回退到 `OPEN`。准入不等于已认证。 |
| 旧配置未指定 `authMode` | 保持原 Digest 行为。明确指定但不可用的 `credentialRef` 报缺项，禁止降级。仅旧本地回环夹具可继续使用既有默认凭据。 |
| 新建或更新 | 填写有效密码时走 `DIGEST`，有效本地密码优先于别名。显式 `NONE` 须部署允许且无有效口令或别名，冲突时拒绝。编辑不填沿用旧值，禁止因留空自动关闭鉴权。 |
| 读写分离 | `password` 只写，保存在受保护的本机配置中。详情、列表、`saved`、`active`、预览与差异仅返回配置状态和允许展示的别名。日志、报文、时间线、录制、提取、导出及 CLI 不得输出口令、认证头、带密 URL 或 ZLM 密钥。导入的外部引用仍只认授权别名。 |

`V2Application` 在单测构造时缺省使用 `mock`，常规 [SimulatorCli](../../../src/main/java/io/github/lunasaw/devicesimulator/web/SimulatorCli.java#L100-L102) 入口缺省使用 `loopback`。两种模式执行相同的角色、权限与参数预检。隔离测试可用替身模拟依赖，协议适配器缺路由、超时或被拒时禁止用本地数据冒充对端结果。

### 3.3 动态外部注册的身份与生命周期

D2 的临时 `PEER` 由上级注册表提供。场景主列表仅显示用户显式保存的配置。动态身份、预先建档的外部引用、本地设备和本地下级共享同一注册查询入口。

| 事件 | 处理与回读 |
| --- | --- |
| 首次有效注册 | 以 `sceneId + upperPeerId + deviceGbId` 定位关系，附 `runId + upperGeneration + leaseId` 标记本次有效租约。从注册成功起提供可寻址的临时 `target(kind=PEER)`，供 `registrations` 和 `openLab` 直接引用。挑战、拒绝只进 Case，不产生在线计数。 |
| 识别角色和来源 | 先按本代已知绑定、来源与协议身份匹配本地或已建档引用。身份冲突不得覆盖其他活跃租约。未建档条目显示“角色待确认”，进入实验室或保存前明确选择 `GB_DEVICE` 或 `GB_LOWER`，不能只凭编码前缀、IP 或目录条数猜测。 |
| 续期、重复报文与心跳 | 同一租约续期更新到期时间，稳定复用引用。重传去重，心跳只更新活跃时间，报警按有效租约计数。同一编号在两个上级下分别维护，注册表与本地绑定视图合并时每条关系只计一次。 |
| 注销、过期、上级停止或重启 | 立即停止向旧地址发新请求，释放本代专属资源。保留历史身份快照和终态，清除可执行引用与目录缓存。过期后重注册发新租约，旧标签不得静默指向新连接，迟到响应或回调只处理原代。 |
| 保存为外部引用 | 按明确选择的角色和关系校验后幂等保存。已有唯一匹配档案则关联，角色冲突或多候选须显式解决。持久引用与原临时标识保留关联，当前租约不重复注册。保存后新记录使用 `EXTERNAL_PEER`，历史记录保留 `DYNAMIC_EXTERNAL`。复制、导入与恢复不复活租约。 |
| 多个视图观察 | 相同视图、相同双方及通道可复用实验室。协议事件只落一次，多个视图按对应关系读取。关闭一个视图仅释放它持有的预览，不停止其他视图或远端发起的媒体。 |

注册来源固定为 `LOCAL_DEVICE`、`LOCAL_LOWER`、`EXTERNAL_PEER`、`DYNAMIC_EXTERNAL`。注册列表与实验室按当前关联显示，历史证据保留发生时的来源。`DYNAMIC_EXTERNAL` 表示引用的来源，既不扩展角色枚举，也不增加 `DS2Target.kind`。

---

## 4. 配对关系与方向矩阵

### 4.1 统一配对抽象

`LabService` 和 `ProtocolLabView` 按[协议方向](../../contracts/product-v1/protocols.md#L15)解析双方。左栏 `managedSide` 显示设备或下级，右栏 `controllerSide` 显示上级或客户端。下面的箭头表示 `Pair.initiator → Pair.responder`。每次具体动作都要再判断发起方，例如国标设备向上级注册，点播邀请却由上级发出。

| 协议 | 左栏 | 右栏 |
| --- | --- | --- |
| GB28181 | 关系发起方，`DEVICE`、`PEER(GB_DEVICE)` 或 `PEER(GB_LOWER)` | 响应方，`PEER(GB_UPPER)` |
| ONVIF | 响应方，`DEVICE` 或 `PEER(ONVIF_DEVICE)` | 关系发起方，`PEER(ONVIF_CLIENT)` |

```mermaid
flowchart LR
    subgraph Left["左栏：设备 / 下级侧（managedSide）"]
        L1["本地模拟设备<br/>(DEVICE, LOCAL)"]
        L2["本地国标下级<br/>(PEER/GB_LOWER, LOCAL)"]
        L3["外部国标设备或下级<br/>(PEER/GB_DEVICE·GB_LOWER, EXTERNAL)"]
        L5["外部 ONVIF 设备<br/>(PEER/ONVIF_DEVICE, EXTERNAL)"]
        L4["动态注册的国标设备或下级<br/>(本地上级注册表)"]
    end
    subgraph Right["右栏：上级 / 客户端侧（controllerSide）"]
        R1["本地国标上级<br/>(PEER/GB_UPPER, LOCAL)"]
        R2["外部国标上级 / Voglander<br/>(PEER/GB_UPPER, EXTERNAL)"]
        R3["本地 ONVIF 客户端<br/>(PEER/ONVIF_CLIENT, LOCAL)"]
        R4["外部 ONVIF 客户端<br/>(PEER/ONVIF_CLIENT, EXTERNAL)"]
    end
    L1 -->|"C1"| R1
    L1 -->|"C2"| R2
    L2 -->|"C4"| R1
    L2 -->|"C5"| R2
    L3 -->|"C3 / C6"| R1
    L4 -->|"C3 / C6"| R1
    R3 -->|"C7a"| L1
    R4 -->|"C8"| L1
    R3 -->|"C7b"| L5
```

<a id="pairs"></a>

### 4.2 合法配对与主干逐路核对

左栏为设备或下级，右栏为上级或客户端。下表的“主干”只记录本次查到的实现和已存在的用例，“目标与完成判据”用于后续验收。C7a、C7b 共享 C7 的协议方向。动态注册与预先建档均落在 C3 或 C6 中。

| 编号 | 左栏与右栏（箭头表示配对方向） | 主干 `b29160d` | 目标与完成判据 |
| --- | --- | --- | --- |
| **C1** | 本地国标设备 → 本地国标上级 | 有注册、目录、云台、报警、点播和释放回环用例。解码证据需校正 | 双侧可控。按绑定选通道，核对查询结果、云台读回、点播 / 回放 / 对讲各自的信令与媒体、停播静默和回收 |
| **C2** | 本地国标设备 → 外部国标上级 | 可解析获准 `targetRef`，设备端接收部分命令。缺跨机媒体授权与入站会话归档 | 本地注册、心跳、报警与故障可控。只观察外部查询、控制、邀请和停播，核对本地发送与释放，不推断平台出画 |
| **C3** | 外部国标设备 → 本地国标上级 | 可接收注册，外部注册表、查询寻址、收流和可见性未贯通 | 上级按有效租约查信息、状态和目录，选获准通道点播、PTZ、BYE。保存引用可选，核对接收层证据 |
| **C4** | 本地国标下级 → 本地国标上级 | 有下级注册、心跳、目录应答与注销路径，实验室和代理不完整 | 按上级分别注册、授权和共享，查询、点播、云台与报警关联到源通道。撤权只影响对应绑定 |
| **C5** | 本地国标下级 → 外部国标上级 | 下级只查本地上级注册表 | 下级主动注册并发布获准目录，按真实入站查询、PTZ 和邀请转发，核对本地发流、对话释放和其他上级不受影响 |
| **C6** | 外部国标下级 → 本地国标上级 | 可保存引用，尚无完整级联实验室路径 | 向注册下级查询多批目录，按共享编码发控制或 INVITE。目标是选定的下级通道，不能把下级平台编码当摄像机 |
| **C7a** | 本地 ONVIF 设备 ← 本地客户端 | 有发现、SOAP、PTZ、RTSP 与预览回环路径 | 由客户端按能力发现、选 Profile、拉流、订阅与读回，按会话 TEARDOWN 并退订，双协议共用物理状态 |
| **C7b** | 外部 ONVIF 设备 ← 本地客户端 | 能按别名建档，手工地址校验字段不一致。查询、订阅和媒体仍依赖本地设备注册表 | 授权端点经 SOAP 服务和 Profile 解析取得流地址，独立验证 RTSP、PTZ、PullPoint 及清理。禁止本地启停外部设备 |
| **C8** | 本地 ONVIF 设备 ← 外部客户端 | 有设备侧 SOAP / RTSP 入口，外部访问与实验室事件关联待补 | 本地管理设备、报警和断流。按真实 SOAP、RTSP 请求和本地发流观察外部客户端，不代发或替其确认呈现 |

图中动态引用和预建引用共用 C3 / C6，按路径编号去重。2 种国标被管角色 × 3 种至少一侧为本地的来源组合得到 6 条，1 种 ONVIF 被管角色 × 3 种组合得到 3 条。无论管理哪一侧，打开实验室只建立观察关系，不自动注册、选通道、授予权限或开流。

### 4.3 配对与动作各自校验

1. 先解析请求路径、`sceneId`、双方 `kind/id`、协议和归属。使用实际对象的 `active` 配置或有效注册引用，拒绝跨场景、缺失、过期或含糊的对象。`openLab` 与 `quickPair` 走同一方向检查。只允许 `quickPair` 按明确意图准备本地对端，不暗改绑定。
2. 正向匹配第 4.2 节。国标 `initiator` 是设备或下级，ONVIF `initiator` 是客户端。反向、同向、双外部、混协议、两个 `DEVICE`、未启用对应协议等不匹配组合均在预检拒绝，返回 `422 ROLE_MISMATCH`。拒绝不建会话、不发报文、不改物理状态。
3. 查看离线档案可以打开观察视图。实际执行前重查本侧控制权、当前代次、注册租约、就绪状态及授权。控制方为外部时，本地不得代发 `query / play / remotePtz / remoteDevice / subscribe` 或对外代做回放控制。`remoteDevice` 另限本实例受控设备，保留预览与确认要求。
4. 国标动作先确认对应的有效绑定或注册关系。未绑定不能按“已绑定且省略授权列表”处理。ONVIF 按服务与 Profile 校验，不套用国标绑定。设备级查询可省略通道。GB 目录返回的 `target` 应带所属 `deviceId` 或 `peerId` 和稳定的通道标识，`sharedCode` 承载对外编码。名称不作 ID。允许手填的 20 位编码也必须能映射到当前获准通道。ONVIF 按设备及有效 Profile token 寻址。
5. 点播、回放、云台等通道动作必须有明确的有效目标。缺少通道或尚未取得必要映射返回 `422 PRECONDITION`，已知未共享返回 `403 NOT_SHARED`，部署不允许返回 `403 TARGET_DENIED`，未实现的动作或传输返回 `422 UNSUPPORTED`。不回退到 `C1`、首台设备、首个 Profile 或设备 / 平台编码。换通道显式新建或复用对应组合，不能改写已有会话目标。

<a id="probe"></a>

### 4.4 主干复测与预期差异

本轮在 `b29160d` 的隔离副本中使用[实验室单测](../../../src/test/java/io/github/lunasaw/devicesimulator/v2/lab/M5LabSessionTimelineCaptureTest.java)同类的内存网关，运行真实的契约校验器、对象服务、操作引擎、时间线和会话逻辑。准备一台双协议云台 IPC、另一台 IPC、3 个本地测试端和 5 个采用 `targetRef` 的外部引用。8 种 `PEER` 配置均能创建并按 Schema 回读。外部引用仅代表本地档案。

九条路径均不指定通道。分别执行 `openLab`、同视图重复打开、`labView`、目录或 Profile 查询、读取结果和时间线、`remotePtz(STOP)`、`play(LIVE)`、`session`、`stopSession` 和 `closeLab`。9 条均能复用原视图，产生的 Mock 会话均回读为 `RELEASED`，视图均关闭。以下是操作与设计不符之处，不能计作协议通过。

| 核对项 | 主干实测 | 修复后如何判定 |
| --- | --- | --- |
| 配对预检 | 5 条无效组合中，`openLab` 只拒绝两台设备。设备配下级、上级反向配设备、双外部、国标设备配 ONVIF 客户端均可打开。相同的设备配下级被 [quickPair](../../../src/main/java/io/github/lunasaw/devicesimulator/v2/lab/LabService.java#L200-L214) 正确拒绝 | 两个入口按同一规则校验，违规组合没有新增实验室、测试端或操作副作用 |
| 目录和 Profile | C3、C4、C5、C6、C7b 均为两个 `PEER`，没有收到对端业务答复却返回 0 条、`complete=true`。其余四条返回本地通道 1 条，其中 C2、C8 的主控方在外部 | 真正的空目录与未收到结果分开。外部主控场景只允许观察其实际发来的请求 |
| 方向与目标 | C3–C6 的查询事件均将设备或下级记为查询发起方。[角色提取](../../../src/main/java/io/github/lunasaw/devicesimulator/v2/lab/LabService.java#L1294-L1313)按首个 `PEER` 取值。点播记录又将上级自身作为目标 | 国标查询由上级发向注册的设备或下级。事件、会话和提取结果中的具体动作方向一致，点播指向被管通道 |
| 通道前置条件 | 9 条路径的云台停止和点播均返回 `SUCCEEDED`。4 条含本地设备的路径默认使用通道 `C1`，另外 5 条点播目标为 `PEER` | 外部代发、缺通道或授权不足均应在创建会话前拒绝。用[云台](../../../src/main/java/io/github/lunasaw/devicesimulator/v2/lab/LabService.java#L403-L440)和[点播](../../../src/main/java/io/github/lunasaw/devicesimulator/v2/lab/LabService.java#L485-L529)两条路径分别回归 |
| 媒体可见性 | C3、C6、C7b 的接收端在本地，仍因组合含外部对象而得到 `UNAVAILABLE` | 以实际发送端、接收端及其观测能力决定可见性，不能只看配对是否涉及外部 |

该复现是服务层行为检查。外部目标使用隔离替身，未发送协议报文。复查时还要以正确授权、有效绑定和明确通道做正例，避免只实现拒绝而破坏合法操作。

---

## 5. 控制面契约与兼容策略

### 5.1 试验分支精选范围与 Phase 0 契约冻结

前置精选只处理 `rc.3` 已允许的网络行为及内部解析准备。`DS2Network` 已有 `bindIp / advertisedIp / sipPort / transport`，本地上级已有 `gbId / version / responsePolicy / credentialRef / autoStart`，本地下级已有 `uppers / sharedSources`。已有端点可编辑、删除、控制下级注册、读注册表。[字段定义](../../contracts/product-v1/models.py#L155-L161)和[操作定义](../../contracts/product-v1/operations.py#L178-L208)是兼容依据。

**国标直连必须在契约冻结后开放。** 主干 `EXTERNAL GB_*` 要求 `targetRef`，允许直接提供 `address` 的现有角色仅有 `ONVIF_DEVICE`。试验分支的最小国标直连输入在主干 Schema 校验不通过。[V2HttpHandler](../../../src/main/java/io/github/lunasaw/devicesimulator/v2/http/V2HttpHandler.java#L113-L125) 在进入服务前按 [OpenApiCatalog](../../../src/main/java/io/github/lunasaw/devicesimulator/v2/http/OpenApiCatalog.java#L155-L164) 加载的运行时契约校验。只引入业务方法会造成单测能够调用、Web 和 CLI 无法提交的差异。前置阶段保持两份 `openapi.json` 与现有摘要不变，不开放新输入。

Phase 0 在 Apifox 的 Device Simulator 模块（项目 `6629203` / 模块 `9078889`）评审请求、响应、错误和 Mock。按仓内[交接规则](../../contracts/product-v1/review.md)同步契约源、脱敏快照、索引、协议样例、验收表与摘要。契约 PR 不含业务实现。记录同一份核准制品的原始字节 SHA-256，服务端、Web、CLI 和 QA 使用同版输入。不能手改本地 JSON 样例或覆盖历史期望。首次消费新契约时，打包资源 `src/main/resources/v2/openapi.json` 必须与 `docs/contracts/product-v1/openapi.json` 逐字节一致，不支持的组合在生效前明确拒绝。

### 5.2 拟定的 `2.0.0-rc.4` 变化

下表给出待冻结语义。新增字段以可选为主，涉及输入校验、缺省值、错误码或旧枚举解释的变更须逐项验证。保留 rc.3 的 138 个操作和历史样例作为回归输入，具体新增操作数以核准后的导出为准。

| 对象 | 拟新增或明确的行为 | 兼容与拒绝 |
| --- | --- | --- |
| 本地 `GB_UPPER` | `realm` 缺省取有效 `gbId` 前 10 位。增加 `authMode`、`registrationPolicy` 和受部署约束的准入清单引用。传输沿用 `network.transport` | 遵循第 3.2 节。旧配置缺省沿用 Digest，`REJECT_AUTH` 返回 SIP 403，`REJECT_BUSY` 返回 SIP 486 |
| 凭据输入与读回 | 创建及配置允许只写 `password`，编辑省略保留、给非空值替换、显式 `clearPassword=true` 清除。清除与赋值互斥。读模型用 `passwordConfigured` 表示是否设过口令，`credentialReady` 表示当前凭据是否可用 | 区分写入与读出 Schema。清除后重新检查别名和认证模式。`apply=LATER` 保持旧运行配置，应用失败回滚。`peer / peers`、冲突差异与备份元数据均不回显密码 |
| 本地 `GB_LOWER` | 补齐 `realm` 和可选 `sharedSources[].gbId`，沿用 `network.sipPort` 与 `uppers[].grants` | 共享编码的优先级见第 6.3 节。禁止重复或悬挂映射 |
| 外部 `GB_*` | 主动访问的目标使用已授权 `targetRef` 或获准 `address(ip, port)` 二选一，SIP 传输及域按目标和绑定核对。可写入受保护口令 | 只有被动注册的 `GB_DEVICE / GB_LOWER` 可两者都不填，此时必填 `gbId` 和 `upperPeerId`，匹配该本地上级下的有效注册后才可执行。别名、直接地址、被动身份三个分支互斥 |
| `PeerState / Registration / Relation` | 按上级回填已注册数、通道数、最近心跳、最近交互、实际监听和通告地址。注册含 `target / state / authenticated / channelCount`，拟扩展 `origin / resolvedRole / deviceGbId / remoteAddress / transport / leaseId / expiresAt / lastHeartbeatAt / alarmCount / catalogChannels` | 复用 `Binding` 的 `bindingId / peerId / generation`。未鉴权成功和免鉴权须区别记录。未查目录不把计数零当成目录确认，缓存带完整性和代次 |
| `Target / Pair / Lab` | 保留原枚举。动态 `PEER` 由 `registrations[].target` 提供。`openLab` 使用该目标与所属上级，待确认时显式提交 `managedRole`。`createPeer` 可携带注册引用和选定角色，沿用写入幂等键 | 按本代租约核验角色，冲突或过期时拒绝。仅浏览不持久化，未选通道按第 4.3 节预检。旧 `DEVICE ↔ PEER` 按原协议方向解释 |
| `Session / Operation` | 新增只读 `initiatedBy=LOCAL_CONTROLLER / EXTERNAL_INBOUND` 和适用时的 `mediaEngine=BUILTIN / ZLM`。入站会话保持必填 `operationId`，允许没有 `labId` | 同一信令对话只登记一次。系统入站操作同样支持 `operation / byRequest` 回查。原生操作的 `Idempotency-Key` 与入站事务去重分别处理。历史提取保留外部执行方 |
| `play / Session.transport` | 国标媒体新增接收端视角 `TCP_PASSIVE / TCP_ACTIVE`。新客户端明确选择方向。拟保留原回读 `transport=TCP`，用可选 `tcpMode` 回读协商方向，避免旧客户端遇到未知枚举 | 旧 `TCP` 输入仅在明确接收端方向且引擎支持时执行，不能明确时返回 `422 UNSUPPORTED` 并提示选择方向。UDP、ONVIF 的 `RTSP_TCP / RTSP_UDP` 和 SIP 传输分别处理。禁止静默改用 UDP |
| 媒体证据 | 沿用 `SIGNAL / SEND / FIRST_PACKET / DECODE / PRESENT`，在证据中单独记录解复用 `DEMUX` 与解码观测器 | 不向旧 `phase` 枚举直接插值。缺测省略计数，有效观察窗口内确实为零才写零 |

### 5.3 从写入到回读

- 创建或修改按现有 `Idempotency-Key`、适用的 `If-Match`、预览计划和二次确认执行，不允许配置编辑更换角色或来源。预检拒绝无副作用。执行时重查资源、计划、代次与授权，待生效、失败和回滚分别展示。
- `202` 只表示受理。按 `operationId` 查终态，按 `results[].target`、`sessionId`、`bindingId` 等回读具体结果。连接中断用原请求标识找回已受理写入。业务答复缺失、远端不可观测与本地清理失败分别记录。
- 对照 `rc.3` 的旧输入、输出、错误路径和客户端解释逐项列差异。若旧客户端不能兼容，先在契约评审列明迁移和回退，未经确认不宣称完全兼容。历史不合规的伪造结果不作为兼容要求。

---

## 6. 协议运行时与观测闭环

### 6.1 本地国标上级接收注册并发起动作（C1、C3、C4、C6）

1. **启动与核对。** `LocalGbUpperRuntime` 按 `activeConfig` 解析服务器编码、域、应答策略、鉴权方式与凭据。使用 `ResourceRegistry` 检查监听地址、传输和端口，手工端口被占用时拒绝并保留原有效配置。SIP Via / Contact 使用可达通告地址，媒体 SDP 使用实际接收端通告地址。两者可以不同。
2. **注册与入站 Case。** `PeerProtocolGateway` 增加注册快照查询及事件观察接口。按第 3.3 节维护注册关系。受理、401 质询、200 成功、403 拒绝、486 忙、`Expires=0` 注销和租约到期分别入时间线。`NONE` 被允许时可直接注册，`authenticated=false`。同源有效保活更新心跳，不能替代续期。失败或过期条目保留原因，排除在在线总数之外。
3. **关系与时间线。** `PeerService.registrations`、`relations`、`PeerState` 读取同一代快照，按来源合并本地设备、本地下级、外部档案与动态注册。`TimelineService` 记录真实双方、请求方向、观察点、脱敏内容和关联键。无可靠匹配时保留在上级 Case 流中，禁止按时间接近拼入实验室。
4. **寻址与目录。** 按 `managedSide` 解析设备或下级的注册编码，按 `controllerSide` 选择上级实例。查当前上级下的有效租约获得实际远端，不能因设备在本机存在而绕过注册。事务应答与业务 MESSAGE 分开。按上级、租约、代次、来源身份、`CmdType`、目标与 `SN` 关联，依据 `SumNum` 汇集多批结果，重复条目去重。明确空目录可记 `complete=true`，缺批或超时保留已收条目与 `complete=false`，迟到批次不改写新查询。
5. **控制与媒体。** 查询、`sendPtz`、`inviteLive` 使用选定通道的共享编码和所属设备或下级的注册地址。`remoteDevice` 涉及重启、校时和恢复出厂时仍限本地受控目标。云台以事务应答和姿态读回分别取证。外部被管端没有本地 `gbDevice` 也可接收其媒体，不能因配对含外部端而将本地接收者标为不可观测。

### 6.2 本地设备或下级接受外部上级访问（C2、C5）

**主动动作与被动观测分开。** 设备与下级复用获准上级解析器，按稳定绑定执行注册、注销、暂停和恢复心跳。设备侧按 `registration` 操作，下级使用 `lowerRegistration`。当主控端是外部上级时，模拟器只能控制本地行为。旧 `runUnobservableExternal()` 的固定包数和字节数必须删除。`loopback` 的查询、PTZ、订阅等缺少路由或返回空结果时，按真实原因返回 `UNREACHABLE / TIMEOUT / PEER_REJECTED` 等，禁止伪造 `CONFIRMED`、修改本地姿态或补写成功结果。

**外部主动交互不依赖页面已打开。** `GbDeviceRuntime` 与 `LocalGbLowerRuntime` 将实际收到的查询、控制、`SUBSCRIBE`、`INVITE / ACK / BYE / CANCEL / INFO` 和回复写入统一时间线。只有匹配当前绑定、来源、代次和授权的请求才能改变业务状态。平台访问本地模拟设备时，平台拥有操作意图，模拟器只登记本侧事实。

| 对话阶段 | 操作、会话与资源处理 |
| --- | --- |
| 有效 INVITE | 按 `runId + sceneId + bindingId + generation` 限定作用域，以 Via branch、Call-ID、CSeq 和方法识别事务，成立后用双方 tag 识别对话。创建一次可查询的系统入站操作，分配内部 `requestId / operationId` 和 `sessionId`，`initiatedBy=EXTERNAL_INBOUND`，会话为 `NEGOTIATING`。不伪造 HTTP 调用或本地 `play` 请求 |
| 接受、重传与 ACK | 校验媒体目标及资源后回复协商结果。重传复用原事务和同一租约，ACK 前不发流，有效 ACK 后进入 `ACTIVE`。拒绝、未确认超时、早期 CANCEL 等结束本次预留，已成立对话不受迟到 CANCEL 影响 |
| 活动与结果 | `sessions / session / operation / timeline` 可用同一标识回查。发包、字节及码率取自真实发送端。外部接收端无证据时 `receiverObservation=UNAVAILABLE`、省略 `receiver`，对应阶段 `UNCONFIRMED`。原始观测结论在窗口结束时固定，后续状态变化只追加证据 |
| 视图与报告 | 无实验室时省略 `labId`。若唯一匹配可关联，多个视图共享一次事实，通过关系和会话索引查询，不随意选中一个标签。`extract` 记录外部动作为 `owner=PLATFORM`、`client=EXTERNAL`，人工注释单列 `MANUAL`。历史报告保留当时的身份和证据，不重放原信令 |
| BYE、异常和释放 | 仅匹配本代对话才可停止该会话。远端 BYE、本机停机、撤权、断连或超时关闭自身媒体与计时器，按 `cleanup.local / remote / remaining` 留证。确实回收后置 `RELEASED`。重复停止返回原清理结果，旧代回调不得释放新会话 |

### 6.3 本地下级的多上级级联（C4、C5）

- **配置与身份。** `sharedSources[]` 先把下级的 `channelId` 映射到同场景的 `deviceId + sourceChannelId`，再按 `uppers[].peerId` 找到稳定 `bindingId`。同一上级不得重复。调整数组顺序不换绑定。协议身份、源通道 ID、下级通道 ID、对外编码分开保存。
- **每个上级单算。** 可访问范围取有效共享源与当前绑定 `grants` 的交集。省略 `grants` 表示全部有效共享源，`[]` 表示零通道。对外编码优先用当前 `grant.gbId`，其次取 `sharedSources[].gbId`，再使用本地稳定分配的共享编码。校验 20 位格式及同一绑定内唯一性。来自不同上级的同号通道按绑定隔离。
- **入站分派。** 先按上级身份、授权源地址、传输连接和有效代次匹配唯一绑定，禁止只按来源端口或首个匹配项路由。后续目录、信息、状态、录像、点播、PTZ、语音、报警、订阅和通知只使用该绑定映射。目录隐藏未授权项，控制面拒绝为 `403 NOT_SHARED`，协议侧按动作给出拒绝并记证据。
- **转发与回收。** 复用源设备物理状态及只读素材。每个对话独占通道映射快照、媒体游标、SSRC 和端口租约。支持指定 `network.sipPort` 与 `advertisedIp`，向本地或外部上级分别注册。撤权时立即停止被撤销的代理，清除相关缓存和订阅，保留其他上级的会话。拒绝或丢失应答不伪造 `lastAckAt`。

**双上级验收样例**　下级共享 C1、C2、C3，甲获 C1/C2，乙获 C2/C3，C2 在两侧公布不同编码。甲查询和控制 C3 均不能生效。并行点播 C2 后撤销甲的 C2，仅甲侧对应会话释放，乙的媒体和共享物理状态继续有效。

### 6.4 内置 UDP 与可选 ZLM 媒体引擎（D3）

信令由 Java 侧 Sip-Proxy、上级、设备和下级运行时处理。Phase 1、2 支持 SIP UDP，Phase 3 补 SIP TCP 客户端、服务端与连接归属。在支持前，SIP TCP 配置明确提示不支持。媒体 TCP 与 SIP TCP 分开协商，不能从其中一个推断另一个。

`MediaSessionGateway` 负责媒体会话，`PreviewStreamGateway` 负责预览租约，`ZlmMediaBridge` 封装可替换的 ZLM 调用。启动时按 `v2.media.engine` 选择引擎。`builtin` 默认单进程，国标媒体仅 UDP。`zlm` 要求显式配置受保护的 `v2.zlm.apiUrl / secret / mediaIp`，地址需获准。引擎不可用时报告原因，不改用另一引擎制造成功。

| 媒体传输（以接收端为准） | 协商和连接步骤 | 验收重点 |
| --- | --- | --- |
| 内置 UDP | 在本地上级 `bindIp` 分配接收端口，SDP 通告可达 `advertisedIp` 和该端口。设备发送端同步校验目标并绑定合适的本地接口 | 默认回环。仅修改上级接收地址仍不足以跨机。设备端不再仅接受固定回环地址，也不能任意接受 SDP 目的 |
| ZLM UDP | `openRtpServer(tcp_mode=0)`，用返回的端口与 `mediaIp` 生成 SDP | 与本次协商的通道、载荷、SSRC 及流标识匹配 |
| ZLM TCP 被动 | `openRtpServer(tcp_mode=1)`，接收端提议 `TCP/RTP/AVP`、`setup:passive`，校验对端主动模式，等待设备连接 | 没有来连时超时清理，不调用主动连接接口 |
| ZLM TCP 主动 | `openRtpServer(tcp_mode=2)` 创建会话。接收端提议 `setup:active`，从有效应答 SDP 确认对端被动监听的地址和端口。重新核对部署授权后，以同一流标识调用 `connectRtpServer(stream_id, dst_url, dst_port)` 并检查业务结果 | 开端口不代表已连接。协商方向冲突、目标被拒、连接失败或超时均不得记收流成功，已建立的 SIP 对话按协议结束 |

`stream_id` 由本轮实例、场景、会话和代次唯一确定。协商失败、超时、停播、BYE、实例关闭都要幂等清理，按归属调用 `closeRtpServer`，核实读者和端口释放，失败进入 `cleanup.remaining`。延迟 Hook 必须核对原会话身份。ZLM 收流能力不自动赋予本地模拟设备或下级 TCP 发流能力，只有双方支持的模式才开放。

预览遵循 [viewId 与租约规则](../../contracts/product-v1/domain.md#L52)。控制面优先通过同源 `previewContent` 提供已授权内容，不向浏览器暴露密钥。按轨道、编码和播放器能力协商预览。H.264、H.265 分别验收，存在 fMP4、FLV 或 RTSP 输出地址不能证明浏览器已解码或呈现。

接口依据见 [ZLM 官方 API](https://github.com/ZLMediaKit/ZLMediaKit/wiki/MediaServer%E6%94%AF%E6%8C%81%E7%9A%84HTTP-API)、[创建、主动连接与关闭的实现](https://github.com/ZLMediaKit/ZLMediaKit/blob/master/server/WebApi.cpp#L1368-L1494)。首次接入前在协议交接物中锁定所选 ZLM 版本和 API 样例。离线验收使用隔离替身，不要求启动容器。

### 6.5 五阶段媒体证据和解复用检查点

[既有协议判据](../../contracts/product-v1/protocols.md#L76-L91) 对两种引擎同样有效。以 `runId / sessionId / generation`、方向和通道匹配证据。观测窗口从本次请求开始，迟到事件保留在原会话中。首包前不能报告解码成功，解码成功也不能代替呈现。

| 观察点 | 确认依据 | 证据不足的处理 |
| --- | --- | --- |
| `SIGNAL` | 正确事务、对话和协商结果 | 请求受理、开端口或 SIP 收件成功不能代替业务成功 |
| `SEND` | 本会话发送端实际发包或字节递增 | 外部发送端不可观测时省略 `sender`，禁止使用接收计数反填 |
| `FIRST_PACKET` | 接收端收到与协商传输、地址、SSRC 或轨道匹配的媒体包 | 实际观察完整窗口且零包才记 `TIMEOUT`，后续阶段 `NOT_STARTED`。缺少观测能力记 `UNCONFIRMED` |
| `DEMUX`（附加证据） | 匹配流的 PS / RTP 解复用得到完整编码数据，记录轨道、编码和解析结果 | 仅有连接、流存在、速率或零散 NAL 不足。此项保存在证据中，不改变原五阶段顺序 |
| `DECODE` | 对应接收端解码器实际输出该通道首个完整帧，记录观测者和时间 | 有包但解码器明确报错记失败。只有已封装数据或轨道统计时保持 `UNCONFIRMED`，不填解码帧数 |
| `PRESENT` | 播放器提供本会话、通道和时间匹配的呈现证据 | 无播放器证据维持未确认。源端预览、封面或播放 URL 不可替代 |

主干的 [SyntheticMediaCodec](../../../src/main/java/io/github/lunasaw/devicesimulator/v2/adapter/SyntheticMediaCodec.java#L310-L330) 会将部分非 IDR 切片识别为有效帧，且[接收循环](../../../src/main/java/io/github/lunasaw/devicesimulator/v2/adapter/LoopbackMediaSessionGateway.java#L163-L187)同时累加了发送与接收计数。修订后两处都需独立证据。ZLM 的 [轨道统计](https://github.com/ZLMediaKit/ZLMediaKit/blob/master/server/WebApi.cpp#L402-L437)、`getRtpInfo`、`getMediaInfo` 和 Hook 只按实际字段取证。若缺少精确首包或解码输出，保留该层缺口。`SIGNAL_ONLY` 不分配媒体租约，媒体阶段标为 `SKIPPED`。

<a id="onvif"></a>

### 6.6 ONVIF 专项（C7a、C7b、C8）

**C7b 已复现的地址差异。** 在 `rc.3` 中，外部 `ONVIF_DEVICE` 使用 [`address.ip`](../../contracts/product-v1/models.py#L321-L331)。提供回环 IPv4、端口和 `HTTP` 通过了 `createPeer` 请求校验，但 [PeerService](../../../src/main/java/io/github/lunasaw/devicesimulator/v2/peer/PeerService.java#L877-L891) 读取 `address.host`，[地址校验](../../../src/main/java/io/github/lunasaw/devicesimulator/v2/runtime/DeploymentPolicy.java#L168-L184)返回 `400 INVALID_INPUT`，错误定位在 `/address/host`。按现行契约统一使用 `ip` 和 `/address/ip`，同时覆盖创建、编辑、回读及不获准目标。不可通过修改冻结的请求样例迁就服务实现。

| 路径 | 交互与归属 | 失败和释放 |
| --- | --- | --- |
| C7a 本地设备与本地客户端 | 保留本地设备运行时。发现或选已知端点，执行设备信息、能力、Profile、流 URI、PTZ 和事件操作。按设备专用 token 访问服务，跨协议读回同一物理状态 | 不支持的 Profile 或动作明确拒绝。故障只影响本实例与选定通道 |
| C7b 外部设备与本地客户端 | 按 `targetRef` 或授权 ONVIF 地址解析外部端点，查询、订阅、云台和拉流不再强依赖 `registry.onvifDevice`。分别核对 EPR、服务地址、鉴权、Profile、`GetStreamUri`、RTSP 和媒体证据 | 越界地址、SOAP Fault、未知 token、认证失败、RTSP 失败分别归因。PullPoint 按订阅端点续租、拉取及退订，RTSP 按 Session 关闭本次读者 |
| C8 本地设备与外部客户端 | 设备服务与 RTSP 入口将实际 SOAP、订阅和 RTSP 访问按所属设备、服务、消息、读者与代次入时间线。真实流量开始后记录本地发送会话，沿用入站操作归属 | 无可靠外部引用时保留未归属事件，不按 IP 猜测。断开、TEARDOWN 或租约到期时只释放对应读者。外部解码和呈现不可见时保留未确认 |

外部设备的流只用于当前协议测试和接收取证，禁止把它配置为模拟 IPC 素材或 [NVR 通道来源](../../contracts/product-v1/domain.md#L48)。ONVIF 不发国标注册、保活或 Catalog。设备选择以 Profile、服务和通道为准。外部客户端只能被观察，外部设备只接受获准且支持的协议动作。未就绪的场景按 `capabilities` 明示限制，不提供虚构应答。

---

## 7. 前端交互与回读

### 7.1 测试端的创建、编辑和状态

`PeersView.vue` 与拟新增的 `PeerConfigDrawer.vue` 先选来源，再按第 3.1 节的角色表筛选。`LOCAL` 可新建上级、下级、ONVIF 客户端，本地 IPC / NVR 在设备管理创建。`EXTERNAL` 可新建全部五类引用。编辑不允许更换来源与角色，角色名只表达协议职责，来源单列徽标。

| 对象 | 编辑项 | 保存后可核对的事实 |
| --- | --- | --- |
| 本地国标上级 | 名称、自动分配或指定 `gbId`、`realm`、监听及通告地址、`sipPort`、传输、鉴权、准入清单、版本、应答策略与自启动 | 读回已保存和已生效的配置、实际监听与通告、凭据状态、在线数和最近心跳。连接卡只复制非敏感参数 |
| 本地国标下级 | 身份、网络、上级多选、共享源、对外编码及各上级可见通道。区分“继承全部”和“明确不共享” | 逐行显示 `peer.status.bindings`。按 `bindingId` 注册、注销、暂停或恢复心跳，不干扰其他上级 |
| 本地 ONVIF 客户端 | Profile、凭据别名、获准发现目标 | 区分发现、服务访问、Profile 读取和流结果，不显示国标注册按钮 |
| 外部引用 | 按角色选择获准别名、直接地址或被动身份。直接国标地址在新契约与实现生效后才可填写 | 未访问、已注册、已过期和无法确认分别显示。仅维护本地引用，不可对外部实体启停或注入故障 |

- **配置抽屉** 调用 `configurePeer` 的预览、确认和执行流程，区分立即应用和稍后应用。使用 `applyPeer` 处理待生效版本。口令输入框始终初始为空，另设“保留 / 替换 / 清除”操作。失败保留编辑草稿和原有效版本，严禁将掩码作为新密码提交。
- **上级详情** 设“注册客户端”和“入站 Case”两个页签。前者显示来源、角色、编号、实际远端、传输、租约、心跳与目录完整性，按条件提供查询目录、进入实验室及保存外部引用。后者按上级过滤 `timeline`，使用 `runId + sceneId + seq` 去重并按 `nextAfter` 续读，支持展开脱敏报文。拒绝记录可见但不计在线。
- **删除与网络** `deletePeer` 先检查关联、预览影响并二次确认。删除外部档案不关闭外部服务。`SettingsView`、`DeviceCreateDrawer`、`DeviceConfigDrawer` 与测试端表单统一展示 `advertisedIp`，提供本机网卡建议，禁止将通配监听地址当作可达通告地址。

### 7.2 从任一入口打开正确的配对

| 入口 | 自动定位与无歧义处理 |
| --- | --- |
| 上级或 ONVIF 客户端 | 预填右栏。只有一个合法关联时可打开该组合。无候选或有多个候选时打开 `/lab?openModal=1&controllerPeerId=<id>`，显式选择左栏 |
| 本地下级 | 预填左栏。唯一有效上级时直接打开该下级与上级，多个或没有时打开 `/lab?openModal=1&managedPeerId=<id>`，展示绑定状态与准备本地对端入口 |
| 外部国标设备、外部下级、外部 ONVIF 设备 | 按被管角色预填左栏，仅显示合法的本地主控端。动态注册行锁定所属上级，未确认角色先确认，不能切到另一上级复用该租约 |
| 已有 `labId`、旧 `peerId` 链接或快捷配对 | 验证场景和对象后复用指定组合。旧链接按实际角色分派。显式 ID 不存在时提示重新选择，不回退到演示设备。有多个可用本地对端时不默认选第一条 |

### 7.3 实验室内的动作与证据

新建弹窗依次确认协议、被管对象、主控端和可选通道。分组列出本地设备、本地下级、外部设备或下级以及动态注册项。先按协议和来源过滤，再查目标能力。国标设备可先查目录，ONVIF 先查 Profile。选定通道后重新校验配对与映射。

| 面板 | 可操作内容 | 仅观察的内容 |
| --- | --- | --- |
| 本地设备 | 设备源预览、状态、报警、断流、受支持的物理控制，国标设备另有绑定注册 | 源端预览和对端收流分开显示 |
| 本地下级 | 授权映射、上级绑定、共享源预览、允许的报警转发 | 每个绑定的目录、入站命令、独立媒体及释放 |
| 外部设备或下级 | 选择已获准的目录通道或 Profile、记录人工步骤 | 外部侧只读。对方的姿态与目录由本地主控端发起真实查询，不能直接改本地状态 |
| 本地上级或客户端 | 按能力显示相应的查询、点播、回放、云台、订阅、停止与接收预览 | 业务响应、收包、解码和呈现分别显示。`remoteDevice` 另受本地目标限制 |
| 外部上级或客户端 | 获准的诊断视图、手工标注，提示用户到外部系统发起动作 | 只展示实际入站信令、会话及本地发送证据。隐藏代查、代播、代控和伪造首包超时操作 |

媒体页按精确 `sessionId` 回读，切换标签、通道或关闭预览时取消旧请求，不让迟到画面覆盖当前选择。重开标签可追溯原会话。`closeLab`、`previewLease(RELEASE)`、`stopSession`、退订、恢复故障和关闭设备是独立动作。

---

<a id="acceptance"></a>

## 8. 分阶段实施与独立 Mock 契约验收

### 8.1 实施顺序

按 D4 逐阶段独立交付。本轮建议将 Phase 2 拆成 2A 和 2B 分别验收，C7a 的已有回归随 2A 保留，C7b 与 C8 的外部路径在 Phase 3 后独立交付。具体排期仍待确认。未到实施阶段的动作在 UI、能力查询和执行端保持一致的不可用状态。

| 阶段 | 交付范围 | 该阶段应核对的正反例 |
| --- | --- | --- |
| 前置精选 | 逐块核对 `697bb9a`。只引入 `rc.3` 兼容的监听、通告和内部网络解析准备。保留回环默认值与显式部署开关 | 两份 OpenAPI 和 55 项摘要不变。核对通配监听、无权外联、端口冲突、回滚。保留 9 个旧 ONVIF 源文件及 5 个测试文件，排除私有脚本和未经评审的 Schema 改动 |
| Phase 0 | 先独立评审 `rc.4` 契约、原生协议时序与可接受证据。明确兼容、拒绝、读回和清理规则 | 全部旧输入及新增正反例、凭据只写、分上级授权、动态引用和代次、入站操作、TCP 方向、预览租约。核对 Apifox 导出与消费版本，禁止混入业务实现 |
| Phase 1 | 配对拦截、去掉伪造结果、本地上级配置、注册与 Case、凭据读写及页面入口 | 非法组合和代发返回 `422` 且无副作用。国标无有效绑定不得借现有通道执行控制，ONVIF 仍按服务权限判断。旧配置 Digest、显式 NONE、受限 OPEN、清单拒绝、应答策略、重注册与过期。缺失配置不降级，读回不泄密。`openLab / quickPair` 的非法组合检查一致。新入口没有可用组合时提示原因 |
| Phase 2A | 统一双方身份解析、动态引用、外部国标直连、授权 UDP、入站操作、双栏实验室。C1/C2/C3/C6 及 C7a 回归 | 同号双上级、过期重注册、重复保存、零或多个观察视图、目录分批与缺批、通道误选、旧代迟到、入站超时和释放。C3/C6 查询发起方和通道目标正确。内置媒体验证独立证据，外部发送或接收不可见时不补零 |
| Phase 2B | 可选 ZLM，默认仍为内置引擎 | 隔离 HTTP 桩覆盖 UDP、TCP 被动与主动、开端口失败、错误 SDP、`connectRtpServer` 失败、未收流、收到损坏帧、仅有轨道统计、ZLM 不可达、迟到 Hook、重复停止和清理失败。每条路径核对资源归属 |
| Phase 3 | C4/C5 下级级联、各上级权限和拓扑、SIP TCP 客户端与服务端 | 双上级不同映射与同端口不同来源、缺绑定、未指定授权、显式空授权、撤权、查询与代理、PTZ 物理读回、报警转发、对话独立释放。C4/C5 按真实上级记录交互方向。SIP TCP 建链、注册、心跳、查询、邀请、断连重连与旧代丢弃 |
| ONVIF 专项 | C7a/C7b/C8 客户端、设备端与观察链路 | 统一 `address.ip` 的创建、修改和错误定位，按三条路径核对 SOAP 和 RTSP 的角色、授权、Profile、事件订阅和释放。覆盖 SOAP Fault、跨设备 token、外部地址越界、未知客户端、读者断开、退订及外部接收不可观测 |

### 8.2 从创建到回收的统一检查

1. **准备。** 核对 `instance / runId`、场景、协议和双方来源。先读 `capabilities`，按目标创建或选择设备、测试端及授权，核对 `saved / active / status`。模拟端启停仅针对本地。
2. **建立关系。** 国标核对注册成功与租约、心跳、挑战或拒绝，ONVIF 核对服务地址及身份。查看 `registrations / relations` 与时间线，确认无重复、无跨场景误关联。
3. **选对象和通道。** 从详情、旧链接及新建弹窗进入，核对 `openLab → labView` 的角色和方向。先查目录或 Profile，核对 `queryResult.complete`、分页、共享映射和授权。缺通道不发控制报文。
4. **执行。** 本地主控执行允许的动作，查 `operation`、实际协议答复与状态读回。外部主控用隔离替身产生入站交互。主动代发、错误身份、跨绑定访问都应拒绝，且无虚构的成功事件。
5. **观察。** 按 `sessionId` 分开核对信令、发送、接收、解复用、解码和呈现。注入超时、缺包、坏帧或丢失观测时，核对原始结果和证据缺口。按 `timeline → evidence → extract` 追踪真实双方及人工操作。
6. **回收和再入。** 关闭视图只释放预览。停止媒体、退订、恢复故障、注销和停机按实际拥有者分别执行。重试清理不重复发起业务，确认其他上级和读者未受影响，旧代回调不能改变重启后的状态。

### 8.3 回归迁移、证据和回退

- [原回环测试第 10 段](../../../src/test/java/io/github/lunasaw/devicesimulator/v2/adapter/V2LoopbackProtocolClosedLoopTest.java#L222-L230) 当前由外部上级视图发起本地 `play`，与 [rc.3 的 play.role 样例](../../contracts/product-v1/examples.py#L412) 冲突。Phase 1 改为断言 `422 ROLE_MISMATCH`、无会话、无发送。Phase 2A 另以合法入站邀请和 ACK 断言 `EXTERNAL_INBOUND`、真实发送、`receiverObservation=UNAVAILABLE`、省略 `receiver`、接收各阶段未确认及 BYE 释放。保留原来的观测断言，不通过删除场景消除冲突。
- 设备、对端、时钟、媒体与 ZLM 使用固定替身，实跑本仓绑定、校验、业务、序列化和释放路径。不能预填受测输出。开发自验与独立 QA 按同一候选 SHA、同版契约与相同用例分别记录应跑、实跑、通过、失败、错误、跳过、重复和未覆盖项。测试结果只证明实际执行范围。
- 契约检查在 `docs/contracts/product-v1/` 执行 `python3 build.py`、`python3 verify.py --oas`、`python3 check_apifox.py` 和 `sha256sum -c SHA256SUMS`。默认 `check_apifox.py` 只核本地索引，发布时另用本轮授权导出执行 `--exports <私有目录> --exact`。能力登记按 [维护规则](../../capabilities/README.md) 核对。功能交付再同步相应能力源、用例与任务。
- 真实设备、Voglander 联调、ZLM 容器、媒体实收和容量压测需专项授权，不能用历史结果签收新组合。回退时停止新写入与相关租约，核实本地释放，保留原证据。按原版本恢复匹配的客户端、服务端、运行时契约和兼容配置。新配置不得由旧进程直接解释。引擎切换只影响后续会话，不能在运行中替换本次证据来源。

---

## 9. 源码与契约依据索引

- **前端测试端与表单**
  - [`web/src/views/peers/PeersView.vue`](../../../web/src/views/peers/PeersView.vue#L502-L543)（卡片监听展示与「协议调试」无条件跳转 L534–L542）
  - [`web/src/views/peers/PeersView.vue`](../../../web/src/views/peers/PeersView.vue#L651-L687)（新建弹窗角色选项与文案）
  - [`web/src/components/DeviceConfigDrawer.vue`](../../../web/src/components/DeviceConfigDrawer.vue) / [`web/src/components/DeviceCreateDrawer.vue`](../../../web/src/components/DeviceCreateDrawer.vue)（仅筛选 `GB_UPPER` 绑定）
- **前端协议实验室**
  - [`web/src/views/lab/ProtocolLabView.vue`](../../../web/src/views/lab/ProtocolLabView.vue#L286-L310)（路由回退 `devices[0]`）
  - [`web/src/views/lab/ProtocolLabView.vue`](../../../web/src/views/lab/ProtocolLabView.vue#L999-L1197)（左右双栏硬编码）
  - [`web/src/views/lab/ProtocolLabView.vue`](../../../web/src/views/lab/ProtocolLabView.vue#L1273-L1311)（新建配对弹窗）
  - [`web/src/views/lab/labContract.ts`](../../../web/src/views/lab/labContract.ts#L186-L216)（`peerRoleForProtocol` / `buildLabPair`）
- **后端实验室、测试端与网关**
  - [`LabService.java:L283-L381`](../../../src/main/java/io/github/lunasaw/devicesimulator/v2/lab/LabService.java#L283-L381)（`query` 内存兜底）、[`LabService.java:L403-L443`](../../../src/main/java/io/github/lunasaw/devicesimulator/v2/lab/LabService.java#L403-L443)（`remotePtz` 内存兜底）、[`LabService.java:L1264-L1313`](../../../src/main/java/io/github/lunasaw/devicesimulator/v2/lab/LabService.java#L1264-L1313)（`validatePair` 与 `extractKindId`）
  - [`PeerService.java:L339-L395`](../../../src/main/java/io/github/lunasaw/devicesimulator/v2/peer/PeerService.java#L339-L395)（`lowerRegistration`）、[`PeerService.java:L457-L485`](../../../src/main/java/io/github/lunasaw/devicesimulator/v2/peer/PeerService.java#L457-L485)（`registrations`）、[`PeerService.java:L518-L575`](../../../src/main/java/io/github/lunasaw/devicesimulator/v2/peer/PeerService.java#L518-L575)（`relations`）
  - [`LoopbackPeerProtocolGateway.java:L77-L199`](../../../src/main/java/io/github/lunasaw/devicesimulator/v2/adapter/LoopbackPeerProtocolGateway.java#L77-L199)（`startPeer` / `queryPeerDetailed`）、[`L311-L469`](../../../src/main/java/io/github/lunasaw/devicesimulator/v2/adapter/LoopbackPeerProtocolGateway.java#L311-L469)（`LocalGbUpperRuntime`）、[`L672-L764`](../../../src/main/java/io/github/lunasaw/devicesimulator/v2/adapter/LoopbackPeerProtocolGateway.java#L672-L764)（`inviteLive`）、[`L900-L1154`](../../../src/main/java/io/github/lunasaw/devicesimulator/v2/adapter/LoopbackPeerProtocolGateway.java#L900-L1154)（`LocalGbLowerRuntime`）
  - [`LoopbackDeviceProtocolGateway.java:L888-L940`](../../../src/main/java/io/github/lunasaw/devicesimulator/v2/adapter/LoopbackDeviceProtocolGateway.java#L888-L940)（`handleInboundRequest`）
  - [`LoopbackMediaSessionGateway.java:L96-L143`](../../../src/main/java/io/github/lunasaw/devicesimulator/v2/adapter/LoopbackMediaSessionGateway.java#L96-L143)（`runUnobservableExternal` 与 `rxSocket` 硬编码 `127.0.0.1`）
- **策略、模板与冻结契约**
  - [`DeploymentPolicy.java`](../../../src/main/java/io/github/lunasaw/devicesimulator/v2/runtime/DeploymentPolicy.java)、[`V2Application.java:L553-L568`](../../../src/main/java/io/github/lunasaw/devicesimulator/v2/V2Application.java#L553-L568)（`CASCADE`）
  - [`docs/contracts/product-v1/models.py`](../../contracts/product-v1/models.py#L155-L161)（`DS2Network`）、[`models.py:L318-L355`](../../contracts/product-v1/models.py#L318-L355)（`PeerConfig` / `PeerState` / `Registration` / `Pair` / `Lab`）
  - [`docs/contracts/product-v1/protocols.md`](../../contracts/product-v1/protocols.md#L5-L20)（角色方向与诚实观测边界）
- **本次新增核对点**
  - [凭据读回](../../../src/main/java/io/github/lunasaw/devicesimulator/v2/peer/PeerService.java#L894-L920)和[测试端列表与详情路由](../../../src/main/java/io/github/lunasaw/devicesimulator/v2/peer/M4Routes.java#L12-L20)。主干直接复制配置，试验分支 `697bb9a` 的 `M4PeerRelationTest:132` 还断言原文回读，精选时禁止沿用该断言。
  - [入站媒体绑定与目的](../../../src/main/java/io/github/lunasaw/devicesimulator/v2/adapter/LoopbackDeviceProtocolGateway.java#L1050-L1083)、[ACK 与释放](../../../src/main/java/io/github/lunasaw/devicesimulator/v2/adapter/LoopbackDeviceProtocolGateway.java#L1103-L1139)、[下级目录生成](../../../src/main/java/io/github/lunasaw/devicesimulator/v2/adapter/LoopbackPeerProtocolGateway.java#L1114-L1138)。
  - [ONVIF 客户端查询](../../../src/main/java/io/github/lunasaw/devicesimulator/v2/adapter/LoopbackPeerProtocolGateway.java#L1285-L1294)、[RTSP 目标解析](../../../src/main/java/io/github/lunasaw/devicesimulator/v2/adapter/LoopbackMediaSessionGateway.java#L246-L262)、[现有协议用例](../../../src/test/java/io/github/lunasaw/devicesimulator/v2/adapter/V2LoopbackProtocolClosedLoopTest.java)。
  - [分上级共享及预览归属](../../contracts/product-v1/domain.md#L48-L52)、[绑定与会话模型](../../contracts/product-v1/models.py#L296-L386)、[实验室和会话操作](../../contracts/product-v1/operations.py#L210-L251)、[回读样例链](../../contracts/product-v1/flows.md)。

---

## 10. 已确认决策与本轮修订

下列 D1–D5 来自 2026-12-26 原决策。右栏是审核后拟执行的细化，具体字段、阶段交接和验收输入仍以正式冻结结果为准。

| 决策 | 保留的产品选择 | 本轮细化 |
| --- | --- | --- |
| **D1** | 本地上级允许明文输入密码，默认 `OPEN`，可选择免鉴权 | 输入只写、读回仅状态，部署授权优先，准入和鉴权分离，旧配置不自动降级 |
| **D2** | 动态设备只出现在上级详情和实验室，按需保存为外部引用 | 关系、租约与视图分离。区分上级、代次和角色，不污染主列表 |
| **D3** | 内置 UDP + 可选 ZLM，媒体与 SIP 信令分期 | 按接收端区分 TCP 方向，主动连接单独执行。收包、解复用、解码和呈现各取真实证据 |
| **D4** | 前置精选 → Phase 0 → Phase 1 → Phase 2 → Phase 3，逐期独立 PR | Phase 2 按内置路径和 ZLM 拆为 2A、2B。外部 ONVIF 单列专项，不计入国标阶段通过项 |
| **D5** | 从 `697bb9a` 精选整理，保持主干和旧 ONVIF 能力，禁止整体合并 | 前置只接入现行契约内的行为。直连内部准备与公开字段分开，国标直连输入在 Phase 0 之后接通 |

<a id="review"></a>

### 10.1 十项审核回查

| 编号 | 修订位置 | 复验时必须看到的结果 |
| --- | --- | --- |
| P1-01 前置与契约顺序 | 5.1、8.1 | 前置仍接受原有输入，新增国标地址在契约及运行时同步后才开放 |
| P1-02 密码与鉴权 | 3.2、5.2、7.1 | 查询、差异和导出不含口令，保留、替换、清除及回滚互不混淆 |
| P1-03 多上级授权 | 6.3 | 同一通道按绑定分别授权，撤销甲不影响乙 |
| P1-04 动态注册生命周期 | 3.3、5.2 | 同号隔离、续期去重、过期失效、保存幂等、视图互不干扰 |
| P1-05 ZLM 主动收流 | 6.4 | 获得有效 SDP 并重新核准目标后主动连接，失败可追踪且释放 |
| P1-06 媒体证据 | 6.5 | 只有码流或轨道信息时不得判定解码、呈现成功 |
| P2-01 入站会话归属 | 6.2 | 没有页面也可查操作，多个视图共享同一事实，重复报文不创建重复会话 |
| P2-02 通道选择 | 4.3、7.3 | 缺少明确通道可以查目录或 Profile，点播及云台被拒且不发报文 |
| P2-03 ONVIF 范围 | 6.6、8.1 | 本地、外部设备、外部客户端三条路径分别验证。外部地址与现行契约一致，ONVIF 不展示注册 |
| P2-04 旧回归冲突 | 8.3 | 主动代播被拒与真实入站接收不可见两个断言均保留 |

本表记录方案已纳入的修订。当前建议进入契约评审准备，优先消除第 4.4 节的错误配对和错误成功状态。实现、契约发布与独立验收应分别留证。

<a id="verification"></a>

### 10.2 本次复核记录（2026-12-26）

| 检查内容 | 结果与边界 |
| --- | --- |
| 设备 Mock 契约 | 在 `master@b29160d` 隔离副本运行 `scripts/mock-contracts.sh -o`。两轮分别应跑 204、实跑 204、通过 204，失败、跳过、漏项和重复均为 0。逐条核对 ID、TC、入口和观察结果 |
| 结果复核 | `matrix.py` 校验通过。本轮两份 `devices.tsv` 与历史[第一轮](../../acceptance/contracts/full-1.tsv)、[第二轮](../../acceptance/contracts/full-2.tsv)逐字节一致。四份 SHA-256 均为 `2328fbcdc9df6a15181f0529704341f127222f4ef7464271a6bee090785b4ffd` |
| 控制面契约 | `build.py`、`verify.py --oas`、`check_apifox.py` 通过。138 个操作、374 条 Mock 规则、2,656 个样例通过校验，55 份文件摘要匹配。运行时和文档 OpenAPI 逐字节相同，未查询线上 Apifox |
| 操作目录 | 在 `b29160d` 的隔离构建中调用 `CapabilityCatalog.query`。默认 125 个支持、13 个有条件支持。加入场景、设备、测试端 ID 后结果完全相同。指定 2011 后，13 个有条件操作变为未验证 |
| Java 定向回归 | 5 项全部通过，失败、错误及跳过均为 0。覆盖契约注册一致性、测试端关系、下级注册应答时间、实验室会话与时间线、CLI 示例映射 |
| 实验室补充复测 | [第 4.4 节](#probe)记录 9 条路径、5 条非法配对及快捷配对对照。[第 6.6 节](#onvif)记录直连地址差异。复测暴露的缺口仍待实现修复，未修改既有期望 |
| Web 定向回归 | `lab-contract`、`peers-create`、`preview-player-race` 共 25 项通过。验证范围限于主干已有用例 |

设备 Mock 验证默认制品的设备行为，`rc.3` 校验覆盖控制面契约和所选现有用例。两组证据不能相加，也不能推导某一对端的协议通过率。第 4 节的 9 条路径是设计覆盖范围。本轮没有启动真实设备、外部平台、跨机取流、ZLM 或压测，也没有对拟议的 `rc.4` 执行独立 QA。
