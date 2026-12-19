# 设备端开发明细

由 [capabilities.yaml](../capabilities/capabilities.yaml) 生成，修改源后重新生成。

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
| CORE-DOMAIN-001 统一身份 | 设备 · 1 | 已实现且已验证 · Devices.normalize / DeviceManager / VirtualDevice | DeviceManager · 仅设备配置身份，默认 SDK 的 EPR 另计 | 本地映射 / 本地配置 | TC-CORE-DOMAIN-001 重启后 ID 稳定，重复身份拒绝，同名通道不串 |
| CORE-DOMAIN-002 配置文件与恢复 | 设备 · 1 | 已实现且已验证 · Devices、DeviceManager、ManagedSipBundle | 设备配置 · 旧托管引用、原子快照和进程重启，未测断电损坏 | 自有围栏 / 临时目录 | TC-CORE-DOMAIN-002 旧配置可导入，写失败保留旧值，重启不恢复旧会话 |
| CORE-DOMAIN-003 协议共用状态 | 设备 · 3 | 已实现且已验证 · VirtualDevice.Boot、SharedControls、SharedCamera | VirtualDevice · 用 Mock DevicePort 模拟代际切换 | Onvif-Proxy #8 扩展构建 / 双协议对端 | TC-CORE-DOMAIN-003 Mock 契约核对双入口共享姿态和告警，旧代写入被拒。原专项观察项为同机协议交叉读写一致，旧动作不覆盖新动作，单协议退出不影响另一方 |

## T-CORE-API

