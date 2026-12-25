# DS2 `/sim/v2` 真实协议与媒体栈适配器分里程碑实施计划

**对应设计**：[2026-12-25-ds2-real-protocol-adapters-design.md](../specs/2026-12-25-ds2-real-protocol-adapters-design.md)  
**基线提交**：`d07c16f7591f8694828d03ba3721041bbb9f2482`  
**开发分支**：`feat/ds2-real-protocol-adapters`

---

## 里程碑总览

| 里程碑 | 目标与产出 | 验证方式 |
|---|---|---|
| **M1** | 兼容扩展 4 个 `v2.adapter` SPI + 构建 `LoopbackProtocolRegistry`、`SyntheticMediaCodec`、`LoopbackRtspServer`、`V2AdapterBundle` | `mvn test` 既有全量测试 0 退化 + 编解码/RTSP 隔离单测 |
| **M2** | 实现 `LoopbackDeviceProtocolGateway`（多上级 GB28181 + ONVIF 服务 + NVR `ONVIF_RTSP` 7 阶段真实探针 + 最小影响热更新与失败回退） | 隔离单测 + 回环设备注册/注销/回滚/ONVIF 服务验证 |
| **M3** | 实现 `LoopbackPeerProtocolGateway`（多实例 `GB_UPPER`、`GB_LOWER` 级联下级、`ONVIF_CLIENT` 发现与 SOAP/PTZ 客户端） | 回环多上级/级联下级/ONVIF 发现与控制闭环测试 |
| **M4** | 实现 `LoopbackMediaSessionGateway` 与 `LoopbackPreviewStreamGateway`（真实 PS/RTP 与 RTSP 收发/解复用、5 阶段状态机、独占预览 `LOCAL` vs `RECEIVER` vs `AUDIO`） | 回环直播/停播/断流超时/外部不可观测/`SIGNAL_ONLY`/预览隔离测试 |
| **M5** | 装配 `V2Application`、业务服务钩子（`DeviceService`/`PhysicalStateService`/`PeerService`/`LabService`/`PreviewService`/`RuntimeCenterService`）与 `SimulatorCli.serve` 真实适配器默认模式及关停资源回收 | HTTP 全链路闭环 + 关停与异常重启端口/线程释放验证 |
| **M6** | 完整验收回归、留证报告与 PR 发起合并 | `mvn verify` + `mock-contracts.sh` (204/204×2) + `pnpm web test/build` + `sha256sum -c` (55/55) |

---

## 详细任务拆分

### M1：SPI 兼容扩展与媒体/注册表基础
1. 在 `DeviceProtocolGateway`、`PeerProtocolGateway`、`MediaSessionGateway`（保持 `@FunctionalInterface`）、`PreviewStreamGateway` 增补 `default` 方法（心跳暂停、物理态变更/报警投递、真实 Query/PTZ/DeviceControl、`SessionContext`、`stopSession`、`controlSession`、`onLeaseReleased`、`close`）。
2. 实现 `LoopbackProtocolRegistry`：线程安全记录本实例真实 GB/ONVIF/RTSP/Peer 端点、凭据解析（仅通过部署策略或本地回环随机/默认口令，不打印明文）、故障状态及接收端解码帧缓存。
3. 实现 `SyntheticMediaCodec`：
   - 探测宿主机 `ffmpeg`；
   - 纯 Java RFC 合规 H.264 Baseline Annex-B（SPS/PPS/动态 SEI/IDR）生成与解析验证；
   - MPEG-2 PS 封装（`00 00 01 BA/BB/BC+CRC32/E0`）与独立 PS→PES→H.264 解复用校验器；
   - G.711 A-law（PCMA）8kHz 音频帧与 16-bit PCM WAV 生成；
   - 分片 fMP4（`ftyp+moov+moof+mdat`，含 `avcC` 有效配置，有 FFmpeg 时可调用 FFmpeg remux，无 FFmpeg 时使用纯 Java 合法 fMP4 封装）与 `BufferedImage` JPEG 快照。
