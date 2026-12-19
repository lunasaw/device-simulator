# RTSP 发布与消费

## 候选入口与许可

未提供外部主辅 URI 时，ONVIF 可使用本机动态端口的 `rtsp://127.0.0.1` 单轨出口。会话只接受已发布路径和 `trackID=0`，按 CSeq、Session、协商通道和读者区分。支持 OPTIONS、DESCRIBE、SETUP、PLAY、PAUSE（限历史）、GET_PARAMETER、TEARDOWN。TCP 交织默认可用。UDP 需分别设置 `media.rtspUdpMin` 和 `media.rtspUdpMax`，允许的客户端端口限定同一回环、1024 至 65535 内至多连续 64 个，RTP 与 RTCP 必须同时合规。请求读超时 30 秒，每设备最多 32 个连接。URL 限本次开机。回环以外的 ONVIF 绑定须使用部署方提供且与 SDK 同主机的媒体出口。

历史 URI 由发布时的片段范围限定。锁定 SDK 只能为一个已封存片段授予回放 URI。支持正向 `Range: clock`、Scale、暂停和同窗口内重新定位，改变终点需重新建立会话。不提供反向、Rate-Control no 或完整 ONVIF 回放 RTP 扩展。成功返回地址不能证明播放。

外部输入仅允许显式登记的无凭据 IPv4 RTSP URI，端口至少 1024。默认仅 127.0.0.1。部署方可在固定私网 IP 引用上显式设置 `source.<ref>.allowPrivate=true`，只对该引用及其子轨道生效。采用单轨 TCP 交织，捕获 H.264 或 HEVC 单 NAL、聚合包和分片，禁止重定向及跨主机轨道。只将视频字节经管道交给 FFmpeg。直播与写录由 LiveInput 按授权 URI 和编码共享持续连接及解码器，最多两种输入并行。每个读者独立持有最多八帧，队列满时丢弃旧帧。最后一个读者释放输入，连接中断时终止读者，后续新会话从原授权地址重试。JPEG 单次采样仍使用短连接。手工登记的其他 RTSP 服务器不计入设备内置读者统计。

## 设计依据

当前 OnvifEngine 只登记两个 URI，没有 RTSP Server。提案区分共享直播中继和有状态历史会话。平台若校验 URI 与 XAddr 同 host，应通过设备地址的受控 RTSP 入口发布，不能直接把另一主机地址交给客户端。

```mermaid
sequenceDiagram
 participant D as 模拟器
 participant S as RTSP 入口
 participant V as 平台或独立客户端
 D->>S: 发布带版本的主辅源
 S-->>D: 可探测的流路径
 V->>D: GetStreamUri 或 GetReplayUri
 D-->>V: 授权 URI
 V->>S: DESCRIBE 和各轨 SETUP
 S-->>V: SDP 与 Session
 V->>S: PLAY 及可选 Range
 S-->>V: RTP 音视频
 V->>S: TEARDOWN
 S-->>D: 读者数变化
```

- 发布路径建议按 namespace、设备、通道、role、版本隔离。一个发布者可以供多个读者，读者 Session、传输、暂停及游标分别计。客户端直接拉流即可验设备出口。平台选 ZLM 拉流代理时，ZLM 是源的客户端，代理输出属于外部验证。结束平台读者不应误关其他读者或长期预置源。
- 基准采用 RTSP/1.0，逐请求核 CSeq、Session、Transport 和实际 track URL。分别验证 RTP/UDP 和 TCP interleaved。`PLAY` 失败关闭已 SETUP 资源，掉线由会话截止回收。RTSP/2.0 需单独兼容，不混合两版命令。[RFC 2326](https://www.rfc-editor.org/rfc/rfc2326.html) · [RFC 7826](https://www.rfc-editor.org/rfc/rfc7826.html)
- 历史需要真正能读时间线的出口。R17 线测在 PLAY 使用 `Require: onvif-replay` 与 `Range: clock=20261201T000100Z-20261201T000300Z`，核对响应区间、Scale、实际帧。Rate-Control 按支持协商，传输加速与内容倍速分别测。平台若只传 URI，另列整段回放，不计区间定位。[ONVIF Streaming 第 6 章](https://www.onvif.org/specs/stream/ONVIF-Streaming-Spec.pdf)
- ES 经 RTP 时按其负载格式处理参数集、聚合和分片，不能拿 PS 分片器直接发送。[H.264 RTP](https://www.rfc-editor.org/rfc/rfc6184.html) · [HEVC RTP](https://www.rfc-editor.org/rfc/rfc7798.html)

可复用受控 RTSP 发布进程。隔离的 ZLM 或实验 MediaMTX 可作互验选项，设备不依赖指定平台的管理接口。具体版本必须独立验证按 UTC 定位、EOF、并发不同速率及退出，未验证时只开放直播。
