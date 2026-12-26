# §6.4–5 国标媒体与 ZLM

## 锁定的 HTTP 边界

本次选择 [ZLMediaKit/ZLMediaKit@e63c21fbda91450e42708d931dbb5ca4128c1419](https://github.com/ZLMediaKit/ZLMediaKit/commit/e63c21fbda91450e42708d931dbb5ca4128c1419)（2026-12-26 04:39:13 UTC）的 MediaServer `/index/api`。设计给出的 master 是浮动链接，没有指定发行标签。本包以源码提交和[原始字节摘要](sources.sha256)为版本，未选二进制或镜像。`WebApi.cpp` 另与 GitHub Contents 返回的 blob `04031fd9796a4d91ea4df6b235f52ad486fbfb06` 核对。设计中旧行号已移动，以固定链接和方法名为准。

[官方 Wiki 第 24–26、45 项](https://github.com/ZLMediaKit/ZLMediaKit/wiki/MediaServer%E6%94%AF%E6%8C%81%E7%9A%84HTTP-API)给出模式、参数和关闭命中。以下按同一提交的实现补全响应与边界。

- 需要 `ENABLE_RTPPROXY` 和相应 API 可用。启动配置 `v2.media.engine=builtin` 为默认。选 `zlm` 要求部署批准 `v2.zlm.apiUrl`、受保护的 `v2.zlm.secret` 与可达的 `v2.zlm.mediaIp`。授权、配置或可用性缺失不发起会话，不换引擎。模拟器持有 SIP，ZLM 只承担约定的收流和媒体服务。C2/C5 外部接收端不由本地 ZLM 代观测。
- [control.http](zlm/control.http) 固定 POST 表单。API 请求包含受保护的 secret，样例只留 REDACTED。实际部署不把密钥放入 URL 或浏览器。服务端可能返回 Cookie、源 URL、参数、错误详情，入档只留脱敏白名单字段。样例中的错误文字仅供识别，禁止按原文匹配。[请求解析](https://github.com/ZLMediaKit/ZLMediaKit/blob/e63c21fbda91450e42708d931dbb5ca4128c1419/server/WebApi.cpp#L261-L281) · [认证](https://github.com/ZLMediaKit/ZLMediaKit/blob/e63c21fbda91450e42708d931dbb5ca4128c1419/server/WebApi.cpp#L802-L837)
- 先验 HTTP 成功，再验可解析的顶层整数 `code=0` 和所需字段。HTTP 200 仍可能失败。认证 -100、参数 -300、异常 -400、查无媒体 -500、业务失败 -1。网络中断、超时、非 2xx、空体、类型错误和缺字段均不能报告成功。[错误枚举](https://github.com/ZLMediaKit/ZLMediaKit/blob/e63c21fbda91450e42708d931dbb5ca4128c1419/server/WebApi.h#L46-L54) · [响应封装](https://github.com/ZLMediaKit/ZLMediaKit/blob/e63c21fbda91450e42708d931dbb5ca4128c1419/server/WebApi.cpp#L104-L160)
- 本地保存引擎节点、`vhost + app + stream_id` 与 `instance + runId + sceneId + sessionId + generation` 的一一对应，附绑定、通道、方向、SSRC、端口、协议与窗口。例 `i1-r1-s1-live3-g7`。实例重启不得复用。三个模式是独立样例，取同一测试 SSRC，不可当作并发对话。固定 `__defaultVhost__ / rtp`，全程显式传同一组值，禁用多流复用。

| 适配器 → ZLM | 请求与成功字段 | 失败与资源归属 |
| --- | --- | --- |
| [openRtpServer](https://github.com/ZLMediaKit/ZLMediaKit/blob/e63c21fbda91450e42708d931dbb5ca4128c1419/server/WebApi.cpp#L1491-L1529) | `port=0` 申请动态端口，`stream_id`、显式 `tcp_mode=0/1/2`，样例另传获准 `local_ip`、十进制 `ssrc=100000001`。只接收顶层有效整数 `port`。不用旧 `enable_tcp`。 | [重复键](https://github.com/ZLMediaKit/ZLMediaKit/blob/e63c21fbda91450e42708d931dbb5ca4128c1419/server/WebApi.cpp#L540-L561) 返回 -300，禁止按碰撞键关别人的流。开端口未知结果先以分配记录和节点对账，不盲重开或误关。 |
| [connectRtpServer](https://github.com/ZLMediaKit/ZLMediaKit/blob/e63c21fbda91450e42708d931dbb5ca4128c1419/server/WebApi.cpp#L1570-L1597) | 仅主动模式，携同一 `stream_id`、对方被动监听 IP `dst_url` 和 `dst_port`。异步回调成功示例仅有 `code=0`。 | 未找到流或连接出错可为 HTTP 200、`code=-1` 与 `msg`。连接超时独立记录，迟到成功只处理原租约。连接成功仍需独立收包证据。 |
| [closeRtpServer](https://github.com/ZLMediaKit/ZLMediaKit/blob/e63c21fbda91450e42708d931dbb5ca4128c1419/server/WebApi.cpp#L1599-L1618) | 原流标识，`code=0, hit=1` 表示移除了该键。 | `hit=0` 可能已超时自清或键不匹配。确认节点、元组、端口、读者及本地租约均已释放才记完成。未知、拒绝或残留进入 `cleanup.remaining`。 |

[RtpServer.start/getPort/connectToServer](https://github.com/ZLMediaKit/ZLMediaKit/blob/e63c21fbda91450e42708d931dbb5ca4128c1419/src/Rtp/RtpServer.cpp#L137-L281) 先准备 UDP RTP/RTCP 端口对，TCP 被动另监听，主动由后续连接建立。主动连接使用原端口和实现内的通配本地地址，不能把 `local_ip`、SDP 通告、主动出站网卡视为同一条件。未验证部署可达性。API 返回端口及 UDP socket 的存在都不能证明 TCP 已连接或 UDP 回退获准。

## 一轮点播

以 **接收端** 命名媒体传输。SIP 走 UDP 或 TCP 与下表独立。旧 `transport=TCP` 仅在可确定方向且双方支持时受理，拟回读 TCP 与 `tcpMode`。方向不明、设备或下级缺相应 TCP 发流能力时 `422 UNSUPPORTED`，不降为 UDP。[现有设备侧 SDP 判断](../../../../src/main/java/io/github/lunasaw/devicesimulator/gb/GbOffer.java)仅供比较，不能代签 DS2。

1. 校验双方、有效绑定、选定共享编码、支持等级和资源。内置引擎在上级 `bindIp` 租 UDP 接收端口，用接收端 `advertisedIp` 通告。ZLM 使用 `mediaIp` 和 open 返回端口。发送方也须核准目标和本地接口。通配地址不能用于外联或通告。仅信令档不分配媒体租约。
2. 上级向实际注册地址发 INVITE。将[原邀请](../wire/01-invite.sip)和 [200](../wire/02-accepted.sip)中的 SDP 分别替换为对应 offer/answer，重算 Content-Length，按新对话生成事务标识。核对通道、`s=Play`、方向 recvonly/sendonly、`y=0100000001`、`PS/90000` 与 PT 96。拒绝冲突、缺失、禁用端口或越界地址。TCP 使用 `TCP/RTP/AVP`、`connection:new` 和互补 setup。主动侧 m 端口为本档样例，不是远端连接目的。
3. 收到 2xx 仍要按对话 ACK。有效协商且获准后按下表执行。已成立对话遇错误 SDP、拒绝或连接失败要 ACK 后 BYE 并清理。非 2xx 按失败 ACK 规则处理。发送方在有效 ACK 前保持媒体静默。

| 引擎与样例 | 协商后动作 | 失败分支 |
| --- | --- | --- |
| 内置 UDP · [邀请](../wire/01-invite.sip) / [应答](../wire/02-accepted.sip) | 绑定、协商、ACK 后设备向接收地址发 RTP，接收方独立核数据报 | 发送成功而收包缺失不能补计数，回收双方独占租约 |
| ZLM 0 · [offer](zlm/udp-offer.sdp) / [answer](zlm/udp-answer.sdp) | 接收 15000，UDP 无 setup，无 connect | `duplicate` 与 `offline` 均不能进入邀请成功路径 |
| ZLM 1 · [offer](zlm/passive-offer.sdp) / [answer](zlm/passive-answer.sdp) | 上级 passive 在 15004 等设备 active 来连，核对实际来源。绝不调用 connect | `no-connect` 等待超时，按 live2-g7 发送 BYE 并关闭。miss-passive 未命中后，核对 ports 中无该元组和端口，保留 live3-g7 |
| ZLM 2 · [offer](zlm/active-offer.sdp) / [answer](zlm/active-answer.sdp) | 上级 active。重新授权应答有效 c/m 的 `127.0.0.2:25008`，再调用 connect。禁止用 SIP 来源、offer 端口 15008 或历史地址替代 | [同向冲突](zlm/conflict-answer.sdp)、[目标越界](zlm/denied-answer.sdp) 不 connect。`connect-fail` 和 `connect-timeout` 均无收流结论 |

TCP 的 RTP 流按 [RFC 4571](https://www.rfc-editor.org/rfc/rfc4571.html) 两字节网络序长度划帧，半包、合包及零长帧分开处理。与 SIP 的 Content-Length、RTSP 交织帧独立。BYE、协商失败、撤权、超时、断连、停机均只清理本对话。重复停止返回原结果，`retry-close` 只重试未完成的清理，不重复邀请或 BYE。远端未确认与本地已回收分记，`FREE` 表示另有资源核验证据，不能只凭 close 响应推导。

## 证据能证明什么

[evidence.http](zlm/evidence.http) 是按字段裁剪的原生样例，Hook 接收路径是本地占位。实际按批准的节点及回调来源匹配，不凭流名或抵达时间单独归属。

| 原生观察 | 可核对字段和局限 |
| --- | --- |
| [getRtpInfo](https://github.com/ZLMediaKit/ZLMediaKit/blob/e63c21fbda91450e42708d931dbb5ca4128c1419/server/WebApi.cpp#L1469-L1489) | 入参 `stream_id`。顶层 `exist` 及存在时的 `peer_ip/peer_port/local_ip/local_port/identifier` 描述进程和连接。`exist=false` 不表示完整窗口内零包。 |
| [getMediaInfo](https://github.com/ZLMediaKit/ZLMediaKit/blob/e63c21fbda91450e42708d931dbb5ca4128c1419/server/WebApi.cpp#L1128-L1140) | 必传 `schema/vhost/app/stream`。返回顶层 [源信息及 tracks](https://github.com/ZLMediaKit/ZLMediaKit/blob/e63c21fbda91450e42708d931dbb5ca4128c1419/server/WebApi.cpp#L436-L538)，包括 bytesSpeed、totalBytes、readerCount、totalReaderCount、可能为空的 originSock，及编码、ready、frames、key_frames、fps 等。可能出现 loss=-1。不能当作独立接收计数、解码或呈现。 |
| [listRtpServer](https://github.com/ZLMediaKit/ZLMediaKit/blob/e63c21fbda91450e42708d931dbb5ca4128c1419/server/WebApi.cpp#L1641-L1656) | 有记录时 `data[]` 含 vhost、app、stream_id、port、ssrc、tcp_mode、only_track。实现按项追加，空表可能无 data。用于按元组核对，不能证明本进程读者或 OS 端口已释放。 |
| [on_stream_changed](https://github.com/ZLMediaKit/ZLMediaKit/blob/e63c21fbda91450e42708d931dbb5ca4128c1419/server/WebHook.cpp#L525-L564) | `regist=true` 带源信息，false 只需 schema、流元组等。键为 `stream`。同一源不同 schema 会分别通知。`down-old` 属于 g6，不得关闭 g7。 |
| [on_rtp_server_timeout](https://github.com/ZLMediaKit/ZLMediaKit/blob/e63c21fbda91450e42708d931dbb5ca4128c1419/server/WebHook.cpp#L840-L853) | 用 `stream_id`、vhost、app、local_port、tcp_mode、re_use_port、ssrc。两类回调均可见 [mediaServerId 和 hook_index](https://github.com/ZLMediaKit/ZLMediaKit/blob/e63c21fbda91450e42708d931dbb5ca4128c1419/server/WebHook.cpp#L176-L184)。序号不代表会话代次，超时通知也不能代替本侧观测窗口。 |

按 runId、sessionId、generation、方向、通道和本次请求起算的窗口核对 [时序向量](traces.tsv)。原结论封存后仅追加迟到记录。

| 阶段 | 可接受证据 | 反例 |
| --- | --- | --- |
| SIGNAL | 正确事务、对话、协商和 ACK | HTTP 受理、分配端口、单个 SIP 200 均不足 |
| SEND | TX 为本发送者实际发包或字节增量 | C3/C6 外部发送不可见时省略 sender，不拿接收计数反填 |
| FIRST_PACKET | RTP 为接收端独立观察到匹配传输、地址及 SSRC 或轨道的包 | `WINDOW_ZERO` 仅在完整可观测窗口确为零才 TIMEOUT，后续 NOT_STARTED。迟包不改判。缺测 UNCONFIRMED，外部接收不可见省略 receiver |
| DEMUX（只附证据） | 解复用器记录完整编码单元、轨道、编码和解析结果 | [RTP 前缀](../wire/ps-rtp.hex)、零散 NAL、连接或 `tracks-only` 均不足，不增加 phase 枚举 |
| DECODE | FRAME 为接收端解码器输出首个匹配完整帧，记录观测者与时间 | `damaged` 有包和解复用，解码器明确报错才 FAILED。仅有轨道统计时 UNCONFIRMED 且省略帧数 |
| PRESENT | 播放器上报本会话、通道和时间匹配的实际呈现 | `decoder` 仅到解码，封面、源预览、浏览器能访问地址均不足 |

`signal-only` 后四个媒体阶段为 SKIPPED。预览按 [viewId 与租约](../domain.md) 绑定精确 sessionId，用同源 previewContent，H.264 和 H.265 分别验。关闭视图、释放预览读者、停播、退订、设备停机各自执行。保留其他视图和对话，不向浏览器输出 ZLM 配置。
