# §6.6 ONVIF 与 RTSP

采用 SOAP 1.2、WS-Discovery 2005/04（Addressing 2004/08）、服务样例 WS-Addressing 2005/08、WS-Notification 与 RTSP/1.0。示例是脱敏的对端交互，不假定 SDK 每次都输出相同前缀或可选头。服务命名空间、文档版本、设备返回版本和 Profile 资格分开记录。沿用 [rc.3 参考档](../protocols.md) Core/Streaming 26.06、Media1 24.12。下表为 2026-12-26 核对的 ONVIF 官方文件自报版本，[原始 SHA-256](sources.sha256)随包记录。Media1 WSDL 自报 21.06，不能当成另一版原件。未锁整套传递导入或执行全量 XSD 验证。

| 官方原件 | 版本 | 核对范围 |
| --- | --- | --- |
| [Device](https://www.onvif.org/ver10/device/wsdl/devicemgmt.wsdl) | 26.06 | ver10/device，GetServices、GetCapabilities |
| [Media1](https://www.onvif.org/ver10/media/wsdl/media.wsdl) | 21.06 | ver10/media，GetProfiles、GetStreamUri |
| [PTZ](https://www.onvif.org/ver20/ptz/wsdl/ptz.wsdl) | 26.06 | ver20/ptz，Stop、GetStatus |
| [Events](https://www.onvif.org/ver10/events/wsdl/event.wsdl) | 24.12 | ver10/events，订阅和拉取的 Action、响应结构 |
| [通用数据结构](https://www.onvif.org/ver10/schema/onvif.xsd) | 25.12 | Profile、MediaUri、OnvifVersion |

S 只核本包选定动作。T 的 Media2、H.265 等另验，G 的 Search、Replay 及 UTC 录像窗口另验，M 未验证。服务端提供某操作不推断客户端已支持该 Profile。禁止套用 SIP 注册、心跳或 Catalog，禁止把外部流用作本地素材或 NVR 来源。

## 控制方向与失败归属

| 路径 | 发起方与可见事实 | 隔离断言 |
| --- | --- | --- |
| C7a | 本地客户端 → 本地设备。双方记录 SOAP、PTZ、订阅与 RTSP。GB 与 ONVIF 共享同一物理姿态 | PTZ 后分别读取状态，注入故障仅影响选定实例和通道，不许默认选首个 Profile |
| C7b | 本地客户端 → 外部设备。通过已授权 targetRef 或 address.ip、port、HTTP(S) 和服务路径定位，无需本地设备注册表 | 创建、编辑和回读统一 ip。非法地址定位 /address/ip，越界拒绝，不启停外部对象。只用本地接收证据 |
| C8 | 外部客户端 → 本地设备。按实际请求记录设备、服务、消息、读者和代次，真实发流才登记发送事实 | 不代查、代控、代订阅或代播。未知客户端保留未归属事件，不按 IP 猜。外部接收 UNAVAILABLE，省略 receiver，解码及呈现 UNCONFIRMED |

## 从发现到关闭

1. **发现与认证。** 获准单播 [Probe](../wire/onvif-probe.xml) → [ProbeMatches](../wire/onvif-probe-matches.xml)，核 MessageID/RelatesTo、EPR 和 XAddrs。也可直接选定已授权端点。逐跳检查协议、IP、端口、路径和归属。无响应、身份不符、越界、认证失败分别归因。[GetDeviceInformation](../wire/get-device-information.xml) → [设备身份](../wire/device-information.xml) 或 [NotAuthorized](../wire/not-authorized.xml)。HTTP 成功仍检查 SOAP Fault，认证失败不泄露凭据。
2. **寻址。** 用 [media.soap](onvif/media.soap) 的 GetServices 核对服务命名空间、XAddr 及服务版本。[GetCapabilities](onvif/capabilities.soap) 的 Media 分支核对服务地址和流能力，outside 的异主机地址不得继续访问。设备时间另查。Action、Body、To、MessageID、RelatesTo 按服务与消息匹配。GetProfiles 返回同设备两个 token，示例刻意先列子流，显式选择 D7-C1-main。缺通道时可查 Profile，不能 PTZ 或点播。跨设备 token 在本地预检拦截。若设备收到旧 token，参照 unknown → fault（ter:InvalidArgVal / ter:NoProfile），禁止回退首项。
3. **控制与读回。** 按服务和 Profile 核实节点、轴、预置位、范围与权限。选定通道执行 Stop 后另发 GetStatus，分别核对 PTZStatus 姿态、移动状态和 UTC。单次受理不能证明物理状态。对不支持的动作明确拒绝。
4. **事件。** [events.soap](onvif/events.soap) 以 CreatePullPointSubscription 取得 SubscriptionReference/Address。对该地址重新授权，再 PullMessages → Renew → Unsubscribe。CurrentTime 与 TerminationTime 归当前订阅，续租取新终点。通知的来源和属性另核，空拉取不能当作恢复。Fault、过期、撤权、断连和重复退订只清本订阅，失败保留剩余资源。关闭预览不顺带退订。
5. **拉流。** GetStreamUri 只给 URI。再次检查目标及 RTSP 轨道地址，禁止带凭据地址或未获准重定向。按 [readers.rtsp](onvif/readers.rtsp) 的 describe → sdp，将 Content-Base 与 control 解析为 track1。[TCP SETUP](../wire/rtsp-setup.rtsp) → tcp-ok → [PLAY](../wire/play.rtsp) → [200 与 RTP-Info](../wire/play-ok.rtsp) → [TEARDOWN](../wire/rtsp-teardown.rtsp) → closed。逐跳核 CSeq、Session、Transport、Track。另一路 UDP SETUP 按 client_port/server_port 约定租用端口。读者 81001 关闭不能清 81002。媒体按[独立证据](media.md)判定。
6. **断连与释放。** [PLAY 454](../wire/play-failed.rtsp) 为替代失败分支，旧 Session 不得复用。TEARDOWN、读者断开、租约到期、设备重启分别按原代读者释放连接和端口。迟到回调不得改新读者。C8 保留 EXTERNAL_INBOUND 的 requestId、operationId 和 sessionId，可无 labId。多视图共享一份事实，关闭只释放该视图的预览。

## 0.1.4 制品的限制

- `OnvifClient.mediaService` 在 GetServices 中查 ver10/media。只给 Media2 的设备不能靠该入口选流。`streamUri` 的 Media1 请求使用 RTP-Unicast 与 RTSP，实际媒体的 UDP 或 TCP 交织由 SETUP 确认。现有 [RTSP 适配器](../../../../src/main/java/io/github/lunasaw/devicesimulator/v2/adapter/LoopbackSipSupport.java) 与 SOAP SDK 分开。
- `OnvifClient` 禁止自动重定向。`vettedMediaEndpoint` 核同主机、禁止 HTTPS 服务降级。`EventClient.subscribe` 不支持 WS-Addressing ReferenceParameters。对端若返回异主机 XAddr、降级地址或依赖引用参数的订阅，预期阻止后续访问，记录缺口，不自行删参数或绕过校验。即使同主机，新的端口、路径或 RTSP 地址仍受部署策略限制。
- [现有客户端入口](../../../../src/main/java/io/github/lunasaw/devicesimulator/v2/adapter/LoopbackPeerProtocolGateway.java)与[拉流入口](../../../../src/main/java/io/github/lunasaw/devicesimulator/v2/adapter/LoopbackMediaSessionGateway.java)仍需接通 C7b 授权寻址。C8 还要将设备端请求、读者和订阅关联到会话。上述检查不证明这些运行时缺口已修正。