4. 实现 `LoopbackRtspServer`：在 `127.0.0.1:0` 监听 RTSP/1.0，支持 `OPTIONS`/`DESCRIBE`/`SETUP`（TCP interleaved 0-1 & UDP）/`PLAY`/`PAUSE`/`TEARDOWN` 与真实 H.264 RTP 发包，关闭时释放全部连接与监听端口。

### M2：`LoopbackDeviceProtocolGateway`
1. **GB28181 设备运行时 (`GbDeviceRuntime`)**：
   - 使用 `Sip-Proxy 1.8.12`（`SipRequestBuilderFactory`/`SipRequestUtils`/`SipDigestUtils`/`PTZInstructionFormat`/`Gb28181SdpParser`）实现单设备多上级独立 `GbUpperBindingSession`；
   - 支持初始 `REGISTER` → `401` Digest 质询重发 → `200 OK`、定时 `Keepalive` 与 RTT 统计、`Expires: 0` 注销与 `MANUAL_OFF` 抑制自动重连；
   - 响应入站 `MESSAGE` `Query`（`Catalog` 严格按该上级 `grants` 过滤与别名编码、`DeviceInfo`/`DeviceStatus`/`RecordInfo`/`PTZPosition`/`PresetQuery`）、`Control`（`PTZCmd` 写入共享物理态、`TeleBoot`）、`INVITE`/`ACK`/`BYE`/`CANCEL`/`INFO`（校验授权、ACK 后开流、BYE 立即停流释放端口）；
   - 实现 `deliverAlarm` 真实发送 `MESSAGE` `Notify/Alarm` 并按 SIP 应答写 `CONFIRMED`/`FAILED`。
2. **ONVIF 设备运行时 (`OnvifDeviceRuntime`)**：
   - 复用 `Onvif-Proxy 0.1.4` `OnvifServer` / `OnvifServerGroup`（支持 `SHARED_LISTENER` 引用计数复用与末设备关闭）；
   - 实现 `PtzPort`、`EventSource`、`MediaProvider`（绑定 `LoopbackRtspServer` URI 与快照）、`DeviceManagement`，全部读写共享 `DeviceStateBridge`；
   - 配置热更新按字段差异最小影响生效，端口/网络变更失败时保留旧监听并抛错由 `DeviceService` 回滚。
3. **NVR `ONVIF_RTSP` 7 阶段真实拉流探针**：
   - 真实执行 `DISCOVERY`（`Discovery.unicast`）→ `AUTH`（`OnvifClient.deviceInformation`）→ `PROFILE`（`OnvifClient.profiles`）→ `STREAM_URI`（`OnvifClient.streamUri`）→ `SETUP`（RTSP `DESCRIBE`/`SETUP`/`PLAY`）→ `FIRST_PACKET`（实收 RTP 包）→ `DECODE`（H.264 NAL/IDR 解析）；任一阶段失败即截断并将后续标为 `NOT_STARTED`，绝不回退 `DIRECT`/`BUILTIN`。

### M3：`LoopbackPeerProtocolGateway`
1. **`LocalGbUpperRuntime`**：每实例独立 `127.0.0.1` UDP 套接字 + `LabSessions` 语义会话表 + `DigestServerAuthenticationHelper` 真实 401/200 鉴权；支持向已注册设备/下级主动发 `Query`、`PTZ`、`INVITE`/`ACK`/`BYE` 并接收 `Notify/Alarm` 与 `Response`。
2. **`LocalGbLowerRuntime`**：级联下级，支持向多个 `GB_UPPER` 独立注册/注销（含 `MANUAL_OFF`），按 `sharedSources` 映射目录并向对应源设备通道转发点播与 PTZ。
3. **`LocalOnvifClientRuntime`**：基于 `Discovery.unicast`（严守回环与 `DeploymentPolicy` 白名单）和 `OnvifClient` 实现真实设备发现、信息/能力/Profile/StreamUri 查询与 PTZ SOAP 控制。