**主阶段 1 · P0 · [CLI、Web 与共享指标](../platform/management-api.md)** · 依赖 [T-CORE-DOMAIN](#t-core-domain)

CLI 和 Web 复用本机控制入口、配置与指标快照，先支持无界面联调和人工接入，再随设备能力增加动作和指标。

同一实例可跨入口读写，不启动第二台设备，脚本有明确失败与清理结果，页面能定位目标和异常。

| 范围 | 归属 · 阶段 | 状态与实现 | 负责模块与改动 | 依赖或复用点 | 独立验收 |
| --- | --- | --- | --- | --- | --- |
| CORE-API-001 共用本地设备操作 | 设备 · 1 | 已实现但未验证 · SimulatorCli、ControlServer、device.js → DeviceManager | DeviceManager 与本地入口 · 未做 CLI 与浏览器交叉验收 | JDK HttpServer / 同一实例 | TC-CORE-API-001 CLI 启动后页面可读，页面停机后 CLI 可查，重复操作无重复设备或流 |
| CORE-API-002 外部场景与报告 | 测试 · 1 | 已实现但未验证 · scripts/ds-http.py、ds-onvif-http.py | 外部测试工具 · 未强制中断自动化脚本验证首错保留 | 自有脚本 / 独立采集器 | TC-CORE-API-002 脚本能分别记录原失败与退出清理结果，不要求设备导出报告 |
| CORE-API-003 无界面启动与退出 | 设备 · 1 | 已实现但未验证 · SimulatorCli.serve、ControlServer、DeviceManager.shutdown | CLI · 未做完整命令行预检与异常退出专项 | 沿用现有入口 / 独立进程 | TC-CORE-API-003 无浏览器完成预检、启动和清理，旧实例标识不能关闭新实例 |
| CORE-API-004 脚本等待与机器输出 | 设备 · 1 | 已实现但未验证 · SimulatorCli.remote、DeviceManager.snapshot | CLI · 未逐码测试等待条件和诊断输出 | 沿用现有入口 / 独立上级或客户端 | TC-CORE-API-004 就绪、拒绝、超时和未确认可区分，输出与诊断分离，空集合不成功 |
| CORE-API-005 人工接入其他平台 | 设备 · 1 | 已实现但未验证 · device.html、device.js、Devices | 本地 Web 与配置 · 地址和凭据由部署文件提供，页面选别名，未验真实平台 | 沿用现有入口 / 受控测试端 | TC-CORE-API-005 不用 Voglander 接口即可完成接入，校验失败无业务流量，CLI 能复用同一配置 |
| CORE-API-006 接入与异常指标 | 设备 · 1 | 已实现但未验证 · Metrics.sum、GbBinding、OnvifBinding | 共享快照 · 已核缺测和单次汇总，未独立验证租期过期与页面展示 | 沿用现有入口 / 两台设备和两入口 | TC-CORE-API-006 同一采样下注册、心跳、服务就绪和外部访问分开，缺测与过期可辨 |
| CORE-API-007 出流与回收指标 | 设备 · 2 | 已实现但未验证 · Metrics.sum、DeviceMedia、Stream | 共享快照 · 未比对 ACK、发送统计、实收与静默 | 沿用现有入口 / 独立媒体接收器 | TC-CORE-API-007 ACK 前无发送，发送后速率与计数相符，停后速率归零，设备发送和实收独立判定 |
| CORE-API-008 设备动作与指标 | 设备 · 3 | 已实现且已验证 · OnvifBinding.snapshot、ExtendedStartup、DeviceMedia | 设备动作和共享快照 · 管理接口用导出规则，音频方向沿用原实现 | Onvif-Proxy #8 扩展构建 / 命令与订阅对端 | TC-CORE-API-008 Mock 契约核对读回动作状态，订阅计数、溢出和取消相互隔离。原专项观察项为一端操作另一端读回，订阅端核实事件，云台、录制和音频方向按实际状态展示 |
| CORE-API-009 批量进度与异常筛选 | 设备 · 4 | 已实现但未验证 · DeviceManager.bulk、Metrics.sum、device.js | 批次与共享快照 · 尚缺页面筛选、远端未知及跨实例并发取消验收 | 沿用现有入口 / 小批混跑 | TC-CORE-API-009 部分失败可定位，双协议设备总数去重，取消不影响其他实例，未确认单列 |

## T-GB-REG

**主阶段 1 · P0 · [国标接入](../protocols/gb28181/registration.md)** · 依赖 [T-CORE-DOMAIN](#t-core-domain)

拆分上级绑定与租期，保留 UDP 独立事务；添加编码和版本策略；TCP 信令独立开关与路由验证。

独立端记录两台不同挑战、过期、注销和重连，拒错地址。

| 范围 | 归属 · 阶段 | 状态与实现 | 负责模块与改动 | 依赖或复用点 | 独立验收 |
| --- | --- | --- | --- | --- | --- |
| GB-REG-001 UDP 注册 | 设备 · 1 | 已实现但未验证 · GbBinding、GbEngine.manualRegister | 绑定管理 · 新路径需对端核 Contact 及租期 | SipRequestBuilderFactory / SIP 上级 | TC-GB-REG-001 对端确认 D7 Contact 和正租期且仅一条绑定 |
| GB-REG-002 摘要认证 | 设备 · 1 | 已实现但未验证 · GbEngine.authorization | 认证适配 · 需补 407 与拒绝消歧 | SipDigestUtils / SIP 上级 | TC-GB-REG-002 双设备独立挑战及凭据，拒绝后不上线 |
| GB-REG-003 续期 | 设备 · 1 | 已实现但未验证 · GbBinding.maintain、GbEngine.untilRenewalNanos | 租期调度 · 需对端核短租续期与并发保活 | 注册构造器 / SIP 上级 | TC-GB-REG-003 短租前发新事务，心跳不推迟续期 |
| GB-REG-004 心跳 | 设备 · 1 | 已实现但未验证 · GbBinding.pauseHeartbeat、GbEngine.tick | 保活调度 · 需对端核连续应答与超时阈值 | DeviceKeepLiveNotify 可用 / SIP 上级 | TC-GB-REG-004 对端连续匹配至少三次身份和状态 |
| GB-REG-005 主动注销 | 设备 · 1 | 已实现但未验证 · GbBinding.logout、GbEngine.manualUnregister | 绑定管理 · 需对端核带挑战注销及未知状态 | 注册构造器 / SIP 上级 | TC-GB-REG-005 注销挑战后仍为零，对端绑定消失 |
| GB-REG-006 过期离线 | 设备 · 1 | 已实现但未验证 · GbEngine.registered、GbService.withdraw | 状态中心 · 需核过期时旧媒体静默 | 本地计时 / SIP 上级 | TC-GB-REG-006 租期后查询不报在线，旧媒体停止 |
| GB-REG-007 网络恢复重连 | 设备 · 1 | 已实现但未验证 · GbBinding.lost、GbBinding.maintain | 生命周期 · 需核断连重建与注销抢占 | 注册构造器 / SIP 上级 | TC-GB-REG-007 恢复后新注册，注销取消重试 |
| GB-REG-008 重复注册 | 设备 · 1 | 已实现但未验证 · GbBinding.register、Devices.uniqueGb | 绑定管理 · 需对端重放过期事务 | 注册构造器 / SIP 上级 | TC-GB-REG-008 重放旧 CSeq 不生成第二绑定 |
| GB-REG-009 TCP 信令 | 设备 · 1 | 已实现但未验证 · GbTcp、GbEngine.acceptFrame | TCP 传输 · 持久连接单绑定，半包与重连待验 | JAIN NIO / SDK 对端 | TC-GB-REG-009 分段信令正确重组，断线重注册旧连接回收 |
| GB-REG-010 版本互认 | 设备 · 1 | 已实现但未验证 · GbEngine.registrationRequest、GbEngine.acceptFrame | 协商表 · 显式版本策略，无自动降级 | GbExtensionHeaderDecorator / SIP 上级 | TC-GB-REG-010 401 和成功响应分别记录，缺失不猜 |
| GB-REG-011 中文信令 | 设备 · 1 | 已实现但未验证 · GbXml.read、GbEngine.encodeXml | 字节编解码 · GB18030、GB2312、UTF-8 需对照原字节 | XmlUtils 部分支持 / SIP 上级 | TC-GB-REG-011 中文名跨包读回，长度按字节 |

## T-GB-QUERY

**主阶段 1 · P0 · [设备信息与状态](../protocols/gb28181/query-and-catalog.md)** · 依赖 [T-CORE-DOMAIN](#t-core-domain)

补 DeviceInfo 和基本状态，核对 SN 与 XML。依赖动作的查询在阶段 3 验证。

独立上级按同设备同 SN 读回名称、型号和状态，未知项不假成功。

| 范围 | 归属 · 阶段 | 状态与实现 | 负责模块与改动 | 依赖或复用点 | 独立验收 |
| --- | --- | --- | --- | --- | --- |
| GB-QUERY-001 设备信息 | 设备 · 1 | 已实现但未验证 · GbCommands.query、DeviceInfo | 设备查询 · 需实包核中文名及型号 | DeviceInfo / 独立 SIP 上级 | TC-GB-QUERY-001 SN、型号、中文名和通道数一致 |
| GB-QUERY-002 基本状态 | 设备 · 1 | 已实现但未验证 · GbCommands.query | 状态快照 · 需实包核离线与错误身份 | DeviceStatus 可用 / SIP 上级 | TC-GB-QUERY-002 在线取回同 SN 和状态，掉线不误报 |
| GB-QUERY-003 动态状态 | 设备 · 3 | 已实现但未验证 · GbCommands.query、DeviceMedia.recording | 状态快照 · 需核录像与布撤防交叉回读 | DeviceStatus / 模拟事件 | TC-GB-QUERY-003 录像和布防改变后反查对应字段 |
| GB-QUERY-004 看守位查询 | 设备 · 3 | 已实现但未验证 · GbPtz.read、CameraHead.tick | 云台查询 · 需核看守位效果 | HomePositionResponse / 独立上级 | TC-GB-QUERY-004 读回启用、间隔与目标位 |
| GB-QUERY-005 存储卡状态 | 设备 · 3 | 已实现但未验证 · GbCommands.query、DeviceMedia.storage | 存储查询 · 虚拟配额按 MiB 整数换算，需满盘夹具 | SDCardStatusResponse / 录像索引 | TC-GB-QUERY-005 写入后余量变化，故障状态可见 |

## T-GB-CATALOG

**主阶段 1 · P0 · [多通道目录](../protocols/gb28181/query-and-catalog.md)** · 依赖 [T-CORE-DOMAIN](#t-core-domain)

按父设备查显式通道表，冻结本次目录并按字节分批。阶段 3 接通变更通知。

空、单、多批的父子关系和总数准确，同序号不同设备隔离。

| 范围 | 归属 · 阶段 | 状态与实现 | 负责模块与改动 | 依赖或复用点 | 独立验收 |
| --- | --- | --- | --- | --- | --- |
| GB-CATALOG-001 单通道目录 | 设备 · 1 | 已实现但未验证 · GbCommands.catalogItem | 目录快照 · 需核显式父子编号 | DeviceResponse 可用 / SIP 上级 | TC-GB-CATALOG-001 D7 独立返回 C1 及正确 ParentID |
| GB-CATALOG-002 多通道 NVR | 设备 · 1 | 已实现但未验证 · GbCommands.query、GbCommands.catalogItem | 目录快照 · 需核多通道变更与隔离 | DeviceItem / SIP 上级 | TC-GB-CATALOG-002 多通道父子及 ON/OFF 与设备台账一致 |
| GB-CATALOG-003 目录分批 | 设备 · 1 | 已实现但未验证 · GbCommands.pages、GbService.batch | 批次发送 · 需核丢包、逐批确认和空集 | sendCatalogCommandBatched / SIP 上级 | TC-GB-CATALOG-003 逐批收到 SIP 200 后发送且同 SN，空集无列表 |
| GB-CATALOG-004 目录变更 | 设备 · 3 | 已实现但未验证 · VirtualDevice.update、GbEvents | 目录事件 · 同代移除的编号不能重用，未核对独立 NOTIFY 和重复报文 | DeviceOtherUpdateNotify / 订阅租约 | TC-GB-CATALOG-004 增删改回读差异，重复消息不多增 |
| GB-CATALOG-005 通道状态通知 | 设备 · 3 | 已实现但未验证 · GbEvents.catalog | 目录事件 · 目前按通道可用性发 ON 或 OFF | CatalogNotifyHandler / 订阅租约 | TC-GB-CATALOG-005 视频丢失与恢复更新目标通道 |

## T-ONVIF-DISCOVERY

**主阶段 1 · P1 · [稳定发现与认证](../protocols/onvif/discovery-and-auth.md)** · 依赖 [T-CORE-DOMAIN](#t-core-domain)

先接通独立设备发现、身份、认证和地址发布。组播须有获准链路，配对共享传输单独评估。

区分设备身份、授权结果与停机后释放。稳定 EPR 按实际 SDK 单验。

| 范围 | 归属 · 阶段 | 状态与实现 | 负责模块与改动 | 依赖或复用点 | 独立验收 |
| --- | --- | --- | --- | --- | --- |
| ONVIF-DISCOVERY-001 单播设备发现 | 设备 · 1 | 已实现但未验证 · OnvifBinding.proveDiscovery | 发现适配器 · 本轮未独立测 UDP | Discovery.unicast 与 OnvifServer.probe / 独立 UDP 客户端 | TC-ONVIF-DISCOVERY-001 逐台核对 RelatesTo、唯一 EPR 和正确 XAddr，停一台后仅另一台应答 |
| ONVIF-DISCOVERY-002 受控组播发现 | 设备 · 1 | 已实现但未验证 · OnvifOptions.requireIsolatedLink 与 SDK Config.multicast | 发现适配器 · 仅显式隔离 Linux 链路，未实发 | 单机 Config.multicast 支持，Group 不支持 / 授权隔离链路和客户端 | TC-ONVIF-DISCOVERY-002 独立客户端发现目标 EPR，销毁后无应答且已退组 |
| ONVIF-DISCOVERY-003 稳定设备身份 | 设备 · 1 | 已实现且已验证 · ExtendedStartup.identity、OnvifServer.Identity | 身份映射库 · 部署需固定 namespace 和 deviceId | Onvif-Proxy #4 服务端路径复用于 #8 / 稳定命名空间和可注入 SDK | TC-ONVIF-DISCOVERY-003 Mock 契约核对D7 重绑 UUID、序列号一致，D8 和异命名空间不同。原专项观察项为同一 D7 重绑后 EPR 与序列号不变，D8 不同，跨命名空间无冲突 |
| ONVIF-DISCOVERY-004 发现范围过滤 | 设备 · 1 | 已实现且已验证 · DiscoveryMetadata、ExtendedStartup.scopes | 发现元数据提供器 · 最多 16 个配置范围，名称过长不附加名称范围 | Onvif-Proxy #8 扩展构建 / Onvif-Proxy | TC-ONVIF-DISCOVERY-004 Mock 契约核对作用域按路径段匹配，更新后旧范围失效、元数据版本递增。原专项观察项为匹配条件仅 D7 返回，非匹配无答，变更后 MetadataVersion 递增 |
| ONVIF-DISCOVERY-005 上线离线通告 | 设备 · 1 | 已实现且已验证 · DiscoveryMetadata.notice、OnvifServer.announce | 发现生命周期 · 需隔离组播和显式 announce，异常终止无 Bye | Onvif-Proxy #8 扩展构建 / 允许组播的隔离链路 | TC-ONVIF-DISCOVERY-005 Mock 契约核对Hello 和 Bye 的动作与 EPR 一致。原专项观察项为观察受控启停通告对应同一 EPR，异常终止另以超时判断 |
| ONVIF-DISCOVERY-006 按身份解析地址 | 设备 · 1 | 已实现且已验证 · Discovery.unicast、DiscoveryMetadata.reply | 发现适配器 · 客户端仅向明确指定的单播地址请求 | Onvif-Proxy #8 扩展构建 / Onvif-Proxy | TC-ONVIF-DISCOVERY-006 Mock 契约核对仅目标 EPR 有响应，RelatesTo 和 XAddr 对应，移除后无答。原专项观察项为目标 EPR 仅解析到当前地址，已移除 EPR 无有效匹配 |
| ONVIF-DISCOVERY-007 SOAP 凭据认证 | 设备 · 1 | 已实现且已验证 · OnvifOptions.auth 与 SDK Config | 认证配置适配器 · 仅 WS-Security UsernameToken | OnvifServer.authentic 和 OnvifClient 支持 / 隔离测试凭据 | TC-ONVIF-DISCOVERY-007 核对授权信息成功和未授权拒绝，校时可用不计已认证 |
| ONVIF-DISCOVERY-008 HTTP 层认证 | 设备 · 1 | 已实现且已验证 · DigestAccess、DigestHeader、OnvifClient | 认证策略 · 显式 SHA-256、qop=auth，公开时钟保持原行为 | Onvif-Proxy #8 扩展构建 / Onvif-Proxy | TC-ONVIF-DISCOVERY-008 Mock 契约核对匿名拒绝、挑战后读取、重复计数拒绝。原专项观察项为独立按声明方式完成授权读取，未授权不返回受保护信息 |
| ONVIF-DISCOVERY-009 共享传输下设备隔离 | 设备 · 4 | 已实现且已验证 · OnvifServerGroup、ExtendedStartup.release | 共享传输适配器 · 共享 HTTP 仅回环，UDP 独立，使用内存传输替身 | Onvif-Proxy #4 服务端路径复用于 #8 / 配对 SDK | TC-ONVIF-DISCOVERY-009 Mock 契约核对共享路径按身份隔离，一台退役后另一台可用，最后解除绑定。原专项观察项为共享端口两相机信息不串，移除一个路径后另一台可查，最后监听归零 |
| ONVIF-DISCOVERY-010 发布地址与监听地址分离 | 设备 · 1 | 已实现且已验证 · OnvifServer.Extensions、localEndpoint | 发布地址策略 · 仅分离 HTTP origin，RTSP 另受设备源约束 | Onvif-Proxy #8 扩展构建 / 同地址受控出口 | TC-ONVIF-DISCOVERY-010 Mock 契约核对本机自检与发布端口分离，拒绝跨网络边界发布。原专项观察项为获准对端可按声明访问服务，回环模式不对外发布，越界配置被拒 |

## T-ONVIF-DEVICE

**主阶段 1 · P1 · [设备服务](../protocols/onvif/device-service.md)** · 依赖 [T-ONVIF-DISCOVERY](#t-onvif-discovery)

按实际能力公布服务，读身份、时钟和虚拟参数。写入与重启在阶段 3 验证。

独立客户端读回声明和身份，停一台不影响另一台。

| 范围 | 归属 · 阶段 | 状态与实现 | 负责模块与改动 | 依赖或复用点 | 独立验收 |
| --- | --- | --- | --- | --- | --- |
| ONVIF-DEVICE-001 读取设备信息 | 设备 · 1 | 已实现且已验证 · OnvifBinding 与 SDK GetDeviceInformation | 设备元数据 · 厂商、固件、硬件由 SDK 固定 | OnvifClient.deviceInformation / 独立 SOAP 客户端 | TC-ONVIF-DEVICE-001 实收型号等于预期身份，序列号非空且同批不重复 |
| ONVIF-DEVICE-002 服务目录 | 设备 · 1 | 已实现且已验证 · SDK GetServices | 服务注册表 · IncludeCapability=true 未验 | OnvifClient.services / 独立 SOAP 客户端 | TC-ONVIF-DEVICE-002 false 请求含 Device、Media1、PTZ、Events 地址，未配置录像时无录像服务 |
| ONVIF-DEVICE-003 分类能力查询 | 设备 · 1 | 已实现且已验证 · SDK GetCapabilities | 服务注册表 · 未验证所有分类 | OnvifClient.mediaCapability 和 OnvifServer.capabilities / 独立 SOAP 客户端 | TC-ONVIF-DEVICE-003 对照 Media 与 All 结果，各服务地址和 GetServices 相符且可访问 |
| ONVIF-DEVICE-004 UTC 时钟 | 设备 · 1 | 已实现且已验证 · SDK GetSystemDateAndTime | 协议时钟 · 不代表已认证 | OnvifClient.deviceUtcTime / 独立 SOAP 客户端 | TC-ONVIF-DEVICE-004 UTC 可解析且与测试机偏差小于 10 秒，停机后不再判健康 |
| ONVIF-DEVICE-005 设备在线状态回读 | 设备 · 1 | 已实现且已验证 · OnvifBinding.observe 和 snapshot | 状态采样器 · 仅设备端，无平台在线结论 | SDK 可读取设备身份 / 独立 SOAP 客户端 | TC-ONVIF-DEVICE-005 运行时能读身份，设备停机后不可达，恢复后再次读取并核对身份，独立记录外部访问 |
| ONVIF-DEVICE-006 虚拟网卡读取 | 设备 · 1 | 已实现且已验证 · DeviceManagement、SharedCamera.network | 虚拟网络配置 · 单虚拟网卡，不读取宿主硬件地址 | Onvif-Proxy #8 扩展构建 / Onvif-Proxy | TC-ONVIF-DEVICE-006 Mock 契约核对eth0、虚拟 MAC 和私有地址读回一致。原专项观察项为读取接口 token、启用状态、地址与模板一致，不泄露宿主网卡 |
| ONVIF-DEVICE-007 虚拟网卡修改 | 设备 · 3 | 已实现且已验证 · NetworkService、VirtualDevice.Boot.change | 虚拟网络配置 · RebootNeeded=false，不提供 DHCP 或宿主网络变更 | Onvif-Proxy #8 扩展构建 / Onvif-Proxy | TC-ONVIF-DEVICE-007 Mock 契约核对静态 IPv4 原子生效，错误字段保持旧值，重绑读回。原专项观察项为合法写后按 RebootNeeded 核对生效时间，拒绝项保持旧配置 |
| ONVIF-DEVICE-008 设备远程重启 | 设备 · 3 | 已实现且已验证 · NetworkService、OnvifServer.handle、Boot.reboot | 设备生命周期 · 用内存状态模拟重绑和回调 | Onvif-Proxy #8 扩展构建 / Onvif-Proxy | TC-ONVIF-DEVICE-008 Mock 契约核对先完成应答再重启，旧授权失效，其他设备不变。原专项观察项为应答后旧代连接失效，新代身份与配置保留，D8 不受影响 |
| ONVIF-DEVICE-009 多设备冷启动稳定性 | 设备 · 4 | 已实现且已验证 · OnvifBinding.BOOTSTRAP、proveDiscovery | 启动调度与观测 · 只核对冷启动契约，未测启动耗时或并发容量 | 模拟器本地实现 / 独立端点和资源采样 | TC-ONVIF-DEVICE-009 Mock 契约核对每轮模拟两批 32 个身份，各轮询三次并清空注册表。原专项观察项为按相同参数重复冷启动 32 台，全量核身份和持续轮询，首次失败必须留痕并查因 |

## T-MEDIA-SOURCE

**主阶段 2 · P0 · [素材目录](../media/media-source.md)** · 依赖 [T-CORE-DOMAIN](#t-core-domain)

抽象准备、探测和游标；缓存同源只读 GOP；加入主辅、文件、编码选择与特征图。

用不同画面证明选流正确，探测规格且共享源引用可归零。

| 范围 | 归属 · 阶段 | 状态与实现 | 负责模块与改动 | 依赖或复用点 | 独立验收 |
| --- | --- | --- | --- | --- | --- |
| MEDIA-SOURCE-001 合成 H.264 | 设备 · 2 | 已实现但未验证 · LocalPsFixtureProvider / Video.Block | 素材准备 · 新入口用带通道和时码的合成图，未验跨周期解码 | FFmpeg libx264 / FFmpeg | TC-MEDIA-SOURCE-001 跨周期解出 160×90 变化帧且无子进程遗留 |
| MEDIA-SOURCE-002 预编码共享 | 设备 · 2 | 已实现但未验证 · Video.Read / Video.Job | SourceCatalog · 未验十读者并发及最后读者退出 | 无需协议 SDK / 素材预算 | TC-MEDIA-SOURCE-002 十个读者共一份编码，关闭其一不影响其他 |
| MEDIA-SOURCE-003 文件循环 | 设备 · 2 | 已实现但未验证 · Video.Source.local / Block.encode | SourceCatalog · 未验循环、末段与非闭合输入 | FFmpeg 待适配 / 合成文件 | TC-MEDIA-SOURCE-003 非闭合 GOP 输入受控规范化，三轮连续播放 |
| MEDIA-SOURCE-004 独立通道与主辅 | 设备 · 2 | 已实现但未验证 · DeviceMedia.source / Video.Block | Rendition · 未验多通道像素及客户端识别 | 外部合成与中继 / FFmpeg | TC-MEDIA-SOURCE-004 选 C1 主辅与 C2 可区分标记和规格 |
| MEDIA-SOURCE-005 H.265 | 设备 · 2 | 已实现但未验证 · Video.Block / Packets.ps / Packets.video | SourceCatalog · 未验 HEVC 首 GOP，ONVIF 固定 Profile 仅支持 H.264 | 需编码器和解码器 / HEVC 工具链 | TC-MEDIA-SOURCE-005 首个 GOP 可解且 probe 为 HEVC，缺依赖拒绝 |
| MEDIA-SOURCE-006 图像联动 | 设备 · 3 | 已实现但未验证 · VirtualDevice.Boot.tick / Stream.frame / Video.Block | 画面变换 · 按视频块更新，未验特征点 | 需受控滤镜 / 特征图 | TC-MEDIA-SOURCE-006 移动后特征点偏移符合方向，停止后保持 |

## T-MEDIA-SESSION

**主阶段 2 · P0 · [多路会话](../media/media-session.md)** · 依赖 [T-MEDIA-SOURCE](#t-media-source)

沿用原媒体提供器，逐步增加有界的独立会话和超时关闭。

双读者停一路、延迟释放、旧 BYE 与立即重开均互不干扰。

| 范围 | 归属 · 阶段 | 状态与实现 | 负责模块与改动 | 依赖或复用点 | 独立验收 |
| --- | --- | --- | --- | --- | --- |
| MEDIA-SESSION-001 单租约 | 设备 · 2 | 已实现但未验证 · DeviceMedia.reserve / Stream.start / Stream.finish | MediaLease · 新路径 ACK 前静默、停发及端口重用未验 | MediaLeaseProvider / 合成源 | TC-MEDIA-SESSION-001 ACK 前无包，BYE 后可绑端口，重开旧包无效 |
| MEDIA-SESSION-002 并发多路 | 设备 · 2 | 已实现但未验证 · DeviceMedia.open / Stream / Transport | MediaLease · 未验并行收流、丢包和停止隔离 | 独立运行器 / 资源池 | TC-MEDIA-SESSION-002 两路以上独立解码，单路停播不串流 |
| MEDIA-SESSION-003 断流恢复 | 设备 · 2 | 已实现但未验证 · DeviceMedia.interrupt / DeviceMedia.offline | Sender · 需重新协商，未验接收侧 | 自有重连 / 健康源 | TC-MEDIA-SESSION-003 断流可观测，源恢复仅新合法会话出流 |
| MEDIA-SESSION-004 背压 | 设备 · 2 | 已实现但未验证 · Stream.watch / Video.Read | Sender · 未验慢读者和断连恢复 | 自有调度 / 限速读者 | TC-MEDIA-SESSION-004 拥塞时队列有界，旁路帧连续 |
| MEDIA-SESSION-005 本地预览 | 设备 · 2 | 已实现但未验证 · LocalPsFixtureProvider.previewMp4、DeviceManager.snapshotJpeg | Preview · 旧 MP4 与实际画面未验，JPEG 不等同 ONVIF 快照 | FFmpeg setts / FFmpeg | TC-MEDIA-SESSION-005 只能在活动租约读到可解 MP4，关闭预览不停流 |

## T-MEDIA-RTP

**主阶段 2 · P0 · [传输与时钟](../media/ps-rtp.md)** · 依赖 [T-MEDIA-SOURCE](#t-media-source)

封装 PS 时钟，建立受控地址及端口池；拆分 UDP 和两种 TCP；独立核验 RTCP。

跨周期解码，检查分片、回绕、写超时、连接关闭。

| 范围 | 归属 · 阶段 | 状态与实现 | 负责模块与改动 | 依赖或复用点 | 独立验收 |
| --- | --- | --- | --- | --- | --- |
| MEDIA-RTP-001 跨循环 PS 时钟 | 设备 · 2 | 已实现但未验证 · Stream.video / Packets.ps | PS 时钟 · 无 B 帧，未验时钟连续性和回绕 | 自有合成源时钟 / FFprobe | TC-MEDIA-RTP-001 20 秒边界前后无时间倒退且持续解码 |
| MEDIA-RTP-002 分片发送 | 设备 · 2 | 已实现但未验证 · Packets.ps / Transport.Udp | Sender · 候选接收与重组未验 | Java DatagramSocket / UDP 对端 | TC-MEDIA-RTP-002 按 SSRC 拼回 PS，序号连续、帧独立可解 |
| MEDIA-RTP-003 主动 TCP | 设备 · 2 | 已实现但未验证 · Transport.Tcp.start / send | Transport · 未验对端分帧与断线 | 须新增传输适配 / TCP 接收器 | TC-MEDIA-RTP-003 独立监听端能解分帧并正常回收 |
| MEDIA-RTP-004 被动 TCP | 设备 · 2 | 已实现但未验证 · Transport.Tcp.start / send | Transport · 未验实际连接和旧端口重用 | 须新增传输适配 / TCP 客户端 | TC-MEDIA-RTP-004 合法对端连接后才发，断开释放监听 |
| MEDIA-RTP-005 接收反馈 | 设备 · 2 | 已实现但未验证 · Packets.senderReport、Rtcp、Stream、Transport | RTCP · GB 正向协商 UDP、TCP 或 RTSP，反向广播不协商反馈，未验对端 | 需要媒体实现 / 独立接收器 | TC-MEDIA-RTP-005 比对双方计数和 NTP 映射，结束无反馈残留 |

## T-GB-LIVE

**主阶段 2 · P0 · [直播协商](../protocols/gb28181/live-stream.md)** · 依赖 [T-GB-CATALOG](#t-gb-catalog)、[T-MEDIA-RTP](#t-media-rtp)、[T-MEDIA-SESSION](#t-media-session)

基于现有调度器加对话键、协商策略和取消路径；启用安全网络映射、主辅及多路。

ACK 前无包，错配拒绝，实际解码、停止和端口回收。

| 范围 | 归属 · 阶段 | 状态与实现 | 负责模块与改动 | 依赖或复用点 | 独立验收 |
| --- | --- | --- | --- | --- | --- |
| GB-LIVE-001 实时邀请 | 设备 · 2 | 已实现但未验证 · GbOffer.parse、GbDialogs.handle | 实时协商 · 合法 SDP 与目标拒绝需线级验证 | Gb28181SdpParser / SIP 上级 | TC-GB-LIVE-001 合法请求获得 SDP 及设备 tag |
| GB-LIVE-002 确认开流 | 设备 · 2 | 已实现但未验证 · GbDialogs.answer、GbDialogs.handle | 对话管理 · ACK 前后需独立收包 | JAIN Request / RTP 接收器 | TC-GB-LIVE-002 ACK 前静默，匹配后仅一个发送者 |
| GB-LIVE-003 主动停播 | 设备 · 2 | 已实现但未验证 · GbDialogs.remove、Stream.finish | 对话管理 · 待核 BYE 静默和端口释放 | SipRequestUtils / RTP 接收器 | TC-GB-LIVE-003 停流静默且源端口可重绑 |
| GB-LIVE-004 早期取消 | 设备 · 2 | 已实现但未验证 · GbDialogs.reserve、GbDialogs.fail | 对话管理 · 需复现异步预留期间 CANCEL | CancelRequestProcessor 可参考 / 独立上级 | TC-GB-LIVE-004 预留中撤销返回 200 与 INVITE 487，迟到分配回收 |
| GB-LIVE-005 媒体标识 | 设备 · 2 | 已实现但未验证 · GbOffer.parse、DeviceMedia.open | 媒体分配 · 需核 SSRC 冲突及 RTP 字节 | YFieldParser / RTP 接收器 | TC-GB-LIVE-005 包头 SSRC 等于协商数值且拒绝异常值 |
| GB-LIVE-006 动态端口和分端口 | 设备 · 2 | 已实现但未验证 · GbSettings、GbEngine.acceptFrame | 网络策略 · 有界 IPv4，需核端口越界拒绝 | SDP 解析器 / SIP 上级 | TC-GB-LIVE-006 范围外拒绝，命令端口不能确认注册 |
| GB-LIVE-007 UDP 直播 | 设备 · 2 | 已实现但未验证 · GbOffer、Transport.Udp | 媒体会话 · 实际接收和跨循环解码未验 | SDP 解析器 / FFmpeg | TC-GB-LIVE-007 跨循环顺序和钟连续，独立解码变化帧 |
| GB-LIVE-008 设备主动 TCP | 设备 · 2 | 已实现但未验证 · GbOffer、Transport.Tcp | 媒体传输 · 未配初连重试，需核主动连接 | InviteEntity 可构造邀约 / TCP 接收器 | TC-GB-LIVE-008 设备连接获准被动端并解码 |
| GB-LIVE-009 设备被动 TCP | 设备 · 2 | 已实现但未验证 · GbOffer、Transport.Tcp | 媒体传输 · 仅核来端 IP，需验监听和消费 | InviteEntity 可构造邀约 / TCP 接收器 | TC-GB-LIVE-009 上级主动连接授权端口，结束可重绑 |
| GB-LIVE-010 传输质量反馈 | 设备 · 2 | 已实现但未验证 · GbOffer、Transport、Rtcp、Stream | RTCP 会话 · 显式独立端口，未验双方时钟与丢包 | 需媒体实现 / 独立接收器 | TC-GB-LIVE-010 发送时钟映射正确，丢包可观测 |
| GB-LIVE-011 主辅切换 | 设备 · 2 | 已实现但未验证 · GbOffer、DeviceMedia.source | 码流选择 · 需独立核两档帧 | InviteEntity / 双源 | TC-GB-LIVE-011 两档分别解出正确画面和分辨率 |
| GB-LIVE-012 HEVC 视频 | 设备 · 2 | 已实现但未验证 · Video、Packets.ps | 媒体源 · 需实流核 HEVC 及参数集 | 协商层部分支持 / HEVC 解码器 | TC-GB-LIVE-012 独立解码确认 HEVC 和参数集 |
| GB-LIVE-013 多路并发 | 设备 · 2 | 已实现但未验证 · GbDialogs、DeviceMedia.open | 对话池 · 待核并发读者与清理 | 对话抽象可用 / 多接收器 | TC-GB-LIVE-013 两路同时解码，停一路另一路连续 |
| GB-LIVE-014 重播与去重 | 设备 · 2 | 已实现但未验证 · GbService.tx、GbDialogs.handle | 对话管理 · 需重放过时 ACK、BYE 和重复邀请 | JAIN Request / 独立上级 | TC-GB-LIVE-014 迟到 ACK 和 BYE 不影响新流 |
| GB-LIVE-015 握手超时 | 设备 · 2 | 已实现但未验证 · GbDialogs.tick、Stream.watch | 对话管理 · 采用有界实验超时，需核回收 | 自有调度 / 独立上级 | TC-GB-LIVE-015 超时后名额及端口均释放 |
| GB-LIVE-016 断流恢复 | 设备 · 2 | 已实现但未验证 · GbDialogs.tick、Stream.watch | 媒体看护 · 断源后重邀，未验下游失流 | 需要状态编排 / 媒体节点 | TC-GB-LIVE-016 断源可见，旧流清理后新邀请可解码 |

## T-MEDIA-ARCHIVE

**主阶段 2 · P0 · [设备归档](../media/recording-engine.md)** · 依赖 [T-MEDIA-SESSION](#t-media-session)

先用预制带时码的素材建立通道内存索引，支持检索、控制和下载。阶段 3 单独增加设备写入与覆盖。

A/B 片定位、空洞、取消与正常 EOF 有独立证据，缺片不补直播。

| 范围 | 归属 · 阶段 | 状态与实现 | 负责模块与改动 | 依赖或复用点 | 独立验收 |
| --- | --- | --- | --- | --- | --- |
| MEDIA-ARCHIVE-001 按时检索 | 设备 · 2 | 已实现但未验证 · Archive.query / DeviceMedia.query | Archive · 多协议分页、实片和跨日专项未验 | 领域索引 / 合成录像 | TC-MEDIA-ARCHIVE-001 跨天、边界、空洞与分页集合一致 |
| MEDIA-ARCHIVE-002 实时录制 | 设备 · 3 | 已实现但未验证 · Archive.Recorder / Archive.seal | SegmentWriter · 未验新片首尾、掉电及录制时间 | FFmpeg 可分段 / 临时卷 | TC-MEDIA-ARCHIVE-002 停录后片可解，未封口不展示 |
| MEDIA-ARCHIVE-003 循环覆盖 | 设备 · 3 | 已实现但未验证 · Archive.retain / Archive.release / Archive.seal | Archive · 未验满盘和读者竞争 | 领域逻辑 / 限额卷 | TC-MEDIA-ARCHIVE-003 读中片不删，满盘失败后可恢复 |
| MEDIA-ARCHIVE-004 历史预生成 | 设备 · 2 | 已实现但未验证 · ArchiveFixture、Archive.mux、Video.Block | Archive · 需 FFmpeg 和可写目录，未执行生成、色块和首尾解码验收 | FFmpeg / 合成素材 | TC-MEDIA-ARCHIVE-004 按时间命中正确色块和机位 |
| MEDIA-ARCHIVE-005 回放控制 | 设备 · 2 | 已实现但未验证 · Stream.control / Stream.frame | ReplayCursor · 限连续窗口和正向速率，未验时码及定位误差 | 游标执行待建 / 独立解码 | TC-MEDIA-ARCHIVE-005 暂停冻结，跳转到 B，倍速按标记验算 |
| MEDIA-ARCHIVE-006 下载与结束 | 设备 · 2 | 已实现但未验证 · Stream.video / GbDialogs.end | Archive · 未验接收文件完整性和结束 ACK | 传输适配待建 / 接收落盘 | TC-MEDIA-ARCHIVE-006 首尾和时长命中，早停不能报完成 |

## T-MEDIA-RTSP

**主阶段 2 · P1 · [受控流入口](../media/rtsp.md)** · 依赖 [T-MEDIA-SESSION](#t-media-session)

复用受控 RTSP 出口，分别验证主辅流和按 UTC 播放。

独立读者实际解码和关闭，整段与指定 Range 分测。

| 范围 | 归属 · 阶段 | 状态与实现 | 负责模块与改动 | 依赖或复用点 | 独立验收 |
| --- | --- | --- | --- | --- | --- |
| MEDIA-RTSP-001 主辅流发布 | 设备 · 2 | 已实现但未验证 · RtspServer.Client / Packets.video | RTSP 入口 · 未验实际播放及像素 | SDK 仅报地址 / 受控 RTSP 出口和独立读者 | TC-MEDIA-RTSP-001 主辅读者均收到正确像素，最后读者退出可回收 |
| MEDIA-RTSP-002 外部输入 | 设备 · 2 | 已实现但未验证 · RtspPull / LiveInput / Video.Block | SourceCatalog · 最多两个并行输入，源中断后新会话重试，未验实流 | 外部拉流器待接 / 授权源 | TC-MEDIA-RTSP-002 拉流中断可见，恢复不越出原授权目标 |
| MEDIA-RTSP-003 按时回放 | 设备 · 2 | 已实现且已验证 · ReplayRequest、Stream.replayWindow | 回放出口 · 按模拟帧时间检查，正向连续区间 | 模拟器本地实现 / 独立 RTSP 客户端 | TC-MEDIA-RTSP-003 Mock 契约核对两个读者各自定位并命中请求窗口首帧标记。原专项观察项为两读者不同时间窗首帧均命中 |

## T-GB-PLAYBACK

**主阶段 2 · P0 · [国标回放](../protocols/gb28181/recording-and-playback.md)** · 依赖 [T-MEDIA-ARCHIVE](#t-media-archive)、[T-GB-LIVE](#t-gb-live)

按通道和时区检索并分批发送 RecordInfo，实现回放、下载与 INFO。

上级收到同 SN 目录，实际画面和速率正确，结束不影响并存直播。

| 范围 | 归属 · 阶段 | 状态与实现 | 负责模块与改动 | 依赖或复用点 | 独立验收 |
| --- | --- | --- | --- | --- | --- |
| GB-PLAYBACK-001 录像检索 | 设备 · 2 | 已实现但未验证 · GbCommands.query、DeviceMedia.query | 录像查询 · 需核父信令地址加通道 XML | DeviceRecordQuery、DeviceRecord / 录像索引 | TC-GB-PLAYBACK-001 按通道和时间交集回同 SN |
| GB-PLAYBACK-002 录像分页 | 设备 · 2 | 已实现但未验证 · GbCommands.pages、GbService.batch | 批次发送 · 等每批终响应，实包待验 | sendDeviceRecordCommandBatched / 独立 SIP 上级 | TC-GB-PLAYBACK-002 核同 SN、总数及各批条目，重传内容一致，缺批或超时留未完成结果 |
| GB-PLAYBACK-003 空洞与跨日 | 设备 · 2 | 已实现但未验证 · GbCommands.millis、Archive.select | 时间索引 · 空洞与跨日需样本实测 | DeviceRecord / 合成录像 | TC-GB-PLAYBACK-003 空窗 SumNum=0，跨日两段内容正确 |
| GB-PLAYBACK-004 录像回放 | 设备 · 2 | 已实现但未验证 · GbOffer、GbDialogs、Archive.retain | 历史会话 · 仅完整连续片，时窗首帧未核 | InviteEntity 和 SDP 解析 / RTP 接收器 | TC-GB-PLAYBACK-004 指定窗口解码时间标记正确 |
| GB-PLAYBACK-005 文件下载 | 设备 · 2 | 已实现但未验证 · GbOffer、Stream.video | 下载会话 · 需核接收文件和最后一帧 | deviceInviteDownload / RTP 文件接收器 | TC-GB-PLAYBACK-005 文件可完整解码，大小和末帧可核验 |
| GB-PLAYBACK-006 暂停 | 设备 · 2 | 已实现但未验证 · GbDialogs.control、Stream.control | 回放控制 · 需核暂停后无新增包 | ManSrtspParser / 历史会话 | TC-GB-PLAYBACK-006 暂停后无新媒体且时标冻结 |
| GB-PLAYBACK-007 续播 | 设备 · 2 | 已实现但未验证 · GbDialogs.control、Stream.control | 回放控制 · 需核恢复游标及速率 | ManSrtspParser / 历史会话 | TC-GB-PLAYBACK-007 首帧承接暂停点，原速率不丢 |
| GB-PLAYBACK-008 快放 | 设备 · 2 | 已实现但未验证 · GbDialogs.control、Stream.video | 回放控制 · 需按内容时码核倍率 | InviteEntity.playSpeed / 解码端 | TC-GB-PLAYBACK-008 2 倍下内容推进与墙钟比约 2 |
| GB-PLAYBACK-009 慢放 | 设备 · 2 | 已实现但未验证 · GbDialogs.control、Stream.video | 回放控制 · 需按内容时码核慢放 | ManSrtspParser / 解码端 | TC-GB-PLAYBACK-009 0.5 倍下内容推进与墙钟比约 0.5 |
| GB-PLAYBACK-010 拖动定位 | 设备 · 2 | 已实现但未验证 · GbDialogs.control、Stream.control | 回放控制 · 支持 NPT，未验边界定位 | InviteEntity.playRange / 录像索引 | TC-GB-PLAYBACK-010 偏移 60 秒命中目标画面，越界不移动 |
| GB-PLAYBACK-011 回放结束 | 设备 · 2 | 已实现但未验证 · GbDialogs.end、Stream.video | 历史会话 · 需实包核仅自然 EOF 一次通知 | sendMediaStatusCommand / 独立 SIP 上级 | TC-GB-PLAYBACK-011 仅自然结束一次，旁路直播不受影响 |
| GB-PLAYBACK-012 下载结束 | 设备 · 2 | 已实现但未验证 · GbDialogs.end、Stream.video | 下载会话 · 需核完整下载及异常中断区别 | MediaStatusNotify / 文件接收器 | TC-GB-PLAYBACK-012 仅最后一段完成后通知，残缺文件失败 |
| GB-PLAYBACK-013 主动停止 | 设备 · 2 | 已实现但未验证 · GbDialogs.control、GbDialogs.remove | 历史会话 · 需核 TEARDOWN 与 BYE 竞态 | ManSrtspParser / SIP 上级 | TC-GB-PLAYBACK-013 先停后到 EOF 回调不重复通知 |

## T-ONVIF-MEDIA

**主阶段 2 · P1 · [ONVIF 主辅流](../protocols/onvif/media-service.md)** · 依赖 [T-ONVIF-DEVICE](#t-onvif-device)、[T-MEDIA-RTSP](#t-media-rtsp)

将 Profile 绑定真实轨道，分别验证 Media1、Media2、快照和读者隔离，阶段 3 接通配置写入与 Imaging。

阶段 2 按 token 解码并独立停播，阶段 3 写后读回，缺失服务不宣告。

| 范围 | 归属 · 阶段 | 状态与实现 | 负责模块与改动 | 依赖或复用点 | 独立验收 |
| --- | --- | --- | --- | --- | --- |
| ONVIF-MEDIA-001 主辅配置读取 | 设备 · 2 | 已实现且已验证 · SDK OnvifServer.profile | 媒体配置目录 · 按 SDK 声明核对，实际画面未验 | OnvifClient.open 和 profiles / 独立 SOAP 客户端 | TC-ONVIF-MEDIA-001 独立读取到两个 Profile，main 和 sub 分别可解析 |
| ONVIF-MEDIA-002 主辅流地址 | 设备 · 2 | 已实现且已验证 · OnvifOptions.resolve 与 DeviceMedia.rtsp | 媒体配置目录 · 未全面校验 StreamSetup，出流另验 | OnvifClient.streamUri / 已配置回环源 | TC-ONVIF-MEDIA-002 分别请求两个 token 并核对准确 URI，不能据此判出流 |
| ONVIF-MEDIA-003 独立主辅媒体解码 | 设备 · 2 | 已实现但未验证 · DeviceMedia.rtsp 与 RtspServer | 媒体出口 · 独立播放和解码专项未执行 | SDK 只返回地址 / RTSP 服务和独立解码器 | TC-ONVIF-MEDIA-003 从返回地址解出两种目标画面，声明和实测编码、尺寸、帧率一致 |
| ONVIF-MEDIA-004 多通道配置与独立选流 | 设备 · 2 | 已实现且已验证 · SharedCamera.profiles、OnvifMedia | 按通道的配置目录 · 主选通道保留 main、sub，其他使用通道前缀 | Onvif-Proxy #8 扩展构建 / 可注入媒体 SDK | TC-ONVIF-MEDIA-004 Mock 契约核对两通道四路独立，停用一路不影响另一路，错误 token 拒绝。原专项观察项为两通道各两流唯一，停 C1 不影响 C2，错误 token 不转默认流 |
| ONVIF-MEDIA-005 编码参数读取 | 设备 · 2 | 已实现且已验证 · OnvifMedia.encoder、options | 编码配置适配器 · 主辅分辨率和帧率固定 | Onvif-Proxy #8 扩展构建 / Onvif-Proxy | TC-ONVIF-MEDIA-005 Mock 契约核对配置、分辨率、编码、码率和选项与模拟源一致。原专项观察项为读取配置与 Profile 及实际帧匹配，选项未超出编码器能力 |
| ONVIF-MEDIA-006 编码参数写入 | 设备 · 3 | 已实现且已验证 · SharedCamera.bitrate、DeviceMedia.settings、Video.Block | 编码配置适配器 · 可写项为码率上限 64 至 2048 kbps | Onvif-Proxy #8 扩展构建 / 编码器和 SDK | TC-ONVIF-MEDIA-006 Mock 契约核对写入、读回、重绑及忙碌冲突，越界值不生效。原专项观察项为写后回读、重启验证，再独立解码。无效输入不干扰已有流 |
| ONVIF-MEDIA-007 Media2 配置枚举 | 设备 · 2 | 已实现且已验证 · OnvifMedia.profile、GetProfiles | Media2 适配器 · 支持 All、VideoSource、VideoEncoder 和 PTZ | Onvif-Proxy #8 扩展构建 / Onvif-Proxy | TC-ONVIF-MEDIA-007 Mock 契约核对Media2 按 Token 和 Type 过滤，Media1 只暴露 H.264。原专项观察项为按 Type 和 Token 过滤，Media1 旧客户端继续可用 |
| ONVIF-MEDIA-008 Media2 视频选流 | 设备 · 2 | 已实现且已验证 · OnvifMedia.dispatch、SharedCamera.stream | Media2 适配器 · 单播 RTSP 选流，未进行媒体解码 | Onvif-Proxy #8 扩展构建 / SDK 与 H.265 解码器 | TC-ONVIF-MEDIA-008 Mock 契约核对按 Protocol 和 ProfileToken 返回 H.265 对应 URI，非法协议拒绝。原专项观察项为用 Protocol 和 ProfileToken 取得 Uri，实解 H.265，错误协议拒绝 |
| ONVIF-MEDIA-009 设备快照 | 设备 · 2 | 已实现且已验证 · OnvifMedia.snapshot、SharedCamera.jpeg | 快照出口 · 30 秒一次性授权，使用二进制替身 | Onvif-Proxy #8 扩展构建 / 帧缓存及 HTTP 服务 | TC-ONVIF-MEDIA-009 Mock 契约核对授权首次返回 JPEG 字节及采集时间，复用、旧代、未知令牌拒绝。原专项观察项为取 JPEG 并解码确认通道和采集时间，错误 token 无图像 |
| ONVIF-MEDIA-010 成像选项与查询 | 设备 · 3 | 已实现且已验证 · OnvifMedia.image、SharedCamera.image | 成像配置 · 亮度、对比度、饱和度三个整数项 | Onvif-Proxy #8 扩展构建 / Onvif-Proxy | TC-ONVIF-MEDIA-010 Mock 契约核对按源查询选项和当前值，未知来源拒绝。原专项观察项为按视频源读取当前值和有效范围，未知源拒绝 |
| ONVIF-MEDIA-011 成像参数调整 | 设备 · 3 | 已实现且已验证 · SharedCamera.image、Video.Picture、Video.Block | 成像配置和滤镜 · 取值 0 至 100，FFmpeg 画面联动未作视觉检测 | Onvif-Proxy #8 扩展构建 / SDK 和媒体引擎 | TC-ONVIF-MEDIA-011 Mock 契约核对局部写入保留其他项，越界不生效，通道隔离。原专项观察项为写后读回，超界值不生效，启用画面联动时核对同素材亮度变化 |
| ONVIF-MEDIA-013 设备源读者隔离 | 设备 · 2 | 已实现但未验证 · RtspServer.Client 和 Stream | 设备 RTSP 出口 · 双读者接收与释放未实测 | 沿用现有入口 / 两个独立读者 | TC-ONVIF-MEDIA-013 直接连接源，停一个读者时另一路可解，最后关闭只释放本次资源 |

## T-ONVIF-REPLAY

**主阶段 2 · P1 · [录像与回放服务](../protocols/onvif/recording-and-replay.md)** · 依赖 [T-ONVIF-MEDIA](#t-onvif-media)、[T-MEDIA-ARCHIVE](#t-media-archive)

将 Search 和 Replay 映射到同一通道索引，区分整段和按 UTC 定位，阶段 3 再接实际录像任务。

检索与独立 PLAY 窗口命中正确片段，两个读者进度隔离。双协议另验。

| 范围 | 归属 · 阶段 | 状态与实现 | 负责模块与改动 | 依赖或复用点 | 独立验收 |
| --- | --- | --- | --- | --- | --- |
| ONVIF-REPLAY-001 录像服务发现 | 设备 · 2 | 已实现且已验证 · OnvifOptions.resolve 和 SDK Config | 录像能力适配器 · 未实测外置 RTSP 发布者 | 按 OnvifServer.Config 动态启用 / 授权归档源 | TC-ONVIF-REPLAY-001 未配置时不声明，配置固定 URI 后仅 Recording 和 Replay，再加区间才有 Search |
| ONVIF-REPLAY-002 录像列表与配置 | 设备 · 2 | 已实现且已验证 · SDK OnvifReplay | 录像目录适配器 · 仅单记录令牌 | SDK 固定 lab-replay / 配对或支持录像的 SDK | TC-ONVIF-REPLAY-002 核对返回 token 和来源，按 token 回查同一配置，不存在的记录拒绝 |
| ONVIF-REPLAY-003 录像覆盖信息 | 设备 · 2 | 已实现且已验证 · DeviceMedia.rtspClip 与 SDK OnvifRecordingSearch | 录像目录适配器 · 单片，未核对解码时长 | OnvifRecordingSearch.dispatch / 片段索引 | TC-ONVIF-REPLAY-003 按记录读回轨道和最早、最晚时间，与已封存文件比对，暂存文件不可见 |
| ONVIF-REPLAY-004 开始检索 | 设备 · 2 | 已实现且已验证 · SDK OnvifRecordingSearch | 检索适配器 · 仅支持全量和 token 过滤 | RecordingClient.search 与 OnvifRecordingSearch / 已封存索引 | TC-ONVIF-REPLAY-004 合法 Scope 和 KeepAliveTime 获独立 SearchToken，错误参数不占用搜索会话 |
| ONVIF-REPLAY-005 结果分页与时间过滤 | 设备 · 2 | 已实现且已验证 · OnvifRecordingSearch、SharedRecordings | 检索适配器 · 服务按源和录像过滤，UTC 相交由客户端计算 | Onvif-Proxy #8 扩展构建 / 多段归档及上游扩展 | TC-ONVIF-REPLAY-005 Mock 契约核对分页快照、过滤、过期、空洞与半开区间一致。原专项观察项为分页完成后对照半开区间交集，空洞与相邻边界无命中，无重项或遗漏 |
| ONVIF-REPLAY-006 结束检索和到期回收 | 设备 · 2 | 已实现且已验证 · SDK OnvifRecordingSearch | 检索会话 · 丢包和并发检索未测 | RecordingClient.SearchSession.close 与 OnvifRecordingSearch / 独立 SOAP 客户端 | TC-ONVIF-REPLAY-006 完成及中断后 EndSearch 释放，过期 token 被拒，其他查询仍可读 |
| ONVIF-REPLAY-007 映射回放地址 | 设备 · 2 | 已实现且已验证 · OnvifOptions.resolve 与 SDK OnvifReplay | 录像地址解析器 · URI 不代表实际媒体可读 | RecordingClient.replayUri 与 OnvifReplay / 同主机 RTSP 出口 | TC-ONVIF-REPLAY-007 仅命中令牌返回对应归档的地址，未完成或无匹配时不打开直播 |
| ONVIF-REPLAY-008 整段归档解码 | 设备 · 2 | 已实现但未验证 · DeviceMedia.rtspClip 和 RtspServer | 有限归档发布者 · 整片解码与 EOF 未实测 | SDK 负责地址发现 / RTSP 服务和独立解码器 | TC-ONVIF-REPLAY-008 从实际 URI 解至 EOF，逐帧校验颜色或摘要，读者与发布进程释放 |
| ONVIF-REPLAY-009 指定 UTC 窗口回放与定位 | 设备 · 2 | 已实现且已验证 · OnvifReplay、ReplayRequest、Stream | 回放会话与媒体出口 · 支持正向连续片段，使用模拟帧时钟 | Onvif-Proxy #8 扩展构建 / 具备定时回放的 RTSP 双端 | TC-ONVIF-REPLAY-009 Mock 契约核对轨道、UTC 请求和响应对应，重新定位后不返回旧标记。原专项观察项为独立核对 Range、响应与解码帧内 UTC，重新定位后旧帧不出现 |
| ONVIF-REPLAY-010 设备录像任务查询 | 设备 · 3 | 已实现且已验证 · OnvifBinding 受管目录与 SDK OnvifRecordingJob | 录像任务适配器 · 需要认证与专属空目录 | OnvifRecordingJob 与 RecordingClient.jobs / 凭据与独立目录 | TC-ONVIF-REPLAY-010 列出已配置任务并回查配置，任务和记录令牌分离且正确关联 |
| ONVIF-REPLAY-011 设备录像控制及回读 | 设备 · 3 | 已实现且已验证 · OnvifRecordingJob、SharedRecordings、Archive | 录像任务适配器 · 需鉴权，验证作业契约和索引，不写实片 | Onvif-Proxy #8 扩展构建 / FFmpeg、FFprobe 和独立目录 | TC-ONVIF-REPLAY-011 Mock 契约核对任务启动、停止、读回与错误传播，未封片不可检索。原专项观察项为Active 后确认有数据，Idle 后核对封存、可检索及可解码，失败不暴露半文件 |
| ONVIF-REPLAY-012 同一通道双协议共用录像库 | 设备 · 2 | 已实现且已验证 · RecordingProvider、DeviceMedia.continuous、Archive | 统一录像索引 · 启用 recordings，共用设备本地封片索引 | Onvif-Proxy #8 扩展构建 / Onvif-Proxy 与录像引擎 | TC-ONVIF-REPLAY-012 Mock 契约核对两个协议读同一时间点的素材与帧标记，空洞一致且独立释放。原专项观察项为两协议取同一 UTC 秒对应相同画面标记，空洞一致，停止一路不删另一路在读文件 |

## T-GB-CONFIG

**主阶段 3 · P1 · [配置与远控](../protocols/gb28181/device-control.md)** · 依赖 [T-GB-QUERY](#t-gb-query)

只读 BasicParam 可先行，写入和重启检查文件快照，布撤防、复位与录像控制分别接通。

参数重启后可读，越界保持旧值，手动和计划录像能查到新片。

| 范围 | 归属 · 阶段 | 状态与实现 | 负责模块与改动 | 依赖或复用点 | 独立验收 |
| --- | --- | --- | --- | --- | --- |
| GB-CONFIG-001 设备配置查询 | 设备 · 1 | 已实现但未验证 · GbCommands.query | 配置读取 · BasicParam 和 VideoRecordPlan，其他类型未接 | DeviceConfigDownloadResponse / 设备配置 | TC-GB-CONFIG-001 BasicParam 与运行版本对应 |
| GB-CONFIG-002 基础参数修改 | 设备 · 3 | 已实现但未验证 · GbCommands.control、VirtualDevice.configure | 配置写入 · 需核持久化与租期切换 | DeviceConfigControlMessageHandler / 配置存储 | TC-GB-CONFIG-002 改名写后读回，重启保留，非法值整组拒绝 |
| GB-CONFIG-003 远程重启 | 设备 · 3 | 已实现但未验证 · GbService.message、VirtualDevice.Boot.reboot | 设备生命周期 · 未验跨重启重复投递 | DeviceControlTeleBoot / SIP 上级 | TC-GB-CONFIG-003 重复控制只增一代，重注册后身份一致 |
| GB-CONFIG-004 布防 | 设备 · 3 | 已实现但未验证 · GbCommands.control、VirtualDevice.Boot.change | 布防控制 · 需注入事件核布防 | DeviceControlGuard / 事件引擎 | TC-GB-CONFIG-004 结果成功后状态可读，注入事件可达 |
| GB-CONFIG-005 撤防 | 设备 · 3 | 已实现但未验证 · GbCommands.control、VirtualDevice.Boot.change | 布防控制 · 需注入事件核撤防 | DeviceControlGuard / 事件引擎 | TC-GB-CONFIG-005 撤防后指定布防类事件被抑制 |
| GB-CONFIG-006 报警复位 | 设备 · 3 | 已实现但未验证 · GbCommands.control、GbEvents | 告警控制 · 仅支持已映射的报警类型 | DeviceControlAlarm / 事件引擎 | TC-GB-CONFIG-006 仅匹配方式和类型的锁存被清除 |
| GB-CONFIG-007 启动手动录像 | 设备 · 3 | 已实现但未验证 · GbCommands.control、Archive.start | 录像控制 · 实际成片待验 | DeviceControlRecordCmd / 录像引擎 | TC-GB-CONFIG-007 响应后写入量递增，重复请求不重复建段 |
| GB-CONFIG-008 停止手动录像 | 设备 · 3 | 已实现但未验证 · GbCommands.control、Archive.cancel | 录像控制 · 停录和检索分开，待验封片 | DeviceControlRecordCmd / 录像引擎 | TC-GB-CONFIG-008 封口后检索到本段并解码末帧 |
| GB-CONFIG-009 强制关键帧 | 设备 · 3 | 已实现但未验证 · DeviceMedia.keyframe、Stream.control / video | 关键帧调度 · 仅当前直播，唤醒下一帧并校验 IDR、SPS、PPS，未验对端解码 | DeviceControlMessageHandler 匹配 IFameCmd / Sip-Proxy 和编码器 | TC-GB-CONFIG-009 标准指令与兼容指令分别取到新关键帧 |
| GB-CONFIG-010 录像计划 | 设备 · 3 | 已实现但未验证 · GbPlan、VirtualDevice.Boot.change、Archive.schedule | 计划管理 · 仅主码流，跨日与重启恢复未验 | VideoRecordPlanConfig / 录像引擎 | TC-GB-CONFIG-010 跨日计划定时开停并生成两侧正确时间索引 |

## T-GB-PTZ

**主阶段 3 · P1 · [云台、镜头和预置位](../protocols/gb28181/ptz.md)** · 依赖 [T-GB-CATALOG](#t-gb-catalog)

解析镜头与控制字节；按单调时钟推进姿态；实现预置、巡航、扫描与超时停止。

停止后姿态稳定，重复相对命令不重复移动。

| 范围 | 归属 · 阶段 | 状态与实现 | 负责模块与改动 | 依赖或复用点 | 独立验收 |
| --- | --- | --- | --- | --- | --- |
| GB-PTZ-001 基础方向 | 设备 · 3 | 已实现但未验证 · GbPtz.decode、CameraHead.tick | 云台状态 · 需核轴向及限位 | PTZInstructionFormat / 通道模型 | TC-GB-PTZ-001 四方向分别改变目标轴并受限位保护 |
| GB-PTZ-002 组合方向 | 设备 · 3 | 已实现但未验证 · GbPtz.decode、CameraHead.tick | 云台状态 · 需核正交和冲突指令 | PTZInstructionBuilder / 通道模型 | TC-GB-PTZ-002 斜向同时改变两轴，反向冲突拒绝 |
| GB-PTZ-003 变倍 | 设备 · 3 | 已实现但未验证 · GbPtz.decode、CameraHead.tick | 云台状态 · 需核倍率与边界 | PTZInstructionFormat / 通道模型 | TC-GB-PTZ-003 放大缩小单调且不越界 |
| GB-PTZ-004 聚焦 | 设备 · 3 | 已实现但未验证 · GbPtz.decode、CameraHead.tick | 镜头状态 · 需核焦距读回 | PTZInstructionFormat / 通道模型 | TC-GB-PTZ-004 方向反转后焦点反向，40 停止 |
| GB-PTZ-005 光圈 | 设备 · 3 | 已实现但未验证 · GbPtz.decode、CameraHead.tick | 镜头状态 · 需核光圈读回 | PTZInstructionFormat / 通道模型 | TC-GB-PTZ-005 开合改变目标字段且不改变方位 |
| GB-PTZ-006 停止 | 设备 · 3 | 已实现但未验证 · GbPtz.decode、CameraHead.stop | 云台状态 · 需核 PTZ 与 FI 分轴停止 | DeviceControlPtz / 通道模型 | TC-GB-PTZ-006 停后两次读数相同，旧定时器无效 |
| GB-PTZ-007 设置预置位 | 设备 · 3 | 已实现但未验证 · GbPtz.decode、CameraHead.command | 预置位 · 需核写入、重试及恢复 | PTZInstructionBuilder / 配置存储 | TC-GB-PTZ-007 同编号再次设置只更新一次 |
| GB-PTZ-008 预置位查询 | 设备 · 3 | 已实现但未验证 · GbPtz.read | 预置位 · 需核列表和通道归属 | PresetQueryResponse / 独立 SIP 上级 | TC-GB-PTZ-008 编号和名称与保存结果一致 |
| GB-PTZ-009 调用预置位 | 设备 · 3 | 已实现但未验证 · GbPtz.decode、CameraHead.go | 预置位 · 需核姿态返回 | PTZInstructionBuilder / 配置存储 | TC-GB-PTZ-009 离开后调用回到保存位置和倍率 |
| GB-PTZ-010 删除预置位 | 设备 · 3 | 已实现但未验证 · GbPtz.decode、CameraHead.command | 预置位 · 需核引用拒绝 | PTZInstructionBuilder / 配置存储 | TC-GB-PTZ-010 删除后列表无此项，再调用不移动 |
| GB-PTZ-011 巡航 | 设备 · 3 | 已实现但未验证 · GbPtz.decode、CameraHead.tick | 巡航调度 · 需核巡航序列和驻留 | PTZInstructionFormat / 预置位 | TC-GB-PTZ-011 按序访问两点，驻留可量测，停止无后续动作 |
| GB-PTZ-012 自动扫描 | 设备 · 3 | 已实现但未验证 · GbPtz.decode、CameraHead.tick | 扫描调度 · 需核扫描边界与停止 | PTZInstructionFormat / 云台模型 | TC-GB-PTZ-012 到左右边界换向且停止生效 |
| GB-PTZ-013 辅助开关 | 设备 · 3 | 已实现但未验证 · GbPtz.decode、CameraHead.command | 辅助控制 · 支持二值开关，未验雨刷 | PTZInstructionFormat / 通道模型 | TC-GB-PTZ-013 指定开关正确变化，重复包不重复步进 |
| GB-PTZ-014 巡航信息 | 设备 · 3 | 已实现但未验证 · GbPtz.read | 巡航调度 · 需核列表与明细一致 | CruiseTrackResponse / 独立对端 | TC-GB-PTZ-014 列表与轨迹明细点序一致 |
| GB-PTZ-015 精准位置 | 设备 · 3 | 已实现但未验证 · GbPtz.position | 云台状态 · 需核虚拟角度和倍率量纲 | PTZPositionResponse / 独立 SIP 上级 | TC-GB-PTZ-015 运动中变化，停止后稳定 |

## T-ONVIF-PTZ

**主阶段 3 · P1 · [云台与预置位](../protocols/onvif/ptz.md)** · 依赖 [T-ONVIF-DEVICE](#t-onvif-device)

复用 SDK 云台、坐标转换和预置位，接通状态接口后再验跨协议停止。

单协议可移动、停止、读回，另一相机不变。共享姿态另验。

| 范围 | 归属 · 阶段 | 状态与实现 | 负责模块与改动 | 依赖或复用点 | 独立验收 |
| --- | --- | --- | --- | --- | --- |
| ONVIF-PTZ-001 云台状态 | 设备 · 3 | 已实现且已验证 · OnvifServer 加载 SDK 的 PTZ 服务 | 云台状态端口 · 仅 SDK 本机状态，未与国标共享 | PtzClient.status 与 OnvifPtz / 独立 SOAP 客户端 | TC-ONVIF-PTZ-001 main 操作后用 sub 读回对应位置，停止后为 IDLE |
| ONVIF-PTZ-002 绝对移动 | 设备 · 3 | 已实现且已验证 · SDK OnvifPtz.move | 云台状态端口 · 仅 SDK 本机状态，未与国标共享 | PtzClient.absoluteMove / 独立 SOAP 客户端 | TC-ONVIF-PTZ-002 移至指定 Position 后读取三轴值，误差各小于 0.02 |
| ONVIF-PTZ-003 相对移动 | 设备 · 3 | 已实现且已验证 · SDK OnvifPtz.move | 云台状态端口 · 仅 SDK 本机状态，未与国标共享 | PtzClient.relativeMove / 独立 SOAP 客户端 | TC-ONVIF-PTZ-003 sub 发送 Translation，main 读值等于原值与位移之和，测试点不触边 |
| ONVIF-PTZ-004 连续移动 | 设备 · 3 | 已实现且已验证 · SDK OnvifPtz.continuous | 云台状态端口 · 仅 SDK 本机状态，未与国标共享 | PtzClient.continuousMove / 独立 SOAP 客户端 | TC-ONVIF-PTZ-004 给定正向速度和 2 秒超时，观察 MOVING 和位移增长 |
| ONVIF-PTZ-005 云台停止 | 设备 · 3 | 已实现且已验证 · SDK OnvifPtz.stop | 云台状态端口 · 仅 SDK 本机状态，未与国标共享 | PtzClient.stop / 独立 SOAP 客户端 | TC-ONVIF-PTZ-005 双标志为真，停止后两次采样相隔 120 ms 无持续漂移 |
| ONVIF-PTZ-006 设置预置点 | 设备 · 3 | 已实现且已验证 · SDK OnvifPtz.setPreset | 预置点映射 · 仅 SDK 本机状态，未与国标共享 | PtzClient.setPreset / 独立 SOAP 客户端 | TC-ONVIF-PTZ-006 静止时省略 token 新建，返回标识可被另一 profile 查到 |
| ONVIF-PTZ-007 查询预置点 | 设备 · 3 | 已实现且已验证 · SDK OnvifPtz.presets | 预置点映射 · 仅 SDK 本机状态，未与国标共享 | PtzClient.presets / 独立 SOAP 客户端 | TC-ONVIF-PTZ-007 写入后从 sub 核对 token 和带特殊字符的名称 |
| ONVIF-PTZ-008 调用预置点 | 设备 · 3 | 已实现且已验证 · SDK OnvifPtz.gotoPreset | 预置点映射 · 仅 SDK 本机状态，未与国标共享 | PtzClient.gotoPreset / 独立 SOAP 客户端 | TC-ONVIF-PTZ-008 离开预置位置再调用，读回预期水平位置，删除后调用被拒 |
| ONVIF-PTZ-009 删除预置点 | 设备 · 3 | 已实现且已验证 · SDK OnvifPtz.removePreset | 预置点映射 · 仅 SDK 本机状态，未与国标共享 | PtzClient.removePreset / 独立 SOAP 客户端 | TC-ONVIF-PTZ-009 读回列表不含原 token，错误调用不改变姿态 |
| ONVIF-PTZ-010 节点与配置查询 | 设备 · 3 | 已实现且已验证 · SDK OnvifPtz | 云台能力目录 · 仅 SDK 本机状态，未与国标共享 | OnvifPtz.dispatch / 独立 SOAP 客户端 | TC-ONVIF-PTZ-010 令牌、配置、节点一致，核对超时和坐标范围，错误令牌失败 |
| ONVIF-PTZ-011 缺轴、超时保护与运动中写入 | 设备 · 3 | 已实现且已验证 · OnvifPtz、CameraHead | 云台状态端口 · 独立计时，按模拟时钟验收 | Onvif-Proxy #8 扩展构建 / Onvif-Proxy | TC-ONVIF-PTZ-011 Mock 契约核对省略轴继续、零速停止、超时停车，移动中预置写入被拒。原专项观察项为省略轴保留运动，显式零停止，移动中写预置失败，超时自动停 |
| ONVIF-PTZ-012 双协议共享姿态及预置点 | 设备 · 3 | 已实现且已验证 · PtzPort、SharedControls、CameraHead | 设备云台及持久化 · GB 端使用已解析命令对象 | Onvif-Proxy #8 扩展构建 / 双协议适配器 | TC-ONVIF-PTZ-012 Mock 契约核对跨协议移动与停止共享姿态，预置编号与令牌映射可恢复。原专项观察项为国标移动后 SOAP 读回同一位置，切换协议停住，重启后预置点仍存在 |

## T-GB-EVENT

**主阶段 3 · P1 · [事件与订阅](../protocols/gb28181/subscription-and-events.md)** · 依赖 [T-GB-CATALOG](#t-gb-catalog)

对话化订阅表、续订和退订；接入目录、告警与定位边沿；加慢订阅隔离。

独立端核对首报、去重、恢复、到期及停机无残留。

| 范围 | 归属 · 阶段 | 状态与实现 | 负责模块与改动 | 依赖或复用点 | 独立验收 |
| --- | --- | --- | --- | --- | --- |
| GB-EVENT-001 目录订阅 | 设备 · 3 | 已实现但未验证 · GbEvents.subscribe、GbEvents.catalog | 订阅管理 · 需核首包及差量 | SubscribeCatalogQueryMessageHandler / SIP 上级 | TC-GB-EVENT-001 首次通知异常目录，后续只发差量 |
| GB-EVENT-002 报警订阅 | 设备 · 3 | 已实现但未验证 · GbBindings、GbEvents.subscribe / alarm | 订阅管理 · 仅显式部署的一至四个上级，未验筛选通知与重订 | SubscribeAlarmQueryMessageHandler / 事件引擎 | TC-GB-EVENT-002 两个上级不同筛选，各自只收符合条件事件 |
| GB-EVENT-003 移动订阅 | 设备 · 3 | 已实现但未验证 · GbEvents.reportPosition | 订阅管理 · 需核周期与独立取消 | SubscribeMobilePositionQueryMessageHandler / 轨迹引擎 | TC-GB-EVENT-003 按各自周期发送，取消一方不影响另一方 |
| GB-EVENT-004 续订 | 设备 · 3 | 已实现但未验证 · GbEvents.subscribe | 订阅管理 · 需验证重复续订 | SubscribeRegistry 仅按设备键 / SIP 上级 | TC-GB-EVENT-004 新 CSeq 续期，同包重放不重复延长 |
| GB-EVENT-005 退订 | 设备 · 3 | 已实现但未验证 · GbEvents.subscribe、GbEngine.notify | 订阅管理 · 需核终止及后续静默 | unsubscribe 属于订阅方 / SIP 上级 | TC-GB-EVENT-005 最后通知后静默，旧续订不能复活 |
| GB-EVENT-006 自然到期 | 设备 · 3 | 已实现但未验证 · GbEvents.tick | 订阅管理 · 到期精度受调度影响 | 需对话支持 / SIP 上级 | TC-GB-EVENT-006 超时取消计时，续期与到期互斥 |
| GB-EVENT-007 对话内事件 | 设备 · 3 | 已实现但未验证 · GbEvents.send、GbEngine.notify | 事件适配 · 需对端观察双 tag 和 Event | sendCatalogChangeNotify 用 MESSAGE / Sip-Proxy | TC-GB-EVENT-007 对端实际收到 NOTIFY，误路由拒绝，重发不重复消费 |
| GB-EVENT-008 主动报警 | 设备 · 3 | 已实现但未验证 · GbEvents.alarm、GbEvents.acknowledge | 报警状态 · 需实包核 SIP 与业务回执 | DeviceAlarmNotify / 独立 SIP 上级 | TC-GB-EVENT-008 独立上级核同一事件的重传关联、级别与时间，设备不重复生成事件 |
| GB-EVENT-009 报警恢复 | 设备 · 3 | 已实现但未验证 · GbEvents.changed、VirtualDevice.Boot.change | 事件引擎 · 无通用恢复码，需对端核复位行为 | SDK 只处理报文 / 设备告警开关 | TC-GB-EVENT-009 按类型恢复，设备报警锁存等待复位 |
| GB-EVENT-010 历史报警查询 | 设备 · 3 | 已实现且已验证 · AlarmHistoryXml、AlarmHistoryRequests、GbAlarmHistory | 报警索引 · 仅双方约定 sip-proxy-1，每绑定每代最近 256 条。旧 Query Alarm 和网关不切换 | Sip-Proxy #82 可选扩展 / Sip-Proxy AlarmHistory 双端约定 | TC-GB-EVENT-010 Mock 契约核对显式扩展的时间、方式、空集、分页、乱序和拒绝路径通过。原专项观察项为取得契约后按时间及方式核对集合 |
| GB-EVENT-011 精准位置变化 | 设备 · 3 | 已实现但未验证 · GbEvents.reportPosition | 订阅管理 · 需核位移变化及停止 | SubscribePtzPositionQueryMessageHandler / 云台状态 | TC-GB-EVENT-011 订阅中位置可见，到期不再发送 |

## T-ONVIF-EVENT

**主阶段 3 · P1 · [事件订阅与拉取](../protocols/onvif/events.md)** · 依赖 [T-ONVIF-DEVICE](#t-onvif-device)

复用 PullPoint 订阅，按订阅隔离游标并对接设备告警源。

单协议核对起止、空拉、续退订、到期和回收，双协议事件另验。

| 范围 | 归属 · 阶段 | 状态与实现 | 负责模块与改动 | 依赖或复用点 | 独立验收 |
| --- | --- | --- | --- | --- | --- |
| ONVIF-EVENT-001 创建订阅 | 设备 · 3 | 已实现且已验证 · SDK OnvifEvents | 事件订阅适配器 · 仅 SDK 合成 motion 消息 | EventClient.subscribe / 独立 SOAP 客户端 | TC-ONVIF-EVENT-001 取得合法 SubscriptionReference 和有效租期，后续对订阅地址实际拉取 |
| ONVIF-EVENT-002 事件拉取与恢复 | 设备 · 3 | 已实现且已验证 · SDK OnvifEvents.pull | 事件订阅适配器 · 仅 SDK 合成 motion 消息 | EventClient.pull / 独立 SOAP 客户端 | TC-ONVIF-EVENT-002 第一次按序获得 true 与 false，下一次无新事件返回空列表 |
| ONVIF-EVENT-003 续订 | 设备 · 3 | 已实现且已验证 · SDK OnvifEvents.renew | 订阅租约 · 仅 SDK 合成 motion 消息 | EventClient.renew / 独立 SOAP 客户端 | TC-ONVIF-EVENT-003 同一订阅续期后 TerminationTime 推进，地址保持可用 |
| ONVIF-EVENT-004 主动退订 | 设备 · 3 | 已实现且已验证 · SDK OnvifEvents.unsubscribe | 订阅租约 · 仅 SDK 合成 motion 消息 | EventClient.unsubscribe / 独立 SOAP 客户端 | TC-ONVIF-EVENT-004 退订后原地址拉取被拒，订阅回收 |
| ONVIF-EVENT-005 自然过期与重新订阅 | 设备 · 3 | 已实现且已验证 · SDK OnvifEvents.active | 订阅租约 · 仅 SDK 合成 motion 消息 | SDK 有到期清理逻辑 / 独立 SOAP 客户端 | TC-ONVIF-EVENT-005 不续订至过期，原地址不可用，新建地址可拉取，旧等待者退出 |
| ONVIF-EVENT-006 事件主题查询与过滤 | 设备 · 3 | 已实现且已验证 · EventFilter、OnvifEvents | 事件主题表 · ConcreteSet 和来源相等过滤子集 | Onvif-Proxy #8 扩展构建 / Onvif-Proxy | TC-ONVIF-EVENT-006 Mock 契约核对按主题和来源过滤，未支持主题拒绝。原专项观察项为公布主题能被订阅，只收匹配来源，未知主题不建立订阅 |
| ONVIF-EVENT-007 订阅状态同步 | 设备 · 3 | 已实现且已验证 · EventSource、SharedControls | 属性快照 · 以设备当前属性快照为准 | Onvif-Proxy #8 扩展构建 / Onvif-Proxy | TC-ONVIF-EVENT-007 Mock 契约核对同步点返回当前活动和恢复状态，清除旧队列。原专项观察项为运动进行中同步返回 Initialized=true，结束后重同步为 false |
| ONVIF-EVENT-008 动态告警和跨协议关联 | 设备 · 3 | 已实现且已验证 · SharedControls、GbEvents、EventClient | 事件总线适配器 · 检查模拟来源和 UTC，不接平台 | Onvif-Proxy #8 扩展构建 / Onvif-Proxy 与国标适配器 | TC-ONVIF-EVENT-008 Mock 契约核对通知含来源、UTC 和事件标识，恢复可关联且设备隔离。原专项观察项为只触发 D7 并恢复，独立客户端按序拉取，两协议核对源和 UTC，D8 不串 |
| ONVIF-EVENT-009 拉取背压与订阅隔离 | 设备 · 3 | 已实现且已验证 · OnvifEvents、ExtendedStartup.contribute | 事件队列与计量 · 每批上限 16，溢出后可请求重新同步 | Onvif-Proxy #8 扩展构建 / 独立并发消费者 | TC-ONVIF-EVENT-009 Mock 契约核对请求 17 条分批返回，拥塞计数、退订及等待者隔离。原专项观察项为请求大于可提供条数时按规范分批返回，取消一端不阻塞其他操作 |

## T-GB-GPS

**主阶段 3 · P1 · [轨迹上报](../protocols/gb28181/mobile-position.md)** · 依赖 [T-GB-EVENT](#t-gb-event)

保留固定坐标；实现路径插值和时区转换；按绑定控制单点或列表投影。

轨迹方向、采样间隔和订阅期限与上级记录相符。

| 范围 | 归属 · 阶段 | 状态与实现 | 负责模块与改动 | 依赖或复用点 | 独立验收 |
| --- | --- | --- | --- | --- | --- |
| GB-GPS-001 固定位置 | 设备 · 3 | 已实现但未验证 · GbCommands.positions、GbEvents.changed | 位置报告 · 需核独立事务和时区 | MobilePositionNotify / SIP 上级 | TC-GB-GPS-001 对端核对时间、经纬度、身份及 SN |
| GB-GPS-002 一次位置请求 | 设备 · 3 | 已实现但未验证 · GbCommands.query、GbCommands.positions | 位置查询 · 单次回 Notify，未验对端消费 | DeviceMobileQueryMessageClientHandler / 平台确认 | TC-GB-GPS-002 与周期订阅区分，一次请求不永久建租约 |
| GB-GPS-003 轨迹移动 | 设备 · 3 | 已实现但未验证 · Track、GbCommands.positions | 轨迹引擎 · 速度和时刻已接入，镜头方位缺值省略 | 单点 DTO / 合成时钟 | TC-GB-GPS-003 轨迹转弯和停止时方向速度正确 |
| GB-GPS-004 位置列表 | 设备 · 3 | 已实现但未验证 · GbCommands.positions、VirtualDevice.Boot.tick | 位置适配 · 2022 按显式通道路线组装多项，未验独立采样和读回 | MobilePositionNotify 仅顶层坐标 / Sip-Proxy | TC-GB-GPS-004 两项位置独立采集时间及坐标均可回读 |

## T-MEDIA-AUDIO

**主阶段 3 · P2 · [音频管道](../media/ps-rtp.md)** · 依赖 [T-MEDIA-RTP](#t-media-rtp)、[T-MEDIA-SESSION](#t-media-session)

增加合成音调、采样时钟和双向收发；记录脉冲与画面误差。

两向音频可辨，停止后无残留且音画偏差可复核。

| 范围 | 归属 · 阶段 | 状态与实现 | 负责模块与改动 | 依赖或复用点 | 独立验收 |
| --- | --- | --- | --- | --- | --- |
| MEDIA-AUDIO-001 合成音频 | 设备 · 3 | 已实现但未验证 · Packets.tone / Stream.audio | AudioSource · 未验频率和节律 | FFmpeg 音源待接 / 合成音调 | TC-MEDIA-AUDIO-001 独立端解出节律和预期频率 |
| MEDIA-AUDIO-002 双向音轨 | 设备 · 3 | 已实现但未验证 · Stream.audio / Transport.Udp | AudioSession · 限单声道 160 样本，未验双端 | 需双向管道 / 双端合成源 | TC-MEDIA-AUDIO-002 两端不同音调互收，任一端停后各自回收 |
| MEDIA-AUDIO-003 音画同步 | 设备 · 3 | 已实现但未验证 · DeviceMedia.firstVideoSlot / audioPhase、Rtcp | AudioClock · 只对合成标记做对齐，未验对端时钟及漂移 | 需复用器配合 / 闪屏样本 | TC-MEDIA-AUDIO-003 对照脉冲和画面，报告偏差与累计漂移 |

## T-GB-TALK

**主阶段 3 · P2 · [广播和对讲](../protocols/gb28181/audio-and-talk.md)** · 依赖 [T-MEDIA-AUDIO](#t-media-audio)、[T-GB-REG](#t-gb-reg)

分别处理广播反向邀请和上级 Talk，按方向协商并管理收发会话。

单向及双向分别收音，拒接、取消、重开均可回收。

| 范围 | 归属 · 阶段 | 状态与实现 | 负责模块与改动 | 依赖或复用点 | 独立验收 |
| --- | --- | --- | --- | --- | --- |
| GB-TALK-001 广播通知 | 设备 · 3 | 已实现但未验证 · GbDialogs.broadcast、GbDialogs.reverse | 语音编排 · 限预配置 SourceID，需核重复和拒绝 | BroadcastNotifyMessageHandler / 语音发送方 | TC-GB-TALK-001 SourceID 和 TargetID 对应，重复不双呼 |
| GB-TALK-002 广播收音 | 设备 · 3 | 已实现但未验证 · GbDialogs.connected、Stream.audio | 广播会话 · 需核来端过滤与解码 | sendInvitePlayCommand / PCMA 发送端 | TC-GB-TALK-002 设备收到可识别合成音且静音段正确 |
| GB-TALK-003 双流程对讲 | 设备 · 3 | 已实现但未验证 · GbDialogs.partner、Stream.audio | 语音编排 · 显式 pairAudio，两腿联动需实测 | 需组合两个对话 / 双向音频对端 | TC-GB-TALK-003 上下行用不同频率均可识别，终止无残留 |
| GB-TALK-004 单向 Talk | 设备 · 3 | 已实现但未验证 · GbOffer、Stream.audio | 直连语音 · 需核单向无反发 | InviteEntity.getInviteTalkBody / 单向 PCMA 测试端 | TC-GB-TALK-004 只接收对端 PCMA 且不反发 |
| GB-TALK-005 双向 Talk | 设备 · 3 | 已实现但未验证 · GbOffer、Stream.audio | 直连语音 · 需双端解码和 SSRC 隔离核对 | deviceInviteTalk 仅上级 / 双向音频测试端 | TC-GB-TALK-005 两方向分别解码和统计，错源无效 |
| GB-TALK-006 音频 RTP | 设备 · 3 | 已实现但未验证 · Stream.audio、Packets.decode | 音频收发 · 需核 20ms 和丢包后时钟 | 需媒体实现 / PCMA 编解码器 | TC-GB-TALK-006 每包 160 样本，丢包后时钟恢复 |
| GB-TALK-007 音画同步 | 设备 · 3 | 已实现但未验证 · DeviceMedia、Stream、Packets.ps / senderReport | 媒体时钟 · 未测独立客户端的音画偏差与漂移 | 需媒体实现 / 音视频解码端 | TC-GB-TALK-007 合成闪帧和脉冲偏移在约定阈值内 |
| GB-TALK-008 音频释放 | 设备 · 3 | 已实现但未验证 · GbDialogs.remove、Stream.finish | 音频会话 · 需核 BYE、音频超时与晚包 | ByeRequestProcessorClient / SIP 上级 | TC-GB-TALK-008 停止后无音频，端口可复用，迟到包不污染新会话 |

## T-CORE-FAULT

**主阶段 4 · P1 · [设备故障开关](../platform/fault-simulation.md)** · 依赖 [T-CORE-API](#t-core-api)

用本机动作模拟设备掉线、通道中断、断流和恢复。协议异常由独立对端或测试夹具产生。

目标恢复后可再点播，D8 对照不受影响，重启不恢复旧故障。

| 范围 | 归属 · 阶段 | 状态与实现 | 负责模块与改动 | 依赖或复用点 | 独立验收 |
| --- | --- | --- | --- | --- | --- |
| CORE-FAULT-001 设备局部异常与恢复 | 设备 · 4 | 已实现但未验证 · VirtualDevice、GbBinding、DeviceMedia.interrupt | 设备和通道动作 · 未在真实活动会话断流，未测对端超时和媒体重开 | 测试替身已有 / 隔离设备与对照组 | TC-CORE-FAULT-001 F03、F04、F12、F14 分别验证命中、恢复和隔离，其他用例按实际归属另测 |

## T-CORE-LOAD

**主阶段 4 · P2 · [批量启停与稳定性](../acceptance/performance.md)** · 依赖 [T-CORE-API](#t-core-api)

按配置展开设备、限制启动速率与并发，保留现有任务隔离。由外部对端验证实际接入、媒体和资源。

按选定范围核实真实身份和停止回收。大档与原生基准分别记录，不阻塞小批交付。

| 范围 | 归属 · 阶段 | 状态与实现 | 负责模块与改动 | 依赖或复用点 | 独立验收 |
| --- | --- | --- | --- | --- | --- |
| CORE-LOAD-001 批量信令 | 设备 · 4 | 已实现但未验证 · Coordinator、DeviceManager.bulk、GbBinding | Coordinator · 未做容量窗口验收，不沿用历史成绩 | 1.8.10 / 独立上级 | TC-CORE-LOAD-001 按窗比对真实身份，清理后复跑 |
| CORE-LOAD-002 原生 TCP | 测试 · 4 | 已实现但未验证 · loadtest/native-sip | NativeRuns · 本轮不发压，不计设备能力 | 专用制品 / Linux | TC-CORE-LOAD-002 单列制品、档位、连接、心跳与零残留 |
| CORE-LOAD-003 混跑与媒体 | 设备 · 4 | 已实现但未验证 · DeviceManager.bulk、DeviceMedia、Metrics | 批量设备与媒体 · 未做协议并发、收流及容量专项 | PR4 等 / 专用测试机 | TC-CORE-LOAD-003 选定档内各协议实际在线，独立接收端验证媒体并发窗口和回收 |

## 外部观察

保留原编号，只有另行安排[平台联调](../acceptance/voglander-integration.md)时才观察。

| 平台或媒体节点职责 | 对照编号 | 观察结果 |
| --- | --- | --- |
| ONVIF-DEVICE-010 平台网段访问策略 | TC-ONVIF-DEVICE-010 | 受控修改平台策略后对照允许与拒绝，设备参数保持不变 |
| MEDIA-RTSP-004 平台代理回收 | TC-MEDIA-RTSP-004 | 核对代理关闭且源按归属保留 |
| ONVIF-MEDIA-012 平台代理与停播清理 | TC-ONVIF-MEDIA-012 | 从 ZLM 输出解码后仅停本次 stream，代理和读者回收，其他读者继续 |
| ONVIF-REPLAY-013 平台云录像 | TC-ONVIF-REPLAY-013 | 设备录像服务关闭时仍可独立验证平台侧录制，云端结果不计设备录像 |
