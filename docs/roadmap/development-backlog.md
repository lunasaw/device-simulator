# 设备端开发明细

由 [capabilities.yaml](../capabilities/capabilities.yaml) 生成，修改源后重新生成。设备 Mock 契约使用 Sip-Proxy 1.8.12 和 Onvif-Proxy 0.1.4。

按主阶段与依赖排列，行内阶段决定具体交付顺序。已验证项用于回归，部分项补差距，待确认项先核实。测试行仅属独立工具。平台观察集中在文末，不计入设备任务。

参见[首批工作](README.md)、[实施路线](implementation-phases.md)、[双入口验收](../acceptance/entrypoints.md)与[公共判据](../acceptance/acceptance-standard.md)。

## T-CORE-BASE

**主阶段 1 · P0 · [独立回归基线](../acceptance/baseline.md)** · 无前置依赖

把现有 UDP、SOAP 和直播正反例固定为独立测试，记录冷启动失败阶段。

按改动选取基线，保留实际执行数、跳过数、第一轮失败和清理结果。

| 范围 | 归属 · 阶段 | 状态与实现 | 负责模块与改动 | 依赖或复用点 | 独立验收 |
| --- | --- | --- | --- | --- | --- |
| CORE-BASE-001 回归基线 | 测试 · 1 | 部分实现 · ds-http.py、ds-onvif-http.py、ds-soap.py | 测试夹具 · 未复验旧 UDP、直播、32 台冷启动 | 两 SDK / JDK17 | TC-CORE-BASE-001 固化正反例且报告跳过数与实际观察 |

## T-CORE-DOMAIN