### M4：`LoopbackMediaSessionGateway` 与 `LoopbackPreviewStreamGateway`
1. **`LoopbackMediaSessionGateway`**：
   - `SIGNAL_ONLY`：零媒体套接字分配，媒体阶段全标 `SKIPPED`；
   - GB28181 `LIVE`/`REPLAY`/`BROADCAST`/`TALK`：通过本地 `GB_UPPER` 发起真实 SIP `INVITE`/`200`/`ACK`，在本地独立 UDP 套接字实收 PS/RTP 或 PCMA/RTP 包，实测 `sender`/`receiver` 计数与解复用帧数；
   - ONVIF `LIVE`/`REPLAY`：通过 `LocalOnvifClientRuntime` 获取真实 `streamUri`，建立真实 RTSP TCP/UDP 会话收包并解出 H.264 帧；
   - 严格区分：本地 0 包 → `INTERRUPTED` + `FIRST_PACKET=TIMEOUT` + `DECODE=NOT_STARTED`；外部不可观测 → `FIRST_PACKET/DECODE/PRESENT=UNCONFIRMED` + `receiverObservation=UNAVAILABLE` + 省略 `receiver`；`stopSession` 发真实 `BYE`/`TEARDOWN` 并释放所有本地端口与线程。
2. **`LoopbackPreviewStreamGateway`**：
   - `LOCAL` 读取设备本地动态画面（fMP4/JPEG），不发起协议邀请；
   - `RECEIVER` 仅从 `sessionId` 的实收解码帧缓存输出 fMP4，无解码帧严格拒绝（绝不回退 `LOCAL`）；
   - `AUDIO` 按 `FORWARD`/`REVERSE` 输出真实解码 WAV 或本地合成 WAV；
   - 配合 `PreviewService` 严格落实 `viewId` 归属与 30s TTL 释放。

### M5：控制面装配与关停释放
1. 在 `V2Application`、`DeviceService`、`PhysicalStateService`、`PeerService`、`LabService`、`PreviewService`、`RuntimeCenterService` 接通新增 `default` 钩子与 `V2AdapterBundle.close()`。
2. 在 `SimulatorCli.serve` 默认启用 `loopback` 真实适配器（支持 `v2.adapters=mock|loopback` 配置项与 `--v2-adapters` 开关），并将 `v2.close()` 接入 `shutdownHook`。
3. 在 `CapabilityCatalog` 与 `RuntimeCenterService` 诚实呈现适配器模式与 SDK 支持级别。

### M6：测试补齐、全量验证与 PR 交付
1. 隔离单测（`SyntheticMediaCodecTest`、`V2AdapterIsolationTest`）：无外网/无 FFmpeg 依赖下覆盖编解码、PS/H.264 解复用、fMP4/WAV/JPEG 封装、5 阶段状态机边界与故障注入。
2. `127.0.0.1` 回环真实协议自闭环测试（`V2LoopbackProtocolClosedLoopTest`）：
   - GB28181：多上级注册/401 Digest/Keepalive/授权目录过滤/未授权拒绝/云台控制读回/报警投递确认/`MANUAL_OFF` 抑制重连/真实 PS-RTP 直播与停播/断流超时 (`FIRST_PACKET=TIMEOUT`, `DECODE=NOT_STARTED`)/外部不可观测 (`UNCONFIRMED` 且无 `receiver`)/`SIGNAL_ONLY` 零媒体资源/级联 `GB_LOWER`；
   - ONVIF：单播 WS-Discovery 发现/DeviceInfo/Profiles/StreamUri/SOAP PTZ 共享状态读回/真实 RTSP 拉流解码/NVR `ONVIF_RTSP` 7 阶段成功与源离线失败截断；
   - 独占预览与生命周期：`LOCAL` vs `RECEIVER`（未解码拒绝回退、解码后输出实收帧）vs `AUDIO`、`viewId` 越权拒绝、30s TTL 过期释放、配置失败回退与最小影响、关停/重启后全部本地端口与工作线程归零。
3. 运行全部 4 项验收命令并留证，确认 `docs/contracts/product-v1/` 零变更，推送分支并发起 PR 自动合并。
