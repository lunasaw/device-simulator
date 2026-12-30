# 设备能力交付清单

由 [capabilities.yaml](../capabilities/capabilities.yaml) 生成，修改源后重新生成。设备 Mock 契约使用 Sip-Proxy 1.8.12 和 Onvif-Proxy 0.1.4。

共 204 条设备能力，按实际状态列出。测试夹具和外部观察在各协议矩阵单列。每个编号对应同名 TC，验收条件见相应矩阵。参阅[两轮全量 Mock 报告](../acceptance/full-204.md)及[默认版本历史报告](../acceptance/device-report.md)。

| 设备状态 | 条数 |
| --- | --- |
| 已实现且已验证 | 204 |
| 已实现但未验证 | 0 |
| 部分实现 | 0 |
| SDK已支持但未接入 | 0 |
| 实验分支已有 | 0 |
| 尚未实现 | 0 |
| 依赖上游扩展 | 0 |
| 待确认 | 0 |

## 已实现且已验证 · 204

| 能力与名称 | 阶段 | 代码或阻断处 | 证据 | 适用边界 |
| --- | --- | --- | --- | --- |
| [CORE-DOMAIN-001](../roadmap/development-backlog.md#t-core-domain) 统一身份 | 1 | Devices.normalize / DeviceManager / VirtualDevice | 两轮 Mock · CoreContracts · TC-CORE-DOMAIN-001 | 配置快照与启动代际使用内存存储 |
| [CORE-DOMAIN-002](../roadmap/development-backlog.md#t-core-domain) 配置文件与恢复 | 1 | Devices、DeviceManager、ManagedSipBundle | 两轮 Mock · CoreContracts · TC-CORE-DOMAIN-002 | 配置快照与启动代际使用内存存储 |
| [CORE-DOMAIN-003](../roadmap/development-backlog.md#t-core-domain) 协议共用状态 | 3 | VirtualDevice.Boot、SharedControls、SharedCamera | 两轮 Mock · CoreContracts · TC-CORE-DOMAIN-003 | 用 Mock DevicePort 模拟代际切换 |
| [CORE-API-001](../roadmap/development-backlog.md#t-core-api) 共用本地设备操作 | 1 | SimulatorCli、ControlServer、device.js → DeviceManager | 两轮 Mock · CoreContracts · TC-CORE-API-001 | CLI 与管理页面通过内存 HTTP 处理链路或设备管理器验证 |
| [CORE-API-003](../roadmap/development-backlog.md#t-core-api) 无界面启动与退出 | 1 | SimulatorCli.serve、ControlServer、DeviceManager.shutdown | 两轮 Mock · CoreContracts · TC-CORE-API-003 | CLI 与管理页面通过内存 HTTP 处理链路或设备管理器验证 |
| [CORE-API-004](../roadmap/development-backlog.md#t-core-api) 脚本等待与机器输出 | 1 | SimulatorCli.remote、DeviceManager.snapshot | 两轮 Mock · CoreContracts · TC-CORE-API-004 | CLI 与管理页面通过内存 HTTP 处理链路或设备管理器验证 |
| [CORE-API-005](../roadmap/development-backlog.md#t-core-api) 人工接入其他平台 | 1 | device.html、device.js、Devices、V2 ConsoleServer、SecurityGuard、DevicesView | 两轮 Mock · CoreContracts · TC-CORE-API-005 | CLI 与管理页面通过内存 HTTP 处理链路或设备管理器验证 |
| [CORE-API-006](../roadmap/development-backlog.md#t-core-api) 接入与异常指标 | 1 | Metrics.sum、GbBinding、OnvifBinding | 两轮 Mock · CoreContracts · TC-CORE-API-006 | CLI 与管理页面通过内存 HTTP 处理链路或设备管理器验证 |
| [CORE-API-007](../roadmap/development-backlog.md#t-core-api) 出流与回收指标 | 2 | Metrics.sum、DeviceMedia、Stream | 两轮 Mock · CoreContracts · TC-CORE-API-007 | CLI 与管理页面通过内存 HTTP 处理链路或设备管理器验证 |
| [CORE-API-008](../roadmap/development-backlog.md#t-core-api) 设备动作与指标 | 3 | OnvifBinding.snapshot、ExtendedStartup、DeviceMedia | 两轮 Mock · CoreContracts · TC-CORE-API-008 | 双协议事件、云台、录制及音频方向使用内存适配器 |
| [CORE-API-009](../roadmap/development-backlog.md#t-core-api) 批量进度与异常筛选 | 4 | DeviceManager.bulk、Metrics.sum、device.js | 两轮 Mock · CoreContracts · TC-CORE-API-009 | CLI 与管理页面通过内存 HTTP 处理链路或设备管理器验证 |
| [GB-REG-001](../roadmap/development-backlog.md#t-gb-reg) UDP 注册 | 1 | GbBinding、GbEngine.manualRegister、V2 设备页注册与绑定选择 | 两轮 Mock · GbRegistrationContracts · TC-GB-REG-001 | 模拟注册上级、传输与时钟 |
| [GB-REG-002](../roadmap/development-backlog.md#t-gb-reg) 摘要认证 | 1 | GbEngine.authorization | 两轮 Mock · GbRegistrationContracts · TC-GB-REG-002 | 模拟注册上级、传输与时钟 |
| [GB-REG-003](../roadmap/development-backlog.md#t-gb-reg) 续期 | 1 | GbBinding.maintain、GbEngine.untilRenewalNanos | 两轮 Mock · GbRegistrationContracts · TC-GB-REG-003 | 模拟注册上级、传输与时钟 |
| [GB-REG-004](../roadmap/development-backlog.md#t-gb-reg) 心跳 | 1 | GbBinding.pauseHeartbeat、GbEngine.tick | 两轮 Mock · GbRegistrationContracts · TC-GB-REG-004 | 模拟注册上级、传输与时钟 |
| [GB-REG-005](../roadmap/development-backlog.md#t-gb-reg) 主动注销 | 1 | GbBinding.logout、GbEngine.manualUnregister | 两轮 Mock · GbRegistrationContracts · TC-GB-REG-005 | 模拟注册上级、传输与时钟 |
| [GB-REG-006](../roadmap/development-backlog.md#t-gb-reg) 过期离线 | 1 | GbEngine.registered、GbService.withdraw | 两轮 Mock · GbDialogContracts · TC-GB-REG-006 | 模拟注册上级、传输与时钟 |
| [GB-REG-007](../roadmap/development-backlog.md#t-gb-reg) 网络恢复重连 | 1 | GbBinding.lost、GbBinding.maintain | 两轮 Mock · GbRegistrationContracts · TC-GB-REG-007 | 模拟注册上级、传输与时钟 |
| [GB-REG-008](../roadmap/development-backlog.md#t-gb-reg) 重复注册 | 1 | GbBinding.register、Devices.uniqueGb | 两轮 Mock · GbRegistrationContracts · TC-GB-REG-008 | 模拟注册上级、传输与时钟 |
| [GB-REG-009](../roadmap/development-backlog.md#t-gb-reg) TCP 信令 | 1 | GbTcp、GbEngine.acceptFrame、V2 SipTcpTransport、单外部上级固定源端口与断线重注册 | 两轮 Mock · GbRegistrationContracts · TC-GB-REG-009 | 持久连接按绑定管理，模拟分段与重连 |
| [GB-REG-010](../roadmap/development-backlog.md#t-gb-reg) 版本互认 | 1 | GbEngine.registrationRequest、GbEngine.acceptFrame | 两轮 Mock · GbRegistrationContracts · TC-GB-REG-010 | 按配置选择版本，不自动降级 |
| [GB-REG-011](../roadmap/development-backlog.md#t-gb-reg) 中文信令 | 1 | GbXml.read、GbEngine.encodeXml | 两轮 Mock · GbRegistrationContracts · TC-GB-REG-011 | 模拟注册上级、传输与时钟 |
| [GB-QUERY-001](../roadmap/development-backlog.md#t-gb-query) 设备信息 | 1 | GbCommands.query、DeviceInfo | 两轮 Mock · GbControlContracts · TC-GB-QUERY-001 | 内存 SIP 对端和设备快照 |
| [GB-QUERY-002](../roadmap/development-backlog.md#t-gb-query) 基本状态 | 1 | GbCommands.query | 两轮 Mock · GbControlContracts · TC-GB-QUERY-002 | 内存 SIP 对端和设备快照 |
| [GB-QUERY-003](../roadmap/development-backlog.md#t-gb-query) 动态状态 | 3 | GbCommands.query、DeviceMedia.recording | 两轮 Mock · GbControlContracts · TC-GB-QUERY-003 | 内存 SIP 对端和设备快照 |
| [GB-QUERY-004](../roadmap/development-backlog.md#t-gb-query) 看守位查询 | 3 | GbPtz.read、CameraHead.tick | 两轮 Mock · GbControlContracts · TC-GB-QUERY-004 | 内存 SIP 对端和设备快照 |
| [GB-QUERY-005](../roadmap/development-backlog.md#t-gb-query) 存储卡状态 | 3 | GbCommands.query、DeviceMedia.storage | 两轮 Mock · GbControlContracts · TC-GB-QUERY-005 | 内存 SIP 对端和设备快照 |
| [GB-CATALOG-001](../roadmap/development-backlog.md#t-gb-catalog) 单通道目录 | 1 | GbCommands.catalogItem | 两轮 Mock · GbControlContracts · TC-GB-CATALOG-001 | 模拟目录查询和通知事务，已移除编号在同一代内保留 |
| [GB-CATALOG-002](../roadmap/development-backlog.md#t-gb-catalog) 多通道 NVR | 1 | GbCommands.query、GbCommands.catalogItem | 两轮 Mock · GbControlContracts · TC-GB-CATALOG-002 | 模拟目录查询和通知事务，已移除编号在同一代内保留 |
| [GB-CATALOG-003](../roadmap/development-backlog.md#t-gb-catalog) 目录分批 | 1 | GbCommands.pages、GbService.batch | 两轮 Mock · GbControlContracts · TC-GB-CATALOG-003 | 模拟目录查询和通知事务，已移除编号在同一代内保留 |
| [GB-CATALOG-004](../roadmap/development-backlog.md#t-gb-catalog) 目录变更 | 3 | VirtualDevice.update、GbEvents | 两轮 Mock · GbControlContracts · TC-GB-CATALOG-004 | 模拟目录查询和通知事务，已移除编号在同一代内保留 |
| [GB-CATALOG-005](../roadmap/development-backlog.md#t-gb-catalog) 通道状态通知 | 3 | GbEvents.catalog | 两轮 Mock · GbControlContracts · TC-GB-CATALOG-005 | 模拟目录查询和通知事务，已移除编号在同一代内保留 |
| [ONVIF-DISCOVERY-001](../roadmap/development-backlog.md#t-onvif-discovery) 单播设备发现 | 1 | OnvifBinding.proveDiscovery | 两轮 Mock · OnvifContracts · TC-ONVIF-DISCOVERY-001 | Mock 发现报文与认证处理，不发组播 |
| [ONVIF-DISCOVERY-002](../roadmap/development-backlog.md#t-onvif-discovery) 受控组播发现 | 1 | OnvifOptions.requireIsolatedLink 与 SDK Config.multicast | 两轮 Mock · OnvifContracts · TC-ONVIF-DISCOVERY-002 | Mock 发现报文与认证处理，不发组播 |
| [ONVIF-DISCOVERY-003](../roadmap/development-backlog.md#t-onvif-discovery) 稳定设备身份 | 1 | ExtendedStartup.identity、OnvifServer.Identity | 两轮 Mock · OnvifContracts · TC-ONVIF-DISCOVERY-003 | 部署需固定 namespace 和 deviceId |
| [ONVIF-DISCOVERY-004](../roadmap/development-backlog.md#t-onvif-discovery) 发现范围过滤 | 1 | DiscoveryMetadata、ExtendedStartup.scopes | 两轮 Mock · OnvifContracts · TC-ONVIF-DISCOVERY-004 | 最多 16 个配置范围，名称过长不附加名称范围 |
| [ONVIF-DISCOVERY-005](../roadmap/development-backlog.md#t-onvif-discovery) 上线离线通告 | 1 | DiscoveryMetadata.notice、OnvifServer.announce | 两轮 Mock · OnvifContracts · TC-ONVIF-DISCOVERY-005 | 需隔离组播和显式 announce，异常终止无 Bye |
| [ONVIF-DISCOVERY-006](../roadmap/development-backlog.md#t-onvif-discovery) 按身份解析地址 | 1 | Discovery.unicast、DiscoveryMetadata.reply | 两轮 Mock · OnvifContracts · TC-ONVIF-DISCOVERY-006 | 客户端仅向明确指定的单播地址请求 |
| [ONVIF-DISCOVERY-007](../roadmap/development-backlog.md#t-onvif-discovery) SOAP 凭据认证 | 1 | OnvifOptions.auth 与 SDK Config | 两轮 Mock · OnvifContracts · TC-ONVIF-DISCOVERY-007 | Mock 发现报文与认证处理，不发组播 |
| [ONVIF-DISCOVERY-008](../roadmap/development-backlog.md#t-onvif-discovery) HTTP 层认证 | 1 | DigestAccess、DigestHeader、OnvifClient | 两轮 Mock · OnvifContracts · TC-ONVIF-DISCOVERY-008 | 显式 SHA-256、qop=auth，公开时钟保持原行为 |
| [ONVIF-DISCOVERY-009](../roadmap/development-backlog.md#t-onvif-discovery) 共享传输下设备隔离 | 4 | OnvifServerGroup、ExtendedStartup.release | 两轮 Mock · OnvifContracts · TC-ONVIF-DISCOVERY-009 | 共享 HTTP 仅回环，UDP 独立，使用内存传输替身 |
| [ONVIF-DISCOVERY-010](../roadmap/development-backlog.md#t-onvif-discovery) 发布地址与监听地址分离 | 1 | OnvifServer.Extensions、localEndpoint | 两轮 Mock · OnvifContracts · TC-ONVIF-DISCOVERY-010 | 仅分离 HTTP origin，RTSP 另受设备源约束 |
| [ONVIF-DEVICE-001](../roadmap/development-backlog.md#t-onvif-device) 读取设备信息 | 1 | OnvifBinding 与 SDK GetDeviceInformation | 两轮 Mock · OnvifContracts · TC-ONVIF-DEVICE-001 | 厂商、固件、硬件由 SDK 固定 |
| [ONVIF-DEVICE-002](../roadmap/development-backlog.md#t-onvif-device) 服务目录 | 1 | SDK GetServices | 两轮 Mock · OnvifContracts · TC-ONVIF-DEVICE-002 | 扩展 SDK 内存 SOAP 分派 |
| [ONVIF-DEVICE-003](../roadmap/development-backlog.md#t-onvif-device) 分类能力查询 | 1 | SDK GetCapabilities | 两轮 Mock · OnvifContracts · TC-ONVIF-DEVICE-003 | 扩展 SDK 内存 SOAP 分派 |
| [ONVIF-DEVICE-004](../roadmap/development-backlog.md#t-onvif-device) UTC 时钟 | 1 | SDK GetSystemDateAndTime | 两轮 Mock · OnvifContracts · TC-ONVIF-DEVICE-004 | 扩展 SDK 内存 SOAP 分派 |
| [ONVIF-DEVICE-005](../roadmap/development-backlog.md#t-onvif-device) 设备在线状态回读 | 1 | OnvifBinding.observe 和 snapshot | 两轮 Mock · OnvifContracts · TC-ONVIF-DEVICE-005 | 扩展 SDK 内存 SOAP 分派 |
| [ONVIF-DEVICE-006](../roadmap/development-backlog.md#t-onvif-device) 虚拟网卡读取 | 1 | DeviceManagement、SharedCamera.network | 两轮 Mock · OnvifContracts · TC-ONVIF-DEVICE-006 | 单虚拟网卡，不读取宿主硬件地址 |
| [ONVIF-DEVICE-007](../roadmap/development-backlog.md#t-onvif-device) 虚拟网卡修改 | 3 | NetworkService、VirtualDevice.Boot.change | 两轮 Mock · OnvifContracts · TC-ONVIF-DEVICE-007 | RebootNeeded=false，不提供 DHCP 或宿主网络变更 |
| [ONVIF-DEVICE-008](../roadmap/development-backlog.md#t-onvif-device) 设备远程重启 | 3 | NetworkService、OnvifServer.handle、Boot.reboot | 两轮 Mock · OnvifContracts · TC-ONVIF-DEVICE-008 | 用内存状态模拟重绑和回调 |
| [ONVIF-DEVICE-009](../roadmap/development-backlog.md#t-onvif-device) 多设备冷启动稳定性 | 4 | OnvifBinding.BOOTSTRAP、proveDiscovery | 两轮 Mock · OnvifContracts · TC-ONVIF-DEVICE-009 | 只核对冷启动契约，未测启动耗时或并发容量 |
| [MEDIA-SOURCE-001](../roadmap/development-backlog.md#t-media-source) 合成 H.264 | 2 | LocalPsFixtureProvider / Video.Block | 两轮 Mock · MediaContracts · TC-MEDIA-SOURCE-001 | 核对编码计划及内存访问单元 |
| [MEDIA-SOURCE-002](../roadmap/development-backlog.md#t-media-source) 预编码共享 | 2 | Video.Read / Video.Job | 两轮 Mock · MediaContracts · TC-MEDIA-SOURCE-002 | 核对编码计划及内存访问单元 |
| [MEDIA-SOURCE-003](../roadmap/development-backlog.md#t-media-source) 文件循环 | 2 | Video.Source.local / Block.encode | 两轮 Mock · MediaContracts · TC-MEDIA-SOURCE-003 | 核对编码计划及内存访问单元 |
| [MEDIA-SOURCE-004](../roadmap/development-backlog.md#t-media-source) 独立通道与主辅 | 2 | DeviceMedia.source / Video.Block / v2.media.SourceCatalog | 两轮 Mock · MediaContracts · TC-MEDIA-SOURCE-004 | Apple 芯片 Mac 互动演示绑定 21 个机位、27 张图与 23 段 MP4。DeviceMaterialSnapshotTest 核对快照、主辅视频和接收端隔离。只有 P0 第一路发布给平台 |
| [MEDIA-SOURCE-005](../roadmap/development-backlog.md#t-media-source) H.265 | 2 | Video.Block / Packets.ps / Packets.video | 两轮 Mock · MediaContracts · TC-MEDIA-SOURCE-005 | 核对编码计划及内存访问单元 |
| [MEDIA-SOURCE-006](../roadmap/development-backlog.md#t-media-source) 图像联动 | 3 | VirtualDevice.Boot.tick / Stream.frame / Video.Block | 两轮 Mock · MediaContracts · TC-MEDIA-SOURCE-006 | 核对编码计划及内存访问单元 |
| [MEDIA-SESSION-001](../roadmap/development-backlog.md#t-media-session) 单租约 | 2 | DeviceMedia.reserve / Stream.start / Stream.finish | 两轮 Mock · MediaContracts · TC-MEDIA-SESSION-001 | 内存传输、租约与模拟时钟 |
| [MEDIA-SESSION-002](../roadmap/development-backlog.md#t-media-session) 并发多路 | 2 | DeviceMedia.open / Stream / Transport | 两轮 Mock · MediaContracts · TC-MEDIA-SESSION-002 | 内存传输、租约与模拟时钟 |
| [MEDIA-SESSION-003](../roadmap/development-backlog.md#t-media-session) 断流恢复 | 2 | DeviceMedia.interrupt / DeviceMedia.offline | 两轮 Mock · MediaContracts · TC-MEDIA-SESSION-003 | 内存传输、租约与模拟时钟 |
| [MEDIA-SESSION-004](../roadmap/development-backlog.md#t-media-session) 背压 | 2 | Stream.watch / Video.Read | 两轮 Mock · MediaContracts · TC-MEDIA-SESSION-004 | 内存传输、租约与模拟时钟 |
| [MEDIA-SESSION-005](../roadmap/development-backlog.md#t-media-session) 本地预览 | 2 | LocalPsFixtureProvider.previewMp4、DeviceManager.snapshotJpeg | 两轮 Mock · MediaContracts · TC-MEDIA-SESSION-005 | 内存传输、租约与模拟时钟 |
| [MEDIA-RTP-001](../roadmap/development-backlog.md#t-media-rtp) 跨循环 PS 时钟 | 2 | Stream.video / Packets.ps | 两轮 Mock · MediaContracts · TC-MEDIA-RTP-001 | 内存包序列与虚拟时钟 |
| [MEDIA-RTP-002](../roadmap/development-backlog.md#t-media-rtp) 分片发送 | 2 | Packets.ps / Transport.Udp | 两轮 Mock · MediaContracts · TC-MEDIA-RTP-002 | 内存包序列与虚拟时钟 |
| [MEDIA-RTP-003](../roadmap/development-backlog.md#t-media-rtp) 主动 TCP | 2 | Transport.Tcp.start / send | 两轮 Mock · MediaContracts · TC-MEDIA-RTP-003 | 内存包序列与虚拟时钟 |
| [MEDIA-RTP-004](../roadmap/development-backlog.md#t-media-rtp) 被动 TCP | 2 | Transport.Tcp.start / send | 两轮 Mock · MediaContracts · TC-MEDIA-RTP-004 | 内存包序列与虚拟时钟 |
| [MEDIA-RTP-005](../roadmap/development-backlog.md#t-media-rtp) 接收反馈 | 2 | Packets.senderReport、Rtcp、Stream、Transport | 两轮 Mock · MediaContracts · TC-MEDIA-RTP-005 | 反向广播不协商反馈 |
| [GB-LIVE-001](../roadmap/development-backlog.md#t-gb-live) 实时邀请 | 2 | GbOffer.parse、GbDialogs.handle | 两轮 Mock · GbDialogContracts · TC-GB-LIVE-001 | 信令和 PS/RTP 使用内存对端，编码器输出合成访问单元 |
| [GB-LIVE-002](../roadmap/development-backlog.md#t-gb-live) 确认开流 | 2 | GbDialogs.answer、GbDialogs.handle | 两轮 Mock · GbDialogContracts · TC-GB-LIVE-002 | 信令和 PS/RTP 使用内存对端，编码器输出合成访问单元 |
| [GB-LIVE-003](../roadmap/development-backlog.md#t-gb-live) 主动停播 | 2 | GbDialogs.remove、Stream.finish | 两轮 Mock · GbDialogContracts · TC-GB-LIVE-003 | 信令和 PS/RTP 使用内存对端，编码器输出合成访问单元 |
| [GB-LIVE-004](../roadmap/development-backlog.md#t-gb-live) 早期取消 | 2 | GbDialogs.reserve、GbDialogs.fail | 两轮 Mock · GbDialogContracts · TC-GB-LIVE-004 | 信令和 PS/RTP 使用内存对端，编码器输出合成访问单元 |
| [GB-LIVE-005](../roadmap/development-backlog.md#t-gb-live) 媒体标识 | 2 | GbOffer.parse、DeviceMedia.open | 两轮 Mock · GbDialogContracts · TC-GB-LIVE-005 | 信令和 PS/RTP 使用内存对端，编码器输出合成访问单元 |
| [GB-LIVE-006](../roadmap/development-backlog.md#t-gb-live) 动态端口和分端口 | 2 | GbSettings、GbEngine.acceptFrame、V2 DeploymentPolicy、ResourceRegistry、RtpSockets | 两轮 Mock · GbDialogContracts · TC-GB-LIVE-006 | 信令和 PS/RTP 使用内存对端，编码器输出合成访问单元 |
| [GB-LIVE-007](../roadmap/development-backlog.md#t-gb-live) UDP 直播 | 2 | GbOffer、Transport.Udp | 两轮 Mock · GbDialogContracts · TC-GB-LIVE-007 | 信令和 PS/RTP 使用内存对端，编码器输出合成访问单元 |
| [GB-LIVE-008](../roadmap/development-backlog.md#t-gb-live) 设备主动 TCP | 2 | GbOffer、Transport.Tcp | 两轮 Mock · GbDialogContracts · TC-GB-LIVE-008 | 信令和 PS/RTP 使用内存对端，编码器输出合成访问单元 |
| [GB-LIVE-009](../roadmap/development-backlog.md#t-gb-live) 设备被动 TCP | 2 | GbOffer、Transport.Tcp | 两轮 Mock · GbDialogContracts · TC-GB-LIVE-009 | 信令和 PS/RTP 使用内存对端，编码器输出合成访问单元 |
| [GB-LIVE-010](../roadmap/development-backlog.md#t-gb-live) 传输质量反馈 | 2 | GbOffer、Transport、Rtcp、Stream | 两轮 Mock · GbDialogContracts · TC-GB-LIVE-010 | 信令和 PS/RTP 使用内存对端，编码器输出合成访问单元 |
| [GB-LIVE-011](../roadmap/development-backlog.md#t-gb-live) 主辅切换 | 2 | GbOffer、DeviceMedia.source | 两轮 Mock · GbDialogContracts · TC-GB-LIVE-011 | 信令和 PS/RTP 使用内存对端，编码器输出合成访问单元 |
| [GB-LIVE-012](../roadmap/development-backlog.md#t-gb-live) HEVC 视频 | 2 | Video、Packets.ps | 两轮 Mock · GbDialogContracts · TC-GB-LIVE-012 | 信令和 PS/RTP 使用内存对端，编码器输出合成访问单元 |
| [GB-LIVE-013](../roadmap/development-backlog.md#t-gb-live) 多路并发 | 2 | GbDialogs、DeviceMedia.open | 两轮 Mock · GbDialogContracts · TC-GB-LIVE-013 | 信令和 PS/RTP 使用内存对端，编码器输出合成访问单元 |
| [GB-LIVE-014](../roadmap/development-backlog.md#t-gb-live) 重播与去重 | 2 | GbService.tx、GbDialogs.handle | 两轮 Mock · GbDialogContracts · TC-GB-LIVE-014 | 信令和 PS/RTP 使用内存对端，编码器输出合成访问单元 |
| [GB-LIVE-015](../roadmap/development-backlog.md#t-gb-live) 握手超时 | 2 | GbDialogs.tick、Stream.watch | 两轮 Mock · GbDialogContracts · TC-GB-LIVE-015 | 信令和 PS/RTP 使用内存对端，编码器输出合成访问单元 |
| [GB-LIVE-016](../roadmap/development-backlog.md#t-gb-live) 断流恢复 | 2 | GbDialogs.tick、Stream.watch | 两轮 Mock · GbDialogContracts · TC-GB-LIVE-016 | 信令和 PS/RTP 使用内存对端，编码器输出合成访问单元 |
| [MEDIA-ARCHIVE-001](../roadmap/development-backlog.md#t-media-archive) 按时检索 | 2 | Archive.query / DeviceMedia.query | 两轮 Mock · MediaContracts · TC-MEDIA-ARCHIVE-001 | 内存存储与合成录像片段 |
| [MEDIA-ARCHIVE-002](../roadmap/development-backlog.md#t-media-archive) 实时录制 | 3 | Archive.Recorder / Archive.seal | 两轮 Mock · MediaContracts · TC-MEDIA-ARCHIVE-002 | 内存存储与合成录像片段 |
| [MEDIA-ARCHIVE-003](../roadmap/development-backlog.md#t-media-archive) 循环覆盖 | 3 | Archive.retain / Archive.release / Archive.seal | 两轮 Mock · MediaContracts · TC-MEDIA-ARCHIVE-003 | 内存存储与合成录像片段 |
| [MEDIA-ARCHIVE-004](../roadmap/development-backlog.md#t-media-archive) 历史预生成 | 2 | ArchiveFixture、Archive.mux、Video.Block | 两轮 Mock · MediaContracts · TC-MEDIA-ARCHIVE-004 | 内存存储与合成录像片段 |
| [MEDIA-ARCHIVE-005](../roadmap/development-backlog.md#t-media-archive) 回放控制 | 2 | Stream.control / Stream.frame | 两轮 Mock · MediaContracts · TC-MEDIA-ARCHIVE-005 | 内存存储与合成录像片段 |
| [MEDIA-ARCHIVE-006](../roadmap/development-backlog.md#t-media-archive) 下载与结束 | 2 | Stream.video / GbDialogs.end | 两轮 Mock · MediaContracts · TC-MEDIA-ARCHIVE-006 | 内存存储与合成录像片段 |
| [MEDIA-RTSP-001](../roadmap/development-backlog.md#t-media-rtsp) 主辅流发布 | 2 | RtspServer.Client / Packets.video | 两轮 Mock · MediaContracts · TC-MEDIA-RTSP-001 | 内存 RTSP 对端和媒体适配器 |
| [MEDIA-RTSP-002](../roadmap/development-backlog.md#t-media-rtsp) 外部输入 | 2 | RtspPull / LiveInput / Video.Block | 两轮 Mock · MediaContracts · TC-MEDIA-RTSP-002 | 内存 RTSP 对端和媒体适配器 |
| [MEDIA-RTSP-003](../roadmap/development-backlog.md#t-media-rtsp) 按时回放 | 2 | ReplayRequest、Stream.replayWindow | 两轮 Mock · MediaContracts · TC-MEDIA-RTSP-003 | 按模拟帧时间检查，正向连续区间 |
| [GB-PLAYBACK-001](../roadmap/development-backlog.md#t-gb-playback) 录像检索 | 2 | GbCommands.query、DeviceMedia.query、V2 GbRecordingWindow、按设备时区查询 | 两轮 Mock · GbDialogContracts · TC-GB-PLAYBACK-001 | 预置跨日片段、模拟时钟与内存接收端 |
| [GB-PLAYBACK-002](../roadmap/development-backlog.md#t-gb-playback) 录像分页 | 2 | GbCommands.pages、GbService.batch | 两轮 Mock · GbDialogContracts · TC-GB-PLAYBACK-002 | 预置跨日片段、模拟时钟与内存接收端 |
| [GB-PLAYBACK-003](../roadmap/development-backlog.md#t-gb-playback) 空洞与跨日 | 2 | GbCommands.millis、Archive.select | 两轮 Mock · GbDialogContracts · TC-GB-PLAYBACK-003 | 预置跨日片段、模拟时钟与内存接收端 |
| [GB-PLAYBACK-004](../roadmap/development-backlog.md#t-gb-playback) 录像回放 | 2 | GbOffer、GbDialogs、Archive.retain | 两轮 Mock · GbDialogContracts · TC-GB-PLAYBACK-004 | 预置跨日片段、模拟时钟与内存接收端 |
| [GB-PLAYBACK-005](../roadmap/development-backlog.md#t-gb-playback) 文件下载 | 2 | GbOffer、Stream.video | 两轮 Mock · GbDialogContracts · TC-GB-PLAYBACK-005 | 预置跨日片段、模拟时钟与内存接收端 |
| [GB-PLAYBACK-006](../roadmap/development-backlog.md#t-gb-playback) 暂停 | 2 | GbDialogs.control、Stream.control | 两轮 Mock · GbDialogContracts · TC-GB-PLAYBACK-006 | 预置跨日片段、模拟时钟与内存接收端 |
| [GB-PLAYBACK-007](../roadmap/development-backlog.md#t-gb-playback) 续播 | 2 | GbDialogs.control、Stream.control | 两轮 Mock · GbDialogContracts · TC-GB-PLAYBACK-007 | 预置跨日片段、模拟时钟与内存接收端 |
| [GB-PLAYBACK-008](../roadmap/development-backlog.md#t-gb-playback) 快放 | 2 | GbDialogs.control、Stream.video | 两轮 Mock · GbDialogContracts · TC-GB-PLAYBACK-008 | 预置跨日片段、模拟时钟与内存接收端 |
| [GB-PLAYBACK-009](../roadmap/development-backlog.md#t-gb-playback) 慢放 | 2 | GbDialogs.control、Stream.video | 两轮 Mock · GbDialogContracts · TC-GB-PLAYBACK-009 | 预置跨日片段、模拟时钟与内存接收端 |
| [GB-PLAYBACK-010](../roadmap/development-backlog.md#t-gb-playback) 拖动定位 | 2 | GbDialogs.control、Stream.control | 两轮 Mock · GbDialogContracts · TC-GB-PLAYBACK-010 | 预置跨日片段、模拟时钟与内存接收端 |
| [GB-PLAYBACK-011](../roadmap/development-backlog.md#t-gb-playback) 回放结束 | 2 | GbDialogs.end、Stream.video | 两轮 Mock · GbDialogContracts · TC-GB-PLAYBACK-011 | 预置跨日片段、模拟时钟与内存接收端 |
| [GB-PLAYBACK-012](../roadmap/development-backlog.md#t-gb-playback) 下载结束 | 2 | GbDialogs.end、Stream.video | 两轮 Mock · GbDialogContracts · TC-GB-PLAYBACK-012 | 预置跨日片段、模拟时钟与内存接收端 |
| [GB-PLAYBACK-013](../roadmap/development-backlog.md#t-gb-playback) 主动停止 | 2 | GbDialogs.control、GbDialogs.remove | 两轮 Mock · GbDialogContracts · TC-GB-PLAYBACK-013 | 预置跨日片段、模拟时钟与内存接收端 |
| [ONVIF-MEDIA-001](../roadmap/development-backlog.md#t-onvif-media) 主辅配置读取 | 2 | SDK OnvifServer.profile | 两轮 Mock · OnvifContracts · TC-ONVIF-MEDIA-001 | 内存 SOAP、媒体配置和帧计划 |
| [ONVIF-MEDIA-002](../roadmap/development-backlog.md#t-onvif-media) 主辅流地址 | 2 | OnvifOptions.resolve 与 DeviceMedia.rtsp | 两轮 Mock · OnvifContracts · TC-ONVIF-MEDIA-002 | 内存 SOAP、媒体配置和帧计划 |
| [ONVIF-MEDIA-003](../roadmap/development-backlog.md#t-onvif-media) 独立主辅媒体解码 | 2 | DeviceMedia.rtsp 与 RtspServer | 两轮 Mock · OnvifContracts · TC-ONVIF-MEDIA-003 | 内存 SOAP、媒体配置和帧计划 |
| [ONVIF-MEDIA-004](../roadmap/development-backlog.md#t-onvif-media) 多通道配置与独立选流 | 2 | SharedCamera.profiles、OnvifMedia | 两轮 Mock · OnvifContracts · TC-ONVIF-MEDIA-004 | 主选通道保留 main、sub，其他使用通道前缀 |
| [ONVIF-MEDIA-005](../roadmap/development-backlog.md#t-onvif-media) 编码参数读取 | 2 | OnvifMedia.encoder、options | 两轮 Mock · OnvifContracts · TC-ONVIF-MEDIA-005 | 主辅分辨率和帧率固定 |
| [ONVIF-MEDIA-006](../roadmap/development-backlog.md#t-onvif-media) 编码参数写入 | 3 | SharedCamera.bitrate、DeviceMedia.settings、Video.Block | 两轮 Mock · OnvifContracts · TC-ONVIF-MEDIA-006 | 可写项为码率上限 64 至 2048 kbps |
| [ONVIF-MEDIA-007](../roadmap/development-backlog.md#t-onvif-media) Media2 配置枚举 | 2 | OnvifMedia.profile、GetProfiles | 两轮 Mock · OnvifContracts · TC-ONVIF-MEDIA-007 | 支持 All、VideoSource、VideoEncoder 和 PTZ |
| [ONVIF-MEDIA-008](../roadmap/development-backlog.md#t-onvif-media) Media2 视频选流 | 2 | OnvifMedia.dispatch、SharedCamera.stream | 两轮 Mock · OnvifContracts · TC-ONVIF-MEDIA-008 | 单播 RTSP 选流，未进行媒体解码 |
| [ONVIF-MEDIA-009](../roadmap/development-backlog.md#t-onvif-media) 设备快照 | 2 | OnvifMedia.snapshot、SharedCamera.jpeg | 两轮 Mock · OnvifContracts · TC-ONVIF-MEDIA-009 | 30 秒一次性授权，使用二进制替身 |
| [ONVIF-MEDIA-010](../roadmap/development-backlog.md#t-onvif-media) 成像选项与查询 | 3 | OnvifMedia.image、SharedCamera.image | 两轮 Mock · OnvifContracts · TC-ONVIF-MEDIA-010 | 亮度、对比度、饱和度三个整数项 |
| [ONVIF-MEDIA-011](../roadmap/development-backlog.md#t-onvif-media) 成像参数调整 | 3 | SharedCamera.image、Video.Picture、Video.Block | 两轮 Mock · OnvifContracts · TC-ONVIF-MEDIA-011 | 取值 0 至 100，FFmpeg 画面联动未作视觉检测 |
| [ONVIF-MEDIA-013](../roadmap/development-backlog.md#t-onvif-media) 设备源读者隔离 | 2 | RtspServer.Client 和 Stream | 两轮 Mock · OnvifContracts · TC-ONVIF-MEDIA-013 | 内存 SOAP、媒体配置和帧计划 |
| [ONVIF-REPLAY-001](../roadmap/development-backlog.md#t-onvif-replay) 录像服务发现 | 2 | OnvifOptions.resolve 和 SDK Config | 两轮 Mock · OnvifContracts · TC-ONVIF-REPLAY-001 | 模拟录像提供方与内存回放游标 |
| [ONVIF-REPLAY-002](../roadmap/development-backlog.md#t-onvif-replay) 录像列表与配置 | 2 | SDK OnvifReplay | 两轮 Mock · OnvifContracts · TC-ONVIF-REPLAY-002 | 模拟录像提供方与内存回放游标 |
| [ONVIF-REPLAY-003](../roadmap/development-backlog.md#t-onvif-replay) 录像覆盖信息 | 2 | DeviceMedia.rtspClip 与 SDK OnvifRecordingSearch | 两轮 Mock · OnvifContracts · TC-ONVIF-REPLAY-003 | 模拟录像提供方与内存回放游标 |
| [ONVIF-REPLAY-004](../roadmap/development-backlog.md#t-onvif-replay) 开始检索 | 2 | SDK OnvifRecordingSearch | 两轮 Mock · OnvifContracts · TC-ONVIF-REPLAY-004 | 仅支持全量和 token 过滤 |
| [ONVIF-REPLAY-005](../roadmap/development-backlog.md#t-onvif-replay) 结果分页与时间过滤 | 2 | OnvifRecordingSearch、SharedRecordings | 两轮 Mock · OnvifContracts · TC-ONVIF-REPLAY-005 | 服务按源和录像过滤，UTC 相交由客户端计算 |
| [ONVIF-REPLAY-006](../roadmap/development-backlog.md#t-onvif-replay) 结束检索和到期回收 | 2 | SDK OnvifRecordingSearch | 两轮 Mock · OnvifContracts · TC-ONVIF-REPLAY-006 | 模拟录像提供方与内存回放游标 |
| [ONVIF-REPLAY-007](../roadmap/development-backlog.md#t-onvif-replay) 映射回放地址 | 2 | OnvifOptions.resolve 与 SDK OnvifReplay | 两轮 Mock · OnvifContracts · TC-ONVIF-REPLAY-007 | 模拟录像提供方与内存回放游标 |
| [ONVIF-REPLAY-008](../roadmap/development-backlog.md#t-onvif-replay) 整段归档解码 | 2 | DeviceMedia.rtspClip 和 RtspServer | 两轮 Mock · OnvifContracts · TC-ONVIF-REPLAY-008 | 模拟录像提供方与内存回放游标 |
| [ONVIF-REPLAY-009](../roadmap/development-backlog.md#t-onvif-replay) 指定 UTC 窗口回放与定位 | 2 | OnvifReplay、ReplayRequest、Stream | 两轮 Mock · OnvifContracts · TC-ONVIF-REPLAY-009 | 支持正向连续片段，使用模拟帧时钟 |
| [ONVIF-REPLAY-010](../roadmap/development-backlog.md#t-onvif-replay) 设备录像任务查询 | 3 | OnvifBinding 受管目录与 SDK OnvifRecordingJob | 两轮 Mock · OnvifContracts · TC-ONVIF-REPLAY-010 | 实际部署按录像模式配置认证和存储 |
| [ONVIF-REPLAY-011](../roadmap/development-backlog.md#t-onvif-replay) 设备录像控制及回读 | 3 | OnvifRecordingJob、SharedRecordings、Archive | 两轮 Mock · OnvifContracts · TC-ONVIF-REPLAY-011 | 需鉴权，验证作业契约和索引，不写实片 |
| [ONVIF-REPLAY-012](../roadmap/development-backlog.md#t-onvif-replay) 同一通道双协议共用录像库 | 2 | RecordingProvider、DeviceMedia.continuous、Archive | 两轮 Mock · OnvifContracts · TC-ONVIF-REPLAY-012 | 启用 recordings，共用设备本地封片索引 |
| [GB-CONFIG-001](../roadmap/development-backlog.md#t-gb-config) 设备配置查询 | 1 | GbCommands.query | 两轮 Mock · GbControlContracts · TC-GB-CONFIG-001 | 按设备映射范围核对命令与回读 |
| [GB-CONFIG-002](../roadmap/development-backlog.md#t-gb-config) 基础参数修改 | 3 | GbCommands.control、VirtualDevice.configure | 两轮 Mock · GbControlContracts · TC-GB-CONFIG-002 | 按设备映射范围核对命令与回读 |
| [GB-CONFIG-003](../roadmap/development-backlog.md#t-gb-config) 远程重启 | 3 | GbService.message、VirtualDevice.Boot.reboot | 两轮 Mock · GbControlContracts · TC-GB-CONFIG-003 | 按设备映射范围核对命令与回读 |
| [GB-CONFIG-004](../roadmap/development-backlog.md#t-gb-config) 布防 | 3 | GbCommands.control、VirtualDevice.Boot.change | 两轮 Mock · GbControlContracts · TC-GB-CONFIG-004 | 按设备映射范围核对命令与回读 |
| [GB-CONFIG-005](../roadmap/development-backlog.md#t-gb-config) 撤防 | 3 | GbCommands.control、VirtualDevice.Boot.change | 两轮 Mock · GbControlContracts · TC-GB-CONFIG-005 | 按设备映射范围核对命令与回读 |
| [GB-CONFIG-006](../roadmap/development-backlog.md#t-gb-config) 报警复位 | 3 | GbCommands.control、GbEvents | 两轮 Mock · GbControlContracts · TC-GB-CONFIG-006 | 仅支持已映射的报警类型 |
| [GB-CONFIG-007](../roadmap/development-backlog.md#t-gb-config) 启动手动录像 | 3 | GbCommands.control、Archive.start | 两轮 Mock · GbControlContracts · TC-GB-CONFIG-007 | 按设备映射范围核对命令与回读 |
| [GB-CONFIG-008](../roadmap/development-backlog.md#t-gb-config) 停止手动录像 | 3 | GbCommands.control、Archive.cancel | 两轮 Mock · GbControlContracts · TC-GB-CONFIG-008 | 按设备映射范围核对命令与回读 |
| [GB-CONFIG-009](../roadmap/development-backlog.md#t-gb-config) 强制关键帧 | 3 | DeviceMedia.keyframe、Stream.control / video | 两轮 Mock · GbControlContracts · TC-GB-CONFIG-009 | 限当前直播的随机访问点 |
| [GB-CONFIG-010](../roadmap/development-backlog.md#t-gb-config) 录像计划 | 3 | GbPlan、VirtualDevice.Boot.change、Archive.schedule | 两轮 Mock · GbControlContracts · TC-GB-CONFIG-010 | 按设备映射范围核对命令与回读 |
| [GB-PTZ-001](../roadmap/development-backlog.md#t-gb-ptz) 基础方向 | 3 | GbPtz.decode、CameraHead.tick、V2 LoopbackDeviceProtocolGateway、设备地址与通道编码校验 | 两轮 Mock · GbControlContracts · TC-GB-PTZ-001 | 内存云台、镜头和预置配置 |
| [GB-PTZ-002](../roadmap/development-backlog.md#t-gb-ptz) 组合方向 | 3 | GbPtz.decode、CameraHead.tick | 两轮 Mock · GbControlContracts · TC-GB-PTZ-002 | 内存云台、镜头和预置配置 |
| [GB-PTZ-003](../roadmap/development-backlog.md#t-gb-ptz) 变倍 | 3 | GbPtz.decode、CameraHead.tick | 两轮 Mock · GbControlContracts · TC-GB-PTZ-003 | 内存云台、镜头和预置配置 |
| [GB-PTZ-004](../roadmap/development-backlog.md#t-gb-ptz) 聚焦 | 3 | GbPtz.decode、CameraHead.tick | 两轮 Mock · GbControlContracts · TC-GB-PTZ-004 | 内存云台、镜头和预置配置 |
| [GB-PTZ-005](../roadmap/development-backlog.md#t-gb-ptz) 光圈 | 3 | GbPtz.decode、CameraHead.tick | 两轮 Mock · GbControlContracts · TC-GB-PTZ-005 | 内存云台、镜头和预置配置 |
| [GB-PTZ-006](../roadmap/development-backlog.md#t-gb-ptz) 停止 | 3 | GbPtz.decode、CameraHead.stop | 两轮 Mock · GbControlContracts · TC-GB-PTZ-006 | 内存云台、镜头和预置配置 |
| [GB-PTZ-007](../roadmap/development-backlog.md#t-gb-ptz) 设置预置位 | 3 | GbPtz.decode、CameraHead.command | 两轮 Mock · GbControlContracts · TC-GB-PTZ-007 | 内存云台、镜头和预置配置 |
| [GB-PTZ-008](../roadmap/development-backlog.md#t-gb-ptz) 预置位查询 | 3 | GbPtz.read | 两轮 Mock · GbControlContracts · TC-GB-PTZ-008 | 内存云台、镜头和预置配置 |
| [GB-PTZ-009](../roadmap/development-backlog.md#t-gb-ptz) 调用预置位 | 3 | GbPtz.decode、CameraHead.go | 两轮 Mock · GbControlContracts · TC-GB-PTZ-009 | 内存云台、镜头和预置配置 |
| [GB-PTZ-010](../roadmap/development-backlog.md#t-gb-ptz) 删除预置位 | 3 | GbPtz.decode、CameraHead.command | 两轮 Mock · GbControlContracts · TC-GB-PTZ-010 | 内存云台、镜头和预置配置 |
| [GB-PTZ-011](../roadmap/development-backlog.md#t-gb-ptz) 巡航 | 3 | GbPtz.decode、CameraHead.tick | 两轮 Mock · GbControlContracts · TC-GB-PTZ-011 | 内存云台、镜头和预置配置 |
| [GB-PTZ-012](../roadmap/development-backlog.md#t-gb-ptz) 自动扫描 | 3 | GbPtz.decode、CameraHead.tick | 两轮 Mock · GbControlContracts · TC-GB-PTZ-012 | 内存云台、镜头和预置配置 |
| [GB-PTZ-013](../roadmap/development-backlog.md#t-gb-ptz) 辅助开关 | 3 | GbPtz.decode、CameraHead.command | 两轮 Mock · GbControlContracts · TC-GB-PTZ-013 | 内存云台、镜头和预置配置 |
| [GB-PTZ-014](../roadmap/development-backlog.md#t-gb-ptz) 巡航信息 | 3 | GbPtz.read | 两轮 Mock · GbControlContracts · TC-GB-PTZ-014 | 内存云台、镜头和预置配置 |
| [GB-PTZ-015](../roadmap/development-backlog.md#t-gb-ptz) 精准位置 | 3 | GbPtz.position | 两轮 Mock · GbControlContracts · TC-GB-PTZ-015 | 内存云台、镜头和预置配置 |
| [ONVIF-PTZ-001](../roadmap/development-backlog.md#t-onvif-ptz) 云台状态 | 3 | OnvifServer 加载 SDK 的 PTZ 服务 | 两轮 Mock · OnvifContracts · TC-ONVIF-PTZ-001 | 扩展 SDK 与共享云台状态 |
| [ONVIF-PTZ-002](../roadmap/development-backlog.md#t-onvif-ptz) 绝对移动 | 3 | SDK OnvifPtz.move | 两轮 Mock · OnvifContracts · TC-ONVIF-PTZ-002 | 扩展 SDK 与共享云台状态 |
| [ONVIF-PTZ-003](../roadmap/development-backlog.md#t-onvif-ptz) 相对移动 | 3 | SDK OnvifPtz.move | 两轮 Mock · OnvifContracts · TC-ONVIF-PTZ-003 | 扩展 SDK 与共享云台状态 |
| [ONVIF-PTZ-004](../roadmap/development-backlog.md#t-onvif-ptz) 连续移动 | 3 | SDK OnvifPtz.continuous | 两轮 Mock · OnvifContracts · TC-ONVIF-PTZ-004 | 扩展 SDK 与共享云台状态 |
| [ONVIF-PTZ-005](../roadmap/development-backlog.md#t-onvif-ptz) 云台停止 | 3 | SDK OnvifPtz.stop | 两轮 Mock · OnvifContracts · TC-ONVIF-PTZ-005 | 扩展 SDK 与共享云台状态 |
| [ONVIF-PTZ-006](../roadmap/development-backlog.md#t-onvif-ptz) 设置预置点 | 3 | SDK OnvifPtz.setPreset | 两轮 Mock · OnvifContracts · TC-ONVIF-PTZ-006 | 扩展 SDK 与共享云台状态 |
| [ONVIF-PTZ-007](../roadmap/development-backlog.md#t-onvif-ptz) 查询预置点 | 3 | SDK OnvifPtz.presets | 两轮 Mock · OnvifContracts · TC-ONVIF-PTZ-007 | 扩展 SDK 与共享云台状态 |
| [ONVIF-PTZ-008](../roadmap/development-backlog.md#t-onvif-ptz) 调用预置点 | 3 | SDK OnvifPtz.gotoPreset | 两轮 Mock · OnvifContracts · TC-ONVIF-PTZ-008 | 扩展 SDK 与共享云台状态 |
| [ONVIF-PTZ-009](../roadmap/development-backlog.md#t-onvif-ptz) 删除预置点 | 3 | SDK OnvifPtz.removePreset | 两轮 Mock · OnvifContracts · TC-ONVIF-PTZ-009 | 扩展 SDK 与共享云台状态 |
| [ONVIF-PTZ-010](../roadmap/development-backlog.md#t-onvif-ptz) 节点与配置查询 | 3 | SDK OnvifPtz | 两轮 Mock · OnvifContracts · TC-ONVIF-PTZ-010 | 扩展 SDK 与共享云台状态 |
| [ONVIF-PTZ-011](../roadmap/development-backlog.md#t-onvif-ptz) 缺轴、超时保护与运动中写入 | 3 | OnvifPtz、CameraHead | 两轮 Mock · OnvifContracts · TC-ONVIF-PTZ-011 | 独立计时，按模拟时钟验收 |
| [ONVIF-PTZ-012](../roadmap/development-backlog.md#t-onvif-ptz) 双协议共享姿态及预置点 | 3 | PtzPort、SharedControls、CameraHead | 两轮 Mock · OnvifContracts · TC-ONVIF-PTZ-012 | GB 端使用已解析命令对象 |
| [GB-EVENT-001](../roadmap/development-backlog.md#t-gb-event) 目录订阅 | 3 | GbEvents.subscribe、GbEvents.catalog | 两轮 Mock · GbControlContracts · TC-GB-EVENT-001 | 模拟订阅者、事件分发与定时器 |
| [GB-EVENT-002](../roadmap/development-backlog.md#t-gb-event) 报警订阅 | 3 | GbBindings、GbEvents.subscribe / alarm | 两轮 Mock · GbControlContracts · TC-GB-EVENT-002 | 模拟订阅者、事件分发与定时器 |
| [GB-EVENT-003](../roadmap/development-backlog.md#t-gb-event) 移动订阅 | 3 | GbEvents.reportPosition | 两轮 Mock · GbControlContracts · TC-GB-EVENT-003 | 模拟订阅者、事件分发与定时器 |
| [GB-EVENT-004](../roadmap/development-backlog.md#t-gb-event) 续订 | 3 | GbEvents.subscribe | 两轮 Mock · GbControlContracts · TC-GB-EVENT-004 | 模拟订阅者、事件分发与定时器 |
| [GB-EVENT-005](../roadmap/development-backlog.md#t-gb-event) 退订 | 3 | GbEvents.subscribe、GbEngine.notify | 两轮 Mock · GbControlContracts · TC-GB-EVENT-005 | 模拟订阅者、事件分发与定时器 |
| [GB-EVENT-006](../roadmap/development-backlog.md#t-gb-event) 自然到期 | 3 | GbEvents.tick | 两轮 Mock · GbControlContracts · TC-GB-EVENT-006 | 模拟订阅者、事件分发与定时器 |
| [GB-EVENT-007](../roadmap/development-backlog.md#t-gb-event) 对话内事件 | 3 | GbEvents.send、GbEngine.notify | 两轮 Mock · GbControlContracts · TC-GB-EVENT-007 | 模拟订阅者、事件分发与定时器 |
| [GB-EVENT-008](../roadmap/development-backlog.md#t-gb-event) 主动报警 | 3 | GbEvents.alarm、GbEvents.acknowledge | 两轮 Mock · GbControlContracts · TC-GB-EVENT-008 | 模拟订阅者、事件分发与定时器 |
| [GB-EVENT-009](../roadmap/development-backlog.md#t-gb-event) 报警恢复 | 3 | GbEvents.changed、VirtualDevice.Boot.change | 两轮 Mock · GbControlContracts · TC-GB-EVENT-009 | 模拟订阅者、事件分发与定时器 |
| [GB-EVENT-010](../roadmap/development-backlog.md#t-gb-event) 历史报警查询 | 3 | AlarmHistoryXml、AlarmHistoryRequests、GbAlarmHistory | 两轮 Mock · GbAlarmHistoryMock · TC-GB-EVENT-010 | 仅双方约定 sip-proxy-1，每绑定每代最近 256 条。旧 Query Alarm 和网关不切换 |
| [GB-EVENT-011](../roadmap/development-backlog.md#t-gb-event) 精准位置变化 | 3 | GbEvents.reportPosition | 两轮 Mock · GbControlContracts · TC-GB-EVENT-011 | 模拟订阅者、事件分发与定时器 |
| [ONVIF-EVENT-001](../roadmap/development-backlog.md#t-onvif-event) 创建订阅 | 3 | SDK OnvifEvents | 两轮 Mock · OnvifContracts · TC-ONVIF-EVENT-001 | 扩展 SDK 拉取订阅和模拟属性源 |
| [ONVIF-EVENT-002](../roadmap/development-backlog.md#t-onvif-event) 事件拉取与恢复 | 3 | SDK OnvifEvents.pull | 两轮 Mock · OnvifContracts · TC-ONVIF-EVENT-002 | 扩展 SDK 拉取订阅和模拟属性源 |
| [ONVIF-EVENT-003](../roadmap/development-backlog.md#t-onvif-event) 续订 | 3 | SDK OnvifEvents.renew | 两轮 Mock · OnvifContracts · TC-ONVIF-EVENT-003 | 扩展 SDK 拉取订阅和模拟属性源 |
| [ONVIF-EVENT-004](../roadmap/development-backlog.md#t-onvif-event) 主动退订 | 3 | SDK OnvifEvents.unsubscribe | 两轮 Mock · OnvifContracts · TC-ONVIF-EVENT-004 | 扩展 SDK 拉取订阅和模拟属性源 |
| [ONVIF-EVENT-005](../roadmap/development-backlog.md#t-onvif-event) 自然过期与重新订阅 | 3 | SDK OnvifEvents.active | 两轮 Mock · OnvifContracts · TC-ONVIF-EVENT-005 | 扩展 SDK 拉取订阅和模拟属性源 |
| [ONVIF-EVENT-006](../roadmap/development-backlog.md#t-onvif-event) 事件主题查询与过滤 | 3 | EventFilter、OnvifEvents | 两轮 Mock · OnvifContracts · TC-ONVIF-EVENT-006 | ConcreteSet 和来源相等过滤子集 |
| [ONVIF-EVENT-007](../roadmap/development-backlog.md#t-onvif-event) 订阅状态同步 | 3 | EventSource、SharedControls | 两轮 Mock · OnvifContracts · TC-ONVIF-EVENT-007 | 以设备当前属性快照为准 |
| [ONVIF-EVENT-008](../roadmap/development-backlog.md#t-onvif-event) 动态告警和跨协议关联 | 3 | SharedControls、GbEvents、EventClient | 两轮 Mock · OnvifContracts · TC-ONVIF-EVENT-008 | 检查模拟来源和 UTC，不接平台 |
| [ONVIF-EVENT-009](../roadmap/development-backlog.md#t-onvif-event) 拉取背压与订阅隔离 | 3 | OnvifEvents、ExtendedStartup.contribute | 两轮 Mock · OnvifContracts · TC-ONVIF-EVENT-009 | 每批上限 16，溢出后可请求重新同步 |
| [GB-GPS-001](../roadmap/development-backlog.md#t-gb-gps) 固定位置 | 3 | GbCommands.positions、GbEvents.changed | 两轮 Mock · GbControlContracts · TC-GB-GPS-001 | 模拟轨迹、时间和位置订阅 |
| [GB-GPS-002](../roadmap/development-backlog.md#t-gb-gps) 一次位置请求 | 3 | GbCommands.query、GbCommands.positions | 两轮 Mock · GbControlContracts · TC-GB-GPS-002 | 模拟轨迹、时间和位置订阅 |
| [GB-GPS-003](../roadmap/development-backlog.md#t-gb-gps) 轨迹移动 | 3 | Track、GbCommands.positions | 两轮 Mock · GbControlContracts · TC-GB-GPS-003 | 模拟轨迹、时间和位置订阅 |
| [GB-GPS-004](../roadmap/development-backlog.md#t-gb-gps) 位置列表 | 3 | GbCommands.positions、VirtualDevice.Boot.tick | 两轮 Mock · GbControlContracts · TC-GB-GPS-004 | 镜头方位无值时省略 |
| [MEDIA-AUDIO-001](../roadmap/development-backlog.md#t-media-audio) 合成音频 | 3 | Packets.tone / Stream.audio | 两轮 Mock · MediaContracts · TC-MEDIA-AUDIO-001 | 合成音调、PCMA 和虚拟时钟 |
| [MEDIA-AUDIO-002](../roadmap/development-backlog.md#t-media-audio) 双向音轨 | 3 | Stream.audio / Transport.Udp | 两轮 Mock · MediaContracts · TC-MEDIA-AUDIO-002 | 合成音调、PCMA 和虚拟时钟 |
| [MEDIA-AUDIO-003](../roadmap/development-backlog.md#t-media-audio) 音画同步 | 3 | DeviceMedia.firstVideoSlot / audioPhase、Rtcp | 两轮 Mock · MediaContracts · TC-MEDIA-AUDIO-003 | 合成音调、PCMA 和虚拟时钟 |
| [GB-TALK-001](../roadmap/development-backlog.md#t-gb-talk) 广播通知 | 3 | GbDialogs.broadcast、GbDialogs.reverse | 两轮 Mock · GbDialogContracts · TC-GB-TALK-001 | 内存 PCMA 采样与会话，限协商方向 |
| [GB-TALK-002](../roadmap/development-backlog.md#t-gb-talk) 广播收音 | 3 | GbDialogs.connected、Stream.audio | 两轮 Mock · GbDialogContracts · TC-GB-TALK-002 | 内存 PCMA 采样与会话，限协商方向 |
| [GB-TALK-003](../roadmap/development-backlog.md#t-gb-talk) 双流程对讲 | 3 | GbDialogs.partner、Stream.audio | 两轮 Mock · GbDialogContracts · TC-GB-TALK-003 | 内存 PCMA 采样与会话，限协商方向 |
| [GB-TALK-004](../roadmap/development-backlog.md#t-gb-talk) 单向 Talk | 3 | GbOffer、Stream.audio | 两轮 Mock · GbDialogContracts · TC-GB-TALK-004 | 内存 PCMA 采样与会话，限协商方向 |
| [GB-TALK-005](../roadmap/development-backlog.md#t-gb-talk) 双向 Talk | 3 | GbOffer、Stream.audio | 两轮 Mock · GbDialogContracts · TC-GB-TALK-005 | 内存 PCMA 采样与会话，限协商方向 |
| [GB-TALK-006](../roadmap/development-backlog.md#t-gb-talk) 音频 RTP | 3 | Stream.audio、Packets.decode | 两轮 Mock · GbDialogContracts · TC-GB-TALK-006 | 内存 PCMA 采样与会话，限协商方向 |
| [GB-TALK-007](../roadmap/development-backlog.md#t-gb-talk) 音画同步 | 3 | DeviceMedia、Stream、Packets.ps / senderReport | 两轮 Mock · GbDialogContracts · TC-GB-TALK-007 | 内存 PCMA 采样与会话，限协商方向 |
| [GB-TALK-008](../roadmap/development-backlog.md#t-gb-talk) 音频释放 | 3 | GbDialogs.remove、Stream.finish | 两轮 Mock · GbDialogContracts · TC-GB-TALK-008 | 内存 PCMA 采样与会话，限协商方向 |
| [CORE-FAULT-001](../roadmap/development-backlog.md#t-core-fault) 设备局部异常与恢复 | 4 | VirtualDevice、GbBinding、DeviceMedia.interrupt | 两轮 Mock · CoreContracts · TC-CORE-FAULT-001 | 故障范围限设备开关和受影响的会话 |
| [CORE-LOAD-001](../roadmap/development-backlog.md#t-core-load) 批量信令 | 4 | Coordinator、DeviceManager.bulk、GbBinding、PressureRun、LowerPressureSession | 两轮 Mock · CoreContracts · TC-CORE-LOAD-001。DS2 另见 PressureExecutionTest 与 docs/acceptance/test-center-pressure-20261227.md | Mock 验证状态与隔离。本机 UDP 验证接入、心跳、重连与报警记录，Voglander 事件中心绑定需要直连 TCP |
| [CORE-LOAD-003](../roadmap/development-backlog.md#t-core-load) 混跑与媒体 | 4 | DeviceManager.bulk、DeviceMedia、Metrics、PressureRun、LoopbackRtspServer | 两轮 Mock · CoreContracts · TC-CORE-LOAD-003。DS2 另见 PressureExecutionTest 与 docs/acceptance/test-center-pressure-20261227.md | 回环混跑与平台验证分开计数。工作站实测国标 10 路点播和 ONVIF 3 路预览，未验证专机混合容量与长稳 |
