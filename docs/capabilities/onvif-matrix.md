# ONVIF 能力与验收索引

由 [capabilities.yaml](../capabilities/capabilities.yaml) 生成，修改源后重新生成。

状态范围见[扩展候选 Mock 报告](../acceptance/remaining-33.md)、[默认版本历史报告](../acceptance/device-report.md)和[历史基线](../acceptance/baseline.md)。按行查看归属和[开发阶段](../roadmap/implementation-phases.md)，测试与外部行单列。用例按[前置与清理](../acceptance/onvif-cases.md)执行。

| 当前状态 | 条数 |
| --- | --- |
| 已实现且已验证 | 59 |
| 已实现但未验证 | 5 |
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
| ONVIF-DISCOVERY-001 单播设备发现 · Probe / ProbeMatches | 设备 · 1 | 手工接入前独立校验 | OnvifBinding.proveDiscovery | 已实现但未验证 · 历史 B4 独立单播，新绑定启动自检 | 本轮未独立测 UDP | TC-ONVIF-DISCOVERY-001 逐台核对 RelatesTo、唯一 EPR 和正确 XAddr，停一台后仅另一台应答 |
| ONVIF-DISCOVERY-002 受控组播发现 · Probe / ProbeMatch | 设备 · 1 | OnvifMedia.discover 经 ZLM | OnvifOptions.requireIsolatedLink 与 SDK Config.multicast | 已实现但未验证 · 静态核对 b15d7ee 和 0.1.2 | 仅显式隔离 Linux 链路，未实发 | TC-ONVIF-DISCOVERY-002 独立客户端发现目标 EPR，销毁后无应答且已退组 |
| ONVIF-DISCOVERY-003 稳定设备身份 · EndpointReference / SerialNumber | 设备 · 1 | 受信登记及重启重识别 | ExtendedStartup.identity、OnvifServer.Identity | 已实现且已验证 · 两轮 Mock · CameraBridgeMock / CameraContract · D7 重绑 UUID、序列号一致，D8 和异命名空间不同 | 部署需固定 namespace 和 deviceId | TC-ONVIF-DISCOVERY-003 Mock 契约核对D7 重绑 UUID、序列号一致，D8 和异命名空间不同。原专项观察项为同一 D7 重绑后 EPR 与序列号不变，D8 不同，跨命名空间无冲突 |
| ONVIF-DISCOVERY-004 发现范围过滤 · Probe.Scopes / MatchBy | 设备 · 1 | 发现结果筛选，平台具体过滤待确认 | DiscoveryMetadata、ExtendedStartup.scopes | 已实现且已验证 · 两轮 Mock · CameraContract · 作用域按路径段匹配，更新后旧范围失效、元数据版本递增 | 最多 16 个配置范围，名称过长不附加名称范围 | TC-ONVIF-DISCOVERY-004 Mock 契约核对作用域按路径段匹配，更新后旧范围失效、元数据版本递增。原专项观察项为匹配条件仅 D7 返回，非匹配无答，变更后 MetadataVersion 递增 |
| ONVIF-DISCOVERY-005 上线离线通告 · Hello / Bye | 设备 · 1 | 发现变化，现平台监听待确认 | DiscoveryMetadata.notice、OnvifServer.announce | 已实现且已验证 · 两轮 Mock · CameraContract · Hello 和 Bye 的动作与 EPR 一致 | 需隔离组播和显式 announce，异常终止无 Bye | TC-ONVIF-DISCOVERY-005 Mock 契约核对Hello 和 Bye 的动作与 EPR 一致。原专项观察项为观察受控启停通告对应同一 EPR，异常终止另以超时判断 |
| ONVIF-DISCOVERY-006 按身份解析地址 · Resolve / ResolveMatches | 设备 · 1 | 地址重绑，独立客户端 | Discovery.unicast、DiscoveryMetadata.reply | 已实现且已验证 · 两轮 Mock · CameraContract · 仅目标 EPR 有响应，RelatesTo 和 XAddr 对应，移除后无答 | 客户端仅向明确指定的单播地址请求 | TC-ONVIF-DISCOVERY-006 Mock 契约核对仅目标 EPR 有响应，RelatesTo 和 XAddr 对应，移除后无答。原专项观察项为目标 EPR 仅解析到当前地址，已移除 EPR 无有效匹配 |
| ONVIF-DISCOVERY-007 SOAP 凭据认证 · UsernameToken / PasswordDigest | 设备 · 1 | 凭据登记与带认证探测 | OnvifOptions.auth 与 SDK Config | 已实现且已验证 · ds-soap inspect 公开时钟、未认证 401、授权成功 | 仅 WS-Security UsernameToken | TC-ONVIF-DISCOVERY-007 核对授权信息成功和未授权拒绝，校时可用不计已认证 |
| ONVIF-DISCOVERY-008 HTTP 层认证 · HTTP Digest | 设备 · 1 | 厂商设备兼容，平台适用性待确认 | DigestAccess、DigestHeader、OnvifClient | 已实现且已验证 · 两轮 Mock · CameraContract · 匿名拒绝、挑战后读取、重复计数拒绝 | 显式 SHA-256、qop=auth，公开时钟保持原行为 | TC-ONVIF-DISCOVERY-008 Mock 契约核对匿名拒绝、挑战后读取、重复计数拒绝。原专项观察项为独立按声明方式完成授权读取，未授权不返回受保护信息 |
| ONVIF-DISCOVERY-009 共享传输下设备隔离 · 按 UUID 路由和独立 UDP 端口 | 设备 · 4 | 多台设备同时登记 | OnvifServerGroup、ExtendedStartup.release | 已实现且已验证 · 两轮 Mock · CameraContract · 共享路径按身份隔离，一台退役后另一台可用，最后解除绑定 | 共享 HTTP 仅回环，UDP 独立，使用内存传输替身 | TC-ONVIF-DISCOVERY-009 Mock 契约核对共享路径按身份隔离，一台退役后另一台可用，最后解除绑定。原专项观察项为共享端口两相机信息不串，移除一个路径后另一台可查，最后监听归零 |
| ONVIF-DISCOVERY-010 发布地址与监听地址分离 · XAddrs / XAddr | 设备 · 1 | 跨容器手动添加 | OnvifServer.Extensions、localEndpoint | 已实现且已验证 · 两轮 Mock · CameraContract · 本机自检与发布端口分离，拒绝跨网络边界发布 | 仅分离 HTTP origin，RTSP 另受设备源约束 | TC-ONVIF-DISCOVERY-010 Mock 契约核对本机自检与发布端口分离，拒绝跨网络边界发布。原专项观察项为获准对端可按声明访问服务，回环模式不对外发布，越界配置被拒 |

