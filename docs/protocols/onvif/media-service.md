# Media1、Media2、快照与图像配置

新入口通过 DeviceMedia.rtsp 将选定通道的主辅源绑定到该服务，或使用已批准的两条外置 URI。内置源选择会在后续读者打开时生效，通道离线由 RTSP 出口拒绝新读者。SDK 仍会返回固定 URI。控制入口拒绝为绑定内置 Media1 的对应通道设置 H.265。独立 H.265 源和 JPEG 功能不代表 ONVIF 存在 Media2 或 GetSnapshotUri。外部发布者的可用性与实际编码由外部确认。本轮只测 SOAP，无接收、播放与解码结论。见[本轮记录](../../roadmap/onvif-progress.md)。

## 基线及目标设计

服务于 `T-ONVIF-MEDIA`。独立客户端按 GetProfiles、GetStreamUri、RTSP PLAY、TEARDOWN 直接验证设备源。下述页面和代理动作只用于指定平台的联调。Voglander 的 `detail.vue` 提交平台设备 id 和 Profile Token。浏览器不决定媒体目标。默认 SDK 在 `/onvif/media_service` 提供 Media1 的 GetProfiles 和 GetStreamUri。用户可选 main/sub，前提是服务端同时配置了两条回环 RTSP URI，且对应发布者已经启动。

## 当前交接与限制

| 交接 | 请求和响应 | 成功判据与失败收敛 |
| --- | --- | --- |
| `POST /api/v1/onvif/devices/{id}/information` | `OnvifSoap.inspect` 调 GetDeviceInformation → `OnvifClient.open` 调 GetServices → GetProfiles。取属性 token、Name、VideoEncoderConfiguration 中 Encoding、Resolution、FrameRateLimit | 默认 main 为 H.264 640×360 15 fps，sub 为 H.264 320×180 10 fps。两个编码配置的 BitrateLimit 均为 768。此为源码声明，发布者可能不同。逐项与实际解码对比，差异另报 |
| `POST …/stream-uri` 或 `…/preview` 选择具体流 | `OnvifSoap.stream` 复用或发现服务地址。GetStreamUri 的 StreamSetup 指 RTP-Unicast 和 Transport.Protocol=RTSP，附 ProfileToken。解析 MediaUri.Uri、InvalidAfterConnect、InvalidAfterReboot、Timeout | 0.1.2 服务端按 token 选 URI，未全面校验 StreamSetup。客户端直接取 Uri。未知 token 返回错误，服务地址失效清缓存，避免把不明流降为主流 |
| `@zlm-default` 特殊选项 | 前端将该值转换为空串。待读取的 profile 为空或未提供时，`OnvifController` 先取设备信息。区域调度路径选择列表首个 token，普通路径在启用 native URI 时走 ZLM `getStreamUrl` | 这是平台路由标记，不发给设备当 ProfileToken。原生功能默认关闭，单列验证实际分支 |
| 平台到媒体节点 | `OnvifMedia.start` 分配 stream 并调用 `addStreamProxy`。开播后客户端按节点、app、stream 取得播放输出 | 平台和 SDK 都要求 RTSP 与设备同主机。需独立媒体服务时，拟在相机发布地址提供受控 RTSP 出口，只映射获准的本设备通道路径。避免公布客户端无法访问的容器回环或透传任意目标 |
| 停止或超时 | `DELETE …/preview/{stream}` → `OnvifMedia.stop`，按 owner 与 camera 核对平台租约，释放 ZLM 代理和调度资源 | 源码普通预览租期 300 秒，容量 24 槽，30 秒定期清理。级联使用另一租期。核对代理、读者和模拟器会话分别消失，保留其他读者及常驻源 |

平台的 `…` 均承接 `/api/v1/onvif/devices/{id}`。前端 `detail.vue` 当前在 profile 变化或创建预览前先关闭旧预览，晚到的创建结果主动发起清理。`OnvifController.streamUri` 只返回去掉查询串的 address 及 parametersHidden 标记，验收真实媒体需跟踪后端实际使用的 URI 和输出流，避免将脱敏展示值当拉流凭证。GetStreamUri 的语义和配置对象见 [Media1 WSDL](https://www.onvif.org/ver10/media/wsdl/media.wsdl) 与 [Media1 规范](https://www.onvif.org/specs/srv/media/ONVIF-Media-Service-Spec.pdf)。

## 目标交接与兼容

1. **按通道出流。** 以持久映射 `(设备, 通道, 码流) → ProfileToken → VideoSourceConfigurationToken、EncoderToken、PtzNode` 驱动 GetProfiles。单通道沿用 main/sub，多通道用每台内唯一 token，旧 token 删除后不重新指向另一通道。NVR 先按 SDK 解析上界 64 个 Profiles 做准入验证，超界先扩展调用侧并验完整性，不能静默截断。共享不可变编码素材，分开读者、SSRC、游标、出口授权和停播操作。通道暂不可用时保留身份，媒体状态标不可用。
2. **主辅切换。** 独立客户端按新 token 取地址并建立第二个读者，解出新标记后再撤旧读者。设备按会话分配和释放资源，新请求失败不误关旧流，错误 token 不回退到其他通道。CLI 与页面只显示各路可观察状态。
3. **编码修改。** 上游先支持配置及选项读取。Media1 SetVideoEncoderConfiguration 传 Configuration 和 ForcePersistence。预校验编码、宽高、帧率、码率、GOP 和所有引用者的配额，暂存新素材，独立解码成功后提交配置版本。无法无缝切换时先拒绝在用配置写入，提示停流再改。回读配置、重启并解码，任一失败退回上个可用版本。当前没有该写入接口。
4. **Media2。** 独立发布 `http://www.onvif.org/ver20/media/wsdl`。GetProfiles 可带 Token 和 Type，GetStreamUri 使用 Protocol 和 ProfileToken，直接返回 Uri，SetVideoEncoderConfiguration 用 VideoEncoder2Configuration。保留 Media1 的现有调用和 H.264 配置。先用独立 Media2 客户端验 H.265，再决定 Voglander 如何展示，禁止把 Media2 响应塞给 Media1 解析。[Media2 WSDL](https://www.onvif.org/ver20/media/wsdl/media.wsdl) 与 [Media2 规范](https://www.onvif.org/specs/srv/media/ONVIF-Media2-Service-Spec.pdf)
5. **快照与 Imaging。** GetSnapshotUri 按 ProfileToken 解析，独立 HTTP 消费者取 JPEG 并解码验证设备、通道、时间。Imaging 使用 VideoSourceToken 读取 GetOptions、GetImagingSettings，再写 SetImagingSettings。给定同一素材和光照，先核对值域与写后读回，另测亮度等是否作用于真实帧。仅做状态变化时标注画面未联动。当前 SDK 缺对应服务，Voglander 的此处取流路径也没有消费它们。[Imaging WSDL](https://www.onvif.org/ver20/imaging/wsdl/imaging.wsdl)

## 独立验证

在 R17 让 D7/C1 主流显示 A、辅流显示 B，D8 显示 C。用独立客户端获取 URI，不直接喂预置地址。逐流采集连续帧和尺寸、编码、帧率，使用时变标记排除冻结或串台。故意停止辅流发布者，URI 仍能返回时必须判媒体不可用。恢复后重新获取 URI 并解码。随后并行停一个读者，再停 D7，检查 D8 不丢路，最后只释放本次资源。历史 `c573163` 的红蓝源解码可复用方法，不能证明配置一致或当前版本自动出流。
