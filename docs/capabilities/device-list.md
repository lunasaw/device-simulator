# 设备能力交付清单

由 [capabilities.yaml](../capabilities/capabilities.yaml) 生成，修改源后重新生成。

共 204 条设备能力，按实际状态列出。测试夹具和外部观察在各协议矩阵单列。每个编号对应同名 TC，验收条件见相应矩阵。参阅[扩展候选 Mock 报告](../acceptance/remaining-33.md)及[默认版本历史报告](../acceptance/device-report.md)。

| 设备状态 | 条数 |
| --- | --- |
| 已实现且已验证 | 65 |
| 已实现但未验证 | 139 |
| 部分实现 | 0 |
| SDK已支持但未接入 | 0 |
| 实验分支已有 | 0 |
| 尚未实现 | 0 |
| 依赖上游扩展 | 0 |
| 待确认 | 0 |

## 已实现且已验证 · 65

| 能力与名称 | 阶段 | 代码或阻断处 | 证据 | 限制与缺口 |
| --- | --- | --- | --- | --- |
| [CORE-DOMAIN-001](../roadmap/development-backlog.md#t-core-domain) 统一身份 | 1 | Devices.normalize / DeviceManager / VirtualDevice | DS-001、003、004，HTTP identity-isolation、restore，SOAP peers | 仅设备配置身份，默认 SDK 的 EPR 另计 |
| [CORE-DOMAIN-002](../roadmap/development-backlog.md#t-core-domain) 配置文件与恢复 | 1 | Devices、DeviceManager、ManagedSipBundle | HTTP managed-import、写失败读回、restore，DS-027 | 旧托管引用、原子快照和进程重启，未测断电损坏 |
| [CORE-DOMAIN-003](../roadmap/development-backlog.md#t-core-domain) 协议共用状态 | 3 | VirtualDevice.Boot、SharedControls、SharedCamera | 两轮 Mock · SharedControlsMock / CameraBridgeMock · 双入口共享姿态和告警，旧代写入被拒 | 用 Mock DevicePort 模拟代际切换 |
| [CORE-API-008](../roadmap/development-backlog.md#t-core-api) 设备动作与指标 | 3 | OnvifBinding.snapshot、ExtendedStartup、DeviceMedia | 两轮 Mock · SharedControlsContract / Apifox · 读回动作状态，订阅计数、溢出和取消相互隔离 | 管理接口用导出规则，音频方向沿用原实现 |
| [ONVIF-DISCOVERY-003](../roadmap/development-backlog.md#t-onvif-discovery) 稳定设备身份 | 1 | ExtendedStartup.identity、OnvifServer.Identity | 两轮 Mock · CameraBridgeMock / CameraContract · D7 重绑 UUID、序列号一致，D8 和异命名空间不同 | 部署需固定 namespace 和 deviceId |
| [ONVIF-DISCOVERY-004](../roadmap/development-backlog.md#t-onvif-discovery) 发现范围过滤 | 1 | DiscoveryMetadata、ExtendedStartup.scopes | 两轮 Mock · CameraContract · 作用域按路径段匹配，更新后旧范围失效、元数据版本递增 | 最多 16 个配置范围，名称过长不附加名称范围 |
| [ONVIF-DISCOVERY-005](../roadmap/development-backlog.md#t-onvif-discovery) 上线离线通告 | 1 | DiscoveryMetadata.notice、OnvifServer.announce | 两轮 Mock · CameraContract · Hello 和 Bye 的动作与 EPR 一致 | 需隔离组播和显式 announce，异常终止无 Bye |
| [ONVIF-DISCOVERY-006](../roadmap/development-backlog.md#t-onvif-discovery) 按身份解析地址 | 1 | Discovery.unicast、DiscoveryMetadata.reply | 两轮 Mock · CameraContract · 仅目标 EPR 有响应，RelatesTo 和 XAddr 对应，移除后无答 | 客户端仅向明确指定的单播地址请求 |
| [ONVIF-DISCOVERY-007](../roadmap/development-backlog.md#t-onvif-discovery) SOAP 凭据认证 | 1 | OnvifOptions.auth 与 SDK Config | ds-soap inspect 公开时钟、未认证 401、授权成功 | 仅 WS-Security UsernameToken |
| [ONVIF-DISCOVERY-008](../roadmap/development-backlog.md#t-onvif-discovery) HTTP 层认证 | 1 | DigestAccess、DigestHeader、OnvifClient | 两轮 Mock · CameraContract · 匿名拒绝、挑战后读取、重复计数拒绝 | 显式 SHA-256、qop=auth，公开时钟保持原行为 |
| [ONVIF-DISCOVERY-009](../roadmap/development-backlog.md#t-onvif-discovery) 共享传输下设备隔离 | 4 | OnvifServerGroup、ExtendedStartup.release | 两轮 Mock · CameraContract · 共享路径按身份隔离，一台退役后另一台可用，最后解除绑定 | 共享 HTTP 仅回环，UDP 独立，使用内存传输替身 |
| [ONVIF-DISCOVERY-010](../roadmap/development-backlog.md#t-onvif-discovery) 发布地址与监听地址分离 | 1 | OnvifServer.Extensions、localEndpoint | 两轮 Mock · CameraContract · 本机自检与发布端口分离，拒绝跨网络边界发布 | 仅分离 HTTP origin，RTSP 另受设备源约束 |
| [ONVIF-DEVICE-001](../roadmap/development-backlog.md#t-onvif-device) 读取设备信息 | 1 | OnvifBinding 与 SDK GetDeviceInformation | ds-soap inspect 型号及 wireSerial 隔离 | 厂商、固件、硬件由 SDK 固定 |
| [ONVIF-DEVICE-002](../roadmap/development-backlog.md#t-onvif-device) 服务目录 | 1 | SDK GetServices | ds-soap inspect 四类配置的目录比对 | IncludeCapability=true 未验 |
| [ONVIF-DEVICE-003](../roadmap/development-backlog.md#t-onvif-device) 分类能力查询 | 1 | SDK GetCapabilities | ds-soap inspect Media 与 All 对照目录并逐项请求 | 未验证所有分类 |
| [ONVIF-DEVICE-004](../roadmap/development-backlog.md#t-onvif-device) UTC 时钟 | 1 | SDK GetSystemDateAndTime | ds-soap inspect 公开 UTC 偏差小于 10 秒 | 不代表已认证 |
| [ONVIF-DEVICE-005](../roadmap/development-backlog.md#t-onvif-device) 设备在线状态回读 | 1 | OnvifBinding.observe 和 snapshot | ds-onvif-http recovery 停启、外部 SOAP 计数和旁路核对 | 仅设备端，无平台在线结论 |
| [ONVIF-DEVICE-006](../roadmap/development-backlog.md#t-onvif-device) 虚拟网卡读取 | 1 | DeviceManagement、SharedCamera.network | 两轮 Mock · CameraContract / CameraBridgeMock · eth0、虚拟 MAC 和私有地址读回一致 | 单虚拟网卡，不读取宿主硬件地址 |
| [ONVIF-DEVICE-007](../roadmap/development-backlog.md#t-onvif-device) 虚拟网卡修改 | 3 | NetworkService、VirtualDevice.Boot.change | 两轮 Mock · CameraContract / CameraBridgeMock · 静态 IPv4 原子生效，错误字段保持旧值，重绑读回 | RebootNeeded=false，不提供 DHCP 或宿主网络变更 |
| [ONVIF-DEVICE-008](../roadmap/development-backlog.md#t-onvif-device) 设备远程重启 | 3 | NetworkService、OnvifServer.handle、Boot.reboot | 两轮 Mock · CameraContract / CameraBridgeMock · 先完成应答再重启，旧授权失效，其他设备不变 | 用内存状态模拟重绑和回调 |
| [ONVIF-DEVICE-009](../roadmap/development-backlog.md#t-onvif-device) 多设备冷启动稳定性 | 4 | OnvifBinding.BOOTSTRAP、proveDiscovery | 两轮 Mock · CameraContract · 每轮模拟两批 32 个身份，各轮询三次并清空注册表 | 只核对冷启动契约，未测启动耗时或并发容量 |
| [MEDIA-RTSP-003](../roadmap/development-backlog.md#t-media-rtsp) 按时回放 | 2 | ReplayRequest、Stream.replayWindow | 两轮 Mock · ReplayWindowMock · 两个读者各自定位并命中请求窗口首帧标记 | 按模拟帧时间检查，正向连续区间 |
| [ONVIF-MEDIA-001](../roadmap/development-backlog.md#t-onvif-media) 主辅配置读取 | 2 | SDK OnvifServer.profile | ds-soap media 两 token 与 H264 参数 | 按 SDK 声明核对，实际画面未验 |
| [ONVIF-MEDIA-002](../roadmap/development-backlog.md#t-onvif-media) 主辅流地址 | 2 | OnvifOptions.resolve 与 DeviceMedia.rtsp | ds-soap media 地址、错误及缺失 token | 未全面校验 StreamSetup，出流另验 |
| [ONVIF-MEDIA-004](../roadmap/development-backlog.md#t-onvif-media) 多通道配置与独立选流 | 2 | SharedCamera.profiles、OnvifMedia | 两轮 Mock · CameraContract / CameraBridgeMock · 两通道四路独立，停用一路不影响另一路，错误 token 拒绝 | 主选通道保留 main、sub，其他使用通道前缀 |
| [ONVIF-MEDIA-005](../roadmap/development-backlog.md#t-onvif-media) 编码参数读取 | 2 | OnvifMedia.encoder、options | 两轮 Mock · CameraContract / CameraBridgeMock · 配置、分辨率、编码、码率和选项与模拟源一致 | 主辅分辨率和帧率固定 |
| [ONVIF-MEDIA-006](../roadmap/development-backlog.md#t-onvif-media) 编码参数写入 | 3 | SharedCamera.bitrate、DeviceMedia.settings、Video.Block | 两轮 Mock · CameraContract / CameraBridgeMock · 写入、读回、重绑及忙碌冲突，越界值不生效 | 可写项为码率上限 64 至 2048 kbps |
| [ONVIF-MEDIA-007](../roadmap/development-backlog.md#t-onvif-media) Media2 配置枚举 | 2 | OnvifMedia.profile、GetProfiles | 两轮 Mock · CameraContract · Media2 按 Token 和 Type 过滤，Media1 只暴露 H.264 | 支持 All、VideoSource、VideoEncoder 和 PTZ |
| [ONVIF-MEDIA-008](../roadmap/development-backlog.md#t-onvif-media) Media2 视频选流 | 2 | OnvifMedia.dispatch、SharedCamera.stream | 两轮 Mock · CameraContract / CameraBridgeMock · 按 Protocol 和 ProfileToken 返回 H.265 对应 URI，非法协议拒绝 | 单播 RTSP 选流，未进行媒体解码 |
| [ONVIF-MEDIA-009](../roadmap/development-backlog.md#t-onvif-media) 设备快照 | 2 | OnvifMedia.snapshot、SharedCamera.jpeg | 两轮 Mock · CameraContract · 授权首次返回 JPEG 字节及采集时间，复用、旧代、未知令牌拒绝 | 30 秒一次性授权，使用二进制替身 |
| [ONVIF-MEDIA-010](../roadmap/development-backlog.md#t-onvif-media) 成像选项与查询 | 3 | OnvifMedia.image、SharedCamera.image | 两轮 Mock · CameraContract / CameraBridgeMock · 按源查询选项和当前值，未知来源拒绝 | 亮度、对比度、饱和度三个整数项 |
| [ONVIF-MEDIA-011](../roadmap/development-backlog.md#t-onvif-media) 成像参数调整 | 3 | SharedCamera.image、Video.Picture、Video.Block | 两轮 Mock · CameraContract / CameraBridgeMock · 局部写入保留其他项，越界不生效，通道隔离 | 取值 0 至 100，FFmpeg 画面联动未作视觉检测 |
| [ONVIF-REPLAY-001](../roadmap/development-backlog.md#t-onvif-replay) 录像服务发现 | 2 | OnvifOptions.resolve 和 SDK Config | ds-onvif-http peers、index、unindexed、recording 目录比较 | 未实测外置 RTSP 发布者 |
| [ONVIF-REPLAY-002](../roadmap/development-backlog.md#t-onvif-replay) 录像列表与配置 | 2 | SDK OnvifReplay | ds-soap archive 读取来源、配置、非法令牌 | 仅单记录令牌 |
| [ONVIF-REPLAY-003](../roadmap/development-backlog.md#t-onvif-replay) 录像覆盖信息 | 2 | DeviceMedia.rtspClip 与 SDK OnvifRecordingSearch | ds-soap archive 读轨道与固定区间，受管封片后可查 | 单片，未核对解码时长 |
| [ONVIF-REPLAY-004](../roadmap/development-backlog.md#t-onvif-replay) 开始检索 | 2 | SDK OnvifRecordingSearch | ds-soap search 启动、空结果、无效租期 | 仅支持全量和 token 过滤 |
| [ONVIF-REPLAY-005](../roadmap/development-backlog.md#t-onvif-replay) 结果分页与时间过滤 | 2 | OnvifRecordingSearch、SharedRecordings | 两轮 Mock · RecordingProviderCheck / ReplayWindowMock · 分页快照、过滤、过期、空洞与半开区间一致 | 服务按源和录像过滤，UTC 相交由客户端计算 |
| [ONVIF-REPLAY-006](../roadmap/development-backlog.md#t-onvif-replay) 结束检索和到期回收 | 2 | SDK OnvifRecordingSearch | ds-soap search EndSearch、过期令牌被拒 | 丢包和并发检索未测 |
| [ONVIF-REPLAY-007](../roadmap/development-backlog.md#t-onvif-replay) 映射回放地址 | 2 | OnvifOptions.resolve 与 SDK OnvifReplay | ds-soap archive 命中、无效令牌及未封存拒绝 | URI 不代表实际媒体可读 |
| [ONVIF-REPLAY-009](../roadmap/development-backlog.md#t-onvif-replay) 指定 UTC 窗口回放与定位 | 2 | OnvifReplay、ReplayRequest、Stream | 两轮 Mock · RecordingProviderCheck / ReplayWindowMock · 轨道、UTC 请求和响应对应，重新定位后不返回旧标记 | 支持正向连续片段，使用模拟帧时钟 |
| [ONVIF-REPLAY-010](../roadmap/development-backlog.md#t-onvif-replay) 设备录像任务查询 | 3 | OnvifBinding 受管目录与 SDK OnvifRecordingJob | ds-soap job 任务、配置和录像标识核对 | 需要认证与专属空目录 |
| [ONVIF-REPLAY-011](../roadmap/development-backlog.md#t-onvif-replay) 设备录像控制及回读 | 3 | OnvifRecordingJob、SharedRecordings、Archive | 两轮 Mock · RecordingProviderCheck / ReplayWindowMock · 任务启动、停止、读回与错误传播，未封片不可检索 | 需鉴权，验证作业契约和索引，不写实片 |
| [ONVIF-REPLAY-012](../roadmap/development-backlog.md#t-onvif-replay) 同一通道双协议共用录像库 | 2 | RecordingProvider、DeviceMedia.continuous、Archive | 两轮 Mock · ReplayWindowMock · 两个协议读同一时间点的素材与帧标记，空洞一致且独立释放 | 启用 recordings，共用设备本地封片索引 |
| [ONVIF-PTZ-001](../roadmap/development-backlog.md#t-onvif-ptz) 云台状态 | 3 | OnvifServer 加载 SDK 的 PTZ 服务 | ds-soap ptz 跨 main/sub 读取姿态与运动状态 | 仅 SDK 本机状态，未与国标共享 |
| [ONVIF-PTZ-002](../roadmap/development-backlog.md#t-onvif-ptz) 绝对移动 | 3 | SDK OnvifPtz.move | ds-soap ptz 绝对位置及越界不变 | 仅 SDK 本机状态，未与国标共享 |
| [ONVIF-PTZ-003](../roadmap/development-backlog.md#t-onvif-ptz) 相对移动 | 3 | SDK OnvifPtz.move | ds-soap ptz 相对位置回读 | 仅 SDK 本机状态，未与国标共享 |
| [ONVIF-PTZ-004](../roadmap/development-backlog.md#t-onvif-ptz) 连续移动 | 3 | SDK OnvifPtz.continuous | ds-soap ptz 连续正向位移与超时自停 | 仅 SDK 本机状态，未与国标共享 |
| [ONVIF-PTZ-005](../roadmap/development-backlog.md#t-onvif-ptz) 云台停止 | 3 | SDK OnvifPtz.stop | ds-soap ptz 停止后 130ms 无漂移 | 仅 SDK 本机状态，未与国标共享 |
| [ONVIF-PTZ-006](../roadmap/development-backlog.md#t-onvif-ptz) 设置预置点 | 3 | SDK OnvifPtz.setPreset | ds-soap ptz 静止创建和更新 | 仅 SDK 本机状态，未与国标共享 |
| [ONVIF-PTZ-007](../roadmap/development-backlog.md#t-onvif-ptz) 查询预置点 | 3 | SDK OnvifPtz.presets | ds-soap ptz 跨 Profile 特殊名称核对 | 仅 SDK 本机状态，未与国标共享 |
| [ONVIF-PTZ-008](../roadmap/development-backlog.md#t-onvif-ptz) 调用预置点 | 3 | SDK OnvifPtz.gotoPreset | ds-soap ptz 回零再调用 | 仅 SDK 本机状态，未与国标共享 |
| [ONVIF-PTZ-009](../roadmap/development-backlog.md#t-onvif-ptz) 删除预置点 | 3 | SDK OnvifPtz.removePreset | ds-soap ptz 移除后拒绝旧令牌 | 仅 SDK 本机状态，未与国标共享 |
| [ONVIF-PTZ-010](../roadmap/development-backlog.md#t-onvif-ptz) 节点与配置查询 | 3 | SDK OnvifPtz | ds-soap ptz 配置、节点、值域、错误令牌 | 仅 SDK 本机状态，未与国标共享 |
| [ONVIF-PTZ-011](../roadmap/development-backlog.md#t-onvif-ptz) 缺轴、超时保护与运动中写入 | 3 | OnvifPtz、CameraHead | 两轮 Mock · SharedControlsContract / SharedControlsMock · 省略轴继续、零速停止、超时停车，移动中预置写入被拒 | 独立计时，按模拟时钟验收 |
| [ONVIF-PTZ-012](../roadmap/development-backlog.md#t-onvif-ptz) 双协议共享姿态及预置点 | 3 | PtzPort、SharedControls、CameraHead | 两轮 Mock · SharedControlsMock · 跨协议移动与停止共享姿态，预置编号与令牌映射可恢复 | GB 端使用已解析命令对象 |
| [GB-EVENT-010](../roadmap/development-backlog.md#t-gb-event) 历史报警查询 | 3 | AlarmHistoryXml、AlarmHistoryRequests、GbAlarmHistory | 两轮 Mock · AlarmHistory*Test / GbAlarmHistoryMock · 显式扩展的时间、方式、空集、分页、乱序和拒绝路径通过 | 仅双方约定 sip-proxy-1，每绑定每代最近 256 条。旧 Query Alarm 和网关不切换 |
| [ONVIF-EVENT-001](../roadmap/development-backlog.md#t-onvif-event) 创建订阅 | 3 | SDK OnvifEvents | ds-soap events 创建并验证订阅地址可拉取 | 仅 SDK 合成 motion 消息 |
| [ONVIF-EVENT-002](../roadmap/development-backlog.md#t-onvif-event) 事件拉取与恢复 | 3 | SDK OnvifEvents.pull | ds-soap events 初始运动起止及空拉 | 仅 SDK 合成 motion 消息 |
| [ONVIF-EVENT-003](../roadmap/development-backlog.md#t-onvif-event) 续订 | 3 | SDK OnvifEvents.renew | ds-soap events 30 秒续至 60 秒 | 仅 SDK 合成 motion 消息 |
| [ONVIF-EVENT-004](../roadmap/development-backlog.md#t-onvif-event) 主动退订 | 3 | SDK OnvifEvents.unsubscribe | ds-soap events 取消后 404 | 仅 SDK 合成 motion 消息 |
| [ONVIF-EVENT-005](../roadmap/development-backlog.md#t-onvif-event) 自然过期与重新订阅 | 3 | SDK OnvifEvents.active | ds-soap events 自然过期唤醒等待、再次拉取失败、重新订阅 | 仅 SDK 合成 motion 消息 |
| [ONVIF-EVENT-006](../roadmap/development-backlog.md#t-onvif-event) 事件主题查询与过滤 | 3 | EventFilter、OnvifEvents | 两轮 Mock · SharedControlsContract / SharedControlsMock · 按主题和来源过滤，未支持主题拒绝 | ConcreteSet 和来源相等过滤子集 |
| [ONVIF-EVENT-007](../roadmap/development-backlog.md#t-onvif-event) 订阅状态同步 | 3 | EventSource、SharedControls | 两轮 Mock · SharedControlsContract / SharedControlsMock · 同步点返回当前活动和恢复状态，清除旧队列 | 以设备当前属性快照为准 |
| [ONVIF-EVENT-008](../roadmap/development-backlog.md#t-onvif-event) 动态告警和跨协议关联 | 3 | SharedControls、GbEvents、EventClient | 两轮 Mock · SharedControlsContract / SharedControlsMock · 通知含来源、UTC 和事件标识，恢复可关联且设备隔离 | 检查模拟来源和 UTC，不接平台 |
| [ONVIF-EVENT-009](../roadmap/development-backlog.md#t-onvif-event) 拉取背压与订阅隔离 | 3 | OnvifEvents、ExtendedStartup.contribute | 两轮 Mock · SharedControlsContract / SharedControlsMock · 请求 17 条分批返回，拥塞计数、退订及等待者隔离 | 每批上限 16，溢出后可请求重新同步 |

## 已实现但未验证 · 139

| 能力与名称 | 阶段 | 代码或阻断处 | 证据 | 限制与缺口 |
| --- | --- | --- | --- | --- |
| [CORE-API-001](../roadmap/development-backlog.md#t-core-api) 共用本地设备操作 | 1 | SimulatorCli、ControlServer、device.js → DeviceManager | DS-001、002、024 共同 HTTP 路径 | 未做 CLI 与浏览器交叉验收 |
| [CORE-API-003](../roadmap/development-backlog.md#t-core-api) 无界面启动与退出 | 1 | SimulatorCli.serve、ControlServer、DeviceManager.shutdown | HTTP 独立进程、旧令牌与 DS-025、026 | 未做完整命令行预检与异常退出专项 |
| [CORE-API-004](../roadmap/development-backlog.md#t-core-api) 脚本等待与机器输出 | 1 | SimulatorCli.remote、DeviceManager.snapshot | 编译，HTTP 非法选择器、空集合与错误回读 | 未逐码测试等待条件和诊断输出 |
| [CORE-API-005](../roadmap/development-backlog.md#t-core-api) 人工接入其他平台 | 1 | device.html、device.js、Devices | DS-005、007、023 仅隔离目标 | 地址和凭据由部署文件提供，页面选别名，未验真实平台 |
| [CORE-API-006](../roadmap/development-backlog.md#t-core-api) 接入与异常指标 | 1 | Metrics.sum、GbBinding、OnvifBinding | DS-005、006、007、008、022，HTTP mixed totals | 已核缺测和单次汇总，未独立验证租期过期与页面展示 |
| [CORE-API-007](../roadmap/development-backlog.md#t-core-api) 出流与回收指标 | 2 | Metrics.sum、DeviceMedia、Stream | DS-010、018、022、026 空闲与回收 | 未比对 ACK、发送统计、实收与静默 |
| [CORE-API-009](../roadmap/development-backlog.md#t-core-api) 批量进度与异常筛选 | 4 | DeviceManager.bulk、Metrics.sum、device.js | DS-019，HTTP 部分失败和批次取消 | 尚缺页面筛选、远端未知及跨实例并发取消验收 |
| [GB-REG-001](../roadmap/development-backlog.md#t-gb-reg) UDP 注册 | 1 | GbBinding、GbEngine.manualRegister | DS-005、006，HTTP 本地上级状态读回，未验 SIP 实包 | 新路径需对端核 Contact 及租期 |
| [GB-REG-002](../roadmap/development-backlog.md#t-gb-reg) 摘要认证 | 1 | GbEngine.authorization | DS-005、006，HTTP 本地上级状态读回，未验 SIP 实包 | 需补 407 与拒绝消歧 |
| [GB-REG-003](../roadmap/development-backlog.md#t-gb-reg) 续期 | 1 | GbBinding.maintain、GbEngine.untilRenewalNanos | 新绑定已编译，未跑信令专项 | 需对端核短租续期与并发保活 |
| [GB-REG-004](../roadmap/development-backlog.md#t-gb-reg) 心跳 | 1 | GbBinding.pauseHeartbeat、GbEngine.tick | DS-005、006，HTTP 本地上级状态读回，未验 SIP 实包 | 需对端核连续应答与超时阈值 |
| [GB-REG-005](../roadmap/development-backlog.md#t-gb-reg) 主动注销 | 1 | GbBinding.logout、GbEngine.manualUnregister | DS-005、006，HTTP 本地上级状态读回，未验 SIP 实包 | 需对端核带挑战注销及未知状态 |
| [GB-REG-006](../roadmap/development-backlog.md#t-gb-reg) 过期离线 | 1 | GbEngine.registered、GbService.withdraw | 新绑定已编译，未跑信令专项 | 需核过期时旧媒体静默 |
| [GB-REG-007](../roadmap/development-backlog.md#t-gb-reg) 网络恢复重连 | 1 | GbBinding.lost、GbBinding.maintain | 新绑定已编译，未跑信令专项 | 需核断连重建与注销抢占 |
| [GB-REG-008](../roadmap/development-backlog.md#t-gb-reg) 重复注册 | 1 | GbBinding.register、Devices.uniqueGb | 新绑定已编译，未跑信令专项 | 需对端重放过期事务 |
| [GB-REG-009](../roadmap/development-backlog.md#t-gb-reg) TCP 信令 | 1 | GbTcp、GbEngine.acceptFrame | 新绑定已编译，未跑信令专项 | 持久连接单绑定，半包与重连待验 |
| [GB-REG-010](../roadmap/development-backlog.md#t-gb-reg) 版本互认 | 1 | GbEngine.registrationRequest、GbEngine.acceptFrame | 新绑定已编译，未跑信令专项 | 显式版本策略，无自动降级 |
| [GB-REG-011](../roadmap/development-backlog.md#t-gb-reg) 中文信令 | 1 | GbXml.read、GbEngine.encodeXml | 新绑定已编译，未跑信令专项 | GB18030、GB2312、UTF-8 需对照原字节 |
| [GB-QUERY-001](../roadmap/development-backlog.md#t-gb-query) 设备信息 | 1 | GbCommands.query、DeviceInfo | 新绑定已编译，未跑信令专项 | 需实包核中文名及型号 |
| [GB-QUERY-002](../roadmap/development-backlog.md#t-gb-query) 基本状态 | 1 | GbCommands.query | 新绑定已编译，未跑信令专项 | 需实包核离线与错误身份 |
| [GB-QUERY-003](../roadmap/development-backlog.md#t-gb-query) 动态状态 | 3 | GbCommands.query、DeviceMedia.recording | 新绑定已编译，未跑信令专项 | 需核录像与布撤防交叉回读 |
| [GB-QUERY-004](../roadmap/development-backlog.md#t-gb-query) 看守位查询 | 3 | GbPtz.read、CameraHead.tick | 新绑定已编译，未跑信令专项 | 需核看守位效果 |
| [GB-QUERY-005](../roadmap/development-backlog.md#t-gb-query) 存储卡状态 | 3 | GbCommands.query、DeviceMedia.storage | 新绑定已编译，未跑信令专项 | 虚拟配额按 MiB 整数换算，需满盘夹具 |
| [GB-CATALOG-001](../roadmap/development-backlog.md#t-gb-catalog) 单通道目录 | 1 | GbCommands.catalogItem | 新绑定已编译，未跑信令专项 | 需核显式父子编号 |
| [GB-CATALOG-002](../roadmap/development-backlog.md#t-gb-catalog) 多通道 NVR | 1 | GbCommands.query、GbCommands.catalogItem | 新绑定已编译，未跑信令专项 | 需核多通道变更与隔离 |
| [GB-CATALOG-003](../roadmap/development-backlog.md#t-gb-catalog) 目录分批 | 1 | GbCommands.pages、GbService.batch | 新绑定已编译，未跑信令专项 | 需核丢包、逐批确认和空集 |
| [GB-CATALOG-004](../roadmap/development-backlog.md#t-gb-catalog) 目录变更 | 3 | VirtualDevice.update、GbEvents | DS-004 在线增删与 HTTP 重复冲突 | 同代移除的编号不能重用，未核对独立 NOTIFY 和重复报文 |
| [GB-CATALOG-005](../roadmap/development-backlog.md#t-gb-catalog) 通道状态通知 | 3 | GbEvents.catalog | 新绑定已编译，未跑信令专项 | 目前按通道可用性发 ON 或 OFF |
| [ONVIF-DISCOVERY-001](../roadmap/development-backlog.md#t-onvif-discovery) 单播设备发现 | 1 | OnvifBinding.proveDiscovery | 历史 B4 独立单播，新绑定启动自检 | 本轮未独立测 UDP |
| [ONVIF-DISCOVERY-002](../roadmap/development-backlog.md#t-onvif-discovery) 受控组播发现 | 1 | OnvifOptions.requireIsolatedLink 与 SDK Config.multicast | 静态核对 b15d7ee 和 0.1.2 | 仅显式隔离 Linux 链路，未实发 |
| [MEDIA-SOURCE-001](../roadmap/development-backlog.md#t-media-source) 合成 H.264 | 2 | LocalPsFixtureProvider / Video.Block | B2 旧 160×90，候选仅编译 | 新入口用带通道和时码的合成图，未验跨周期解码 |
| [MEDIA-SOURCE-002](../roadmap/development-backlog.md#t-media-source) 预编码共享 | 2 | Video.Read / Video.Job | 只读块与共享任务代码 | 未验十读者并发及最后读者退出 |
| [MEDIA-SOURCE-003](../roadmap/development-backlog.md#t-media-source) 文件循环 | 2 | Video.Source.local / Block.encode | 探测、转码和独立文件游标 | 未验循环、末段与非闭合输入 |
| [MEDIA-SOURCE-004](../roadmap/development-backlog.md#t-media-source) 独立通道与主辅 | 2 | DeviceMedia.source / Video.Block | DS-009、HTTP 主辅源别名及拒绝后原值核对 | 未验多通道像素及客户端识别 |
| [MEDIA-SOURCE-005](../roadmap/development-backlog.md#t-media-source) H.265 | 2 | Video.Block / Packets.ps / Packets.video | libx265 选择和 HEVC 分片代码 | 未验 HEVC 首 GOP，ONVIF 固定 Profile 仅支持 H.264 |
| [MEDIA-SOURCE-006](../roadmap/development-backlog.md#t-media-source) 图像联动 | 3 | VirtualDevice.Boot.tick / Stream.frame / Video.Block | 云台姿态写入裁切参数 | 按视频块更新，未验特征点 |
| [MEDIA-SESSION-001](../roadmap/development-backlog.md#t-media-session) 单租约 | 2 | DeviceMedia.reserve / Stream.start / Stream.finish | B1、B2 仅旧方式 | 新路径 ACK 前静默、停发及端口重用未验 |
| [MEDIA-SESSION-002](../roadmap/development-backlog.md#t-media-session) 并发多路 | 2 | DeviceMedia.open / Stream / Transport | 按 SSRC 和读者分配独立租约 | 未验并行收流、丢包和停止隔离 |
| [MEDIA-SESSION-003](../roadmap/development-backlog.md#t-media-session) 断流恢复 | 2 | DeviceMedia.interrupt / DeviceMedia.offline | 按会话、通道释放并记录原因 | 需重新协商，未验接收侧 |
| [MEDIA-SESSION-004](../roadmap/development-backlog.md#t-media-session) 背压 | 2 | Stream.watch / Video.Read | 每路写超时、有限编码队列 | 未验慢读者和断连恢复 |
| [MEDIA-SESSION-005](../roadmap/development-backlog.md#t-media-session) 本地预览 | 2 | LocalPsFixtureProvider.previewMp4、DeviceManager.snapshotJpeg | DS-009、HTTP JPEG 和离线拒绝 | 旧 MP4 与实际画面未验，JPEG 不等同 ONVIF 快照 |
| [MEDIA-RTP-001](../roadmap/development-backlog.md#t-media-rtp) 跨循环 PS 时钟 | 2 | Stream.video / Packets.ps | B2 旧 VOB，候选单调时基 | 无 B 帧，未验时钟连续性和回绕 |
| [MEDIA-RTP-002](../roadmap/development-backlog.md#t-media-rtp) 分片发送 | 2 | Packets.ps / Transport.Udp | 旧 SingleGbLiveIT，新代码分片 | 候选接收与重组未验 |
| [MEDIA-RTP-003](../roadmap/development-backlog.md#t-media-rtp) 主动 TCP | 2 | Transport.Tcp.start / send | 主动连接与 RFC 4571 长度前缀 | 未验对端分帧与断线 |
| [MEDIA-RTP-004](../roadmap/development-backlog.md#t-media-rtp) 被动 TCP | 2 | Transport.Tcp.start / send | 被动监听与对端 IP 校验 | 未验实际连接和旧端口重用 |
| [MEDIA-RTP-005](../roadmap/development-backlog.md#t-media-rtp) 接收反馈 | 2 | Packets.senderReport、Rtcp、Stream、Transport | 已编译，未测时钟映射 | GB 正向协商 UDP、TCP 或 RTSP，反向广播不协商反馈，未验对端 |
| [GB-LIVE-001](../roadmap/development-backlog.md#t-gb-live) 实时邀请 | 2 | GbOffer.parse、GbDialogs.handle | 新绑定已编译，未跑信令专项 | 合法 SDP 与目标拒绝需线级验证 |
| [GB-LIVE-002](../roadmap/development-backlog.md#t-gb-live) 确认开流 | 2 | GbDialogs.answer、GbDialogs.handle | 新绑定已编译，未跑信令专项 | ACK 前后需独立收包 |
| [GB-LIVE-003](../roadmap/development-backlog.md#t-gb-live) 主动停播 | 2 | GbDialogs.remove、Stream.finish | 新绑定已编译，未跑信令专项 | 待核 BYE 静默和端口释放 |
| [GB-LIVE-004](../roadmap/development-backlog.md#t-gb-live) 早期取消 | 2 | GbDialogs.reserve、GbDialogs.fail | 新绑定已编译，未跑信令专项 | 需复现异步预留期间 CANCEL |
| [GB-LIVE-005](../roadmap/development-backlog.md#t-gb-live) 媒体标识 | 2 | GbOffer.parse、DeviceMedia.open | 新绑定已编译，未跑信令专项 | 需核 SSRC 冲突及 RTP 字节 |
| [GB-LIVE-006](../roadmap/development-backlog.md#t-gb-live) 动态端口和分端口 | 2 | GbSettings、GbEngine.acceptFrame | 新绑定已编译，未跑信令专项 | 有界 IPv4，需核端口越界拒绝 |
| [GB-LIVE-007](../roadmap/development-backlog.md#t-gb-live) UDP 直播 | 2 | GbOffer、Transport.Udp | 新绑定已编译，未跑信令专项 | 实际接收和跨循环解码未验 |
| [GB-LIVE-008](../roadmap/development-backlog.md#t-gb-live) 设备主动 TCP | 2 | GbOffer、Transport.Tcp | 新绑定已编译，未跑信令专项 | 未配初连重试，需核主动连接 |
| [GB-LIVE-009](../roadmap/development-backlog.md#t-gb-live) 设备被动 TCP | 2 | GbOffer、Transport.Tcp | 新绑定已编译，未跑信令专项 | 仅核来端 IP，需验监听和消费 |
| [GB-LIVE-010](../roadmap/development-backlog.md#t-gb-live) 传输质量反馈 | 2 | GbOffer、Transport、Rtcp、Stream | 已编译，未验线级反馈 | 显式独立端口，未验双方时钟与丢包 |
| [GB-LIVE-011](../roadmap/development-backlog.md#t-gb-live) 主辅切换 | 2 | GbOffer、DeviceMedia.source | 新绑定已编译，未跑信令专项 | 需独立核两档帧 |
| [GB-LIVE-012](../roadmap/development-backlog.md#t-gb-live) HEVC 视频 | 2 | Video、Packets.ps | 新绑定已编译，未跑信令专项 | 需实流核 HEVC 及参数集 |
| [GB-LIVE-013](../roadmap/development-backlog.md#t-gb-live) 多路并发 | 2 | GbDialogs、DeviceMedia.open | 新绑定已编译，未跑信令专项 | 待核并发读者与清理 |
| [GB-LIVE-014](../roadmap/development-backlog.md#t-gb-live) 重播与去重 | 2 | GbService.tx、GbDialogs.handle | 新绑定已编译，未跑信令专项 | 需重放过时 ACK、BYE 和重复邀请 |
| [GB-LIVE-015](../roadmap/development-backlog.md#t-gb-live) 握手超时 | 2 | GbDialogs.tick、Stream.watch | 新绑定已编译，未跑信令专项 | 采用有界实验超时，需核回收 |
| [GB-LIVE-016](../roadmap/development-backlog.md#t-gb-live) 断流恢复 | 2 | GbDialogs.tick、Stream.watch | 新绑定已编译，未跑信令专项 | 断源后重邀，未验下游失流 |
| [MEDIA-ARCHIVE-001](../roadmap/development-backlog.md#t-media-archive) 按时检索 | 2 | Archive.query / DeviceMedia.query | DS-011、HTTP 两片半开区间与空集 | 多协议分页、实片和跨日专项未验 |
| [MEDIA-ARCHIVE-002](../roadmap/development-backlog.md#t-media-archive) 实时录制 | 3 | Archive.Recorder / Archive.seal | 合成或文件源、任务控制和原子封片代码 | 未验新片首尾、掉电及录制时间 |
| [MEDIA-ARCHIVE-003](../roadmap/development-backlog.md#t-media-archive) 循环覆盖 | 3 | Archive.retain / Archive.release / Archive.seal | 按设备限额回收自有无读者片段 | 未验满盘和读者竞争 |
| [MEDIA-ARCHIVE-004](../roadmap/development-backlog.md#t-media-archive) 历史预生成 | 2 | ArchiveFixture、Archive.mux、Video.Block | 离线生成入口已编译 | 需 FFmpeg 和可写目录，未执行生成、色块和首尾解码验收 |
| [MEDIA-ARCHIVE-005](../roadmap/development-backlog.md#t-media-archive) 回放控制 | 2 | Stream.control / Stream.frame | 速率、暂停、定位和代次检查 | 限连续窗口和正向速率，未验时码及定位误差 |
| [MEDIA-ARCHIVE-006](../roadmap/development-backlog.md#t-media-archive) 下载与结束 | 2 | Stream.video / GbDialogs.end | 下载游标，正常 EOF 与提前关闭分支 | 未验接收文件完整性和结束 ACK |
| [MEDIA-RTSP-001](../roadmap/development-backlog.md#t-media-rtsp) 主辅流发布 | 2 | RtspServer.Client / Packets.video | 设备回环 RTSP 出口，独立读者 | 未验实际播放及像素 |
| [MEDIA-RTSP-002](../roadmap/development-backlog.md#t-media-rtsp) 外部输入 | 2 | RtspPull / LiveInput / Video.Block | 持续 TCP 拉取、同源共享解码、慢读者丢旧帧 | 最多两个并行输入，源中断后新会话重试，未验实流 |
| [GB-PLAYBACK-001](../roadmap/development-backlog.md#t-gb-playback) 录像检索 | 2 | GbCommands.query、DeviceMedia.query | 新绑定已编译，未跑信令专项 | 需核父信令地址加通道 XML |
| [GB-PLAYBACK-002](../roadmap/development-backlog.md#t-gb-playback) 录像分页 | 2 | GbCommands.pages、GbService.batch | 新绑定已编译，未跑信令专项 | 等每批终响应，实包待验 |
| [GB-PLAYBACK-003](../roadmap/development-backlog.md#t-gb-playback) 空洞与跨日 | 2 | GbCommands.millis、Archive.select | 新绑定已编译，未跑信令专项 | 空洞与跨日需样本实测 |
| [GB-PLAYBACK-004](../roadmap/development-backlog.md#t-gb-playback) 录像回放 | 2 | GbOffer、GbDialogs、Archive.retain | 新绑定已编译，未跑信令专项 | 仅完整连续片，时窗首帧未核 |
| [GB-PLAYBACK-005](../roadmap/development-backlog.md#t-gb-playback) 文件下载 | 2 | GbOffer、Stream.video | 新绑定已编译，未跑信令专项 | 需核接收文件和最后一帧 |
| [GB-PLAYBACK-006](../roadmap/development-backlog.md#t-gb-playback) 暂停 | 2 | GbDialogs.control、Stream.control | 新绑定已编译，未跑信令专项 | 需核暂停后无新增包 |
| [GB-PLAYBACK-007](../roadmap/development-backlog.md#t-gb-playback) 续播 | 2 | GbDialogs.control、Stream.control | 新绑定已编译，未跑信令专项 | 需核恢复游标及速率 |
| [GB-PLAYBACK-008](../roadmap/development-backlog.md#t-gb-playback) 快放 | 2 | GbDialogs.control、Stream.video | 新绑定已编译，未跑信令专项 | 需按内容时码核倍率 |
| [GB-PLAYBACK-009](../roadmap/development-backlog.md#t-gb-playback) 慢放 | 2 | GbDialogs.control、Stream.video | 新绑定已编译，未跑信令专项 | 需按内容时码核慢放 |
| [GB-PLAYBACK-010](../roadmap/development-backlog.md#t-gb-playback) 拖动定位 | 2 | GbDialogs.control、Stream.control | 新绑定已编译，未跑信令专项 | 支持 NPT，未验边界定位 |
| [GB-PLAYBACK-011](../roadmap/development-backlog.md#t-gb-playback) 回放结束 | 2 | GbDialogs.end、Stream.video | 新绑定已编译，未跑信令专项 | 需实包核仅自然 EOF 一次通知 |
| [GB-PLAYBACK-012](../roadmap/development-backlog.md#t-gb-playback) 下载结束 | 2 | GbDialogs.end、Stream.video | 新绑定已编译，未跑信令专项 | 需核完整下载及异常中断区别 |
| [GB-PLAYBACK-013](../roadmap/development-backlog.md#t-gb-playback) 主动停止 | 2 | GbDialogs.control、GbDialogs.remove | 新绑定已编译，未跑信令专项 | 需核 TEARDOWN 与 BYE 竞态 |
| [ONVIF-MEDIA-003](../roadmap/development-backlog.md#t-onvif-media) 独立主辅媒体解码 | 2 | DeviceMedia.rtsp 与 RtspServer | 内置 H264 主辅流 URI 经 SOAP 读取 | 独立播放和解码专项未执行 |
| [ONVIF-MEDIA-013](../roadmap/development-backlog.md#t-onvif-media) 设备源读者隔离 | 2 | RtspServer.Client 和 Stream | 协议接线和编译 | 双读者接收与释放未实测 |
| [ONVIF-REPLAY-008](../roadmap/development-backlog.md#t-onvif-replay) 整段归档解码 | 2 | DeviceMedia.rtspClip 和 RtspServer | ds-soap archive 获取独立归档地址 | 整片解码与 EOF 未实测 |
| [GB-CONFIG-001](../roadmap/development-backlog.md#t-gb-config) 设备配置查询 | 1 | GbCommands.query | 新绑定已编译，未跑信令专项 | BasicParam 和 VideoRecordPlan，其他类型未接 |
| [GB-CONFIG-002](../roadmap/development-backlog.md#t-gb-config) 基础参数修改 | 3 | GbCommands.control、VirtualDevice.configure | 新绑定已编译，未跑信令专项 | 需核持久化与租期切换 |
| [GB-CONFIG-003](../roadmap/development-backlog.md#t-gb-config) 远程重启 | 3 | GbService.message、VirtualDevice.Boot.reboot | 新绑定已编译，未跑信令专项 | 未验跨重启重复投递 |
| [GB-CONFIG-004](../roadmap/development-backlog.md#t-gb-config) 布防 | 3 | GbCommands.control、VirtualDevice.Boot.change | 新绑定已编译，未跑信令专项 | 需注入事件核布防 |
| [GB-CONFIG-005](../roadmap/development-backlog.md#t-gb-config) 撤防 | 3 | GbCommands.control、VirtualDevice.Boot.change | 新绑定已编译，未跑信令专项 | 需注入事件核撤防 |
| [GB-CONFIG-006](../roadmap/development-backlog.md#t-gb-config) 报警复位 | 3 | GbCommands.control、GbEvents | 新绑定已编译，未跑信令专项 | 仅支持已映射的报警类型 |
| [GB-CONFIG-007](../roadmap/development-backlog.md#t-gb-config) 启动手动录像 | 3 | GbCommands.control、Archive.start | 新绑定已编译，未跑信令专项 | 实际成片待验 |
| [GB-CONFIG-008](../roadmap/development-backlog.md#t-gb-config) 停止手动录像 | 3 | GbCommands.control、Archive.cancel | 新绑定已编译，未跑信令专项 | 停录和检索分开，待验封片 |
| [GB-CONFIG-009](../roadmap/development-backlog.md#t-gb-config) 强制关键帧 | 3 | DeviceMedia.keyframe、Stream.control / video | 已编译，未发指令 | 仅当前直播，唤醒下一帧并校验 IDR、SPS、PPS，未验对端解码 |
| [GB-CONFIG-010](../roadmap/development-backlog.md#t-gb-config) 录像计划 | 3 | GbPlan、VirtualDevice.Boot.change、Archive.schedule | 新绑定已编译，未跑信令专项 | 仅主码流，跨日与重启恢复未验 |
| [GB-PTZ-001](../roadmap/development-backlog.md#t-gb-ptz) 基础方向 | 3 | GbPtz.decode、CameraHead.tick | 新绑定已编译，未跑信令专项 | 需核轴向及限位 |
| [GB-PTZ-002](../roadmap/development-backlog.md#t-gb-ptz) 组合方向 | 3 | GbPtz.decode、CameraHead.tick | 新绑定已编译，未跑信令专项 | 需核正交和冲突指令 |
| [GB-PTZ-003](../roadmap/development-backlog.md#t-gb-ptz) 变倍 | 3 | GbPtz.decode、CameraHead.tick | 新绑定已编译，未跑信令专项 | 需核倍率与边界 |
| [GB-PTZ-004](../roadmap/development-backlog.md#t-gb-ptz) 聚焦 | 3 | GbPtz.decode、CameraHead.tick | 新绑定已编译，未跑信令专项 | 需核焦距读回 |
| [GB-PTZ-005](../roadmap/development-backlog.md#t-gb-ptz) 光圈 | 3 | GbPtz.decode、CameraHead.tick | 新绑定已编译，未跑信令专项 | 需核光圈读回 |
| [GB-PTZ-006](../roadmap/development-backlog.md#t-gb-ptz) 停止 | 3 | GbPtz.decode、CameraHead.stop | 新绑定已编译，未跑信令专项 | 需核 PTZ 与 FI 分轴停止 |
| [GB-PTZ-007](../roadmap/development-backlog.md#t-gb-ptz) 设置预置位 | 3 | GbPtz.decode、CameraHead.command | 新绑定已编译，未跑信令专项 | 需核写入、重试及恢复 |
| [GB-PTZ-008](../roadmap/development-backlog.md#t-gb-ptz) 预置位查询 | 3 | GbPtz.read | 新绑定已编译，未跑信令专项 | 需核列表和通道归属 |
| [GB-PTZ-009](../roadmap/development-backlog.md#t-gb-ptz) 调用预置位 | 3 | GbPtz.decode、CameraHead.go | 新绑定已编译，未跑信令专项 | 需核姿态返回 |
| [GB-PTZ-010](../roadmap/development-backlog.md#t-gb-ptz) 删除预置位 | 3 | GbPtz.decode、CameraHead.command | 新绑定已编译，未跑信令专项 | 需核引用拒绝 |
| [GB-PTZ-011](../roadmap/development-backlog.md#t-gb-ptz) 巡航 | 3 | GbPtz.decode、CameraHead.tick | 新绑定已编译，未跑信令专项 | 需核巡航序列和驻留 |
| [GB-PTZ-012](../roadmap/development-backlog.md#t-gb-ptz) 自动扫描 | 3 | GbPtz.decode、CameraHead.tick | 新绑定已编译，未跑信令专项 | 需核扫描边界与停止 |
| [GB-PTZ-013](../roadmap/development-backlog.md#t-gb-ptz) 辅助开关 | 3 | GbPtz.decode、CameraHead.command | 新绑定已编译，未跑信令专项 | 支持二值开关，未验雨刷 |
| [GB-PTZ-014](../roadmap/development-backlog.md#t-gb-ptz) 巡航信息 | 3 | GbPtz.read | 新绑定已编译，未跑信令专项 | 需核列表与明细一致 |
| [GB-PTZ-015](../roadmap/development-backlog.md#t-gb-ptz) 精准位置 | 3 | GbPtz.position | 新绑定已编译，未跑信令专项 | 需核虚拟角度和倍率量纲 |
| [GB-EVENT-001](../roadmap/development-backlog.md#t-gb-event) 目录订阅 | 3 | GbEvents.subscribe、GbEvents.catalog | 新绑定已编译，未跑信令专项 | 需核首包及差量 |
| [GB-EVENT-002](../roadmap/development-backlog.md#t-gb-event) 报警订阅 | 3 | GbBindings、GbEvents.subscribe / alarm | HTTP multi-registrar 同机两绑定 | 仅显式部署的一至四个上级，未验筛选通知与重订 |
| [GB-EVENT-003](../roadmap/development-backlog.md#t-gb-event) 移动订阅 | 3 | GbEvents.reportPosition | 新绑定已编译，未跑信令专项 | 需核周期与独立取消 |
| [GB-EVENT-004](../roadmap/development-backlog.md#t-gb-event) 续订 | 3 | GbEvents.subscribe | 新绑定已编译，未跑信令专项 | 需验证重复续订 |
| [GB-EVENT-005](../roadmap/development-backlog.md#t-gb-event) 退订 | 3 | GbEvents.subscribe、GbEngine.notify | 新绑定已编译，未跑信令专项 | 需核终止及后续静默 |
| [GB-EVENT-006](../roadmap/development-backlog.md#t-gb-event) 自然到期 | 3 | GbEvents.tick | 新绑定已编译，未跑信令专项 | 到期精度受调度影响 |
| [GB-EVENT-007](../roadmap/development-backlog.md#t-gb-event) 对话内事件 | 3 | GbEvents.send、GbEngine.notify | 新绑定已编译，未跑信令专项 | 需对端观察双 tag 和 Event |
| [GB-EVENT-008](../roadmap/development-backlog.md#t-gb-event) 主动报警 | 3 | GbEvents.alarm、GbEvents.acknowledge | 新绑定已编译，未跑信令专项 | 需实包核 SIP 与业务回执 |
| [GB-EVENT-009](../roadmap/development-backlog.md#t-gb-event) 报警恢复 | 3 | GbEvents.changed、VirtualDevice.Boot.change | 新绑定已编译，未跑信令专项 | 无通用恢复码，需对端核复位行为 |
| [GB-EVENT-011](../roadmap/development-backlog.md#t-gb-event) 精准位置变化 | 3 | GbEvents.reportPosition | 新绑定已编译，未跑信令专项 | 需核位移变化及停止 |
| [GB-GPS-001](../roadmap/development-backlog.md#t-gb-gps) 固定位置 | 3 | GbCommands.positions、GbEvents.changed | 新绑定已编译，未跑信令专项 | 需核独立事务和时区 |
| [GB-GPS-002](../roadmap/development-backlog.md#t-gb-gps) 一次位置请求 | 3 | GbCommands.query、GbCommands.positions | 新绑定已编译，未跑信令专项 | 单次回 Notify，未验对端消费 |
| [GB-GPS-003](../roadmap/development-backlog.md#t-gb-gps) 轨迹移动 | 3 | Track、GbCommands.positions | 新绑定已编译，未跑信令专项 | 速度和时刻已接入，镜头方位缺值省略 |
| [GB-GPS-004](../roadmap/development-backlog.md#t-gb-gps) 位置列表 | 3 | GbCommands.positions、VirtualDevice.Boot.tick | 新绑定已编译，未跑信令专项 | 2022 按显式通道路线组装多项，未验独立采样和读回 |
| [MEDIA-AUDIO-001](../roadmap/development-backlog.md#t-media-audio) 合成音频 | 3 | Packets.tone / Stream.audio | 880 Hz 合成、8 kHz PCMA | 未验频率和节律 |
| [MEDIA-AUDIO-002](../roadmap/development-backlog.md#t-media-audio) 双向音轨 | 3 | Stream.audio / Transport.Udp | 按方向收发、有限抖动缓存和 A 律解码计数 | 限单声道 160 样本，未验双端 |
| [MEDIA-AUDIO-003](../roadmap/development-backlog.md#t-media-audio) 音画同步 | 3 | DeviceMedia.firstVideoSlot / audioPhase、Rtcp | 同机 RTCP CNAME、单调时钟映射与 PS 同 PTS | 只对合成标记做对齐，未验对端时钟及漂移 |
| [GB-TALK-001](../roadmap/development-backlog.md#t-gb-talk) 广播通知 | 3 | GbDialogs.broadcast、GbDialogs.reverse | 新绑定已编译，未跑信令专项 | 限预配置 SourceID，需核重复和拒绝 |
| [GB-TALK-002](../roadmap/development-backlog.md#t-gb-talk) 广播收音 | 3 | GbDialogs.connected、Stream.audio | 新绑定已编译，未跑信令专项 | 需核来端过滤与解码 |
| [GB-TALK-003](../roadmap/development-backlog.md#t-gb-talk) 双流程对讲 | 3 | GbDialogs.partner、Stream.audio | 新绑定已编译，未跑信令专项 | 显式 pairAudio，两腿联动需实测 |
| [GB-TALK-004](../roadmap/development-backlog.md#t-gb-talk) 单向 Talk | 3 | GbOffer、Stream.audio | 新绑定已编译，未跑信令专项 | 需核单向无反发 |
| [GB-TALK-005](../roadmap/development-backlog.md#t-gb-talk) 双向 Talk | 3 | GbOffer、Stream.audio | 新绑定已编译，未跑信令专项 | 需双端解码和 SSRC 隔离核对 |
| [GB-TALK-006](../roadmap/development-backlog.md#t-gb-talk) 音频 RTP | 3 | Stream.audio、Packets.decode | 新绑定已编译，未跑信令专项 | 需核 20ms 和丢包后时钟 |
| [GB-TALK-007](../roadmap/development-backlog.md#t-gb-talk) 音画同步 | 3 | DeviceMedia、Stream、Packets.ps / senderReport | 已编译，合成音与闪帧共用设备时间基准 | 未测独立客户端的音画偏差与漂移 |
| [GB-TALK-008](../roadmap/development-backlog.md#t-gb-talk) 音频释放 | 3 | GbDialogs.remove、Stream.finish | 新绑定已编译，未跑信令专项 | 需核 BYE、音频超时与晚包 |
| [CORE-FAULT-001](../roadmap/development-backlog.md#t-core-fault) 设备局部异常与恢复 | 4 | VirtualDevice、GbBinding、DeviceMedia.interrupt | DS-006、020、021，HTTP 恢复与定时器隔离 | 未在真实活动会话断流，未测对端超时和媒体重开 |
| [CORE-LOAD-001](../roadmap/development-backlog.md#t-core-load) 批量信令 | 4 | Coordinator、DeviceManager.bulk、GbBinding | HTTP 小批量，DS-019 | 未做容量窗口验收，不沿用历史成绩 |
| [CORE-LOAD-003](../roadmap/development-backlog.md#t-core-load) 混跑与媒体 | 4 | DeviceManager.bulk、DeviceMedia、Metrics | HTTP 两台混合协议状态及资源读回 | 未做协议并发、收流及容量专项 |