**主阶段 1 · P0 · [设备、通道与本地配置](../architecture/04-device-domain-model.md)** · 依赖 [T-CORE-BASE](#t-core-base)

将旧配置读入 DeviceManager、VirtualDevice 和通道表，静态身份从文件恢复，状态在内存维护。

相同配置重启身份稳定，D7 与 D8 的同名通道不串，旧会话不复活。共享写入在阶段 3 另验。

| 范围 | 归属 · 阶段 | 状态与实现 | 负责模块与改动 | 依赖或复用点 | 独立验收 |
| --- | --- | --- | --- | --- | --- |
| CORE-DOMAIN-001 统一身份 | 设备 · 1 | 已实现且已验证 · Devices.normalize / DeviceManager / VirtualDevice | DeviceManager · 配置快照与启动代际使用内存存储 | 本地映射 / 本地配置 | TC-CORE-DOMAIN-001 Mock 契约核对重复设备号、通道国标号和序列号均拒绝，同名通道独立，重启保留身份。可选专项观察为重启后 ID 稳定，重复身份拒绝，同名通道不串 |
| CORE-DOMAIN-002 配置文件与恢复 | 设备 · 1 | 已实现且已验证 · Devices、DeviceManager、ManagedSipBundle | 设备配置 · 配置快照与启动代际使用内存存储 | 自有围栏 / 临时目录 | TC-CORE-DOMAIN-002 Mock 契约核对导入 properties，模拟持久化失败保留旧值，重新加载快照不继承媒体会话。可选专项观察为旧配置可导入，写失败保留旧值，重启不恢复旧会话 |
| CORE-DOMAIN-003 协议共用状态 | 设备 · 3 | 已实现且已验证 · VirtualDevice.Boot、SharedControls、SharedCamera | VirtualDevice · 用 Mock DevicePort 模拟代际切换 | Onvif-Proxy 0.1.4 / 双协议对端 | TC-CORE-DOMAIN-003 Mock 契约核对双协议共享通道布防、注销互不影响，重启拒绝上一代回写。可选专项观察为同机协议交叉读写一致，旧动作不覆盖新动作，单协议退出不影响另一方 |

## T-CORE-API

**主阶段 1 · P0 · [CLI、Web 与共享指标](../platform/management-api.md)** · 依赖 [T-CORE-DOMAIN](#t-core-domain)

CLI 和 Web 复用本机控制入口、配置与指标快照，先支持无界面联调和人工接入，再随设备能力增加动作和指标。

同一实例可跨入口读写，不启动第二台设备，脚本有明确失败与清理结果，页面能定位目标和异常。

| 范围 | 归属 · 阶段 | 状态与实现 | 负责模块与改动 | 依赖或复用点 | 独立验收 |
| --- | --- | --- | --- | --- | --- |
| CORE-API-001 共用本地设备操作 | 设备 · 1 | 已实现且已验证 · SimulatorCli、ControlServer、device.js → DeviceManager | DeviceManager 与本地入口 · CLI 与管理页面通过内存 HTTP 处理链路或设备管理器验证 | JDK HttpServer / 同一实例 | TC-CORE-API-001 Mock 契约核对CLI 发起启动、页面读取并停机、CLI 再查，重复启动返回冲突。可选专项观察为CLI 启动后页面可读，页面停机后 CLI 可查，重复操作无重复设备或流 |
| CORE-API-002 外部场景与报告 | 测试 · 1 | 已实现但未验证 · scripts/ds-http.py、ds-onvif-http.py | 外部测试工具 · 未强制中断自动化脚本验证首错保留 | 自有脚本 / 独立采集器 | TC-CORE-API-002 脚本能分别记录原失败与退出清理结果，不要求设备导出报告 |
| CORE-API-003 无界面启动与退出 | 设备 · 1 | 已实现且已验证 · SimulatorCli.serve、ControlServer、DeviceManager.shutdown | CLI · CLI 与管理页面通过内存 HTTP 处理链路或设备管理器验证 | 沿用现有入口 / 独立进程 | TC-CORE-API-003 Mock 契约核对无界面预检不落状态，启动与关闭可达，旧 runId 不能关闭新实例。可选专项观察为无浏览器完成预检、启动和清理，旧实例标识不能关闭新实例 |
| CORE-API-004 脚本等待与机器输出 | 设备 · 1 | 已实现且已验证 · SimulatorCli.remote、DeviceManager.snapshot | CLI · CLI 与管理页面通过内存 HTTP 处理链路或设备管理器验证 | 沿用现有入口 / 独立上级或客户端 | TC-CORE-API-004 Mock 契约核对就绪、拒绝、超时、未确认、空选退出码分别为 0、4、5、6、2，标准输出单行可解析。可选专项观察为就绪、拒绝、超时和未确认可区分，输出与诊断分离，空集合不成功 |
| CORE-API-005 人工接入其他平台 | 设备 · 1 | 已实现且已验证 · device.html、device.js、Devices、V2 ConsoleServer、SecurityGuard、DevicesView | 本地 Web 与配置 · CLI 与管理页面通过内存 HTTP 处理链路或设备管理器验证 | 沿用现有入口 / 受控测试端 | TC-CORE-API-005 Mock 契约核对未知目标预检拒绝且无协议活动，CLI 和页面使用相同目标配置。可选专项观察为不用 Voglander 接口即可完成接入，校验失败无业务流量，CLI 能复用同一配置 |
| CORE-API-006 接入与异常指标 | 设备 · 1 | 已实现且已验证 · Metrics.sum、GbBinding、OnvifBinding | 共享快照 · CLI 与管理页面通过内存 HTTP 处理链路或设备管理器验证 | 沿用现有入口 / 两台设备和两入口 | TC-CORE-API-006 Mock 契约核对在一次采样中区分注册、心跳过期、ONVIF 就绪和零请求，缺测值为 null。可选专项观察为同一采样下注册、心跳、服务就绪和外部访问分开，缺测与过期可辨 |
| CORE-API-007 出流与回收指标 | 设备 · 2 | 已实现且已验证 · Metrics.sum、DeviceMedia、Stream | 共享快照 · CLI 与管理页面通过内存 HTTP 处理链路或设备管理器验证 | 沿用现有入口 / 独立媒体接收器 | TC-CORE-API-007 Mock 契约核对预留无包，发包窗口按会话核对字节、包数与速率，停止清零，接收端计数独立。可选专项观察为ACK 前无发送，发送后速率与计数相符，停后速率归零，设备发送和实收独立判定 |
| CORE-API-008 设备动作与指标 | 设备 · 3 | 已实现且已验证 · OnvifBinding.snapshot、ExtendedStartup、DeviceMedia | 设备动作和共享快照 · 双协议事件、云台、录制及音频方向使用内存适配器 | Onvif-Proxy 0.1.4 / 命令与订阅对端 | TC-CORE-API-008 Mock 契约核对跨协议读回云台，重复告警去重并分别通知，检查录制状态和音频方向。可选专项观察为一端操作另一端读回，订阅端核实事件，云台、录制和音频方向按实际状态展示 |
| CORE-API-009 批量进度与异常筛选 | 设备 · 4 | 已实现且已验证 · DeviceManager.bulk、Metrics.sum、device.js | 批次与共享快照 · CLI 与管理页面通过内存 HTTP 处理链路或设备管理器验证 | 沿用现有入口 / 小批混跑 | TC-CORE-API-009 Mock 契约核对暂停一个批次读取进度，按批次号取消，检查失败行、协议筛选、双协议去重、跨实例隔离与未确认数。可选专项观察为部分失败可定位，双协议设备总数去重，取消不影响其他实例，未确认单列 |

## T-GB-REG

**主阶段 1 · P0 · [国标接入](../protocols/gb28181/registration.md)** · 依赖 [T-CORE-DOMAIN](#t-core-domain)

拆分上级绑定与租期，保留 UDP 独立事务；添加编码和版本策略；TCP 信令独立开关与路由验证。

独立端记录两台不同挑战、过期、注销和重连，拒错地址。

| 范围 | 归属 · 阶段 | 状态与实现 | 负责模块与改动 | 依赖或复用点 | 独立验收 |
| --- | --- | --- | --- | --- | --- |
| GB-REG-001 UDP 注册 | 设备 · 1 | 已实现且已验证 · GbBinding、GbEngine.manualRegister、V2 设备页注册与绑定选择 | 绑定管理 · 模拟注册上级、传输与时钟 | SipRequestBuilderFactory / SIP 上级 | TC-GB-REG-001 Mock 契约核对UDP 注册核对 Contact、租期、事务完成与唯一在线身份。可选专项观察为对端确认 D7 Contact 和正租期且仅一条绑定 |
| GB-REG-002 摘要认证 | 设备 · 1 | 已实现且已验证 · GbEngine.authorization | 认证适配 · 模拟注册上级、传输与时钟 | SipDigestUtils / SIP 上级 | TC-GB-REG-002 Mock 契约核对两设备独立挑战与认证，拒绝不污染已注册设备。可选专项观察为双设备独立挑战及凭据，拒绝后不上线 |
| GB-REG-003 续期 | 设备 · 1 | 已实现且已验证 · GbBinding.maintain、GbEngine.untilRenewalNanos | 租期调度 · 模拟注册上级、传输与时钟 | 注册构造器 / SIP 上级 | TC-GB-REG-003 Mock 契约核对心跳不推迟协商续期点，续期新事务完成后重新计算截止时间。可选专项观察为短租前发新事务，心跳不推迟续期 |
| GB-REG-004 心跳 | 设备 · 1 | 已实现且已验证 · GbBinding.pauseHeartbeat、GbEngine.tick | 保活调度 · 模拟注册上级、传输与时钟 | DeviceKeepLiveNotify 可用 / SIP 上级 | TC-GB-REG-004 Mock 契约核对三次心跳的身份、状态、递增序号和逐笔成功回执。可选专项观察为对端连续匹配至少三次身份和状态 |
| GB-REG-005 主动注销 | 设备 · 1 | 已实现且已验证 · GbBinding.logout、GbEngine.manualUnregister | 绑定管理 · 模拟注册上级、传输与时钟 | 注册构造器 / SIP 上级 | TC-GB-REG-005 Mock 契约核对注销挑战前后均为零租期，成功后停止心跳并释放绑定。可选专项观察为注销挑战后仍为零，对端绑定消失 |
| GB-REG-006 过期离线 | 设备 · 1 | 已实现且已验证 · GbEngine.registered、GbService.withdraw | 状态中心 · 模拟注册上级、传输与时钟 | 本地计时 / SIP 上级 | TC-GB-REG-006 Mock 契约核对模拟租期到期使身份离线并清退原有媒体租约。可选专项观察为租期后查询不报在线，旧媒体停止 |
| GB-REG-007 网络恢复重连 | 设备 · 1 | 已实现且已验证 · GbBinding.lost、GbBinding.maintain | 生命周期 · 模拟注册上级、传输与时钟 | 注册构造器 / SIP 上级 | TC-GB-REG-007 Mock 契约核对断线重连，显式注销后取消重试，再次注册分配新连接。可选专项观察为恢复后新注册，注销取消重试 |
| GB-REG-008 重复注册 | 设备 · 1 | 已实现且已验证 · GbBinding.register、Devices.uniqueGb | 绑定管理 · 模拟注册上级、传输与时钟 | 注册构造器 / SIP 上级 | TC-GB-REG-008 Mock 契约核对并行重复注册、旧 CSeq 和重复成功响应不产生第二绑定。可选专项观察为重放旧 CSeq 不生成第二绑定 |
| GB-REG-009 TCP 信令 | 设备 · 1 | 已实现且已验证 · GbTcp、GbEngine.acceptFrame、V2 SipTcpTransport、单外部上级固定源端口与断线重注册 | TCP 传输 · 持久连接按绑定管理，模拟分段与重连 | JAIN NIO / SDK 对端 | TC-GB-REG-009 Mock 契约核对TCP 分段、粘包、截断和重复长度校验，断线回收旧连接后重新注册。可选专项观察为分段信令正确重组，断线重注册旧连接回收 |
| GB-REG-010 版本互认 | 设备 · 1 | 已实现且已验证 · GbEngine.registrationRequest、GbEngine.acceptFrame | 协商表 · 按配置选择版本，不自动降级 | GbExtensionHeaderDecorator / SIP 上级 | TC-GB-REG-010 Mock 契约核对区分挑战和最终版本，缺失时保持 unknown。可选专项观察为401 和成功响应分别记录，缺失不猜 |
| GB-REG-011 中文信令 | 设备 · 1 | 已实现且已验证 · GbXml.read、GbEngine.encodeXml | 字节编解码 · 模拟注册上级、传输与时钟 | XmlUtils 部分支持 / SIP 上级 | TC-GB-REG-011 Mock 契约核对2016 和 2022 中文消息按字节计长并由接收端解析还原。可选专项观察为中文名跨包读回，长度按字节 |

## T-GB-QUERY

**主阶段 1 · P0 · [设备信息与状态](../protocols/gb28181/query-and-catalog.md)** · 依赖 [T-CORE-DOMAIN](#t-core-domain)

补 DeviceInfo 和基本状态，核对 SN 与 XML。依赖动作的查询在阶段 3 验证。

独立上级按同设备同 SN 读回名称、型号和状态，未知项不假成功。

| 范围 | 归属 · 阶段 | 状态与实现 | 负责模块与改动 | 依赖或复用点 | 独立验收 |
| --- | --- | --- | --- | --- | --- |
| GB-QUERY-001 设备信息 | 设备 · 1 | 已实现且已验证 · GbCommands.query、DeviceInfo | 设备查询 · 内存 SIP 对端和设备快照 | DeviceInfo / 独立 SIP 上级 | TC-GB-QUERY-001 Mock 契约核对按 GB18030 回读中文名称、型号、通道数，拒绝未知编号与重复 SN。可选专项观察为SN、型号、中文名和通道数一致 |
| GB-QUERY-002 基本状态 | 设备 · 1 | 已实现且已验证 · GbCommands.query | 状态快照 · 内存 SIP 对端和设备快照 | DeviceStatus 可用 / SIP 上级 | TC-GB-QUERY-002 Mock 契约核对通道离线时状态变为 OFFLINE 和 ERROR，未知通道无业务应答。可选专项观察为在线取回同 SN 和状态，掉线不误报 |
| GB-QUERY-003 动态状态 | 设备 · 3 | 已实现且已验证 · GbCommands.query、DeviceMedia.recording | 状态快照 · 内存 SIP 对端和设备快照 | DeviceStatus / 模拟事件 | TC-GB-QUERY-003 Mock 契约核对录制、撤防和报警后读回动态状态，录像不串通道。可选专项观察为录像和布防改变后反查对应字段 |
| GB-QUERY-004 看守位查询 | 设备 · 3 | 已实现且已验证 · GbPtz.read、CameraHead.tick | 云台查询 · 内存 SIP 对端和设备快照 | HomePositionResponse / 独立上级 | TC-GB-QUERY-004 Mock 契约核对拒绝未定义的看守点，启用后回读目标与间隔，到期回位。可选专项观察为看守位启停各返回同 SN 的业务应答，再读回启用、间隔与目标位 |
| GB-QUERY-005 存储卡状态 | 设备 · 3 | 已实现且已验证 · GbCommands.query、DeviceMedia.storage | 存储查询 · 内存 SIP 对端和设备快照 | SDCardStatusResponse / 录像索引 | TC-GB-QUERY-005 Mock 契约核对模拟缺卡、占用和满盘故障，核对容量、非负余量和错误状态。可选专项观察为写入后余量变化，故障状态可见 |

## T-GB-CATALOG

**主阶段 1 · P0 · [多通道目录](../protocols/gb28181/query-and-catalog.md)** · 依赖 [T-CORE-DOMAIN](#t-core-domain)

按父设备查显式通道表，冻结本次目录并按字节分批。阶段 3 接通变更通知。

空、单、多批的父子关系和总数准确，同序号不同设备隔离。

| 范围 | 归属 · 阶段 | 状态与实现 | 负责模块与改动 | 依赖或复用点 | 独立验收 |
| --- | --- | --- | --- | --- | --- |
| GB-CATALOG-001 单通道目录 | 设备 · 1 | 已实现且已验证 · GbCommands.catalogItem | 目录快照 · 模拟目录查询和通知事务，已移除编号在同一代内保留 | DeviceResponse 可用 / SIP 上级 | TC-GB-CATALOG-001 Mock 契约核对独立目录核对通道和父设备编号，缺失通道返回 404。可选专项观察为D7 独立返回 C1 及正确 ParentID |
| GB-CATALOG-002 多通道 NVR | 设备 · 1 | 已实现且已验证 · GbCommands.query、GbCommands.catalogItem | 目录快照 · 模拟目录查询和通知事务，已移除编号在同一代内保留 | DeviceItem / SIP 上级 | TC-GB-CATALOG-002 Mock 契约核对NVR 按目标与全量查询交叉核对父子归属、在线状态和码流列表。可选专项观察为多通道父子及 ON/OFF 与设备台账一致 |
| GB-CATALOG-003 目录分批 | 设备 · 1 | 已实现且已验证 · GbCommands.pages、GbService.batch | 批次发送 · 模拟目录查询和通知事务，已移除编号在同一代内保留 | sendCatalogCommandBatched / SIP 上级 | TC-GB-CATALOG-003 Mock 契约核对冻结三批同 SN 目录，逐批确认才续发，拒绝时中止并计数，空集不带列表。可选专项观察为逐批收到 SIP 200 后发送且同 SN，空集无列表 |
| GB-CATALOG-004 目录变更 | 设备 · 3 | 已实现且已验证 · VirtualDevice.update、GbEvents | 目录事件 · 模拟目录查询和通知事务，已移除编号在同一代内保留 | DeviceOtherUpdateNotify / 订阅租约 | TC-GB-CATALOG-004 Mock 契约核对目录增删改与单通道回读一致，重复状态无新增通知。可选专项观察为增删改回读差异，重复消息不多增 |
| GB-CATALOG-005 通道状态通知 | 设备 · 3 | 已实现且已验证 · GbEvents.catalog | 目录事件 · 模拟目录查询和通知事务，已移除编号在同一代内保留 | CatalogNotifyHandler / 订阅租约 | TC-GB-CATALOG-005 Mock 契约核对视频丢失、存储故障和上下线按通道生成 VLOST、DEFECT、OFF、ON 差量。可选专项观察为视频丢失与恢复更新目标通道 |

## T-ONVIF-DISCOVERY

**主阶段 1 · P1 · [稳定发现与认证](../protocols/onvif/discovery-and-auth.md)** · 依赖 [T-CORE-DOMAIN](#t-core-domain)

先接通独立设备发现、身份、认证和地址发布。组播须有获准链路，配对共享传输单独评估。

区分设备身份、授权结果与停机后释放。稳定 EPR 按实际 SDK 单验。

| 范围 | 归属 · 阶段 | 状态与实现 | 负责模块与改动 | 依赖或复用点 | 独立验收 |
| --- | --- | --- | --- | --- | --- |
| ONVIF-DISCOVERY-001 单播设备发现 | 设备 · 1 | 已实现且已验证 · OnvifBinding.proveDiscovery | 发现适配器 · Mock 发现报文与认证处理，不发组播 | Discovery.unicast 与 OnvifServer.probe / 独立 UDP 客户端 | TC-ONVIF-DISCOVERY-001 Mock 契约核对双机 ProbeMatches 逐项关联请求和唯一地址，移除一机后仅对照机响应。可选专项观察为逐台核对 RelatesTo、唯一 EPR 和正确 XAddr，停一台后仅另一台应答 |
| ONVIF-DISCOVERY-002 受控组播发现 | 设备 · 1 | 已实现且已验证 · OnvifOptions.requireIsolatedLink 与 SDK Config.multicast | 发现适配器 · Mock 发现报文与认证处理，不发组播 | 单机 Config.multicast 支持，Group 不支持 / 授权隔离链路和客户端 | TC-ONVIF-DISCOVERY-002 Mock 契约核对组播配置指向 239.255.255.250 端口 3702，内存 Probe 命中目标，撤销成员后无响应。可选专项观察为独立客户端发现目标 EPR，销毁后无应答且已退组 |
| ONVIF-DISCOVERY-003 稳定设备身份 | 设备 · 1 | 已实现且已验证 · ExtendedStartup.identity、OnvifServer.Identity | 身份映射库 · 部署需固定 namespace 和 deviceId | Onvif-Proxy 0.1.4 共享监听 / 稳定命名空间和可注入 SDK | TC-ONVIF-DISCOVERY-003 Mock 契约核对重新绑定后 EPR 和序列号稳定，另一设备和另一命名空间使用不同 EPR。可选专项观察为同一 D7 重绑后 EPR 与序列号不变，D8 不同，跨命名空间无冲突 |
| ONVIF-DISCOVERY-004 发现范围过滤 | 设备 · 1 | 已实现且已验证 · DiscoveryMetadata、ExtendedStartup.scopes | 发现元数据提供器 · 最多 16 个配置范围，名称过长不附加名称范围 | Onvif-Proxy 0.1.4 / Onvif-Proxy | TC-ONVIF-DISCOVERY-004 Mock 契约核对按位置过滤 D7，错误匹配规则无响应，更新后旧范围失效且版本递增。可选专项观察为匹配条件仅 D7 返回，非匹配无答，变更后 MetadataVersion 递增 |
| ONVIF-DISCOVERY-005 上线离线通告 | 设备 · 1 | 已实现且已验证 · DiscoveryMetadata.notice、OnvifServer.announce | 发现生命周期 · 需隔离组播和显式 announce，异常终止无 Bye | Onvif-Proxy 0.1.4 / 允许组播的隔离链路 | TC-ONVIF-DISCOVERY-005 Mock 契约核对内存 Hello 和 Bye 共享实例、EPR 和设备地址，消息序号递增。可选专项观察为观察受控启停通告对应同一 EPR，异常终止另以超时判断 |
| ONVIF-DISCOVERY-006 按身份解析地址 | 设备 · 1 | 已实现且已验证 · Discovery.unicast、DiscoveryMetadata.reply | 发现适配器 · 客户端仅向明确指定的单播地址请求 | Onvif-Proxy 0.1.4 / Onvif-Proxy | TC-ONVIF-DISCOVERY-006 Mock 契约核对Resolve 仅返回当前 EPR 对应的地址，其他相机和退出后的设备不应答。可选专项观察为目标 EPR 仅解析到当前地址，已移除 EPR 无有效匹配 |
| ONVIF-DISCOVERY-007 SOAP 凭据认证 | 设备 · 1 | 已实现且已验证 · OnvifOptions.auth 与 SDK Config | 认证配置适配器 · Mock 发现报文与认证处理，不发组播 | OnvifServer.authentic 和 OnvifClient 支持 / 隔离测试凭据 | TC-ONVIF-DISCOVERY-007 Mock 契约核对校时公开，受保护身份在带正确 UsernameToken 时可读，匿名读取不泄露序列号。可选专项观察为核对授权信息成功和未授权拒绝，校时可用不计已认证 |
| ONVIF-DISCOVERY-008 HTTP 层认证 | 设备 · 1 | 已实现且已验证 · DigestAccess、DigestHeader、OnvifClient | 认证策略 · 显式 SHA-256、qop=auth，公开时钟保持原行为 | Onvif-Proxy 0.1.4 / Onvif-Proxy | TC-ONVIF-DISCOVERY-008 Mock 契约核对匿名读取获得 SHA-256 Digest 挑战，SDK 客户端按挑战授权后读取正确身份。可选专项观察为独立按声明方式完成授权读取，未授权不返回受保护信息 |
| ONVIF-DISCOVERY-009 共享传输下设备隔离 | 设备 · 4 | 已实现且已验证 · OnvifServerGroup、ExtendedStartup.release | 共享传输适配器 · 共享 HTTP 仅回环，UDP 独立，使用内存传输替身 | Onvif-Proxy 0.1.4 共享监听 / 配对 SDK | TC-ONVIF-DISCOVERY-009 Mock 契约核对共享 HTTP 端口按 UUID 隔离，发现端口独立，末台移除时释放最后一份 Mock 路由。可选专项观察为共享端口两相机信息不串，移除一个路径后另一台可查，最后监听归零 |
| ONVIF-DISCOVERY-010 发布地址与监听地址分离 | 设备 · 1 | 已实现且已验证 · OnvifServer.Extensions、localEndpoint | 发布地址策略 · 仅分离 HTTP origin，RTSP 另受设备源约束 | Onvif-Proxy 0.1.4 / 同地址受控出口 | TC-ONVIF-DISCOVERY-010 Mock 契约核对声明地址对应服务可路由，缺省保留回环，跨网络边界发布被拒。可选专项观察为获准对端可按声明访问服务，回环模式不对外发布，越界配置被拒 |

## T-ONVIF-DEVICE

**主阶段 1 · P1 · [设备服务](../protocols/onvif/device-service.md)** · 依赖 [T-ONVIF-DISCOVERY](#t-onvif-discovery)

按实际能力公布服务，读身份、时钟和虚拟参数。写入与重启在阶段 3 验证。

独立客户端读回声明和身份，停一台不影响另一台。

| 范围 | 归属 · 阶段 | 状态与实现 | 负责模块与改动 | 依赖或复用点 | 独立验收 |
| --- | --- | --- | --- | --- | --- |
| ONVIF-DEVICE-001 读取设备信息 | 设备 · 1 | 已实现且已验证 · OnvifBinding 与 SDK GetDeviceInformation | 设备元数据 · 厂商、固件、硬件由 SDK 固定 | OnvifClient.deviceInformation / 独立 SOAP 客户端 | TC-ONVIF-DEVICE-001 Mock 契约核对双机设备信息按型号及序列号区分。可选专项观察为实收型号等于预期身份，序列号非空且同批不重复 |
| ONVIF-DEVICE-002 服务目录 | 设备 · 1 | 已实现且已验证 · SDK GetServices | 服务注册表 · 扩展 SDK 内存 SOAP 分派 | OnvifClient.services / 独立 SOAP 客户端 | TC-ONVIF-DEVICE-002 Mock 契约核对GetServices 返回相互独立的六条扩展服务地址，未启用录像服务。可选专项观察为false 请求含 Device、Media1、PTZ、Events 地址，未配置录像时无录像服务 |
| ONVIF-DEVICE-003 分类能力查询 | 设备 · 1 | 已实现且已验证 · SDK GetCapabilities | 服务注册表 · 扩展 SDK 内存 SOAP 分派 | OnvifClient.mediaCapability 和 OnvifServer.capabilities / 独立 SOAP 客户端 | TC-ONVIF-DEVICE-003 Mock 契约核对Media 与 All 分类对应服务目录，逐个将 SOAP 请求分发到声明地址。可选专项观察为对照 Media 与 All 结果，各服务地址和 GetServices 相符且可访问 |
| ONVIF-DEVICE-004 UTC 时钟 | 设备 · 1 | 已实现且已验证 · SDK GetSystemDateAndTime | 协议时钟 · 扩展 SDK 内存 SOAP 分派 | OnvifClient.deviceUtcTime / 独立 SOAP 客户端 | TC-ONVIF-DEVICE-004 Mock 契约核对UTC 各字段可解析且偏差小于十秒，退役后校时请求不可达。可选专项观察为UTC 可解析且与测试机偏差小于 10 秒，停机后不再判健康 |
| ONVIF-DEVICE-005 设备在线状态回读 | 设备 · 1 | 已实现且已验证 · OnvifBinding.observe 和 snapshot | 状态采样器 · 扩展 SDK 内存 SOAP 分派 | SDK 可读取设备身份 / 独立 SOAP 客户端 | TC-ONVIF-DEVICE-005 Mock 契约核对运行、停止及恢复时分别核对身份响应、旧路由失效与新实例身份。可选专项观察为运行时能读身份，设备停机后不可达，恢复后再次读取并核对身份，独立记录外部访问 |
| ONVIF-DEVICE-006 虚拟网卡读取 | 设备 · 1 | 已实现且已验证 · DeviceManagement、SharedCamera.network | 虚拟网络配置 · 单虚拟网卡，不读取宿主硬件地址 | Onvif-Proxy 0.1.4 / Onvif-Proxy | TC-ONVIF-DEVICE-006 Mock 契约核对虚拟网卡令牌、启用状态、地址与 MAC 和 Mock 设备模板一致。可选专项观察为读取接口 token、启用状态、地址与模板一致，不泄露宿主网卡 |
| ONVIF-DEVICE-007 虚拟网卡修改 | 设备 · 3 | 已实现且已验证 · NetworkService、VirtualDevice.Boot.change | 虚拟网络配置 · RebootNeeded=false，不提供 DHCP 或宿主网络变更 | Onvif-Proxy 0.1.4 / Onvif-Proxy | TC-ONVIF-DEVICE-007 Mock 契约核对合法地址即时生效，错误令牌和非法回环地址均不覆盖已写配置。可选专项观察为合法写后按 RebootNeeded 核对生效时间，拒绝项保持旧配置 |
| ONVIF-DEVICE-008 设备远程重启 | 设备 · 3 | 已实现且已验证 · NetworkService、OnvifServer.handle、Boot.reboot | 设备生命周期 · 用内存状态模拟重绑和回调 | Onvif-Proxy 0.1.4 / Onvif-Proxy | TC-ONVIF-DEVICE-008 Mock 契约核对SystemReboot 先应答后回调，Mock 重绑保留网络配置，旧实例失效且对照机不变。可选专项观察为应答后旧代连接失效，新代身份与配置保留，D8 不受影响 |
| ONVIF-DEVICE-009 多设备冷启动稳定性 | 设备 · 4 | 已实现且已验证 · OnvifBinding.BOOTSTRAP、proveDiscovery | 启动调度与观测 · 只核对冷启动契约，未测启动耗时或并发容量 | 模拟器本地实现 / 独立端点和资源采样 | TC-ONVIF-DEVICE-009 Mock 契约核对连续两批各构造 32 台内存设备，逐台匹配 Probe 后轮询三次身份，批次结束释放路由。可选专项观察为按相同参数重复冷启动 32 台，全量核身份和持续轮询，首次失败必须留痕并查因 |

## T-MEDIA-SOURCE

**主阶段 2 · P0 · [素材目录](../media/media-source.md)** · 依赖 [T-CORE-DOMAIN](#t-core-domain)

抽象准备、探测和游标；缓存同源只读 GOP；加入主辅、文件、编码选择与特征图。

用不同画面证明选流正确，探测规格且共享源引用可归零。

| 范围 | 归属 · 阶段 | 状态与实现 | 负责模块与改动 | 依赖或复用点 | 独立验收 |
| --- | --- | --- | --- | --- | --- |
| MEDIA-SOURCE-001 合成 H.264 | 设备 · 2 | 已实现且已验证 · LocalPsFixtureProvider / Video.Block | 素材准备 · 核对编码计划及内存访问单元 | FFmpeg libx264 / FFmpeg | TC-MEDIA-SOURCE-001 Mock 契约核对检查 H.264 编码参数、两周期访问单元和缺帧拒绝。可选专项观察为跨周期解出 160×90 变化帧且无子进程遗留 |
| MEDIA-SOURCE-002 预编码共享 | 设备 · 2 | 已实现且已验证 · Video.Read / Video.Job | SourceCatalog · 核对编码计划及内存访问单元 | 无需协议 SDK / 素材预算 | TC-MEDIA-SOURCE-002 Mock 契约核对十读者只提交一次编码，提前退出不影响同伴，最后退出取消待编码任务。可选专项观察为十个读者共一份编码，关闭其一不影响其他 |
| MEDIA-SOURCE-003 文件循环 | 设备 · 2 | 已实现且已验证 · Video.Source.local / Block.encode | SourceCatalog · 核对编码计划及内存访问单元 | FFmpeg 文件循环计划 / 合成文件 | TC-MEDIA-SOURCE-003 Mock 契约核对三轮非整块文件游标按时长回绕，检查转码与关键帧重入参数。可选专项观察为非闭合 GOP 输入受控规范化，三轮连续播放 |
| MEDIA-SOURCE-004 独立通道与主辅 | 设备 · 2 | 已实现且已验证 · DeviceMedia.source / Video.Block / v2.media.SourceCatalog | Rendition · Apple 芯片 Mac 互动演示绑定 21 个机位、27 张图与 23 段 MP4。DeviceMaterialSnapshotTest 核对快照、主辅视频和接收端隔离。只有 P0 第一路发布给平台 | 外部合成与中继 / FFmpeg | TC-MEDIA-SOURCE-004 Mock 契约核对主辅流和第二通道独立选源，错误绑定保留原素材及规格。可选专项观察为选 C1 主辅与 C2 可区分标记和规格 |
| MEDIA-SOURCE-005 H.265 | 设备 · 2 | 已实现且已验证 · Video.Block / Packets.ps / Packets.video | SourceCatalog · 核对编码计划及内存访问单元 | 需编码器和解码器 / HEVC 工具链 | TC-MEDIA-SOURCE-005 Mock 契约核对核对 HEVC 选择、PS 映射、FU 重组及编码失败回收。可选专项观察为首个 GOP 可解且 probe 为 HEVC，缺依赖拒绝 |
| MEDIA-SOURCE-006 图像联动 | 设备 · 3 | 已实现且已验证 · VirtualDevice.Boot.tick / Stream.frame / Video.Block | 画面变换 · 核对编码计划及内存访问单元 | 需受控滤镜 / 特征图 | TC-MEDIA-SOURCE-006 Mock 契约核对云台方向和变焦改变裁切参数，姿态稳定且非法设置不污染配置。可选专项观察为移动后特征点偏移符合方向，停止后保持 |

## T-MEDIA-SESSION

**主阶段 2 · P0 · [多路会话](../media/media-session.md)** · 依赖 [T-MEDIA-SOURCE](#t-media-source)

沿用原媒体提供器，逐步增加有界的独立会话和超时关闭。

双读者停一路、延迟释放、旧 BYE 与立即重开均互不干扰。

| 范围 | 归属 · 阶段 | 状态与实现 | 负责模块与改动 | 依赖或复用点 | 独立验收 |
| --- | --- | --- | --- | --- | --- |
| MEDIA-SESSION-001 单租约 | 设备 · 2 | 已实现且已验证 · DeviceMedia.reserve / Stream.start / Stream.finish | MediaLease · 内存传输、租约与模拟时钟 | MediaLeaseProvider / 合成源 | TC-MEDIA-SESSION-001 Mock 契约核对预留至启动前静默，停止释放且旧会话不能再次发送。可选专项观察为ACK 前无包，BYE 后可绑端口，重开旧包无效 |
| MEDIA-SESSION-002 并发多路 | 设备 · 2 | 已实现且已验证 · DeviceMedia.open / Stream / Transport | MediaLease · 内存传输、租约与模拟时钟 | 独立运行器 / 资源池 | TC-MEDIA-SESSION-002 Mock 契约核对并行主辅租约端口和 SSRC 独立，冲突与超额拒绝，单路释放无串流。可选专项观察为两路以上独立解码，单路停播不串流 |
| MEDIA-SESSION-003 断流恢复 | 设备 · 2 | 已实现且已验证 · DeviceMedia.interrupt / DeviceMedia.offline | Sender · 内存传输、租约与模拟时钟 | 自有重连 / 健康源 | TC-MEDIA-SESSION-003 Mock 契约核对断流记录终止原因，离线拒绝新会话，恢复换源仅新租约可用。可选专项观察为断流可观测，源恢复仅新合法会话出流 |
| MEDIA-SESSION-004 背压 | 设备 · 2 | 已实现且已验证 · Stream.watch / Video.Read | Sender · 内存传输、租约与模拟时钟 | 自有调度 / 限速读者 | TC-MEDIA-SESSION-004 Mock 契约核对模拟阻塞写触发慢读者回收，正常旁路持续发包，满队列可重试。可选专项观察为拥塞时队列有界，旁路帧连续 |
| MEDIA-SESSION-005 本地预览 | 设备 · 2 | 已实现且已验证 · LocalPsFixtureProvider.previewMp4、DeviceManager.snapshotJpeg | Preview · 内存传输、租约与模拟时钟 | FFmpeg setts / FFmpeg | TC-MEDIA-SESSION-005 Mock 契约核对核对 MP4 活跃租约门控、惰性缓存和退订隔离，快照离线及编码异常拒绝。可选专项观察为只能在活动租约读到可解 MP4，关闭预览不停流 |

## T-MEDIA-RTP

**主阶段 2 · P0 · [传输与时钟](../media/ps-rtp.md)** · 依赖 [T-MEDIA-SOURCE](#t-media-source)

封装 PS 时钟，建立受控地址及端口池；拆分 UDP 和两种 TCP；独立核验 RTCP。

跨周期解码，检查分片、回绕、写超时、连接关闭。

| 范围 | 归属 · 阶段 | 状态与实现 | 负责模块与改动 | 依赖或复用点 | 独立验收 |
| --- | --- | --- | --- | --- | --- |
| MEDIA-RTP-001 跨循环 PS 时钟 | 设备 · 2 | 已实现且已验证 · Stream.video / Packets.ps | PS 时钟 · 内存包序列与虚拟时钟 | 自有合成源时钟 / FFprobe | TC-MEDIA-RTP-001 Mock 契约核对解析 PS 的 SCR 和 PTS，验证跨二十秒边界及三十三位回绕连续。可选专项观察为20 秒边界前后无时间倒退且持续解码 |
| MEDIA-RTP-002 分片发送 | 设备 · 2 | 已实现且已验证 · Packets.ps / Transport.Udp | Sender · 内存包序列与虚拟时钟 | Java DatagramSocket / UDP 对端 | TC-MEDIA-RTP-002 Mock 契约核对逐包核对 SSRC、序号和时戳，按 PES 长度重组并检查数据与缺包。可选专项观察为按 SSRC 拼回 PS，序号连续、帧独立可解 |
| MEDIA-RTP-003 主动 TCP | 设备 · 2 | 已实现且已验证 · Transport.Tcp.start / send | Transport · 内存包序列与虚拟时钟 | 须新增传输适配 / TCP 接收器 | TC-MEDIA-RTP-003 Mock 契约核对主动连接适配器只走拨号，校验 RFC4571 连续帧与超长拒绝。可选专项观察为独立监听端能解分帧并正常回收 |
| MEDIA-RTP-004 被动 TCP | 设备 · 2 | 已实现且已验证 · Transport.Tcp.start / send | Transport · 内存包序列与虚拟时钟 | 须新增传输适配 / TCP 客户端 | TC-MEDIA-RTP-004 Mock 契约核对被动连接适配器只走接收，拒绝异源并核对分帧及回收。可选专项观察为合法对端连接后才发，断开释放监听 |
| MEDIA-RTP-005 接收反馈 | 设备 · 2 | 已实现且已验证 · Packets.senderReport、Rtcp、Stream、Transport | RTCP · 反向广播不协商反馈 | 需要媒体实现 / 独立接收器 | TC-MEDIA-RTP-005 Mock 契约核对解析 SR 时间和计数，RR 回绕、重排、异源和停机后反馈不串流。可选专项观察为比对双方计数和 NTP 映射，结束无反馈残留 |

## T-GB-LIVE

**主阶段 2 · P0 · [直播协商](../protocols/gb28181/live-stream.md)** · 依赖 [T-GB-CATALOG](#t-gb-catalog)、[T-MEDIA-RTP](#t-media-rtp)、[T-MEDIA-SESSION](#t-media-session)

基于现有调度器加对话键、协商策略和取消路径；启用安全网络映射、主辅及多路。

ACK 前无包，错配拒绝，实际解码、停止和端口回收。

| 范围 | 归属 · 阶段 | 状态与实现 | 负责模块与改动 | 依赖或复用点 | 独立验收 |
| --- | --- | --- | --- | --- | --- |
| GB-LIVE-001 实时邀请 | 设备 · 2 | 已实现且已验证 · GbOffer.parse、GbDialogs.handle | 实时协商 · 信令和 PS/RTP 使用内存对端，编码器输出合成访问单元 | Gb28181SdpParser / SIP 上级 | TC-GB-LIVE-001 Mock 契约核对合法 INVITE 获得设备 tag 和匹配 SDP，协商本地动态端口。可选专项观察为合法请求获得 SDP 及设备 tag |
| GB-LIVE-002 确认开流 | 设备 · 2 | 已实现且已验证 · GbDialogs.answer、GbDialogs.handle | 对话管理 · 信令和 PS/RTP 使用内存对端，编码器输出合成访问单元 | JAIN Request / RTP 接收器 | TC-GB-LIVE-002 Mock 契约核对错误 tag 的 ACK 无效，匹配和重复 ACK 只提交一个发送者。可选专项观察为ACK 前静默，匹配后仅一个发送者 |
| GB-LIVE-003 主动停播 | 设备 · 2 | 已实现且已验证 · GbDialogs.remove、Stream.finish | 对话管理 · 信令和 PS/RTP 使用内存对端，编码器输出合成访问单元 | SipRequestUtils / RTP 接收器 | TC-GB-LIVE-003 Mock 契约核对BYE 后会话与输出端口释放、发送速率清零。可选专项观察为停流静默且源端口可重绑 |
| GB-LIVE-004 早期取消 | 设备 · 2 | 已实现且已验证 · GbDialogs.reserve、GbDialogs.fail | 对话管理 · 信令和 PS/RTP 使用内存对端，编码器输出合成访问单元 | CancelRequestProcessor 可参考 / 独立上级 | TC-GB-LIVE-004 Mock 契约核对预留期间 CANCEL 返回 200 和 487，迟到的端口分配立即回收。可选专项观察为预留中撤销返回 200 与 INVITE 487，迟到分配回收 |
| GB-LIVE-005 媒体标识 | 设备 · 2 | 已实现且已验证 · GbOffer.parse、DeviceMedia.open | 媒体分配 · 信令和 PS/RTP 使用内存对端，编码器输出合成访问单元 | YFieldParser / RTP 接收器 | TC-GB-LIVE-005 Mock 契约核对RTP 包头 SSRC 与十进制协商值一致，零值、错位、错误历史位拒绝。可选专项观察为包头 SSRC 等于协商数值且拒绝异常值 |
| GB-LIVE-006 动态端口和分端口 | 设备 · 2 | 已实现且已验证 · GbSettings、GbEngine.acceptFrame、V2 DeploymentPolicy、ResourceRegistry、RtpSockets | 网络策略 · 信令和 PS/RTP 使用内存对端，编码器输出合成访问单元 | SDP 解析器 / SIP 上级 | TC-GB-LIVE-006 Mock 契约核对动态端口严格限制目标地址与范围，注册事务拒绝独立命令端口回执。可选专项观察为范围外拒绝，命令端口不能确认注册 |
| GB-LIVE-007 UDP 直播 | 设备 · 2 | 已实现且已验证 · GbOffer、Transport.Udp | 媒体会话 · 信令和 PS/RTP 使用内存对端，编码器输出合成访问单元 | SDP 解析器 / FFmpeg | TC-GB-LIVE-007 Mock 契约核对UDP 模拟接收端重组跨编码块的 PS 帧，序号与 90 kHz 时钟连续。可选专项观察为跨循环顺序和钟连续，独立解码变化帧 |
| GB-LIVE-008 设备主动 TCP | 设备 · 2 | 已实现且已验证 · GbOffer、Transport.Tcp | 媒体传输 · 信令和 PS/RTP 使用内存对端，编码器输出合成访问单元 | InviteEntity 可构造邀约 / TCP 接收器 | TC-GB-LIVE-008 Mock 契约核对上级 passive 对应设备主动 TCP，核对目标、媒体帧和释放。可选专项观察为设备连接获准被动端并解码 |
| GB-LIVE-009 设备被动 TCP | 设备 · 2 | 已实现且已验证 · GbOffer、Transport.Tcp | 媒体传输 · 信令和 PS/RTP 使用内存对端，编码器输出合成访问单元 | InviteEntity 可构造邀约 / TCP 接收器 | TC-GB-LIVE-009 Mock 契约核对上级 active 对应设备被动 TCP，核对 SDP、媒体帧和释放。可选专项观察为上级主动连接授权端口，结束可重绑 |
| GB-LIVE-010 传输质量反馈 | 设备 · 2 | 已实现且已验证 · GbOffer、Transport、Rtcp、Stream | RTCP 会话 · 信令和 PS/RTP 使用内存对端，编码器输出合成访问单元 | 需媒体实现 / 独立接收器 | TC-GB-LIVE-010 Mock 契约核对协商 RTCP 端口，发送报告映射原包时间戳，接收报告读回丢包与抖动。可选专项观察为发送时钟映射正确，丢包可观测 |
| GB-LIVE-011 主辅切换 | 设备 · 2 | 已实现且已验证 · GbOffer、DeviceMedia.source | 码流选择 · 信令和 PS/RTP 使用内存对端，编码器输出合成访问单元 | InviteEntity / 双源 | TC-GB-LIVE-011 Mock 契约核对同一通道默认主流与 streamnumber 子流映射至各自编码源。可选专项观察为两档分别解出正确画面和分辨率 |
| GB-LIVE-012 HEVC 视频 | 设备 · 2 | 已实现且已验证 · Video、Packets.ps | 媒体源 · 信令和 PS/RTP 使用内存对端，编码器输出合成访问单元 | 协商层部分支持 / HEVC 解码器 | TC-GB-LIVE-012 Mock 契约核对HEVC 主流经 PS 封装由 Mock 接收端识别关键帧。可选专项观察为独立解码确认 HEVC 和参数集 |
| GB-LIVE-013 多路并发 | 设备 · 2 | 已实现且已验证 · GbDialogs、DeviceMedia.open | 对话池 · 信令和 PS/RTP 使用内存对端，编码器输出合成访问单元 | 对话抽象可用 / 多接收器 | TC-GB-LIVE-013 Mock 契约核对双会话端口、SSRC 和发送游标隔离，停止一路后另一路继续输出。可选专项观察为两路同时解码，停一路另一路连续 |
| GB-LIVE-014 重播与去重 | 设备 · 2 | 已实现且已验证 · GbService.tx、GbDialogs.handle | 对话管理 · 信令和 PS/RTP 使用内存对端，编码器输出合成访问单元 | JAIN Request / 独立上级 | TC-GB-LIVE-014 Mock 契约核对重复邀请复用回执，重开后旧 ACK 与 BYE 不影响新会话。可选专项观察为迟到 ACK 和 BYE 不影响新流 |
| GB-LIVE-015 握手超时 | 设备 · 2 | 已实现且已验证 · GbDialogs.tick、Stream.watch | 对话管理 · 信令和 PS/RTP 使用内存对端，编码器输出合成访问单元 | 自有调度 / 独立上级 | TC-GB-LIVE-015 Mock 契约核对ACK 截止后释放名额与端口，迟到 ACK 不再开流。可选专项观察为超时后名额及端口均释放 |
| GB-LIVE-016 断流恢复 | 设备 · 2 | 已实现且已验证 · GbDialogs.tick、Stream.watch | 媒体看护 · 信令和 PS/RTP 使用内存对端，编码器输出合成访问单元 | 需要状态编排 / 媒体节点 | TC-GB-LIVE-016 Mock 契约核对断源后原租约失效，恢复后仅新邀请拥有会话。可选专项观察为断源可见，旧流清理后新邀请可解码 |

## T-MEDIA-ARCHIVE

**主阶段 2 · P0 · [设备归档](../media/recording-engine.md)** · 依赖 [T-MEDIA-SESSION](#t-media-session)

先用预制带时码的素材建立通道内存索引，支持检索、控制和下载。阶段 3 单独增加设备写入与覆盖。

A/B 片定位、空洞、取消与正常 EOF 有独立证据，缺片不补直播。

| 范围 | 归属 · 阶段 | 状态与实现 | 负责模块与改动 | 依赖或复用点 | 独立验收 |
| --- | --- | --- | --- | --- | --- |
| MEDIA-ARCHIVE-001 按时检索 | 设备 · 2 | 已实现且已验证 · Archive.query / DeviceMedia.query | Archive · 内存存储与合成录像片段 | 领域索引 / 合成录像 | TC-MEDIA-ARCHIVE-001 Mock 契约核对跨日、半开边界、空洞和分页快照集合一致，重复或重叠片段拒绝。可选专项观察为跨天、边界、空洞与分页集合一致 |
| MEDIA-ARCHIVE-002 实时录制 | 设备 · 3 | 已实现且已验证 · Archive.Recorder / Archive.seal | SegmentWriter · 内存存储与合成录像片段 | FFmpeg 可分段 / 临时卷 | TC-MEDIA-ARCHIVE-002 Mock 契约核对模拟写入、封存发布和失败，未封口不可查，失败不发布半片。可选专项观察为停录后片可解，未封口不展示，10 帧/秒时每 10 帧封装时长为 1 秒 |
| MEDIA-ARCHIVE-003 循环覆盖 | 设备 · 3 | 已实现且已验证 · Archive.retain / Archive.release / Archive.seal | Archive · 内存存储与合成录像片段 | 领域逻辑 / 限额卷 | TC-MEDIA-ARCHIVE-003 Mock 契约核对配额耗尽保护在读和预置片，释放后重试按最早自有片回收。可选专项观察为读中片不删，满盘失败后可恢复 |
| MEDIA-ARCHIVE-004 历史预生成 | 设备 · 2 | 已实现且已验证 · ArchiveFixture、Archive.mux、Video.Block | Archive · 内存存储与合成录像片段 | FFmpeg / 合成素材 | TC-MEDIA-ARCHIVE-004 Mock 契约核对预生成计划绑定 UTC、颜色和机位，拒绝越界帧和无效片名。可选专项观察为按时间命中正确色块和机位 |
| MEDIA-ARCHIVE-005 回放控制 | 设备 · 2 | 已实现且已验证 · Stream.control / Stream.frame | ReplayCursor · 内存存储与合成录像片段 | Stream 回放游标 / 独立解码 | TC-MEDIA-ARCHIVE-005 Mock 契约核对虚拟时钟核对暂停冻结、跳转第二片、倍速间隔与非法操作不改状态。可选专项观察为暂停冻结，跳转到 B，倍速按标记验算 |
| MEDIA-ARCHIVE-006 下载与结束 | 设备 · 2 | 已实现且已验证 · Stream.video / GbDialogs.end | Archive · 内存存储与合成录像片段 | Stream 与 Transport / 接收落盘 | TC-MEDIA-ARCHIVE-006 Mock 契约核对按下载窗口核对首尾包、时长与单次 EOF，提前关闭不触发完成回调。可选专项观察为首尾和时长命中，早停不能报完成 |

## T-MEDIA-RTSP

**主阶段 2 · P1 · [受控流入口](../media/rtsp.md)** · 依赖 [T-MEDIA-SESSION](#t-media-session)

复用受控 RTSP 出口，分别验证主辅流和按 UTC 播放。

独立读者实际解码和关闭，整段与指定 Range 分测。

| 范围 | 归属 · 阶段 | 状态与实现 | 负责模块与改动 | 依赖或复用点 | 独立验收 |
| --- | --- | --- | --- | --- | --- |
| MEDIA-RTSP-001 主辅流发布 | 设备 · 2 | 已实现且已验证 · RtspServer.Client / Packets.video | RTSP 入口 · 内存 RTSP 对端和媒体适配器 | SDK 仅报地址 / 受控 RTSP 出口和独立读者 | TC-MEDIA-RTSP-001 Mock 契约核对内存 DESCRIBE、SETUP、PLAY 核对主辅规格及会话隔离，停一路不影响另一路。可选专项观察为主辅读者均收到正确像素，最后读者退出可回收 |
| MEDIA-RTSP-002 外部输入 | 设备 · 2 | 已实现且已验证 · RtspPull / LiveInput / Video.Block | SourceCatalog · 内存 RTSP 对端和媒体适配器 | RtspPull / 授权源 | TC-MEDIA-RTSP-002 Mock 契约核对内存拉流检查授权轨道、断流重建、跨源和错误编码拒绝。可选专项观察为拉流中断可见，恢复不越出原授权目标 |
| MEDIA-RTSP-003 按时回放 | 设备 · 2 | 已实现且已验证 · ReplayRequest、Stream.replayWindow | 回放出口 · 按模拟帧时间检查，正向连续区间 | 模拟器本地实现 / 独立 RTSP 客户端 | TC-MEDIA-RTSP-003 Mock 契约核对双回放租约时间窗独立，立即定位、时戳、CSeq 和越界拒绝。可选专项观察为两读者不同时间窗首帧均命中 |

## T-GB-PLAYBACK

**主阶段 2 · P0 · [国标回放](../protocols/gb28181/recording-and-playback.md)** · 依赖 [T-MEDIA-ARCHIVE](#t-media-archive)、[T-GB-LIVE](#t-gb-live)

按通道和时区检索并分批发送 RecordInfo，实现回放、下载与 INFO。

上级收到同 SN 目录，实际画面和速率正确，结束不影响并存直播。

| 范围 | 归属 · 阶段 | 状态与实现 | 负责模块与改动 | 依赖或复用点 | 独立验收 |
| --- | --- | --- | --- | --- | --- |
| GB-PLAYBACK-001 录像检索 | 设备 · 2 | 已实现且已验证 · GbCommands.query、DeviceMedia.query、V2 GbRecordingWindow、按设备时区查询 | 录像查询 · 预置跨日片段、模拟时钟与内存接收端 | DeviceRecordQuery、DeviceRecord / 录像索引 | TC-GB-PLAYBACK-001 Mock 契约核对通道地址校验，同 SN 返回时间窗内相交的两段录像。可选专项观察为按通道和时间交集回同 SN |
| GB-PLAYBACK-002 录像分页 | 设备 · 2 | 已实现且已验证 · GbCommands.pages、GbService.batch | 批次发送 · 预置跨日片段、模拟时钟与内存接收端 | sendDeviceRecordCommandBatched / 独立 SIP 上级 | TC-GB-PLAYBACK-002 Mock 契约核对逐页核对总数、条数、顺序和重传一致性，失败回执中断后续分页并计数。可选专项观察为核同 SN、总数及各批条目，重传内容一致，缺批或超时留未完成结果 |
| GB-PLAYBACK-003 空洞与跨日 | 设备 · 2 | 已实现且已验证 · GbCommands.millis、Archive.select | 时间索引 · 预置跨日片段、模拟时钟与内存接收端 | DeviceRecord / 合成录像 | TC-GB-PLAYBACK-003 Mock 契约核对跨 UTC 日期区间可检索，紧邻末段右边界的空窗返回零条。可选专项观察为空窗 SumNum=0，跨日两段内容正确 |
| GB-PLAYBACK-004 录像回放 | 设备 · 2 | 已实现且已验证 · GbOffer、GbDialogs、Archive.retain | 历史会话 · 预置跨日片段、模拟时钟与内存接收端 | InviteEntity 和 SDP 解析 / RTP 接收器 | TC-GB-PLAYBACK-004 Mock 契约核对核对回放时间窗、每帧 PS 结构、时钟、末帧内容时间。可选专项观察为指定窗口解码时间标记正确 |
| GB-PLAYBACK-005 文件下载 | 设备 · 2 | 已实现且已验证 · GbOffer、Stream.video | 下载会话 · 预置跨日片段、模拟时钟与内存接收端 | deviceInviteDownload / RTP 文件接收器 | TC-GB-PLAYBACK-005 Mock 契约核对跨片段下载重组 320 个模拟访问单元，核对总字节和末帧。可选专项观察为文件可完整解码，大小和末帧可核验 |
| GB-PLAYBACK-006 暂停 | 设备 · 2 | 已实现且已验证 · GbDialogs.control、Stream.control | 回放控制 · 预置跨日片段、模拟时钟与内存接收端 | ManSrtspParser / 历史会话 | TC-GB-PLAYBACK-006 Mock 契约核对INFO 暂停期间推进虚拟时钟 500 毫秒，时标不前进且无包。可选专项观察为暂停后无新媒体且时标冻结 |
| GB-PLAYBACK-007 续播 | 设备 · 2 | 已实现且已验证 · GbDialogs.control、Stream.control | 回放控制 · 预置跨日片段、模拟时钟与内存接收端 | ManSrtspParser / 历史会话 | TC-GB-PLAYBACK-007 Mock 契约核对原位置续播保留倍速，未跳过首帧。可选专项观察为首帧承接暂停点，原速率不丢 |
| GB-PLAYBACK-008 快放 | 设备 · 2 | 已实现且已验证 · GbDialogs.control、Stream.video | 回放控制 · 预置跨日片段、模拟时钟与内存接收端 | InviteEntity.playSpeed / 解码端 | TC-GB-PLAYBACK-008 Mock 契约核对两倍速下 20 帧的首末包间隔为 950 毫秒。可选专项观察为2 倍下内容推进与墙钟比约 2 |
| GB-PLAYBACK-009 慢放 | 设备 · 2 | 已实现且已验证 · GbDialogs.control、Stream.video | 回放控制 · 预置跨日片段、模拟时钟与内存接收端 | ManSrtspParser / 解码端 | TC-GB-PLAYBACK-009 Mock 契约核对半速下 20 帧的首末包间隔为 3800 毫秒。可选专项观察为0.5 倍下内容推进与墙钟比约 0.5 |
| GB-PLAYBACK-010 拖动定位 | 设备 · 2 | 已实现且已验证 · GbDialogs.control、Stream.control | 回放控制 · 预置跨日片段、模拟时钟与内存接收端 | InviteEntity.playRange / 录像索引 | TC-GB-PLAYBACK-010 Mock 契约核对拖动至第 60 秒，越界请求返回 400，保留末段 20 帧。可选专项观察为偏移 60 秒命中目标画面，越界不移动 |
| GB-PLAYBACK-011 回放结束 | 设备 · 2 | 已实现且已验证 · GbDialogs.end、Stream.video | 历史会话 · 预置跨日片段、模拟时钟与内存接收端 | sendMediaStatusCommand / 独立 SIP 上级 | TC-GB-PLAYBACK-011 Mock 契约核对自然结束只发送一次 121 通知，同通道直播继续。可选专项观察为仅自然结束时在原 INVITE 对话内通知一次，旁路直播不受影响 |
| GB-PLAYBACK-012 下载结束 | 设备 · 2 | 已实现且已验证 · GbDialogs.end、Stream.video | 下载会话 · 预置跨日片段、模拟时钟与内存接收端 | MediaStatusNotify / 文件接收器 | TC-GB-PLAYBACK-012 Mock 契约核对完整下载仅末段完成后发出 121 通知，中断下载无完成回执。可选专项观察为仅最后一段完成后在原 INVITE 对话内通知，残缺文件失败 |
| GB-PLAYBACK-013 主动停止 | 设备 · 2 | 已实现且已验证 · GbDialogs.control、GbDialogs.remove | 历史会话 · 预置跨日片段、模拟时钟与内存接收端 | ManSrtspParser / SIP 上级 | TC-GB-PLAYBACK-013 Mock 契约核对BYE 先于 EOF，迟到回调不会生成完成通知。可选专项观察为先停后到 EOF 回调不重复通知 |

## T-ONVIF-MEDIA

**主阶段 2 · P1 · [ONVIF 主辅流](../protocols/onvif/media-service.md)** · 依赖 [T-ONVIF-DEVICE](#t-onvif-device)、[T-MEDIA-RTSP](#t-media-rtsp)

将 Profile 绑定真实轨道，分别验证 Media1、Media2、快照和读者隔离，阶段 3 接通配置写入与 Imaging。

阶段 2 按 token 解码并独立停播，阶段 3 写后读回，缺失服务不宣告。

| 范围 | 归属 · 阶段 | 状态与实现 | 负责模块与改动 | 依赖或复用点 | 独立验收 |
| --- | --- | --- | --- | --- | --- |
| ONVIF-MEDIA-001 主辅配置读取 | 设备 · 2 | 已实现且已验证 · SDK OnvifServer.profile | 媒体配置目录 · 内存 SOAP、媒体配置和帧计划 | OnvifClient.open 和 profiles / 独立 SOAP 客户端 | TC-ONVIF-MEDIA-001 Mock 契约核对Media1 可逐一读取主辅 Profile 及 C1 来源，隐藏 H.265 主流。可选专项观察为独立读取到两个 Profile，main 和 sub 分别可解析 |
| ONVIF-MEDIA-002 主辅流地址 | 设备 · 2 | 已实现且已验证 · OnvifOptions.resolve 与 DeviceMedia.rtsp | 媒体配置目录 · 内存 SOAP、媒体配置和帧计划 | OnvifClient.streamUri / 已配置回环源 | TC-ONVIF-MEDIA-002 Mock 契约核对按 main、sub 分别请求 RTSP 地址并核对路径，未知 Profile 拒绝。可选专项观察为分别请求两个 token 并核对准确 URI，不能据此判出流 |
| ONVIF-MEDIA-003 独立主辅媒体解码 | 设备 · 2 | 已实现且已验证 · DeviceMedia.rtsp 与 RtspServer | 媒体出口 · 内存 SOAP、媒体配置和帧计划 | SDK 只返回地址 / RTSP 服务和独立解码器 | TC-ONVIF-MEDIA-003 Mock 契约核对按返回地址检查两路内存帧计划的素材、编码、尺寸和每秒帧数与 Profile 一致。可选专项观察为从返回地址解出两种目标画面，声明和实测编码、尺寸、帧率一致 |
| ONVIF-MEDIA-004 多通道配置与独立选流 | 设备 · 2 | 已实现且已验证 · SharedCamera.profiles、OnvifMedia | 按通道的配置目录 · 主选通道保留 main、sub，其他使用通道前缀 | Onvif-Proxy 0.1.4 / 可注入媒体 SDK | TC-ONVIF-MEDIA-004 Mock 契约核对两通道各两条 Profile 和地址独立，C1 主流不可用时 C2 可读，错误令牌不回退。可选专项观察为两通道各两流唯一，停 C1 不影响 C2，错误 token 不转默认流 |
| ONVIF-MEDIA-005 编码参数读取 | 设备 · 2 | 已实现且已验证 · OnvifMedia.encoder、options | 编码配置适配器 · 主辅分辨率和帧率固定 | Onvif-Proxy 0.1.4 / Onvif-Proxy | TC-ONVIF-MEDIA-005 Mock 契约核对逐个编码配置比对 Profile 和可选分辨率、帧率及码率范围。可选专项观察为读取配置与 Profile 及实际帧匹配，选项未超出编码器能力 |
| ONVIF-MEDIA-006 编码参数写入 | 设备 · 3 | 已实现且已验证 · SharedCamera.bitrate、DeviceMedia.settings、Video.Block | 编码配置适配器 · 可写项为码率上限 64 至 2048 kbps | Onvif-Proxy 0.1.4 / 编码器和 SDK | TC-ONVIF-MEDIA-006 Mock 契约核对主流码率写后回读，拒绝越界值和忙时更改，重新绑定后主辅配置独立保留。可选专项观察为写后回读、重启验证，再独立解码。无效输入不干扰已有流 |
| ONVIF-MEDIA-007 Media2 配置枚举 | 设备 · 2 | 已实现且已验证 · OnvifMedia.profile、GetProfiles | Media2 适配器 · 支持 All、VideoSource、VideoEncoder 和 PTZ | Onvif-Proxy 0.1.4 / Onvif-Proxy | TC-ONVIF-MEDIA-007 Mock 契约核对Media2 联合过滤 Token 和 Type，排除无关来源，旧 Media1 列表保持可读。可选专项观察为按 Type 和 Token 过滤，Media1 旧客户端继续可用 |
| ONVIF-MEDIA-008 Media2 视频选流 | 设备 · 2 | 已实现且已验证 · OnvifMedia.dispatch、SharedCamera.stream | Media2 适配器 · 单播 RTSP 选流，未进行媒体解码 | Onvif-Proxy 0.1.4 / SDK 与 H.265 解码器 | TC-ONVIF-MEDIA-008 Mock 契约核对Media2 返回的 C2 地址对应 H.265 内存源与编码配置，错误协议被拒。可选专项观察为用 Protocol 和 ProfileToken 取得 Uri，实解 H.265，错误协议拒绝 |
| ONVIF-MEDIA-009 设备快照 | 设备 · 2 | 已实现且已验证 · OnvifMedia.snapshot、SharedCamera.jpeg | 快照出口 · 30 秒一次性授权，使用二进制替身 | Onvif-Proxy 0.1.4 / 帧缓存及 HTTP 服务 | TC-ONVIF-MEDIA-009 Mock 契约核对一次性快照地址提供指定来源的 Mock JPEG 字节和采集 UTC，重用与错误令牌均拒绝。可选专项观察为取 JPEG 并解码确认通道和采集时间，错误 token 无图像 |
| ONVIF-MEDIA-010 成像选项与查询 | 设备 · 3 | 已实现且已验证 · OnvifMedia.image、SharedCamera.image | 成像配置 · 亮度、对比度、饱和度三个整数项 | Onvif-Proxy 0.1.4 / Onvif-Proxy | TC-ONVIF-MEDIA-010 Mock 契约核对按源核对亮度、对比度和饱和度的当前值及上下限，未知来源拒绝。可选专项观察为按视频源读取当前值和有效范围，未知源拒绝 |
| ONVIF-MEDIA-011 成像参数调整 | 设备 · 3 | 已实现且已验证 · SharedCamera.image、Video.Picture、Video.Block | 成像配置和滤镜 · 取值 0 至 100，FFmpeg 画面联动未作视觉检测 | Onvif-Proxy 0.1.4 / SDK 和媒体引擎 | TC-ONVIF-MEDIA-011 Mock 契约核对亮度写后读回，越界值不生效，未指定的对比度和饱和度保持。可选专项观察为写后读回，超界值不生效，启用画面联动时核对同素材亮度变化 |
| ONVIF-MEDIA-013 设备源读者隔离 | 设备 · 2 | 已实现且已验证 · RtspServer.Client 和 Stream | 设备 RTSP 出口 · 内存 SOAP、媒体配置和帧计划 | 沿用现有入口 / 两个独立读者 | TC-ONVIF-MEDIA-013 Mock 契约核对直连主流的两个内存读者独立推进，释放一个不影响另一个，重复关闭幂等。可选专项观察为直接连接源，停一个读者时另一路可解，最后关闭只释放本次资源 |

## T-ONVIF-REPLAY

**主阶段 2 · P1 · [录像与回放服务](../protocols/onvif/recording-and-replay.md)** · 依赖 [T-ONVIF-MEDIA](#t-onvif-media)、[T-MEDIA-ARCHIVE](#t-media-archive)

将 Search 和 Replay 映射到同一通道索引，区分整段和按 UTC 定位，阶段 3 再接实际录像任务。

检索与独立 PLAY 窗口命中正确片段，两个读者进度隔离。双协议另验。

| 范围 | 归属 · 阶段 | 状态与实现 | 负责模块与改动 | 依赖或复用点 | 独立验收 |
| --- | --- | --- | --- | --- | --- |
| ONVIF-REPLAY-001 录像服务发现 | 设备 · 2 | 已实现且已验证 · OnvifOptions.resolve 和 SDK Config | 录像能力适配器 · 模拟录像提供方与内存回放游标 | 按 OnvifServer.Config 动态启用 / 授权归档源 | TC-ONVIF-REPLAY-001 Mock 契约核对未启用、固定回放、带时段回放三种目录逐级增开服务，逐一读取能力。可选专项观察为未配置时不声明，配置固定 URI 后仅 Recording 和 Replay，再加区间才有 Search |
| ONVIF-REPLAY-002 录像列表与配置 | 设备 · 2 | 已实现且已验证 · SDK OnvifReplay | 录像目录适配器 · 模拟录像提供方与内存回放游标 | SDK 固定 lab-replay / 配对或支持录像的 SDK | TC-ONVIF-REPLAY-002 Mock 契约核对三条设备归档逐项回查来源和轨道，未知记录被拒。可选专项观察为核对返回 token 和来源，按 token 回查同一配置，不存在的记录拒绝 |
| ONVIF-REPLAY-003 录像覆盖信息 | 设备 · 2 | 已实现且已验证 · DeviceMedia.rtspClip 与 SDK OnvifRecordingSearch | 录像目录适配器 · 模拟录像提供方与内存回放游标 | OnvifRecordingSearch.dispatch / 片段索引 | TC-ONVIF-REPLAY-003 Mock 契约核对相邻片段合并后的最早、最晚 UTC 与视频轨道一致，未封存记录不可见。可选专项观察为按记录读回轨道和最早、最晚时间，与已封存文件比对，暂存文件不可见 |
| ONVIF-REPLAY-004 开始检索 | 设备 · 2 | 已实现且已验证 · SDK OnvifRecordingSearch | 检索适配器 · 仅支持全量和 token 过滤 | RecordingClient.search 与 OnvifRecordingSearch / 已封存索引 | TC-ONVIF-REPLAY-004 Mock 契约核对有效范围返回独立搜索令牌，非法范围或租期不占用 32 个搜索名额。可选专项观察为合法 Scope 和 KeepAliveTime 获独立 SearchToken，错误参数不占用搜索会话 |
| ONVIF-REPLAY-005 结果分页与时间过滤 | 设备 · 2 | 已实现且已验证 · OnvifRecordingSearch、SharedRecordings | 检索适配器 · 服务按源和录像过滤，UTC 相交由客户端计算 | Onvif-Proxy 0.1.4 / 多段归档及上游扩展 | TC-ONVIF-REPLAY-005 Mock 契约核对按源分页后以半开 UTC 区间比对空洞、相邻边界和跨段结果，完成页无重复。可选专项观察为分页完成后对照半开区间交集，空洞与相邻边界无命中，无重项或遗漏 |
| ONVIF-REPLAY-006 结束检索和到期回收 | 设备 · 2 | 已实现且已验证 · SDK OnvifRecordingSearch | 检索会话 · 模拟录像提供方与内存回放游标 | RecordingClient.SearchSession.close 与 OnvifRecordingSearch / 独立 SOAP 客户端 | TC-ONVIF-REPLAY-006 Mock 契约核对搜索完成与中断均可回收，已结束和过期令牌失效，其他查询继续可读。可选专项观察为完成及中断后 EndSearch 释放，过期 token 被拒，其他查询仍可读 |
| ONVIF-REPLAY-007 映射回放地址 | 设备 · 2 | 已实现且已验证 · OnvifOptions.resolve 与 SDK OnvifReplay | 录像地址解析器 · 模拟录像提供方与内存回放游标 | RecordingClient.replayUri 与 OnvifReplay / 同主机 RTSP 出口 | TC-ONVIF-REPLAY-007 Mock 契约核对指定令牌解析到对应封存轨道地址，未完成录像和错误协议均不回退直播。可选专项观察为仅命中令牌返回对应归档的地址，未完成或无匹配时不打开直播 |
| ONVIF-REPLAY-008 整段归档解码 | 设备 · 2 | 已实现且已验证 · DeviceMedia.rtspClip 和 RtspServer | 有限归档发布者 · 模拟录像提供方与内存回放游标 | SDK 负责地址发现 / RTSP 服务和独立解码器 | TC-ONVIF-REPLAY-008 Mock 契约核对沿归档地址检查 2400 个内存帧索引的 UTC 与红蓝素材切换，EOF 只回调一次并释放引用。可选专项观察为从实际 URI 解至 EOF，逐帧校验颜色或摘要，读者与发布进程释放 |
| ONVIF-REPLAY-009 指定 UTC 窗口回放与定位 | 设备 · 2 | 已实现且已验证 · OnvifReplay、ReplayRequest、Stream | 回放会话与媒体出口 · 支持正向连续片段，使用模拟帧时钟 | Onvif-Proxy 0.1.4 / 具备定时回放的 RTSP 双端 | TC-ONVIF-REPLAY-009 Mock 契约核对clock 范围及倍速回执正确，Immediate 重定位后从新 UTC 取帧，空洞被拒。可选专项观察为独立核对 Range、响应与解码帧内 UTC，重新定位后旧帧不出现 |
| ONVIF-REPLAY-010 设备录像任务查询 | 设备 · 3 | 已实现且已验证 · OnvifBinding 受管目录与 SDK OnvifRecordingJob | 录像任务适配器 · 实际部署按录像模式配置认证和存储 | OnvifRecordingJob 与 RecordingClient.jobs / 凭据与独立目录 | TC-ONVIF-REPLAY-010 Mock 契约核对录像任务与记录令牌分离，列表及配置关联一致，混用令牌被拒。可选专项观察为列出已配置任务并回查配置，任务和记录令牌分离且正确关联 |
| ONVIF-REPLAY-011 设备录像控制及回读 | 设备 · 3 | 已实现且已验证 · OnvifRecordingJob、SharedRecordings、Archive | 录像任务适配器 · 需鉴权，验证作业契约和索引，不写实片 | Onvif-Proxy 0.1.4 / FFmpeg、FFprobe 和独立目录 | TC-ONVIF-REPLAY-011 Mock 契约核对只读模式拒绝启录，Mock 写入器故障和录制中均隐藏暂存项，转 Idle 封存后可查。可选专项观察为Active 后确认有数据，Idle 后核对封存、可检索及可解码，失败不暴露半文件 |
| ONVIF-REPLAY-012 同一通道双协议共用录像库 | 设备 · 2 | 已实现且已验证 · RecordingProvider、DeviceMedia.continuous、Archive | 统一录像索引 · 启用 recordings，共用设备本地封片索引 | Onvif-Proxy 0.1.4 / Onvif-Proxy 与录像引擎 | TC-ONVIF-REPLAY-012 Mock 契约核对国标与 ONVIF 游标在相同 UTC 定位同帧，空洞一致，关闭一个读者保留另一路引用。可选专项观察为两协议取同一 UTC 秒对应相同画面标记，空洞一致，停止一路不删另一路在读文件 |

## T-GB-CONFIG

**主阶段 3 · P1 · [配置与远控](../protocols/gb28181/device-control.md)** · 依赖 [T-GB-QUERY](#t-gb-query)

只读 BasicParam 可先行，写入和重启检查文件快照，布撤防、复位与录像控制分别接通。

参数重启后可读，越界保持旧值，手动和计划录像能查到新片。

| 范围 | 归属 · 阶段 | 状态与实现 | 负责模块与改动 | 依赖或复用点 | 独立验收 |
| --- | --- | --- | --- | --- | --- |
| GB-CONFIG-001 设备配置查询 | 设备 · 1 | 已实现且已验证 · GbCommands.query | 配置读取 · 按设备映射范围核对命令与回读 | DeviceConfigDownloadResponse / 设备配置 | TC-GB-CONFIG-001 Mock 契约核对读取 BasicParam 名称和注册心跳参数，拒绝未知配置类别。可选专项观察为BasicParam 与运行版本对应 |
| GB-CONFIG-002 基础参数修改 | 设备 · 3 | 已实现且已验证 · GbCommands.control、VirtualDevice.configure | 配置写入 · 按设备映射范围核对命令与回读 | DeviceConfigControlMessageHandler / 配置存储 | TC-GB-CONFIG-002 Mock 契约核对配置整组校验，非法租期不改名，模拟重启后从保存快照回读。可选专项观察为改名写后读回，重启保留，非法值整组拒绝 |
| GB-CONFIG-003 远程重启 | 设备 · 3 | 已实现且已验证 · GbService.message、VirtualDevice.Boot.reboot | 设备生命周期 · 按设备映射范围核对命令与回读 | DeviceControlTeleBoot / SIP 上级 | TC-GB-CONFIG-003 Mock 契约核对TeleBoot 在应答后调用重启端口，原事务及同 SN 重放均只重启一次。可选专项观察为重复控制只增一代，重注册后身份一致 |
| GB-CONFIG-004 布防 | 设备 · 3 | 已实现且已验证 · GbCommands.control、VirtualDevice.Boot.change | 布防控制 · 按设备映射范围核对命令与回读 | DeviceControlGuard / 事件引擎 | TC-GB-CONFIG-004 Mock 契约核对目标布防后状态可查，运动侦测经主动报警端口发出。可选专项观察为结果成功后状态可读，注入事件可达 |
| GB-CONFIG-005 撤防 | 设备 · 3 | 已实现且已验证 · GbCommands.control、VirtualDevice.Boot.change | 布防控制 · 按设备映射范围核对命令与回读 | DeviceControlGuard / 事件引擎 | TC-GB-CONFIG-005 Mock 契约核对撤防只影响指定通道，抑制后续主动报警，拒绝无效命令。可选专项观察为撤防后指定布防类事件被抑制 |
| GB-CONFIG-006 报警复位 | 设备 · 3 | 已实现且已验证 · GbCommands.control、GbEvents | 告警控制 · 仅支持已映射的报警类型 | DeviceControlAlarm / 事件引擎 | TC-GB-CONFIG-006 Mock 契约核对按通道、方式及类型复位锁存，其他报警保留，未知组合被拒绝。可选专项观察为仅匹配方式和类型的锁存被清除 |
| GB-CONFIG-007 启动手动录像 | 设备 · 3 | 已实现且已验证 · GbCommands.control、Archive.start | 录像控制 · 按设备映射范围核对命令与回读 | DeviceControlRecordCmd / 录像引擎 | TC-GB-CONFIG-007 Mock 契约核对手录指令仅打开一次模拟写入端口，重复投递不建新段，拒绝子码流。可选专项观察为响应后写入量递增，重复请求不重复建段 |
| GB-CONFIG-008 停止手动录像 | 设备 · 3 | 已实现且已验证 · GbCommands.control、Archive.cancel | 录像控制 · 按设备映射范围核对命令与回读 | DeviceControlRecordCmd / 录像引擎 | TC-GB-CONFIG-008 Mock 契约核对停录后读取模拟封口片段起止时间，按通道和录像类型隔离。可选专项观察为封口后检索到本段并解码末帧 |
| GB-CONFIG-009 强制关键帧 | 设备 · 3 | 已实现且已验证 · DeviceMedia.keyframe、Stream.control / video | 关键帧调度 · 限当前直播的随机访问点 | DeviceControlMessageHandler 匹配 IFameCmd / Sip-Proxy 和编码器 | TC-GB-CONFIG-009 Mock 契约核对标准和兼容拼写分别到达关键帧端口，非 SDK 档兼容拼写及离线请求被拒绝。可选专项观察为标准指令与兼容指令分别取到新关键帧 |
| GB-CONFIG-010 录像计划 | 设备 · 3 | 已实现且已验证 · GbPlan、VirtualDevice.Boot.change、Archive.schedule | 计划管理 · 按设备映射范围核对命令与回读 | VideoRecordPlanConfig / 录像引擎 | TC-GB-CONFIG-010 Mock 契约核对跨午夜录像计划下发 UTC 时段，校验拒绝与调度回滚，恢复后滚动到下周并可取消。可选专项观察为跨日计划定时开停并生成两侧正确时间索引 |

## T-GB-PTZ

**主阶段 3 · P1 · [云台、镜头和预置位](../protocols/gb28181/ptz.md)** · 依赖 [T-GB-CATALOG](#t-gb-catalog)

解析镜头与控制字节；按单调时钟推进姿态；实现预置、巡航、扫描与超时停止。

停止后姿态稳定，重复相对命令不重复移动。

| 范围 | 归属 · 阶段 | 状态与实现 | 负责模块与改动 | 依赖或复用点 | 独立验收 |
| --- | --- | --- | --- | --- | --- |
| GB-PTZ-001 基础方向 | 设备 · 3 | 已实现且已验证 · GbPtz.decode、CameraHead.tick、V2 LoopbackDeviceProtocolGateway、设备地址与通道编码校验 | 云台状态 · 内存云台、镜头和预置配置 | PTZInstructionFormat / 通道模型 | TC-GB-PTZ-001 Mock 契约核对四方向真实指令驱动云台至限位，另一轴和其他通道不动，坏校验被拒绝。可选专项观察为四方向分别改变目标轴并受限位保护 |
| GB-PTZ-002 组合方向 | 设备 · 3 | 已实现且已验证 · GbPtz.decode、CameraHead.tick | 云台状态 · 内存云台、镜头和预置配置 | PTZInstructionBuilder / 通道模型 | TC-GB-PTZ-002 Mock 契约核对斜向向量按不同速度移动两轴，左右和上下冲突均拒绝。可选专项观察为斜向同时改变两轴，反向冲突拒绝 |
| GB-PTZ-003 变倍 | 设备 · 3 | 已实现且已验证 · GbPtz.decode、CameraHead.tick | 云台状态 · 内存云台、镜头和预置配置 | PTZInstructionFormat / 通道模型 | TC-GB-PTZ-003 Mock 契约核对变倍按高四位速度单调放大和缩小，双向限位及冲突命令均生效。可选专项观察为放大缩小单调且不越界 |
| GB-PTZ-004 聚焦 | 设备 · 3 | 已实现且已验证 · GbPtz.decode、CameraHead.tick | 镜头状态 · 内存云台、镜头和预置配置 | PTZInstructionFormat / 通道模型 | TC-GB-PTZ-004 Mock 契约核对聚焦正反向改变焦点，FI 停止后保持，拒绝双向冲突。可选专项观察为方向反转后焦点反向，40 停止 |
| GB-PTZ-005 光圈 | 设备 · 3 | 已实现且已验证 · GbPtz.decode、CameraHead.tick | 镜头状态 · 内存云台、镜头和预置配置 | PTZInstructionFormat / 通道模型 | TC-GB-PTZ-005 Mock 契约核对光圈开合改变镜头读数且不影响方位与焦点，拒绝冲突位。可选专项观察为开合改变目标字段且不改变方位 |
| GB-PTZ-006 停止 | 设备 · 3 | 已实现且已验证 · GbPtz.decode、CameraHead.stop | 云台状态 · 内存云台、镜头和预置配置 | DeviceControlPtz / 通道模型 | TC-GB-PTZ-006 Mock 契约核对00 停 PTZ 保留 FI，40 停 FI 保留 PTZ，跨看门狗期限姿态稳定。可选专项观察为停后两次读数相同，旧定时器无效 |
| GB-PTZ-007 设置预置位 | 设备 · 3 | 已实现且已验证 · GbPtz.decode、CameraHead.command | 预置位 · 内存云台、镜头和预置配置 | PTZInstructionBuilder / 配置存储 | TC-GB-PTZ-007 Mock 契约核对同编号覆盖保留令牌，重复设置不重复保存，重建机头后预置位仍可读。可选专项观察为同编号再次设置只更新一次 |
| GB-PTZ-008 预置位查询 | 设备 · 3 | 已实现且已验证 · GbPtz.read | 预置位 · 内存云台、镜头和预置配置 | PresetQueryResponse / 独立 SIP 上级 | TC-GB-PTZ-008 Mock 契约核对分通道核对预置位编号、名称和列表数量，其他通道无该项。可选专项观察为编号和名称与保存结果一致，空通道也返回 SumNum 和带 Num 的 PresetList |
| GB-PTZ-009 调用预置位 | 设备 · 3 | 已实现且已验证 · GbPtz.decode、CameraHead.go | 预置位 · 内存云台、镜头和预置配置 | PTZInstructionBuilder / 配置存储 | TC-GB-PTZ-009 Mock 契约核对偏离后调用预置位，读回保存的水平角、垂直角与倍率。可选专项观察为离开后调用回到保存位置和倍率 |
| GB-PTZ-010 删除预置位 | 设备 · 3 | 已实现且已验证 · GbPtz.decode、CameraHead.command | 预置位 · 内存云台、镜头和预置配置 | PTZInstructionBuilder / 配置存储 | TC-GB-PTZ-010 Mock 契约核对拒绝删除巡航引用点，解除引用后可删除，再调用被拒且不移动。可选专项观察为删除后列表无此项，再调用不移动 |
| GB-PTZ-011 巡航 | 设备 · 3 | 已实现且已验证 · GbPtz.decode、CameraHead.tick | 巡航调度 · 内存云台、镜头和预置配置 | PTZInstructionFormat / 预置位 | TC-GB-PTZ-011 Mock 契约核对双点巡航按序驻留并到达，停止后不再切点，拒绝未知组。可选专项观察为按序访问两点，驻留可量测，停止无后续动作 |
| GB-PTZ-012 自动扫描 | 设备 · 3 | 已实现且已验证 · GbPtz.decode、CameraHead.tick | 扫描调度 · 内存云台、镜头和预置配置 | PTZInstructionFormat / 云台模型 | TC-GB-PTZ-012 Mock 契约核对缺扫描边界时拒绝启动，设定后两端换向并可停止。可选专项观察为到左右边界换向且停止生效 |
| GB-PTZ-013 辅助开关 | 设备 · 3 | 已实现且已验证 · GbPtz.decode、CameraHead.command | 辅助控制 · 内存云台、镜头和预置配置 | PTZInstructionFormat / 通道模型 | TC-GB-PTZ-013 Mock 契约核对重复辅助开关指令幂等，关闭可读，编号零被拒绝。可选专项观察为指定开关正确变化，重复包不重复步进 |
| GB-PTZ-014 巡航信息 | 设备 · 3 | 已实现且已验证 · GbPtz.read | 巡航调度 · 内存云台、镜头和预置配置 | CruiseTrackResponse / 独立对端 | TC-GB-PTZ-014 Mock 契约核对巡航总表与明细组名、点序、驻留和速度一致，其他通道不泄露。可选专项观察为列表与轨迹明细点序一致，查询速度为 1 至 15 |
| GB-PTZ-015 精准位置 | 设备 · 3 | 已实现且已验证 · GbPtz.position | 云台状态 · 内存云台、镜头和预置配置 | PTZPositionResponse / 独立 SIP 上级 | TC-GB-PTZ-015 Mock 契约核对运动中精确位置按角度和倍率读回，停止后三个轴保持稳定。可选专项观察为运动中变化，停止后稳定 |

## T-ONVIF-PTZ

**主阶段 3 · P1 · [云台与预置位](../protocols/onvif/ptz.md)** · 依赖 [T-ONVIF-DEVICE](#t-onvif-device)

复用 SDK 云台、坐标转换和预置位，接通状态接口后再验跨协议停止。

单协议可移动、停止、读回，另一相机不变。共享姿态另验。

| 范围 | 归属 · 阶段 | 状态与实现 | 负责模块与改动 | 依赖或复用点 | 独立验收 |
| --- | --- | --- | --- | --- | --- |
| ONVIF-PTZ-001 云台状态 | 设备 · 3 | 已实现且已验证 · OnvifServer 加载 SDK 的 PTZ 服务 | 云台状态端口 · 扩展 SDK 与共享云台状态 | PtzClient.status 与 OnvifPtz / 独立 SOAP 客户端 | TC-ONVIF-PTZ-001 Mock 契约核对main 操作后从 sub 读回同一静止姿态，另一通道不变，未知 Profile 被拒。可选专项观察为main 操作后用 sub 读回对应位置，停止后为 IDLE |
| ONVIF-PTZ-002 绝对移动 | 设备 · 3 | 已实现且已验证 · SDK OnvifPtz.move | 云台状态端口 · 扩展 SDK 与共享云台状态 | PtzClient.absoluteMove / 独立 SOAP 客户端 | TC-ONVIF-PTZ-002 Mock 契约核对三轴绝对位移落在目标值，非法坐标被拒且不改变姿态。可选专项观察为移至指定 Position 后读取三轴值，误差各小于 0.02 |
| ONVIF-PTZ-003 相对移动 | 设备 · 3 | 已实现且已验证 · SDK OnvifPtz.move | 云台状态端口 · 扩展 SDK 与共享云台状态 | PtzClient.relativeMove / 独立 SOAP 客户端 | TC-ONVIF-PTZ-003 Mock 契约核对sub 相对移动后 main 回读三轴累加值。可选专项观察为sub 发送 Translation，main 读值等于原值与位移之和，测试点不触边 |
| ONVIF-PTZ-004 连续移动 | 设备 · 3 | 已实现且已验证 · SDK OnvifPtz.continuous | 云台状态端口 · 扩展 SDK 与共享云台状态 | PtzClient.continuousMove / 独立 SOAP 客户端 | TC-ONVIF-PTZ-004 Mock 契约核对两秒连续移动在模拟时钟推进后显示 MOVING 和对应轴位移。可选专项观察为给定正向速度和 2 秒超时，观察 MOVING 和位移增长 |
| ONVIF-PTZ-005 云台停止 | 设备 · 3 | 已实现且已验证 · SDK OnvifPtz.stop | 云台状态端口 · 扩展 SDK 与共享云台状态 | PtzClient.stop / 独立 SOAP 客户端 | TC-ONVIF-PTZ-005 Mock 契约核对双轴 Stop 后立即静止，推进 120 毫秒读回无漂移。可选专项观察为双标志为真，停止后两次采样相隔 120 ms 无持续漂移 |
| ONVIF-PTZ-006 设置预置点 | 设备 · 3 | 已实现且已验证 · SDK OnvifPtz.setPreset | 预置点映射 · 扩展 SDK 与共享云台状态 | PtzClient.setPreset / 独立 SOAP 客户端 | TC-ONVIF-PTZ-006 Mock 契约核对静止时新建预置点，另一 Profile 通过返回的令牌查到该点。可选专项观察为静止时省略 token 新建，返回标识可被另一 profile 查到 |
| ONVIF-PTZ-007 查询预置点 | 设备 · 3 | 已实现且已验证 · SDK OnvifPtz.presets | 预置点映射 · 扩展 SDK 与共享云台状态 | PtzClient.presets / 独立 SOAP 客户端 | TC-ONVIF-PTZ-007 Mock 契约核对特殊字符名称按原文回读，更新预置点时令牌保持不变。可选专项观察为写入后从 sub 核对 token 和带特殊字符的名称 |
| ONVIF-PTZ-008 调用预置点 | 设备 · 3 | 已实现且已验证 · SDK OnvifPtz.gotoPreset | 预置点映射 · 扩展 SDK 与共享云台状态 | PtzClient.gotoPreset / 独立 SOAP 客户端 | TC-ONVIF-PTZ-008 Mock 契约核对离开后可恢复预置点三轴位置，删除后原令牌不能跳转。可选专项观察为离开预置位置再调用，读回预期水平位置，删除后调用被拒 |
| ONVIF-PTZ-009 删除预置点 | 设备 · 3 | 已实现且已验证 · SDK OnvifPtz.removePreset | 预置点映射 · 扩展 SDK 与共享云台状态 | PtzClient.removePreset / 独立 SOAP 客户端 | TC-ONVIF-PTZ-009 Mock 契约核对删除后列表为空，错误调用不改变位置，复用编号时旧令牌失效。可选专项观察为读回列表不含原 token，错误调用不改变姿态 |
| ONVIF-PTZ-010 节点与配置查询 | 设备 · 3 | 已实现且已验证 · SDK OnvifPtz | 云台能力目录 · 扩展 SDK 与共享云台状态 | OnvifPtz.dispatch / 独立 SOAP 客户端 | TC-ONVIF-PTZ-010 Mock 契约核对两组 PTZ 配置均关联有效节点，核对超时及坐标范围并拒绝错误令牌。可选专项观察为令牌、配置、节点一致，核对超时和坐标范围，错误令牌失败 |
| ONVIF-PTZ-011 缺轴、超时保护与运动中写入 | 设备 · 3 | 已实现且已验证 · OnvifPtz、CameraHead | 云台状态端口 · 独立计时，按模拟时钟验收 | Onvif-Proxy 0.1.4 / Onvif-Proxy | TC-ONVIF-PTZ-011 Mock 契约核对省略轴继续移动，单轴超时独立停止，显式零停止，运动中保存预置点被拒。可选专项观察为省略轴保留运动，显式零停止，移动中写预置失败，超时自动停 |
| ONVIF-PTZ-012 双协议共享姿态及预置点 | 设备 · 3 | 已实现且已验证 · PtzPort、SharedControls、CameraHead | 设备云台及持久化 · GB 端使用已解析命令对象 | Onvif-Proxy 0.1.4 / 双协议适配器 | TC-ONVIF-PTZ-012 Mock 契约核对模拟国标解码后的移动命令由 SOAP 读回并停止，重建机头后保留数字预置点和令牌映射。可选专项观察为国标移动后 SOAP 读回同一位置，切换协议停住，重启后预置点仍存在 |

## T-GB-EVENT

**主阶段 3 · P1 · [事件与订阅](../protocols/gb28181/subscription-and-events.md)** · 依赖 [T-GB-CATALOG](#t-gb-catalog)

对话化订阅表、续订和退订；接入目录、告警与定位边沿；加慢订阅隔离。

独立端核对首报、去重、恢复、到期及停机无残留。

| 范围 | 归属 · 阶段 | 状态与实现 | 负责模块与改动 | 依赖或复用点 | 独立验收 |
| --- | --- | --- | --- | --- | --- |
| GB-EVENT-001 目录订阅 | 设备 · 3 | 已实现且已验证 · GbEvents.subscribe、GbEvents.catalog | 订阅管理 · 模拟订阅者、事件分发与定时器 | SubscribeCatalogQueryMessageHandler / SIP 上级 | TC-GB-EVENT-001 Mock 契约核对目录首包只报异常，状态不变无新增，单次多页通知仅末页终止。可选专项观察为首次通知异常目录，后续只发差量 |
| GB-EVENT-002 报警订阅 | 设备 · 3 | 已实现且已验证 · GbBindings、GbEvents.subscribe / alarm | 订阅管理 · 模拟订阅者、事件分发与定时器 | SubscribeAlarmQueryMessageHandler / 事件引擎 | TC-GB-EVENT-002 Mock 契约核对两个上级按方式、类型、优先级、通道和半开时间窗独立筛选告警。可选专项观察为两个上级不同筛选，各自只收符合条件事件 |
| GB-EVENT-003 移动订阅 | 设备 · 3 | 已实现且已验证 · GbEvents.reportPosition | 订阅管理 · 模拟订阅者、事件分发与定时器 | SubscribeMobilePositionQueryMessageHandler / 轨迹引擎 | TC-GB-EVENT-003 Mock 契约核对移动位置双周期分别触发，取消短周期后长周期仍按原时刻通知。可选专项观察为按各自周期发送，取消一方不影响另一方 |
| GB-EVENT-004 续订 | 设备 · 3 | 已实现且已验证 · GbEvents.subscribe | 订阅管理 · 模拟订阅者、事件分发与定时器 | SubscribeRegistry 仅按设备键 / SIP 上级 | TC-GB-EVENT-004 Mock 契约核对同对话新 CSeq 延长租期，拒绝旧序号，重放不改变到期时刻。可选专项观察为新 CSeq 续期，同包重放不重复延长 |
| GB-EVENT-005 退订 | 设备 · 3 | 已实现且已验证 · GbEvents.subscribe、GbEngine.notify | 订阅管理 · 模拟订阅者、事件分发与定时器 | unsubscribe 属于订阅方 / SIP 上级 | TC-GB-EVENT-005 Mock 契约核对退订发送最后一条通知，旧对话续订返回 481，后续无周期事件。可选专项观察为最后通知后静默，旧续订不能复活 |
| GB-EVENT-006 自然到期 | 设备 · 3 | 已实现且已验证 · GbEvents.tick | 订阅管理 · 模拟订阅者、事件分发与定时器 | 需对话支持 / SIP 上级 | TC-GB-EVENT-006 Mock 契约核对到期边界拒绝续订，终止通知只发一次，后续报警不命中过期租约。可选专项观察为超时取消计时，续期与到期互斥 |
| GB-EVENT-007 对话内事件 | 设备 · 3 | 已实现且已验证 · GbEvents.send、GbEngine.notify | 事件适配 · 模拟订阅者、事件分发与定时器 | sendCatalogChangeNotify 用 MESSAGE / Sip-Proxy | TC-GB-EVENT-007 Mock 契约核对NOTIFY 保留对话双标签与 Event 标识，事务重放去重，错标签拒绝，对端 481 释放订阅。可选专项观察为对端实际收到 NOTIFY，误路由拒绝，重发不重复消费 |
| GB-EVENT-008 主动报警 | 设备 · 3 | 已实现且已验证 · GbEvents.alarm、GbEvents.acknowledge | 报警状态 · 模拟订阅者、事件分发与定时器 | DeviceAlarmNotify / 独立 SIP 上级 | TC-GB-EVENT-008 Mock 契约核对主动告警按事件去重，核对级别、方式和采集时刻，业务回执与未确认分别计数。可选专项观察为独立上级核同一事件的重传关联、级别与时间，设备不重复生成事件 |
| GB-EVENT-009 报警恢复 | 设备 · 3 | 已实现且已验证 · GbEvents.changed、VirtualDevice.Boot.change | 事件引擎 · 模拟订阅者、事件分发与定时器 | SDK 只处理报文 / 设备告警开关 | TC-GB-EVENT-009 Mock 契约核对视频丢失解除不虚构恢复报警，锁存期间抑制再报，复位后可再次触发。可选专项观察为按类型恢复，设备报警锁存等待复位 |
| GB-EVENT-010 历史报警查询 | 设备 · 3 | 已实现且已验证 · AlarmHistoryXml、AlarmHistoryRequests、GbAlarmHistory | 报警索引 · 仅双方约定 sip-proxy-1，每绑定每代最近 256 条。旧 Query Alarm 和网关不切换 | Sip-Proxy 1.8.12 可选方言 / Sip-Proxy AlarmHistory 双端约定 | TC-GB-EVENT-010 Mock 契约核对验证告警历史的时间窗、方式过滤、分页、绑定隔离、越界及 256 条保留上限。可选专项观察为取得契约后按时间及方式核对集合 |
| GB-EVENT-011 精准位置变化 | 设备 · 3 | 已实现且已验证 · GbEvents.reportPosition | 订阅管理 · 模拟订阅者、事件分发与定时器 | SubscribePtzPositionQueryMessageHandler / 云台状态 | TC-GB-EVENT-011 Mock 契约核对精准位置订阅报告运动增量，静止去重，到期后继续移动不再通知。可选专项观察为订阅中位置可见，到期不再发送 |

## T-ONVIF-EVENT

**主阶段 3 · P1 · [事件订阅与拉取](../protocols/onvif/events.md)** · 依赖 [T-ONVIF-DEVICE](#t-onvif-device)

复用 PullPoint 订阅，按订阅隔离游标并对接设备告警源。

单协议核对起止、空拉、续退订、到期和回收，双协议事件另验。

| 范围 | 归属 · 阶段 | 状态与实现 | 负责模块与改动 | 依赖或复用点 | 独立验收 |
| --- | --- | --- | --- | --- | --- |
| ONVIF-EVENT-001 创建订阅 | 设备 · 3 | 已实现且已验证 · SDK OnvifEvents | 事件订阅适配器 · 扩展 SDK 拉取订阅和模拟属性源 | EventClient.subscribe / 独立 SOAP 客户端 | TC-ONVIF-EVENT-001 Mock 契约核对创建订阅返回有效 PullPoint 地址和 20 秒租期，能通过该地址拉取。可选专项观察为取得合法 SubscriptionReference 和有效租期，后续对订阅地址实际拉取 |
| ONVIF-EVENT-002 事件拉取与恢复 | 设备 · 3 | 已实现且已验证 · SDK OnvifEvents.pull | 事件订阅适配器 · 扩展 SDK 拉取订阅和模拟属性源 | EventClient.pull / 独立 SOAP 客户端 | TC-ONVIF-EVENT-002 Mock 契约核对兼容模式按序拉到运动开始和结束，消费后空拉不重复。可选专项观察为第一次按序获得 true 与 false，下一次无新事件返回空列表 |
| ONVIF-EVENT-003 续订 | 设备 · 3 | 已实现且已验证 · SDK OnvifEvents.renew | 订阅租约 · 扩展 SDK 拉取订阅和模拟属性源 | EventClient.renew / 独立 SOAP 客户端 | TC-ONVIF-EVENT-003 Mock 契约核对同一订阅续期后终止时间推进，原地址仍可用。可选专项观察为同一订阅续期后 TerminationTime 推进，地址保持可用 |
| ONVIF-EVENT-004 主动退订 | 设备 · 3 | 已实现且已验证 · SDK OnvifEvents.unsubscribe | 订阅租约 · 扩展 SDK 拉取订阅和模拟属性源 | EventClient.unsubscribe / 独立 SOAP 客户端 | TC-ONVIF-EVENT-004 Mock 契约核对退订释放订阅并使旧地址返回 Fault。可选专项观察为退订后原地址拉取被拒，订阅回收 |
| ONVIF-EVENT-005 自然过期与重新订阅 | 设备 · 3 | 已实现且已验证 · SDK OnvifEvents.active | 订阅租约 · 扩展 SDK 拉取订阅和模拟属性源 | SDK 有到期清理逻辑 / 独立 SOAP 客户端 | TC-ONVIF-EVENT-005 Mock 契约核对订阅自然到期中断长等待，旧地址失效，新建订阅可独立拉取。可选专项观察为不续订至过期，原地址不可用，新建地址可拉取，旧等待者退出 |
| ONVIF-EVENT-006 事件主题查询与过滤 | 设备 · 3 | 已实现且已验证 · EventFilter、OnvifEvents | 事件主题表 · ConcreteSet 和来源相等过滤子集 | Onvif-Proxy 0.1.4 / Onvif-Proxy | TC-ONVIF-EVENT-006 Mock 契约核对四个公布主题支持按源及并集订阅，排除不匹配事件，非法过滤器不占名额。可选专项观察为公布主题能被订阅，只收匹配来源，未知主题不建立订阅 |
| ONVIF-EVENT-007 订阅状态同步 | 设备 · 3 | 已实现且已验证 · EventSource、SharedControls | 属性快照 · 以设备当前属性快照为准 | Onvif-Proxy 0.1.4 / Onvif-Proxy | TC-ONVIF-EVENT-007 Mock 契约核对运动激活与恢复后分别同步，收到真实属性值为真及假的 Initialized 消息。可选专项观察为运动进行中同步返回 Initialized=true，结束后重同步为 false |
| ONVIF-EVENT-008 动态告警和跨协议关联 | 设备 · 3 | 已实现且已验证 · SharedControls、GbEvents、EventClient | 事件总线适配器 · 检查模拟来源和 UTC，不接平台 | Onvif-Proxy 0.1.4 / Onvif-Proxy 与国标适配器 | TC-ONVIF-EVENT-008 Mock 契约核对D7 激活与恢复共享告警标识，领域来源、UTC 与序号匹配，重复动作及 D8 无额外消息。可选专项观察为只触发 D7 并恢复，独立客户端按序拉取，两协议核对源和 UTC，D8 不串 |
| ONVIF-EVENT-009 拉取背压与订阅隔离 | 设备 · 3 | 已实现且已验证 · OnvifEvents、ExtendedStartup.contribute | 事件队列与计量 · 每批上限 16，溢出后可请求重新同步 | Onvif-Proxy 0.1.4 / 独立并发消费者 | TC-ONVIF-EVENT-009 Mock 契约核对上限 17 时分 16 和 2 条有序返回，溢出可观测并可同步，取消长拉取不阻塞其他订阅。可选专项观察为请求大于可提供条数时按规范分批返回，取消一端不阻塞其他操作 |

## T-GB-GPS

**主阶段 3 · P1 · [轨迹上报](../protocols/gb28181/mobile-position.md)** · 依赖 [T-GB-EVENT](#t-gb-event)

保留固定坐标；实现路径插值和时区转换；按绑定控制单点或列表投影。

轨迹方向、采样间隔和订阅期限与上级记录相符。

| 范围 | 归属 · 阶段 | 状态与实现 | 负责模块与改动 | 依赖或复用点 | 独立验收 |
| --- | --- | --- | --- | --- | --- |
| GB-GPS-001 固定位置 | 设备 · 3 | 已实现且已验证 · GbCommands.positions、GbEvents.changed | 位置报告 · 模拟轨迹、时间和位置订阅 | MobilePositionNotify / SIP 上级 | TC-GB-GPS-001 Mock 契约核对固定位置按站点时区上报经纬度，身份正确且不同事务序号独立。可选专项观察为对端核对时间、经纬度、身份及 SN |
| GB-GPS-002 一次位置请求 | 设备 · 3 | 已实现且已验证 · GbCommands.query、GbCommands.positions | 位置查询 · 模拟轨迹、时间和位置订阅 | DeviceMobileQueryMessageClientHandler / 平台确认 | TC-GB-GPS-002 Mock 契约核对一次位置查询按原 SN 返回，零租期应答后无定时任务，未知目标拒绝。可选专项观察为与周期订阅区分，一次请求不永久建租约 |
| GB-GPS-003 轨迹移动 | 设备 · 3 | 已实现且已验证 · Track、GbCommands.positions | 轨迹引擎 · 模拟轨迹、时间和位置订阅 | 单点 DTO / 合成时钟 | TC-GB-GPS-003 Mock 契约核对真实轨迹跨日期变更线按短弧东行再转北，核对速度、方向与静止读数。可选专项观察为轨迹转弯和停止时方向速度正确 |
| GB-GPS-004 位置列表 | 设备 · 3 | 已实现且已验证 · GbCommands.positions、VirtualDevice.Boot.tick | 位置适配 · 镜头方位无值时省略 | MobilePositionNotify 仅顶层坐标 / Sip-Proxy | TC-GB-GPS-004 Mock 契约核对2022 列表独立采样两条通道路线，核对采集时间、坐标及按通道过滤。可选专项观察为两项位置独立采集时间及坐标均可回读 |

## T-MEDIA-AUDIO

**主阶段 3 · P2 · [音频管道](../media/ps-rtp.md)** · 依赖 [T-MEDIA-RTP](#t-media-rtp)、[T-MEDIA-SESSION](#t-media-session)

增加合成音调、采样时钟和双向收发；记录脉冲与画面误差。

两向音频可辨，停止后无残留且音画偏差可复核。

| 范围 | 归属 · 阶段 | 状态与实现 | 负责模块与改动 | 依赖或复用点 | 独立验收 |
| --- | --- | --- | --- | --- | --- |
| MEDIA-AUDIO-001 合成音频 | 设备 · 3 | 已实现且已验证 · Packets.tone / Stream.audio | AudioSource · 合成音调、PCMA 和虚拟时钟 | Packets.tone / 合成音调 | TC-MEDIA-AUDIO-001 Mock 契约核对从 A 律样本测算音调频率、脉冲节律和周期回绕。可选专项观察为独立端解出节律和预期频率 |
| MEDIA-AUDIO-002 双向音轨 | 设备 · 3 | 已实现且已验证 · Stream.audio / Transport.Udp | AudioSession · 合成音调、PCMA 和虚拟时钟 | 需双向管道 / 双端合成源 | TC-MEDIA-AUDIO-002 Mock 契约核对双向 PCMA 各自时钟、解码及乱序丢包统计，单向限制和停止隔离。可选专项观察为两端不同音调互收，任一端停后各自回收 |
| MEDIA-AUDIO-003 音画同步 | 设备 · 3 | 已实现且已验证 · DeviceMedia.firstVideoSlot / audioPhase、Rtcp | AudioClock · 合成音调、PCMA 和虚拟时钟 | 需复用器配合 / 闪屏样本 | TC-MEDIA-AUDIO-003 Mock 契约核对比对视频标记与音频脉冲的虚拟时钟偏差、累计漂移及同一 PS 内 PTS。可选专项观察为对照脉冲和画面，报告偏差与累计漂移 |

## T-GB-TALK

**主阶段 3 · P2 · [广播和对讲](../protocols/gb28181/audio-and-talk.md)** · 依赖 [T-MEDIA-AUDIO](#t-media-audio)、[T-GB-REG](#t-gb-reg)

分别处理广播反向邀请和上级 Talk，按方向协商并管理收发会话。

单向及双向分别收音，拒接、取消、重开均可回收。

| 范围 | 归属 · 阶段 | 状态与实现 | 负责模块与改动 | 依赖或复用点 | 独立验收 |
| --- | --- | --- | --- | --- | --- |
| GB-TALK-001 广播通知 | 设备 · 3 | 已实现且已验证 · GbDialogs.broadcast、GbDialogs.reverse | 语音编排 · 内存 PCMA 采样与会话，限协商方向 | BroadcastNotifyMessageHandler / 语音发送方 | TC-GB-TALK-001 Mock 契约核对广播目标通道反邀指定音源，同 SN 重发不会引起第二次呼叫。可选专项观察为SourceID 和 TargetID 对应，重复不双呼 |
| GB-TALK-002 广播收音 | 设备 · 3 | 已实现且已验证 · GbDialogs.connected、Stream.audio | 广播会话 · 内存 PCMA 采样与会话，限协商方向 | sendInvitePlayCommand / PCMA 发送端 | TC-GB-TALK-002 Mock 契约核对反向广播接收 PCMA，先静音后音调，采样数与峰值可查。可选专项观察为设备收到可识别合成音且静音段正确 |
| GB-TALK-003 双流程对讲 | 设备 · 3 | 已实现且已验证 · GbDialogs.partner、Stream.audio | 语音编排 · 内存 PCMA 采样与会话，限协商方向 | 需组合两个对话 / 双向音频对端 | TC-GB-TALK-003 Mock 契约核对独立上下行呼叫成对退出，核对双向 440 和 880 Hz 采样。可选专项观察为上下行用不同频率均可识别，终止无残留 |
| GB-TALK-004 单向 Talk | 设备 · 3 | 已实现且已验证 · GbOffer、Stream.audio | 直连语音 · 内存 PCMA 采样与会话，限协商方向 | InviteEntity.getInviteTalkBody / 单向 PCMA 测试端 | TC-GB-TALK-004 Mock 契约核对单向 Talk 仅接收 PCMA，无回送音频包。可选专项观察为只接收对端 PCMA 且不反发 |
| GB-TALK-005 双向 Talk | 设备 · 3 | 已实现且已验证 · GbOffer、Stream.audio | 直连语音 · 内存 PCMA 采样与会话，限协商方向 | deviceInviteTalk 仅上级 / 双向音频测试端 | TC-GB-TALK-005 Mock 契约核对双向 Talk 分别统计发送、接收与解码，错误 SSRC 不计入。可选专项观察为两方向分别解码和统计，错源无效 |
| GB-TALK-006 音频 RTP | 设备 · 3 | 已实现且已验证 · Stream.audio、Packets.decode | 音频收发 · 内存 PCMA 采样与会话，限协商方向 | 需媒体实现 / PCMA 编解码器 | TC-GB-TALK-006 Mock 契约核对PCMA 每包 160 个样本，时钟每包推进 160，丢包后继续解码。可选专项观察为每包 160 样本，丢包后时钟恢复 |
| GB-TALK-007 音画同步 | 设备 · 3 | 已实现且已验证 · DeviceMedia、Stream、Packets.ps / senderReport | 媒体时钟 · 内存 PCMA 采样与会话，限协商方向 | 需媒体实现 / 音视频解码端 | TC-GB-TALK-007 Mock 契约核对虚拟时钟对比音频脉冲与视频闪帧、累计漂移和 PS 内 PTS。可选专项观察为合成闪帧和脉冲偏移在约定阈值内 |
| GB-TALK-008 音频释放 | 设备 · 3 | 已实现且已验证 · GbDialogs.remove、Stream.finish | 音频会话 · 内存 PCMA 采样与会话，限协商方向 | ByeRequestProcessorClient / SIP 上级 | TC-GB-TALK-008 Mock 契约核对释放后复用原端口，新会话计数清零，结束后无发送者。可选专项观察为停止后无音频，端口可复用，迟到包不污染新会话 |

## T-CORE-FAULT

**主阶段 4 · P1 · [设备故障开关](../platform/fault-simulation.md)** · 依赖 [T-CORE-API](#t-core-api)

用本机动作模拟设备掉线、通道中断、断流和恢复。协议异常由独立对端或测试夹具产生。

目标恢复后可再点播，D8 对照不受影响，重启不恢复旧故障。

| 范围 | 归属 · 阶段 | 状态与实现 | 负责模块与改动 | 依赖或复用点 | 独立验收 |
| --- | --- | --- | --- | --- | --- |
| CORE-FAULT-001 设备局部异常与恢复 | 设备 · 4 | 已实现且已验证 · VirtualDevice、GbBinding、DeviceMedia.interrupt | 设备和通道动作 · 故障范围限设备开关和受影响的会话 | 测试替身已有 / 隔离设备与对照组 | TC-CORE-FAULT-001 Mock 契约核对F03 心跳、F04 掉电、F12 通道离线及 F14 单会话断流分别命中、恢复，旧流不复活。可选专项观察为F03、F04、F12、F14 分别验证命中、恢复和隔离，其他用例按实际归属另测 |

## T-CORE-LOAD

**主阶段 4 · P2 · [批量启停与稳定性](../acceptance/performance.md)** · 依赖 [T-CORE-API](#t-core-api)

按配置展开设备、限制启动速率与并发，保留现有任务隔离。由外部对端验证实际接入、媒体和资源。

按选定范围核实真实身份和停止回收。大档与原生基准分别记录，不阻塞小批交付。

| 范围 | 归属 · 阶段 | 状态与实现 | 负责模块与改动 | 依赖或复用点 | 独立验收 |
| --- | --- | --- | --- | --- | --- |
| CORE-LOAD-001 批量信令 | 设备 · 4 | 已实现且已验证 · Coordinator、DeviceManager.bulk、GbBinding、PressureRun、LowerPressureSession | Coordinator · Mock 验证状态与隔离。本机 UDP 验证接入、心跳、重连与报警记录，Voglander 事件中心绑定需要直连 TCP | 1.8.12 / 独立上级 | TC-CORE-LOAD-001 Mock 契约核对两次启动同一组六台逻辑设备，按四个国标身份核对在线集合，停机后绑定清零。可选专项观察为按窗比对真实身份，清理后复跑 |
| CORE-LOAD-002 原生 TCP | 测试 · 4 | 已实现但未验证 · loadtest/native-sip | NativeRuns · 本轮不发压，不计设备能力 | 专用制品 / Linux | TC-CORE-LOAD-002 单列制品、档位、连接、心跳与零残留 |
| CORE-LOAD-003 混跑与媒体 | 设备 · 4 | 已实现且已验证 · DeviceManager.bulk、DeviceMedia、Metrics、PressureRun、LoopbackRtspServer | 批量设备与媒体 · 回环混跑与平台验证分开计数。工作站实测国标 10 路点播和 ONVIF 3 路预览，未验证专机混合容量与长稳 | PR4 等 / 专用测试机 | TC-CORE-LOAD-003 Mock 契约核对六台中各四个国标和 ONVIF 绑定，两路并存分别收取六帧，逐路回收。可选专项观察为选定档内各协议实际在线，独立接收端验证媒体并发窗口和回收 |

## 外部观察

保留原编号，只有另行安排[平台联调](../acceptance/voglander-integration.md)时才观察。

| 平台或媒体节点职责 | 对照编号 | 观察结果 |
| --- | --- | --- |
| ONVIF-DEVICE-010 平台网段访问策略 | TC-ONVIF-DEVICE-010 | 受控修改平台策略后对照允许与拒绝，设备参数保持不变 |
| MEDIA-RTSP-004 平台代理回收 | TC-MEDIA-RTSP-004 | 核对代理关闭且源按归属保留 |
| ONVIF-MEDIA-012 平台代理与停播清理 | TC-ONVIF-MEDIA-012 | 从 ZLM 输出解码后仅停本次 stream，代理和读者回收，其他读者继续 |
| ONVIF-REPLAY-013 平台云录像 | TC-ONVIF-REPLAY-013 | 设备录像服务关闭时仍可独立验证平台侧录制，云端结果不计设备录像 |