## T-ONVIF-DEVICE · 设备服务

主阶段 1 · P1 · [设计](../protocols/onvif/device-service.md) · [任务](../roadmap/development-backlog.md#t-onvif-device)

| 编号 / 操作 | 归属 · 阶段 | 使用场景 | 实现位置 | 状态 / 证据 | 缺口或适用边界 | 验收用例与断言 |
| --- | --- | --- | --- | --- | --- | --- |
| ONVIF-DEVICE-001 读取设备信息 · GetDeviceInformation | 设备 · 1 | 设备详情和 presence 探测 | OnvifBinding 与 SDK GetDeviceInformation | 已实现且已验证 · ds-soap inspect 型号及 wireSerial 隔离 | 厂商、固件、硬件由 SDK 固定 | TC-ONVIF-DEVICE-001 实收型号等于预期身份，序列号非空且同批不重复 |
| ONVIF-DEVICE-002 服务目录 · GetServices | 设备 · 1 | 预览、控制和事件服务定位 | SDK GetServices | 已实现且已验证 · ds-soap inspect 四类配置的目录比对 | IncludeCapability=true 未验 | TC-ONVIF-DEVICE-002 false 请求含 Device、Media1、PTZ、Events 地址，未配置录像时无录像服务 |
| ONVIF-DEVICE-003 分类能力查询 · GetCapabilities | 设备 · 1 | 媒体兼容性检查，独立客户端 | SDK GetCapabilities | 已实现且已验证 · ds-soap inspect Media 与 All 对照目录并逐项请求 | 未验证所有分类 | TC-ONVIF-DEVICE-003 对照 Media 与 All 结果，各服务地址和 GetServices 相符且可访问 |
| ONVIF-DEVICE-004 UTC 时钟 · GetSystemDateAndTime | 设备 · 1 | 校时及模拟器自检 | SDK GetSystemDateAndTime | 已实现且已验证 · ds-soap inspect 公开 UTC 偏差小于 10 秒 | 不代表已认证 | TC-ONVIF-DEVICE-004 UTC 可解析且与测试机偏差小于 10 秒，停机后不再判健康 |
| ONVIF-DEVICE-005 设备在线状态回读 · GetDeviceInformation 与启停 | 设备 · 1 | OnvifPresence.probe | OnvifBinding.observe 和 snapshot | 已实现且已验证 · ds-onvif-http recovery 停启、外部 SOAP 计数和旁路核对 | 仅设备端，无平台在线结论 | TC-ONVIF-DEVICE-005 运行时能读身份，设备停机后不可达，恢复后再次读取并核对身份，独立记录外部访问 |
| ONVIF-DEVICE-006 虚拟网卡读取 · GetNetworkInterfaces | 设备 · 1 | 设备参数，独立客户端 | DeviceManagement、SharedCamera.network | 已实现且已验证 · 两轮 Mock · CameraContract / CameraBridgeMock · eth0、虚拟 MAC 和私有地址读回一致 | 单虚拟网卡，不读取宿主硬件地址 | TC-ONVIF-DEVICE-006 Mock 契约核对eth0、虚拟 MAC 和私有地址读回一致。原专项观察项为读取接口 token、启用状态、地址与模板一致，不泄露宿主网卡 |
| ONVIF-DEVICE-007 虚拟网卡修改 · SetNetworkInterfaces | 设备 · 3 | 设备参数，独立客户端 | NetworkService、VirtualDevice.Boot.change | 已实现且已验证 · 两轮 Mock · CameraContract / CameraBridgeMock · 静态 IPv4 原子生效，错误字段保持旧值，重绑读回 | RebootNeeded=false，不提供 DHCP 或宿主网络变更 | TC-ONVIF-DEVICE-007 Mock 契约核对静态 IPv4 原子生效，错误字段保持旧值，重绑读回。原专项观察项为合法写后按 RebootNeeded 核对生效时间，拒绝项保持旧配置 |
| ONVIF-DEVICE-008 设备远程重启 · SystemReboot | 设备 · 3 | 设备维护，独立客户端 | NetworkService、OnvifServer.handle、Boot.reboot | 已实现且已验证 · 两轮 Mock · CameraContract / CameraBridgeMock · 先完成应答再重启，旧授权失效，其他设备不变 | 用内存状态模拟重绑和回调 | TC-ONVIF-DEVICE-008 Mock 契约核对先完成应答再重启，旧授权失效，其他设备不变。原专项观察项为应答后旧代连接失效，新代身份与配置保留，D8 不受影响 |
| ONVIF-DEVICE-009 多设备冷启动稳定性 · Probe 加设备身份探测 | 设备 · 4 | 多相机接入 | OnvifBinding.BOOTSTRAP、proveDiscovery | 已实现且已验证 · 两轮 Mock · CameraContract · 每轮模拟两批 32 个身份，各轮询三次并清空注册表 | 只核对冷启动契约，未测启动耗时或并发容量 | TC-ONVIF-DEVICE-009 Mock 契约核对每轮模拟两批 32 个身份，各轮询三次并清空注册表。原专项观察项为按相同参数重复冷启动 32 台，全量核身份和持续轮询，首次失败必须留痕并查因 |
| ONVIF-DEVICE-010 平台网段访问策略 · OnvifNetwork 平台策略 | 外部 · 1 | 业务设置中的 ONVIF 网络 | OnvifEngine 仅控制自身监听 | 不适用 · OnvifNetworkSettingsController 源码 | 避免将平台策略写入虚拟设备 | TC-ONVIF-DEVICE-010 受控修改平台策略后对照允许与拒绝，设备参数保持不变 |

## T-ONVIF-MEDIA · ONVIF 主辅流

主阶段 2 · P1 · [设计](../protocols/onvif/media-service.md) · [任务](../roadmap/development-backlog.md#t-onvif-media)

| 编号 / 操作 | 归属 · 阶段 | 使用场景 | 实现位置 | 状态 / 证据 | 缺口或适用边界 | 验收用例与断言 |
| --- | --- | --- | --- | --- | --- | --- |
| ONVIF-MEDIA-001 主辅配置读取 · GetProfiles | 设备 · 2 | 详情选择码流 | SDK OnvifServer.profile | 已实现且已验证 · ds-soap media 两 token 与 H264 参数 | 按 SDK 声明核对，实际画面未验 | TC-ONVIF-MEDIA-001 独立读取到两个 Profile，main 和 sub 分别可解析 |
| ONVIF-MEDIA-002 主辅流地址 · GetStreamUri | 设备 · 2 | OnvifSoap.stream 和预览 | OnvifOptions.resolve 与 DeviceMedia.rtsp | 已实现且已验证 · ds-soap media 地址、错误及缺失 token | 未全面校验 StreamSetup，出流另验 | TC-ONVIF-MEDIA-002 分别请求两个 token 并核对准确 URI，不能据此判出流 |
| ONVIF-MEDIA-003 独立主辅媒体解码 · GetStreamUri 后 RTSP PLAY | 设备 · 2 | 主辅预览 | DeviceMedia.rtsp 与 RtspServer | 已实现但未验证 · 内置 H264 主辅流 URI 经 SOAP 读取 | 独立播放和解码专项未执行 | TC-ONVIF-MEDIA-003 从返回地址解出两种目标画面，声明和实测编码、尺寸、帧率一致 |
| ONVIF-MEDIA-004 多通道配置与独立选流 · ProfileToken / SourceToken | 设备 · 2 | NVR 主辅路由 | SharedCamera.profiles、OnvifMedia | 已实现且已验证 · 两轮 Mock · CameraContract / CameraBridgeMock · 两通道四路独立，停用一路不影响另一路，错误 token 拒绝 | 主选通道保留 main、sub，其他使用通道前缀 | TC-ONVIF-MEDIA-004 Mock 契约核对两通道四路独立，停用一路不影响另一路，错误 token 拒绝。原专项观察项为两通道各两流唯一，停 C1 不影响 C2，错误 token 不转默认流 |
| ONVIF-MEDIA-005 编码参数读取 · GetVideoEncoderConfigurations / GetVideoEncoderConfigurationOptions | 设备 · 2 | 编码参数，独立客户端 | OnvifMedia.encoder、options | 已实现且已验证 · 两轮 Mock · CameraContract / CameraBridgeMock · 配置、分辨率、编码、码率和选项与模拟源一致 | 主辅分辨率和帧率固定 | TC-ONVIF-MEDIA-005 Mock 契约核对配置、分辨率、编码、码率和选项与模拟源一致。原专项观察项为读取配置与 Profile 及实际帧匹配，选项未超出编码器能力 |
| ONVIF-MEDIA-006 编码参数写入 · SetVideoEncoderConfiguration | 设备 · 3 | 设备配置，独立客户端 | SharedCamera.bitrate、DeviceMedia.settings、Video.Block | 已实现且已验证 · 两轮 Mock · CameraContract / CameraBridgeMock · 写入、读回、重绑及忙碌冲突，越界值不生效 | 可写项为码率上限 64 至 2048 kbps | TC-ONVIF-MEDIA-006 Mock 契约核对写入、读回、重绑及忙碌冲突，越界值不生效。原专项观察项为写后回读、重启验证，再独立解码。无效输入不干扰已有流 |
| ONVIF-MEDIA-007 Media2 配置枚举 · GetProfiles | 设备 · 2 | 进阶视频，平台路径待确认 | OnvifMedia.profile、GetProfiles | 已实现且已验证 · 两轮 Mock · CameraContract · Media2 按 Token 和 Type 过滤，Media1 只暴露 H.264 | 支持 All、VideoSource、VideoEncoder 和 PTZ | TC-ONVIF-MEDIA-007 Mock 契约核对Media2 按 Token 和 Type 过滤，Media1 只暴露 H.264。原专项观察项为按 Type 和 Token 过滤，Media1 旧客户端继续可用 |
| ONVIF-MEDIA-008 Media2 视频选流 · GetStreamUri | 设备 · 2 | H.265 兼容，独立客户端 | OnvifMedia.dispatch、SharedCamera.stream | 已实现且已验证 · 两轮 Mock · CameraContract / CameraBridgeMock · 按 Protocol 和 ProfileToken 返回 H.265 对应 URI，非法协议拒绝 | 单播 RTSP 选流，未进行媒体解码 | TC-ONVIF-MEDIA-008 Mock 契约核对按 Protocol 和 ProfileToken 返回 H.265 对应 URI，非法协议拒绝。原专项观察项为用 Protocol 和 ProfileToken 取得 Uri，实解 H.265，错误协议拒绝 |
| ONVIF-MEDIA-009 设备快照 · GetSnapshotUri / HTTP GET | 设备 · 2 | 快照，独立客户端 | OnvifMedia.snapshot、SharedCamera.jpeg | 已实现且已验证 · 两轮 Mock · CameraContract · 授权首次返回 JPEG 字节及采集时间，复用、旧代、未知令牌拒绝 | 30 秒一次性授权，使用二进制替身 | TC-ONVIF-MEDIA-009 Mock 契约核对授权首次返回 JPEG 字节及采集时间，复用、旧代、未知令牌拒绝。原专项观察项为取 JPEG 并解码确认通道和采集时间，错误 token 无图像 |
| ONVIF-MEDIA-010 成像选项与查询 · GetOptions / GetImagingSettings | 设备 · 3 | 图像控制，独立客户端 | OnvifMedia.image、SharedCamera.image | 已实现且已验证 · 两轮 Mock · CameraContract / CameraBridgeMock · 按源查询选项和当前值，未知来源拒绝 | 亮度、对比度、饱和度三个整数项 | TC-ONVIF-MEDIA-010 Mock 契约核对按源查询选项和当前值，未知来源拒绝。原专项观察项为按视频源读取当前值和有效范围，未知源拒绝 |
| ONVIF-MEDIA-011 成像参数调整 · SetImagingSettings | 设备 · 3 | 画面参数，独立客户端 | SharedCamera.image、Video.Picture、Video.Block | 已实现且已验证 · 两轮 Mock · CameraContract / CameraBridgeMock · 局部写入保留其他项，越界不生效，通道隔离 | 取值 0 至 100，FFmpeg 画面联动未作视觉检测 | TC-ONVIF-MEDIA-011 Mock 契约核对局部写入保留其他项，越界不生效，通道隔离。原专项观察项为写后读回，超界值不生效，启用画面联动时核对同素材亮度变化 |
| ONVIF-MEDIA-012 平台代理与停播清理 · RTSP SETUP / PLAY / TEARDOWN | 外部 · 2 | OnvifMedia.start 和 stop | OnvifEngine.start 仅广告源 | 不适用 · OnvifMedia 源码和配对流实验 | 未以默认引擎证明平台完整接入 | TC-ONVIF-MEDIA-012 从 ZLM 输出解码后仅停本次 stream，代理和读者回收，其他读者继续 |
| ONVIF-MEDIA-013 设备源读者隔离 · RTSP PLAY / TEARDOWN | 设备 · 2 | 独立双读者 | RtspServer.Client 和 Stream | 已实现但未验证 · 协议接线和编译 | 双读者接收与释放未实测 | TC-ONVIF-MEDIA-013 直接连接源，停一个读者时另一路可解，最后关闭只释放本次资源 |

## T-ONVIF-REPLAY · 录像与回放服务

主阶段 2 · P1 · [设计](../protocols/onvif/recording-and-replay.md) · [任务](../roadmap/development-backlog.md#t-onvif-replay)

| 编号 / 操作 | 归属 · 阶段 | 使用场景 | 实现位置 | 状态 / 证据 | 缺口或适用边界 | 验收用例与断言 |
| --- | --- | --- | --- | --- | --- | --- |
| ONVIF-REPLAY-001 录像服务发现 · GetServices / GetServiceCapabilities | 设备 · 2 | 设备录像 capabilities | OnvifOptions.resolve 和 SDK Config | 已实现且已验证 · ds-onvif-http peers、index、unindexed、recording 目录比较 | 未实测外置 RTSP 发布者 | TC-ONVIF-REPLAY-001 未配置时不声明，配置固定 URI 后仅 Recording 和 Replay，再加区间才有 Search |
| ONVIF-REPLAY-002 录像列表与配置 · GetRecordings / GetRecordingConfiguration | 设备 · 2 | 独立核验设备录像目录 | SDK OnvifReplay | 已实现且已验证 · ds-soap archive 读取来源、配置、非法令牌 | 仅单记录令牌 | TC-ONVIF-REPLAY-002 核对返回 token 和来源，按 token 回查同一配置，不存在的记录拒绝 |
| ONVIF-REPLAY-003 录像覆盖信息 · GetRecordingInformation | 设备 · 2 | 独立核验设备时段 | DeviceMedia.rtspClip 与 SDK OnvifRecordingSearch | 已实现且已验证 · ds-soap archive 读轨道与固定区间，受管封片后可查 | 单片，未核对解码时长 | TC-ONVIF-REPLAY-003 按记录读回轨道和最早、最晚时间，与已封存文件比对，暂存文件不可见 |
| ONVIF-REPLAY-004 开始检索 · FindRecordings | 设备 · 2 | OnvifDeviceRecording.search | SDK OnvifRecordingSearch | 已实现且已验证 · ds-soap search 启动、空结果、无效租期 | 仅支持全量和 token 过滤 | TC-ONVIF-REPLAY-004 合法 Scope 和 KeepAliveTime 获独立 SearchToken，错误参数不占用搜索会话 |
| ONVIF-REPLAY-005 结果分页与时间过滤 · GetRecordingSearchResults | 设备 · 2 | 设备录像查询结果 | OnvifRecordingSearch、SharedRecordings | 已实现且已验证 · 两轮 Mock · RecordingProviderCheck / ReplayWindowMock · 分页快照、过滤、过期、空洞与半开区间一致 | 服务按源和录像过滤，UTC 相交由客户端计算 | TC-ONVIF-REPLAY-005 Mock 契约核对分页快照、过滤、过期、空洞与半开区间一致。原专项观察项为分页完成后对照半开区间交集，空洞与相邻边界无命中，无重项或遗漏 |
| ONVIF-REPLAY-006 结束检索和到期回收 · GetSearchState / EndSearch | 设备 · 2 | 设备录像检索清理 | SDK OnvifRecordingSearch | 已实现且已验证 · ds-soap search EndSearch、过期令牌被拒 | 丢包和并发检索未测 | TC-ONVIF-REPLAY-006 完成及中断后 EndSearch 释放，过期 token 被拒，其他查询仍可读 |
| ONVIF-REPLAY-007 映射回放地址 · GetReplayUri | 设备 · 2 | OnvifDeviceRecording.play | OnvifOptions.resolve 与 SDK OnvifReplay | 已实现且已验证 · ds-soap archive 命中、无效令牌及未封存拒绝 | URI 不代表实际媒体可读 | TC-ONVIF-REPLAY-007 仅命中令牌返回对应归档的地址，未完成或无匹配时不打开直播 |
| ONVIF-REPLAY-008 整段归档解码 · RTSP PLAY 到 EOF | 设备 · 2 | 设备录像基础播放 | DeviceMedia.rtspClip 和 RtspServer | 已实现但未验证 · ds-soap archive 获取独立归档地址 | 整片解码与 EOF 未实测 | TC-ONVIF-REPLAY-008 从实际 URI 解至 EOF，逐帧校验颜色或摘要，读者与发布进程释放 |
| ONVIF-REPLAY-009 指定 UTC 窗口回放与定位 · PLAY Range clock / Immediate | 设备 · 2 | 设备录像播放与重定位 | OnvifReplay、ReplayRequest、Stream | 已实现且已验证 · 两轮 Mock · RecordingProviderCheck / ReplayWindowMock · 轨道、UTC 请求和响应对应，重新定位后不返回旧标记 | 支持正向连续片段，使用模拟帧时钟 | TC-ONVIF-REPLAY-009 Mock 契约核对轨道、UTC 请求和响应对应，重新定位后不返回旧标记。原专项观察项为独立核对 Range、响应与解码帧内 UTC，重新定位后旧帧不出现 |
| ONVIF-REPLAY-010 设备录像任务查询 · GetRecordingJobs / GetRecordingJobConfiguration | 设备 · 3 | 设备录像任务面板 | OnvifBinding 受管目录与 SDK OnvifRecordingJob | 已实现且已验证 · ds-soap job 任务、配置和录像标识核对 | 需要认证与专属空目录 | TC-ONVIF-REPLAY-010 列出已配置任务并回查配置，任务和记录令牌分离且正确关联 |
| ONVIF-REPLAY-011 设备录像控制及回读 · SetRecordingJobMode / GetRecordingJobState | 设备 · 3 | OnvifDeviceRecording.mode | OnvifRecordingJob、SharedRecordings、Archive | 已实现且已验证 · 两轮 Mock · RecordingProviderCheck / ReplayWindowMock · 任务启动、停止、读回与错误传播，未封片不可检索 | 需鉴权，验证作业契约和索引，不写实片 | TC-ONVIF-REPLAY-011 Mock 契约核对任务启动、停止、读回与错误传播，未封片不可检索。原专项观察项为Active 后确认有数据，Idle 后核对封存、可检索及可解码，失败不暴露半文件 |
| ONVIF-REPLAY-012 同一通道双协议共用录像库 · RecordingToken / TrackToken 映射 | 设备 · 2 | 国标与 ONVIF 交叉核验 | RecordingProvider、DeviceMedia.continuous、Archive | 已实现且已验证 · 两轮 Mock · ReplayWindowMock · 两个协议读同一时间点的素材与帧标记，空洞一致且独立释放 | 启用 recordings，共用设备本地封片索引 | TC-ONVIF-REPLAY-012 Mock 契约核对两个协议读同一时间点的素材与帧标记，空洞一致且独立释放。原专项观察项为两协议取同一 UTC 秒对应相同画面标记，空洞一致，停止一路不删另一路在读文件 |
| ONVIF-REPLAY-013 平台云录像 · 平台 cloud-recording | 外部 · 2 | OnvifCloudRecordingController | OnvifEngine 提供源地址 | 不适用 · 平台控制器源码 | 模拟器只供输入媒体 | TC-ONVIF-REPLAY-013 设备录像服务关闭时仍可独立验证平台侧录制，云端结果不计设备录像 |

## T-ONVIF-PTZ · 云台与预置位

主阶段 3 · P1 · [设计](../protocols/onvif/ptz.md) · [任务](../roadmap/development-backlog.md#t-onvif-ptz)

| 编号 / 操作 | 归属 · 阶段 | 使用场景 | 实现位置 | 状态 / 证据 | 缺口或适用边界 | 验收用例与断言 |
| --- | --- | --- | --- | --- | --- | --- |
| ONVIF-PTZ-001 云台状态 · GetStatus | 设备 · 3 | 云台面板状态 | OnvifServer 加载 SDK 的 PTZ 服务 | 已实现且已验证 · ds-soap ptz 跨 main/sub 读取姿态与运动状态 | 仅 SDK 本机状态，未与国标共享 | TC-ONVIF-PTZ-001 main 操作后用 sub 读回对应位置，停止后为 IDLE |
| ONVIF-PTZ-002 绝对移动 · AbsoluteMove | 设备 · 3 | OnvifPtz.move absolute | SDK OnvifPtz.move | 已实现且已验证 · ds-soap ptz 绝对位置及越界不变 | 仅 SDK 本机状态，未与国标共享 | TC-ONVIF-PTZ-002 移至指定 Position 后读取三轴值，误差各小于 0.02 |
| ONVIF-PTZ-003 相对移动 · RelativeMove | 设备 · 3 | OnvifPtz.move relative | SDK OnvifPtz.move | 已实现且已验证 · ds-soap ptz 相对位置回读 | 仅 SDK 本机状态，未与国标共享 | TC-ONVIF-PTZ-003 sub 发送 Translation，main 读值等于原值与位移之和，测试点不触边 |
| ONVIF-PTZ-004 连续移动 · ContinuousMove | 设备 · 3 | OnvifPtz.move continuous | SDK OnvifPtz.continuous | 已实现且已验证 · ds-soap ptz 连续正向位移与超时自停 | 仅 SDK 本机状态，未与国标共享 | TC-ONVIF-PTZ-004 给定正向速度和 2 秒超时，观察 MOVING 和位移增长 |
| ONVIF-PTZ-005 云台停止 · Stop | 设备 · 3 | 云台面板停止 | SDK OnvifPtz.stop | 已实现且已验证 · ds-soap ptz 停止后 130ms 无漂移 | 仅 SDK 本机状态，未与国标共享 | TC-ONVIF-PTZ-005 双标志为真，停止后两次采样相隔 120 ms 无持续漂移 |
| ONVIF-PTZ-006 设置预置点 · SetPreset | 设备 · 3 | 云台面板保存 | SDK OnvifPtz.setPreset | 已实现且已验证 · ds-soap ptz 静止创建和更新 | 仅 SDK 本机状态，未与国标共享 | TC-ONVIF-PTZ-006 静止时省略 token 新建，返回标识可被另一 profile 查到 |
| ONVIF-PTZ-007 查询预置点 · GetPresets | 设备 · 3 | 云台面板刷新 | SDK OnvifPtz.presets | 已实现且已验证 · ds-soap ptz 跨 Profile 特殊名称核对 | 仅 SDK 本机状态，未与国标共享 | TC-ONVIF-PTZ-007 写入后从 sub 核对 token 和带特殊字符的名称 |
| ONVIF-PTZ-008 调用预置点 · GotoPreset | 设备 · 3 | 云台面板调用 | SDK OnvifPtz.gotoPreset | 已实现且已验证 · ds-soap ptz 回零再调用 | 仅 SDK 本机状态，未与国标共享 | TC-ONVIF-PTZ-008 离开预置位置再调用，读回预期水平位置，删除后调用被拒 |
| ONVIF-PTZ-009 删除预置点 · RemovePreset | 设备 · 3 | 云台面板删除 | SDK OnvifPtz.removePreset | 已实现且已验证 · ds-soap ptz 移除后拒绝旧令牌 | 仅 SDK 本机状态，未与国标共享 | TC-ONVIF-PTZ-009 读回列表不含原 token，错误调用不改变姿态 |
| ONVIF-PTZ-010 节点与配置查询 · GetNodes / GetConfigurations / GetConfigurationOptions | 设备 · 3 | 可用范围探测，独立客户端 | SDK OnvifPtz | 已实现且已验证 · ds-soap ptz 配置、节点、值域、错误令牌 | 仅 SDK 本机状态，未与国标共享 | TC-ONVIF-PTZ-010 令牌、配置、节点一致，核对超时和坐标范围，错误令牌失败 |
| ONVIF-PTZ-011 缺轴、超时保护与运动中写入 · ContinuousMove / SetPreset | 设备 · 3 | 厂商兼容和异常控制 | OnvifPtz、CameraHead | 已实现且已验证 · 两轮 Mock · SharedControlsContract / SharedControlsMock · 省略轴继续、零速停止、超时停车，移动中预置写入被拒 | 独立计时，按模拟时钟验收 | TC-ONVIF-PTZ-011 Mock 契约核对省略轴继续、零速停止、超时停车，移动中预置写入被拒。原专项观察项为省略轴保留运动，显式零停止，移动中写预置失败，超时自动停 |
| ONVIF-PTZ-012 双协议共享姿态及预置点 · GetStatus / GetPresets | 设备 · 3 | 同一设备多入口控制 | PtzPort、SharedControls、CameraHead | 已实现且已验证 · 两轮 Mock · SharedControlsMock · 跨协议移动与停止共享姿态，预置编号与令牌映射可恢复 | GB 端使用已解析命令对象 | TC-ONVIF-PTZ-012 Mock 契约核对跨协议移动与停止共享姿态，预置编号与令牌映射可恢复。原专项观察项为国标移动后 SOAP 读回同一位置，切换协议停住，重启后预置点仍存在 |

## T-ONVIF-EVENT · 事件订阅与拉取

主阶段 3 · P1 · [设计](../protocols/onvif/events.md) · [任务](../roadmap/development-backlog.md#t-onvif-event)

| 编号 / 操作 | 归属 · 阶段 | 使用场景 | 实现位置 | 状态 / 证据 | 缺口或适用边界 | 验收用例与断言 |
| --- | --- | --- | --- | --- | --- | --- |
| ONVIF-EVENT-001 创建订阅 · CreatePullPointSubscription | 设备 · 3 | OnvifEventService.subscribe | SDK OnvifEvents | 已实现且已验证 · ds-soap events 创建并验证订阅地址可拉取 | 仅 SDK 合成 motion 消息 | TC-ONVIF-EVENT-001 取得合法 SubscriptionReference 和有效租期，后续对订阅地址实际拉取 |
| ONVIF-EVENT-002 事件拉取与恢复 · PullMessages | 设备 · 3 | OnvifEventPanel 拉取 | SDK OnvifEvents.pull | 已实现且已验证 · ds-soap events 初始运动起止及空拉 | 仅 SDK 合成 motion 消息 | TC-ONVIF-EVENT-002 第一次按序获得 true 与 false，下一次无新事件返回空列表 |
| ONVIF-EVENT-003 续订 · Renew | 设备 · 3 | OnvifEventService.renew | SDK OnvifEvents.renew | 已实现且已验证 · ds-soap events 30 秒续至 60 秒 | 仅 SDK 合成 motion 消息 | TC-ONVIF-EVENT-003 同一订阅续期后 TerminationTime 推进，地址保持可用 |
| ONVIF-EVENT-004 主动退订 · Unsubscribe | 设备 · 3 | OnvifEventService.unsubscribe | SDK OnvifEvents.unsubscribe | 已实现且已验证 · ds-soap events 取消后 404 | 仅 SDK 合成 motion 消息 | TC-ONVIF-EVENT-004 退订后原地址拉取被拒，订阅回收 |
| ONVIF-EVENT-005 自然过期与重新订阅 · TerminationTime / PullMessages | 设备 · 3 | 订阅过期处理 | SDK OnvifEvents.active | 已实现且已验证 · ds-soap events 自然过期唤醒等待、再次拉取失败、重新订阅 | 仅 SDK 合成 motion 消息 | TC-ONVIF-EVENT-005 不续订至过期，原地址不可用，新建地址可拉取，旧等待者退出 |
| ONVIF-EVENT-006 事件主题查询与过滤 · GetEventProperties / Filter | 设备 · 3 | 过滤订阅，独立客户端 | EventFilter、OnvifEvents | 已实现且已验证 · 两轮 Mock · SharedControlsContract / SharedControlsMock · 按主题和来源过滤，未支持主题拒绝 | ConcreteSet 和来源相等过滤子集 | TC-ONVIF-EVENT-006 Mock 契约核对按主题和来源过滤，未支持主题拒绝。原专项观察项为公布主题能被订阅，只收匹配来源，未知主题不建立订阅 |
| ONVIF-EVENT-007 订阅状态同步 · SetSynchronizationPoint | 设备 · 3 | 重连补状态，独立客户端 | EventSource、SharedControls | 已实现且已验证 · 两轮 Mock · SharedControlsContract / SharedControlsMock · 同步点返回当前活动和恢复状态，清除旧队列 | 以设备当前属性快照为准 | TC-ONVIF-EVENT-007 Mock 契约核对同步点返回当前活动和恢复状态，清除旧队列。原专项观察项为运动进行中同步返回 Initialized=true，结束后重同步为 false |
| ONVIF-EVENT-008 动态告警和跨协议关联 · NotificationMessage | 设备 · 3 | 运动、遮挡与故障恢复 | SharedControls、GbEvents、EventClient | 已实现且已验证 · 两轮 Mock · SharedControlsContract / SharedControlsMock · 通知含来源、UTC 和事件标识，恢复可关联且设备隔离 | 检查模拟来源和 UTC，不接平台 | TC-ONVIF-EVENT-008 Mock 契约核对通知含来源、UTC 和事件标识，恢复可关联且设备隔离。原专项观察项为只触发 D7 并恢复，独立客户端按序拉取，两协议核对源和 UTC，D8 不串 |
| ONVIF-EVENT-009 拉取背压与订阅隔离 · PullMessages.MessageLimit | 设备 · 3 | 并发订阅管理 | OnvifEvents、ExtendedStartup.contribute | 已实现且已验证 · 两轮 Mock · SharedControlsContract / SharedControlsMock · 请求 17 条分批返回，拥塞计数、退订及等待者隔离 | 每批上限 16，溢出后可请求重新同步 | TC-ONVIF-EVENT-009 Mock 契约核对请求 17 条分批返回，拥塞计数、退订及等待者隔离。原专项观察项为请求大于可提供条数时按规范分批返回，取消一端不阻塞其他操作 |
