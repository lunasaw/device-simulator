# ONVIF 能力与验收索引

由 [capabilities.yaml](../capabilities/capabilities.yaml) 生成，修改源后重新生成。设备 Mock 契约使用 Sip-Proxy 1.8.12 和 Onvif-Proxy 0.1.4。

状态范围见[两轮全量 Mock 报告](../acceptance/full-204.md)、[默认版本历史报告](../acceptance/device-report.md)和[历史基线](../acceptance/baseline.md)。按行查看归属和[开发阶段](../roadmap/implementation-phases.md)，测试与外部行单列。用例按[前置与清理](../acceptance/onvif-cases.md)执行。

| 当前状态 | 条数 |
| --- | --- |
| 已实现且已验证 | 64 |
| 已实现但未验证 | 0 |
| 部分实现 | 0 |
| SDK已支持但未接入 | 0 |
| 实验分支已有 | 0 |
| 尚未实现 | 0 |
| 依赖上游扩展 | 0 |
| 不适用 | 3 |
| 待确认 | 0 |

## T-ONVIF-DISCOVERY · 稳定发现与认证

主阶段 1 · P1 · [设计](../protocols/onvif/discovery-and-auth.md) · [任务](../roadmap/development-backlog.md#t-onvif-discovery)

| 编号 / 操作 | 归属 · 阶段 | 使用场景 | 实现位置 | 状态 / 证据 | 缺口或适用边界 | 验收用例与断言 |
| --- | --- | --- | --- | --- | --- | --- |
| ONVIF-DISCOVERY-001 单播设备发现 · Probe / ProbeMatches | 设备 · 1 | 手工接入前独立校验 | OnvifBinding.proveDiscovery | 已实现且已验证 · 两轮 Mock · OnvifContracts · TC-ONVIF-DISCOVERY-001 | Mock 发现报文与认证处理，不发组播 | TC-ONVIF-DISCOVERY-001 Mock 契约核对双机 ProbeMatches 逐项关联请求和唯一地址，移除一机后仅对照机响应。可选专项观察为逐台核对 RelatesTo、唯一 EPR 和正确 XAddr，停一台后仅另一台应答 |
| ONVIF-DISCOVERY-002 受控组播发现 · Probe / ProbeMatch | 设备 · 1 | OnvifMedia.discover 经 ZLM | OnvifOptions.requireIsolatedLink 与 SDK Config.multicast | 已实现且已验证 · 两轮 Mock · OnvifContracts · TC-ONVIF-DISCOVERY-002 | Mock 发现报文与认证处理，不发组播 | TC-ONVIF-DISCOVERY-002 Mock 契约核对组播配置指向 239.255.255.250 端口 3702，内存 Probe 命中目标，撤销成员后无响应。可选专项观察为独立客户端发现目标 EPR，销毁后无应答且已退组 |
| ONVIF-DISCOVERY-003 稳定设备身份 · EndpointReference / SerialNumber | 设备 · 1 | 受信登记及重启重识别 | ExtendedStartup.identity、OnvifServer.Identity | 已实现且已验证 · 两轮 Mock · OnvifContracts · TC-ONVIF-DISCOVERY-003 | 部署需固定 namespace 和 deviceId | TC-ONVIF-DISCOVERY-003 Mock 契约核对重新绑定后 EPR 和序列号稳定，另一设备和另一命名空间使用不同 EPR。可选专项观察为同一 D7 重绑后 EPR 与序列号不变，D8 不同，跨命名空间无冲突 |
| ONVIF-DISCOVERY-004 发现范围过滤 · Probe.Scopes / MatchBy | 设备 · 1 | 发现结果筛选，平台具体过滤待确认 | DiscoveryMetadata、ExtendedStartup.scopes | 已实现且已验证 · 两轮 Mock · OnvifContracts · TC-ONVIF-DISCOVERY-004 | 最多 16 个配置范围，名称过长不附加名称范围 | TC-ONVIF-DISCOVERY-004 Mock 契约核对按位置过滤 D7，错误匹配规则无响应，更新后旧范围失效且版本递增。可选专项观察为匹配条件仅 D7 返回，非匹配无答，变更后 MetadataVersion 递增 |
| ONVIF-DISCOVERY-005 上线离线通告 · Hello / Bye | 设备 · 1 | 发现变化，现平台监听待确认 | DiscoveryMetadata.notice、OnvifServer.announce | 已实现且已验证 · 两轮 Mock · OnvifContracts · TC-ONVIF-DISCOVERY-005 | 需隔离组播和显式 announce，异常终止无 Bye | TC-ONVIF-DISCOVERY-005 Mock 契约核对内存 Hello 和 Bye 共享实例、EPR 和设备地址，消息序号递增。可选专项观察为观察受控启停通告对应同一 EPR，异常终止另以超时判断 |
| ONVIF-DISCOVERY-006 按身份解析地址 · Resolve / ResolveMatches | 设备 · 1 | 地址重绑，独立客户端 | Discovery.unicast、DiscoveryMetadata.reply | 已实现且已验证 · 两轮 Mock · OnvifContracts · TC-ONVIF-DISCOVERY-006 | 客户端仅向明确指定的单播地址请求 | TC-ONVIF-DISCOVERY-006 Mock 契约核对Resolve 仅返回当前 EPR 对应的地址，其他相机和退出后的设备不应答。可选专项观察为目标 EPR 仅解析到当前地址，已移除 EPR 无有效匹配 |
| ONVIF-DISCOVERY-007 SOAP 凭据认证 · UsernameToken / PasswordDigest | 设备 · 1 | 凭据登记与带认证探测 | OnvifOptions.auth 与 SDK Config | 已实现且已验证 · 两轮 Mock · OnvifContracts · TC-ONVIF-DISCOVERY-007 | Mock 发现报文与认证处理，不发组播 | TC-ONVIF-DISCOVERY-007 Mock 契约核对校时公开，受保护身份在带正确 UsernameToken 时可读，匿名读取不泄露序列号。可选专项观察为核对授权信息成功和未授权拒绝，校时可用不计已认证 |
| ONVIF-DISCOVERY-008 HTTP 层认证 · HTTP Digest | 设备 · 1 | 厂商设备兼容，平台适用性待确认 | DigestAccess、DigestHeader、OnvifClient | 已实现且已验证 · 两轮 Mock · OnvifContracts · TC-ONVIF-DISCOVERY-008 | 显式 SHA-256、qop=auth，公开时钟保持原行为 | TC-ONVIF-DISCOVERY-008 Mock 契约核对匿名读取获得 SHA-256 Digest 挑战，SDK 客户端按挑战授权后读取正确身份。可选专项观察为独立按声明方式完成授权读取，未授权不返回受保护信息 |
| ONVIF-DISCOVERY-009 共享传输下设备隔离 · 按 UUID 路由和独立 UDP 端口 | 设备 · 4 | 多台设备同时登记 | OnvifServerGroup、ExtendedStartup.release | 已实现且已验证 · 两轮 Mock · OnvifContracts · TC-ONVIF-DISCOVERY-009 | 共享 HTTP 仅回环，UDP 独立，使用内存传输替身 | TC-ONVIF-DISCOVERY-009 Mock 契约核对共享 HTTP 端口按 UUID 隔离，发现端口独立，末台移除时释放最后一份 Mock 路由。可选专项观察为共享端口两相机信息不串，移除一个路径后另一台可查，最后监听归零 |
| ONVIF-DISCOVERY-010 发布地址与监听地址分离 · XAddrs / XAddr | 设备 · 1 | 跨容器手动添加 | OnvifServer.Extensions、localEndpoint | 已实现且已验证 · 两轮 Mock · OnvifContracts · TC-ONVIF-DISCOVERY-010 | 仅分离 HTTP origin，RTSP 另受设备源约束 | TC-ONVIF-DISCOVERY-010 Mock 契约核对声明地址对应服务可路由，缺省保留回环，跨网络边界发布被拒。可选专项观察为获准对端可按声明访问服务，回环模式不对外发布，越界配置被拒 |

## T-ONVIF-DEVICE · 设备服务

主阶段 1 · P1 · [设计](../protocols/onvif/device-service.md) · [任务](../roadmap/development-backlog.md#t-onvif-device)

| 编号 / 操作 | 归属 · 阶段 | 使用场景 | 实现位置 | 状态 / 证据 | 缺口或适用边界 | 验收用例与断言 |
| --- | --- | --- | --- | --- | --- | --- |
| ONVIF-DEVICE-001 读取设备信息 · GetDeviceInformation | 设备 · 1 | 设备详情和 presence 探测 | OnvifBinding 与 SDK GetDeviceInformation | 已实现且已验证 · 两轮 Mock · OnvifContracts · TC-ONVIF-DEVICE-001 | 厂商、固件、硬件由 SDK 固定 | TC-ONVIF-DEVICE-001 Mock 契约核对双机设备信息按型号及序列号区分。可选专项观察为实收型号等于预期身份，序列号非空且同批不重复 |
| ONVIF-DEVICE-002 服务目录 · GetServices | 设备 · 1 | 预览、控制和事件服务定位 | SDK GetServices | 已实现且已验证 · 两轮 Mock · OnvifContracts · TC-ONVIF-DEVICE-002 | 扩展 SDK 内存 SOAP 分派 | TC-ONVIF-DEVICE-002 Mock 契约核对GetServices 返回相互独立的六条扩展服务地址，未启用录像服务。可选专项观察为false 请求含 Device、Media1、PTZ、Events 地址，未配置录像时无录像服务 |
| ONVIF-DEVICE-003 分类能力查询 · GetCapabilities | 设备 · 1 | 媒体兼容性检查，独立客户端 | SDK GetCapabilities | 已实现且已验证 · 两轮 Mock · OnvifContracts · TC-ONVIF-DEVICE-003 | 扩展 SDK 内存 SOAP 分派 | TC-ONVIF-DEVICE-003 Mock 契约核对Media 与 All 分类对应服务目录，逐个将 SOAP 请求分发到声明地址。可选专项观察为对照 Media 与 All 结果，各服务地址和 GetServices 相符且可访问 |
| ONVIF-DEVICE-004 UTC 时钟 · GetSystemDateAndTime | 设备 · 1 | 校时及模拟器自检 | SDK GetSystemDateAndTime | 已实现且已验证 · 两轮 Mock · OnvifContracts · TC-ONVIF-DEVICE-004 | 扩展 SDK 内存 SOAP 分派 | TC-ONVIF-DEVICE-004 Mock 契约核对UTC 各字段可解析且偏差小于十秒，退役后校时请求不可达。可选专项观察为UTC 可解析且与测试机偏差小于 10 秒，停机后不再判健康 |
| ONVIF-DEVICE-005 设备在线状态回读 · GetDeviceInformation 与启停 | 设备 · 1 | OnvifPresence.probe | OnvifBinding.observe 和 snapshot | 已实现且已验证 · 两轮 Mock · OnvifContracts · TC-ONVIF-DEVICE-005 | 扩展 SDK 内存 SOAP 分派 | TC-ONVIF-DEVICE-005 Mock 契约核对运行、停止及恢复时分别核对身份响应、旧路由失效与新实例身份。可选专项观察为运行时能读身份，设备停机后不可达，恢复后再次读取并核对身份，独立记录外部访问 |
| ONVIF-DEVICE-006 虚拟网卡读取 · GetNetworkInterfaces | 设备 · 1 | 设备参数，独立客户端 | DeviceManagement、SharedCamera.network | 已实现且已验证 · 两轮 Mock · OnvifContracts · TC-ONVIF-DEVICE-006 | 单虚拟网卡，不读取宿主硬件地址 | TC-ONVIF-DEVICE-006 Mock 契约核对虚拟网卡令牌、启用状态、地址与 MAC 和 Mock 设备模板一致。可选专项观察为读取接口 token、启用状态、地址与模板一致，不泄露宿主网卡 |
| ONVIF-DEVICE-007 虚拟网卡修改 · SetNetworkInterfaces | 设备 · 3 | 设备参数，独立客户端 | NetworkService、VirtualDevice.Boot.change | 已实现且已验证 · 两轮 Mock · OnvifContracts · TC-ONVIF-DEVICE-007 | RebootNeeded=false，不提供 DHCP 或宿主网络变更 | TC-ONVIF-DEVICE-007 Mock 契约核对合法地址即时生效，错误令牌和非法回环地址均不覆盖已写配置。可选专项观察为合法写后按 RebootNeeded 核对生效时间，拒绝项保持旧配置 |
| ONVIF-DEVICE-008 设备远程重启 · SystemReboot | 设备 · 3 | 设备维护，独立客户端 | NetworkService、OnvifServer.handle、Boot.reboot | 已实现且已验证 · 两轮 Mock · OnvifContracts · TC-ONVIF-DEVICE-008 | 用内存状态模拟重绑和回调 | TC-ONVIF-DEVICE-008 Mock 契约核对SystemReboot 先应答后回调，Mock 重绑保留网络配置，旧实例失效且对照机不变。可选专项观察为应答后旧代连接失效，新代身份与配置保留，D8 不受影响 |
| ONVIF-DEVICE-009 多设备冷启动稳定性 · Probe 加设备身份探测 | 设备 · 4 | 多相机接入 | OnvifBinding.BOOTSTRAP、proveDiscovery | 已实现且已验证 · 两轮 Mock · OnvifContracts · TC-ONVIF-DEVICE-009 | 只核对冷启动契约，未测启动耗时或并发容量 | TC-ONVIF-DEVICE-009 Mock 契约核对连续两批各构造 32 台内存设备，逐台匹配 Probe 后轮询三次身份，批次结束释放路由。可选专项观察为按相同参数重复冷启动 32 台，全量核身份和持续轮询，首次失败必须留痕并查因 |
| ONVIF-DEVICE-010 平台网段访问策略 · OnvifNetwork 平台策略 | 外部 · 1 | 业务设置中的 ONVIF 网络 | OnvifEngine 仅控制自身监听 | 不适用 · OnvifNetworkSettingsController 源码 | 避免将平台策略写入虚拟设备 | TC-ONVIF-DEVICE-010 受控修改平台策略后对照允许与拒绝，设备参数保持不变 |

## T-ONVIF-MEDIA · ONVIF 主辅流

主阶段 2 · P1 · [设计](../protocols/onvif/media-service.md) · [任务](../roadmap/development-backlog.md#t-onvif-media)

| 编号 / 操作 | 归属 · 阶段 | 使用场景 | 实现位置 | 状态 / 证据 | 缺口或适用边界 | 验收用例与断言 |
| --- | --- | --- | --- | --- | --- | --- |
| ONVIF-MEDIA-001 主辅配置读取 · GetProfiles | 设备 · 2 | 详情选择码流 | SDK OnvifServer.profile | 已实现且已验证 · 两轮 Mock · OnvifContracts · TC-ONVIF-MEDIA-001 | 内存 SOAP、媒体配置和帧计划 | TC-ONVIF-MEDIA-001 Mock 契约核对Media1 可逐一读取主辅 Profile 及 C1 来源，隐藏 H.265 主流。可选专项观察为独立读取到两个 Profile，main 和 sub 分别可解析 |
| ONVIF-MEDIA-002 主辅流地址 · GetStreamUri | 设备 · 2 | OnvifSoap.stream 和预览 | OnvifOptions.resolve 与 DeviceMedia.rtsp | 已实现且已验证 · 两轮 Mock · OnvifContracts · TC-ONVIF-MEDIA-002 | 内存 SOAP、媒体配置和帧计划 | TC-ONVIF-MEDIA-002 Mock 契约核对按 main、sub 分别请求 RTSP 地址并核对路径，未知 Profile 拒绝。可选专项观察为分别请求两个 token 并核对准确 URI，不能据此判出流 |
| ONVIF-MEDIA-003 独立主辅媒体解码 · GetStreamUri 后 RTSP PLAY | 设备 · 2 | 主辅预览 | DeviceMedia.rtsp 与 RtspServer | 已实现且已验证 · 两轮 Mock · OnvifContracts · TC-ONVIF-MEDIA-003 | 内存 SOAP、媒体配置和帧计划 | TC-ONVIF-MEDIA-003 Mock 契约核对按返回地址检查两路内存帧计划的素材、编码、尺寸和每秒帧数与 Profile 一致。可选专项观察为从返回地址解出两种目标画面，声明和实测编码、尺寸、帧率一致 |
| ONVIF-MEDIA-004 多通道配置与独立选流 · ProfileToken / SourceToken | 设备 · 2 | NVR 主辅路由 | SharedCamera.profiles、OnvifMedia | 已实现且已验证 · 两轮 Mock · OnvifContracts · TC-ONVIF-MEDIA-004 | 主选通道保留 main、sub，其他使用通道前缀 | TC-ONVIF-MEDIA-004 Mock 契约核对两通道各两条 Profile 和地址独立，C1 主流不可用时 C2 可读，错误令牌不回退。可选专项观察为两通道各两流唯一，停 C1 不影响 C2，错误 token 不转默认流 |
| ONVIF-MEDIA-005 编码参数读取 · GetVideoEncoderConfigurations / GetVideoEncoderConfigurationOptions | 设备 · 2 | 编码参数，独立客户端 | OnvifMedia.encoder、options | 已实现且已验证 · 两轮 Mock · OnvifContracts · TC-ONVIF-MEDIA-005 | 主辅分辨率和帧率固定 | TC-ONVIF-MEDIA-005 Mock 契约核对逐个编码配置比对 Profile 和可选分辨率、帧率及码率范围。可选专项观察为读取配置与 Profile 及实际帧匹配，选项未超出编码器能力 |
| ONVIF-MEDIA-006 编码参数写入 · SetVideoEncoderConfiguration | 设备 · 3 | 设备配置，独立客户端 | SharedCamera.bitrate、DeviceMedia.settings、Video.Block | 已实现且已验证 · 两轮 Mock · OnvifContracts · TC-ONVIF-MEDIA-006 | 可写项为码率上限 64 至 2048 kbps | TC-ONVIF-MEDIA-006 Mock 契约核对主流码率写后回读，拒绝越界值和忙时更改，重新绑定后主辅配置独立保留。可选专项观察为写后回读、重启验证，再独立解码。无效输入不干扰已有流 |
| ONVIF-MEDIA-007 Media2 配置枚举 · GetProfiles | 设备 · 2 | 进阶视频，平台路径待确认 | OnvifMedia.profile、GetProfiles | 已实现且已验证 · 两轮 Mock · OnvifContracts · TC-ONVIF-MEDIA-007 | 支持 All、VideoSource、VideoEncoder 和 PTZ | TC-ONVIF-MEDIA-007 Mock 契约核对Media2 联合过滤 Token 和 Type，排除无关来源，旧 Media1 列表保持可读。可选专项观察为按 Type 和 Token 过滤，Media1 旧客户端继续可用 |
| ONVIF-MEDIA-008 Media2 视频选流 · GetStreamUri | 设备 · 2 | H.265 兼容，独立客户端 | OnvifMedia.dispatch、SharedCamera.stream | 已实现且已验证 · 两轮 Mock · OnvifContracts · TC-ONVIF-MEDIA-008 | 单播 RTSP 选流，未进行媒体解码 | TC-ONVIF-MEDIA-008 Mock 契约核对Media2 返回的 C2 地址对应 H.265 内存源与编码配置，错误协议被拒。可选专项观察为用 Protocol 和 ProfileToken 取得 Uri，实解 H.265，错误协议拒绝 |
| ONVIF-MEDIA-009 设备快照 · GetSnapshotUri / HTTP GET | 设备 · 2 | 快照，独立客户端 | OnvifMedia.snapshot、SharedCamera.jpeg | 已实现且已验证 · 两轮 Mock · OnvifContracts · TC-ONVIF-MEDIA-009 | 30 秒一次性授权，使用二进制替身 | TC-ONVIF-MEDIA-009 Mock 契约核对一次性快照地址提供指定来源的 Mock JPEG 字节和采集 UTC，重用与错误令牌均拒绝。可选专项观察为取 JPEG 并解码确认通道和采集时间，错误 token 无图像 |
| ONVIF-MEDIA-010 成像选项与查询 · GetOptions / GetImagingSettings | 设备 · 3 | 图像控制，独立客户端 | OnvifMedia.image、SharedCamera.image | 已实现且已验证 · 两轮 Mock · OnvifContracts · TC-ONVIF-MEDIA-010 | 亮度、对比度、饱和度三个整数项 | TC-ONVIF-MEDIA-010 Mock 契约核对按源核对亮度、对比度和饱和度的当前值及上下限，未知来源拒绝。可选专项观察为按视频源读取当前值和有效范围，未知源拒绝 |
| ONVIF-MEDIA-011 成像参数调整 · SetImagingSettings | 设备 · 3 | 画面参数，独立客户端 | SharedCamera.image、Video.Picture、Video.Block | 已实现且已验证 · 两轮 Mock · OnvifContracts · TC-ONVIF-MEDIA-011 | 取值 0 至 100，FFmpeg 画面联动未作视觉检测 | TC-ONVIF-MEDIA-011 Mock 契约核对亮度写后读回，越界值不生效，未指定的对比度和饱和度保持。可选专项观察为写后读回，超界值不生效，启用画面联动时核对同素材亮度变化 |
| ONVIF-MEDIA-012 平台代理与停播清理 · RTSP SETUP / PLAY / TEARDOWN | 外部 · 2 | OnvifMedia.start 和 stop | OnvifEngine.start 仅广告源 | 不适用 · OnvifMedia 源码和配对流实验 | 未以默认引擎证明平台完整接入 | TC-ONVIF-MEDIA-012 从 ZLM 输出解码后仅停本次 stream，代理和读者回收，其他读者继续 |
| ONVIF-MEDIA-013 设备源读者隔离 · RTSP PLAY / TEARDOWN | 设备 · 2 | 独立双读者 | RtspServer.Client 和 Stream | 已实现且已验证 · 两轮 Mock · OnvifContracts · TC-ONVIF-MEDIA-013 | 内存 SOAP、媒体配置和帧计划 | TC-ONVIF-MEDIA-013 Mock 契约核对直连主流的两个内存读者独立推进，释放一个不影响另一个，重复关闭幂等。可选专项观察为直接连接源，停一个读者时另一路可解，最后关闭只释放本次资源 |

## T-ONVIF-REPLAY · 录像与回放服务

主阶段 2 · P1 · [设计](../protocols/onvif/recording-and-replay.md) · [任务](../roadmap/development-backlog.md#t-onvif-replay)

| 编号 / 操作 | 归属 · 阶段 | 使用场景 | 实现位置 | 状态 / 证据 | 缺口或适用边界 | 验收用例与断言 |
| --- | --- | --- | --- | --- | --- | --- |
| ONVIF-REPLAY-001 录像服务发现 · GetServices / GetServiceCapabilities | 设备 · 2 | 设备录像 capabilities | OnvifOptions.resolve 和 SDK Config | 已实现且已验证 · 两轮 Mock · OnvifContracts · TC-ONVIF-REPLAY-001 | 模拟录像提供方与内存回放游标 | TC-ONVIF-REPLAY-001 Mock 契约核对未启用、固定回放、带时段回放三种目录逐级增开服务，逐一读取能力。可选专项观察为未配置时不声明，配置固定 URI 后仅 Recording 和 Replay，再加区间才有 Search |
| ONVIF-REPLAY-002 录像列表与配置 · GetRecordings / GetRecordingConfiguration | 设备 · 2 | 独立核验设备录像目录 | SDK OnvifReplay | 已实现且已验证 · 两轮 Mock · OnvifContracts · TC-ONVIF-REPLAY-002 | 模拟录像提供方与内存回放游标 | TC-ONVIF-REPLAY-002 Mock 契约核对三条设备归档逐项回查来源和轨道，未知记录被拒。可选专项观察为核对返回 token 和来源，按 token 回查同一配置，不存在的记录拒绝 |
| ONVIF-REPLAY-003 录像覆盖信息 · GetRecordingInformation | 设备 · 2 | 独立核验设备时段 | DeviceMedia.rtspClip 与 SDK OnvifRecordingSearch | 已实现且已验证 · 两轮 Mock · OnvifContracts · TC-ONVIF-REPLAY-003 | 模拟录像提供方与内存回放游标 | TC-ONVIF-REPLAY-003 Mock 契约核对相邻片段合并后的最早、最晚 UTC 与视频轨道一致，未封存记录不可见。可选专项观察为按记录读回轨道和最早、最晚时间，与已封存文件比对，暂存文件不可见 |
| ONVIF-REPLAY-004 开始检索 · FindRecordings | 设备 · 2 | OnvifDeviceRecording.search | SDK OnvifRecordingSearch | 已实现且已验证 · 两轮 Mock · OnvifContracts · TC-ONVIF-REPLAY-004 | 仅支持全量和 token 过滤 | TC-ONVIF-REPLAY-004 Mock 契约核对有效范围返回独立搜索令牌，非法范围或租期不占用 32 个搜索名额。可选专项观察为合法 Scope 和 KeepAliveTime 获独立 SearchToken，错误参数不占用搜索会话 |
| ONVIF-REPLAY-005 结果分页与时间过滤 · GetRecordingSearchResults | 设备 · 2 | 设备录像查询结果 | OnvifRecordingSearch、SharedRecordings | 已实现且已验证 · 两轮 Mock · OnvifContracts · TC-ONVIF-REPLAY-005 | 服务按源和录像过滤，UTC 相交由客户端计算 | TC-ONVIF-REPLAY-005 Mock 契约核对按源分页后以半开 UTC 区间比对空洞、相邻边界和跨段结果，完成页无重复。可选专项观察为分页完成后对照半开区间交集，空洞与相邻边界无命中，无重项或遗漏 |
| ONVIF-REPLAY-006 结束检索和到期回收 · GetSearchState / EndSearch | 设备 · 2 | 设备录像检索清理 | SDK OnvifRecordingSearch | 已实现且已验证 · 两轮 Mock · OnvifContracts · TC-ONVIF-REPLAY-006 | 模拟录像提供方与内存回放游标 | TC-ONVIF-REPLAY-006 Mock 契约核对搜索完成与中断均可回收，已结束和过期令牌失效，其他查询继续可读。可选专项观察为完成及中断后 EndSearch 释放，过期 token 被拒，其他查询仍可读 |
| ONVIF-REPLAY-007 映射回放地址 · GetReplayUri | 设备 · 2 | OnvifDeviceRecording.play | OnvifOptions.resolve 与 SDK OnvifReplay | 已实现且已验证 · 两轮 Mock · OnvifContracts · TC-ONVIF-REPLAY-007 | 模拟录像提供方与内存回放游标 | TC-ONVIF-REPLAY-007 Mock 契约核对指定令牌解析到对应封存轨道地址，未完成录像和错误协议均不回退直播。可选专项观察为仅命中令牌返回对应归档的地址，未完成或无匹配时不打开直播 |
| ONVIF-REPLAY-008 整段归档解码 · RTSP PLAY 到 EOF | 设备 · 2 | 设备录像基础播放 | DeviceMedia.rtspClip 和 RtspServer | 已实现且已验证 · 两轮 Mock · OnvifContracts · TC-ONVIF-REPLAY-008 | 模拟录像提供方与内存回放游标 | TC-ONVIF-REPLAY-008 Mock 契约核对沿归档地址检查 2400 个内存帧索引的 UTC 与红蓝素材切换，EOF 只回调一次并释放引用。可选专项观察为从实际 URI 解至 EOF，逐帧校验颜色或摘要，读者与发布进程释放 |
| ONVIF-REPLAY-009 指定 UTC 窗口回放与定位 · PLAY Range clock / Immediate | 设备 · 2 | 设备录像播放与重定位 | OnvifReplay、ReplayRequest、Stream | 已实现且已验证 · 两轮 Mock · OnvifContracts · TC-ONVIF-REPLAY-009 | 支持正向连续片段，使用模拟帧时钟 | TC-ONVIF-REPLAY-009 Mock 契约核对clock 范围及倍速回执正确，Immediate 重定位后从新 UTC 取帧，空洞被拒。可选专项观察为独立核对 Range、响应与解码帧内 UTC，重新定位后旧帧不出现 |
| ONVIF-REPLAY-010 设备录像任务查询 · GetRecordingJobs / GetRecordingJobConfiguration | 设备 · 3 | 设备录像任务面板 | OnvifBinding 受管目录与 SDK OnvifRecordingJob | 已实现且已验证 · 两轮 Mock · OnvifContracts · TC-ONVIF-REPLAY-010 | 实际部署按录像模式配置认证和存储 | TC-ONVIF-REPLAY-010 Mock 契约核对录像任务与记录令牌分离，列表及配置关联一致，混用令牌被拒。可选专项观察为列出已配置任务并回查配置，任务和记录令牌分离且正确关联 |
| ONVIF-REPLAY-011 设备录像控制及回读 · SetRecordingJobMode / GetRecordingJobState | 设备 · 3 | OnvifDeviceRecording.mode | OnvifRecordingJob、SharedRecordings、Archive | 已实现且已验证 · 两轮 Mock · OnvifContracts · TC-ONVIF-REPLAY-011 | 需鉴权，验证作业契约和索引，不写实片 | TC-ONVIF-REPLAY-011 Mock 契约核对只读模式拒绝启录，Mock 写入器故障和录制中均隐藏暂存项，转 Idle 封存后可查。可选专项观察为Active 后确认有数据，Idle 后核对封存、可检索及可解码，失败不暴露半文件 |
| ONVIF-REPLAY-012 同一通道双协议共用录像库 · RecordingToken / TrackToken 映射 | 设备 · 2 | 国标与 ONVIF 交叉核验 | RecordingProvider、DeviceMedia.continuous、Archive | 已实现且已验证 · 两轮 Mock · OnvifContracts · TC-ONVIF-REPLAY-012 | 启用 recordings，共用设备本地封片索引 | TC-ONVIF-REPLAY-012 Mock 契约核对国标与 ONVIF 游标在相同 UTC 定位同帧，空洞一致，关闭一个读者保留另一路引用。可选专项观察为两协议取同一 UTC 秒对应相同画面标记，空洞一致，停止一路不删另一路在读文件 |
| ONVIF-REPLAY-013 平台云录像 · 平台 cloud-recording | 外部 · 2 | OnvifCloudRecordingController | OnvifEngine 提供源地址 | 不适用 · 平台控制器源码 | 模拟器只供输入媒体 | TC-ONVIF-REPLAY-013 设备录像服务关闭时仍可独立验证平台侧录制，云端结果不计设备录像 |

## T-ONVIF-PTZ · 云台与预置位

主阶段 3 · P1 · [设计](../protocols/onvif/ptz.md) · [任务](../roadmap/development-backlog.md#t-onvif-ptz)

| 编号 / 操作 | 归属 · 阶段 | 使用场景 | 实现位置 | 状态 / 证据 | 缺口或适用边界 | 验收用例与断言 |
| --- | --- | --- | --- | --- | --- | --- |
| ONVIF-PTZ-001 云台状态 · GetStatus | 设备 · 3 | 云台面板状态 | OnvifServer 加载 SDK 的 PTZ 服务 | 已实现且已验证 · 两轮 Mock · OnvifContracts · TC-ONVIF-PTZ-001 | 扩展 SDK 与共享云台状态 | TC-ONVIF-PTZ-001 Mock 契约核对main 操作后从 sub 读回同一静止姿态，另一通道不变，未知 Profile 被拒。可选专项观察为main 操作后用 sub 读回对应位置，停止后为 IDLE |
| ONVIF-PTZ-002 绝对移动 · AbsoluteMove | 设备 · 3 | OnvifPtz.move absolute | SDK OnvifPtz.move | 已实现且已验证 · 两轮 Mock · OnvifContracts · TC-ONVIF-PTZ-002 | 扩展 SDK 与共享云台状态 | TC-ONVIF-PTZ-002 Mock 契约核对三轴绝对位移落在目标值，非法坐标被拒且不改变姿态。可选专项观察为移至指定 Position 后读取三轴值，误差各小于 0.02 |
| ONVIF-PTZ-003 相对移动 · RelativeMove | 设备 · 3 | OnvifPtz.move relative | SDK OnvifPtz.move | 已实现且已验证 · 两轮 Mock · OnvifContracts · TC-ONVIF-PTZ-003 | 扩展 SDK 与共享云台状态 | TC-ONVIF-PTZ-003 Mock 契约核对sub 相对移动后 main 回读三轴累加值。可选专项观察为sub 发送 Translation，main 读值等于原值与位移之和，测试点不触边 |
| ONVIF-PTZ-004 连续移动 · ContinuousMove | 设备 · 3 | OnvifPtz.move continuous | SDK OnvifPtz.continuous | 已实现且已验证 · 两轮 Mock · OnvifContracts · TC-ONVIF-PTZ-004 | 扩展 SDK 与共享云台状态 | TC-ONVIF-PTZ-004 Mock 契约核对两秒连续移动在模拟时钟推进后显示 MOVING 和对应轴位移。可选专项观察为给定正向速度和 2 秒超时，观察 MOVING 和位移增长 |
| ONVIF-PTZ-005 云台停止 · Stop | 设备 · 3 | 云台面板停止 | SDK OnvifPtz.stop | 已实现且已验证 · 两轮 Mock · OnvifContracts · TC-ONVIF-PTZ-005 | 扩展 SDK 与共享云台状态 | TC-ONVIF-PTZ-005 Mock 契约核对双轴 Stop 后立即静止，推进 120 毫秒读回无漂移。可选专项观察为双标志为真，停止后两次采样相隔 120 ms 无持续漂移 |
| ONVIF-PTZ-006 设置预置点 · SetPreset | 设备 · 3 | 云台面板保存 | SDK OnvifPtz.setPreset | 已实现且已验证 · 两轮 Mock · OnvifContracts · TC-ONVIF-PTZ-006 | 扩展 SDK 与共享云台状态 | TC-ONVIF-PTZ-006 Mock 契约核对静止时新建预置点，另一 Profile 通过返回的令牌查到该点。可选专项观察为静止时省略 token 新建，返回标识可被另一 profile 查到 |
| ONVIF-PTZ-007 查询预置点 · GetPresets | 设备 · 3 | 云台面板刷新 | SDK OnvifPtz.presets | 已实现且已验证 · 两轮 Mock · OnvifContracts · TC-ONVIF-PTZ-007 | 扩展 SDK 与共享云台状态 | TC-ONVIF-PTZ-007 Mock 契约核对特殊字符名称按原文回读，更新预置点时令牌保持不变。可选专项观察为写入后从 sub 核对 token 和带特殊字符的名称 |
| ONVIF-PTZ-008 调用预置点 · GotoPreset | 设备 · 3 | 云台面板调用 | SDK OnvifPtz.gotoPreset | 已实现且已验证 · 两轮 Mock · OnvifContracts · TC-ONVIF-PTZ-008 | 扩展 SDK 与共享云台状态 | TC-ONVIF-PTZ-008 Mock 契约核对离开后可恢复预置点三轴位置，删除后原令牌不能跳转。可选专项观察为离开预置位置再调用，读回预期水平位置，删除后调用被拒 |
| ONVIF-PTZ-009 删除预置点 · RemovePreset | 设备 · 3 | 云台面板删除 | SDK OnvifPtz.removePreset | 已实现且已验证 · 两轮 Mock · OnvifContracts · TC-ONVIF-PTZ-009 | 扩展 SDK 与共享云台状态 | TC-ONVIF-PTZ-009 Mock 契约核对删除后列表为空，错误调用不改变位置，复用编号时旧令牌失效。可选专项观察为读回列表不含原 token，错误调用不改变姿态 |
| ONVIF-PTZ-010 节点与配置查询 · GetNodes / GetConfigurations / GetConfigurationOptions | 设备 · 3 | 可用范围探测，独立客户端 | SDK OnvifPtz | 已实现且已验证 · 两轮 Mock · OnvifContracts · TC-ONVIF-PTZ-010 | 扩展 SDK 与共享云台状态 | TC-ONVIF-PTZ-010 Mock 契约核对两组 PTZ 配置均关联有效节点，核对超时及坐标范围并拒绝错误令牌。可选专项观察为令牌、配置、节点一致，核对超时和坐标范围，错误令牌失败 |
| ONVIF-PTZ-011 缺轴、超时保护与运动中写入 · ContinuousMove / SetPreset | 设备 · 3 | 厂商兼容和异常控制 | OnvifPtz、CameraHead | 已实现且已验证 · 两轮 Mock · OnvifContracts · TC-ONVIF-PTZ-011 | 独立计时，按模拟时钟验收 | TC-ONVIF-PTZ-011 Mock 契约核对省略轴继续移动，单轴超时独立停止，显式零停止，运动中保存预置点被拒。可选专项观察为省略轴保留运动，显式零停止，移动中写预置失败，超时自动停 |
| ONVIF-PTZ-012 双协议共享姿态及预置点 · GetStatus / GetPresets | 设备 · 3 | 同一设备多入口控制 | PtzPort、SharedControls、CameraHead | 已实现且已验证 · 两轮 Mock · OnvifContracts · TC-ONVIF-PTZ-012 | GB 端使用已解析命令对象 | TC-ONVIF-PTZ-012 Mock 契约核对模拟国标解码后的移动命令由 SOAP 读回并停止，重建机头后保留数字预置点和令牌映射。可选专项观察为国标移动后 SOAP 读回同一位置，切换协议停住，重启后预置点仍存在 |

## T-ONVIF-EVENT · 事件订阅与拉取

主阶段 3 · P1 · [设计](../protocols/onvif/events.md) · [任务](../roadmap/development-backlog.md#t-onvif-event)

| 编号 / 操作 | 归属 · 阶段 | 使用场景 | 实现位置 | 状态 / 证据 | 缺口或适用边界 | 验收用例与断言 |
| --- | --- | --- | --- | --- | --- | --- |
| ONVIF-EVENT-001 创建订阅 · CreatePullPointSubscription | 设备 · 3 | OnvifEventService.subscribe | SDK OnvifEvents | 已实现且已验证 · 两轮 Mock · OnvifContracts · TC-ONVIF-EVENT-001 | 扩展 SDK 拉取订阅和模拟属性源 | TC-ONVIF-EVENT-001 Mock 契约核对创建订阅返回有效 PullPoint 地址和 20 秒租期，能通过该地址拉取。可选专项观察为取得合法 SubscriptionReference 和有效租期，后续对订阅地址实际拉取 |
| ONVIF-EVENT-002 事件拉取与恢复 · PullMessages | 设备 · 3 | OnvifEventPanel 拉取 | SDK OnvifEvents.pull | 已实现且已验证 · 两轮 Mock · OnvifContracts · TC-ONVIF-EVENT-002 | 扩展 SDK 拉取订阅和模拟属性源 | TC-ONVIF-EVENT-002 Mock 契约核对兼容模式按序拉到运动开始和结束，消费后空拉不重复。可选专项观察为第一次按序获得 true 与 false，下一次无新事件返回空列表 |
| ONVIF-EVENT-003 续订 · Renew | 设备 · 3 | OnvifEventService.renew | SDK OnvifEvents.renew | 已实现且已验证 · 两轮 Mock · OnvifContracts · TC-ONVIF-EVENT-003 | 扩展 SDK 拉取订阅和模拟属性源 | TC-ONVIF-EVENT-003 Mock 契约核对同一订阅续期后终止时间推进，原地址仍可用。可选专项观察为同一订阅续期后 TerminationTime 推进，地址保持可用 |
| ONVIF-EVENT-004 主动退订 · Unsubscribe | 设备 · 3 | OnvifEventService.unsubscribe | SDK OnvifEvents.unsubscribe | 已实现且已验证 · 两轮 Mock · OnvifContracts · TC-ONVIF-EVENT-004 | 扩展 SDK 拉取订阅和模拟属性源 | TC-ONVIF-EVENT-004 Mock 契约核对退订释放订阅并使旧地址返回 Fault。可选专项观察为退订后原地址拉取被拒，订阅回收 |
| ONVIF-EVENT-005 自然过期与重新订阅 · TerminationTime / PullMessages | 设备 · 3 | 订阅过期处理 | SDK OnvifEvents.active | 已实现且已验证 · 两轮 Mock · OnvifContracts · TC-ONVIF-EVENT-005 | 扩展 SDK 拉取订阅和模拟属性源 | TC-ONVIF-EVENT-005 Mock 契约核对订阅自然到期中断长等待，旧地址失效，新建订阅可独立拉取。可选专项观察为不续订至过期，原地址不可用，新建地址可拉取，旧等待者退出 |
| ONVIF-EVENT-006 事件主题查询与过滤 · GetEventProperties / Filter | 设备 · 3 | 过滤订阅，独立客户端 | EventFilter、OnvifEvents | 已实现且已验证 · 两轮 Mock · OnvifContracts · TC-ONVIF-EVENT-006 | ConcreteSet 和来源相等过滤子集 | TC-ONVIF-EVENT-006 Mock 契约核对四个公布主题支持按源及并集订阅，排除不匹配事件，非法过滤器不占名额。可选专项观察为公布主题能被订阅，只收匹配来源，未知主题不建立订阅 |
| ONVIF-EVENT-007 订阅状态同步 · SetSynchronizationPoint | 设备 · 3 | 重连补状态，独立客户端 | EventSource、SharedControls | 已实现且已验证 · 两轮 Mock · OnvifContracts · TC-ONVIF-EVENT-007 | 以设备当前属性快照为准 | TC-ONVIF-EVENT-007 Mock 契约核对运动激活与恢复后分别同步，收到真实属性值为真及假的 Initialized 消息。可选专项观察为运动进行中同步返回 Initialized=true，结束后重同步为 false |
| ONVIF-EVENT-008 动态告警和跨协议关联 · NotificationMessage | 设备 · 3 | 运动、遮挡与故障恢复 | SharedControls、GbEvents、EventClient | 已实现且已验证 · 两轮 Mock · OnvifContracts · TC-ONVIF-EVENT-008 | 检查模拟来源和 UTC，不接平台 | TC-ONVIF-EVENT-008 Mock 契约核对D7 激活与恢复共享告警标识，领域来源、UTC 与序号匹配，重复动作及 D8 无额外消息。可选专项观察为只触发 D7 并恢复，独立客户端按序拉取，两协议核对源和 UTC，D8 不串 |
| ONVIF-EVENT-009 拉取背压与订阅隔离 · PullMessages.MessageLimit | 设备 · 3 | 并发订阅管理 | OnvifEvents、ExtendedStartup.contribute | 已实现且已验证 · 两轮 Mock · OnvifContracts · TC-ONVIF-EVENT-009 | 每批上限 16，溢出后可请求重新同步 | TC-ONVIF-EVENT-009 Mock 契约核对上限 17 时分 16 和 2 条有序返回，溢出可观测并可同步，取消长拉取不阻塞其他订阅。可选专项观察为请求大于可提供条数时按规范分批返回，取消一端不阻塞其他操作 |
