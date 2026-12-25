# DS2 `/sim/v2` 真实协议与媒体栈适配器（`v2.adapter`）架构设计

**状态**：已核实代码基线并进入实施  
**代码基线**：`lunasaw/device-simulator` `master` `d07c16f7591f8694828d03ba3721041bbb9f2482`  
**分支**：`feat/ds2-real-protocol-adapters`  
**契约基线**：`DS2 2.0.0-rc.3`（`docs/contracts/product-v1/` 138 ops / 55/55 SHA-256 零修改）  
**锁定 SDK**：`Sip-Proxy 1.8.12`（`gb28181-common`/`client`/`server`/`sip-common`）、`Onvif-Proxy 0.1.4`（`onvif-server`/`onvif-client`）

---

## 1. Check 关键点（阶段一核查结论）

### 1.1 目标
在严格保持 `DS2 2.0.0-rc.3` 冻结契约、`/sim/v1`、204 条旧基线和默认隔离 Mock 网关兼容的前提下，为 `V2Application` 的 4 个 `v2.adapter` SPI 实装基于 `127.0.0.1` 回环的真实协议与合成媒体适配器，完成「模拟设备 ↔ 本地测试端」真实协议自闭环：

1. `DeviceProtocolGateway`：真实多上级 GB28181（注册/401 Digest/心跳/目录授权过滤/PTZ/报警/注销与 `MANUAL_OFF` 抑制重连）+ 真实 ONVIF 设备服务（`OnvifServer`/`OnvifServerGroup` + 共享 PTZ/事件/媒体 Provider）+ NVR `ONVIF_RTSP` 7 阶段真实拉流探针 + 配置最小影响热更新与失败回退。
2. `PeerProtocolGateway`：可多实例并行的本地 `GB_UPPER`（Digest 鉴权 + 独立会话表 + 主动查询/云台/点播/停播）、`GB_LOWER`（国标级联下级多上级注册与按绑定共享过滤）和 `ONVIF_CLIENT`（获准单播 WS-Discovery 发现 + 真实 `OnvifClient` SOAP 查询/云台 + RTSP 拉流）。
3. `MediaSessionGateway`：真实 `127.0.0.1` PS/RTP UDP 与 RTSP/RTP TCP/UDP 收发及独立接收解复用/帧解析，严格按实测计数驱动 5 阶段状态机（`SIGNAL → SEND → FIRST_PACKET → DECODE → PRESENT`）：本地 0 包判 `TIMEOUT` 且 `DECODE=NOT_STARTED`；外部不可观测标 `UNCONFIRMED` 且省略 `receiver` 计数（绝不补零）；`SIGNAL_ONLY` 不分配媒体资源。
4. `PreviewStreamGateway`：同源分片 fMP4/WAV/JPEG 预览流，支持 FFmpeg 加速与无 FFmpeg 环境纯 Java 合成 fMP4/WAV/JPEG 回退；严格区分 `LOCAL`（设备源画面，不发协议邀请）与 `RECEIVER`（指定 `sessionId` 实收已解码帧，无帧严禁回退本地图），落实 `viewId` 归属与 30s 租约释放。
5. 运行入口装配：保留默认隔离 Mock 网关供既有单测零改动稳定运行；`SimulatorCli.serve`（`run` / `run --web`）默认启用真实回环适配器并支持 `v2.adapters=mock|loopback` 配置/开关；正常关停与 JVM 关闭钩子释放全部本地端口、套接字与线程。

### 1.2 非目标与严守红线
- 不升级 `Sip-Proxy 1.8.12` / `Onvif-Proxy 0.1.4`，不在仓内复制上游协议栈；SDK 未提供/未验证项在 `/sim/v2/capabilities` 和兼容性任务中诚实标注 `CONDITIONAL` / `UNVERIFIED` / `UNSUPPORTED`。
- 不依赖真实外部摄像机、Voglander 平台、数据库、Redis 或外网；默认严格限制在 `127.0.0.1` 回环（外网或未授权私网目标一律拒绝）。
- 禁止修改 `docs/contracts/product-v1/` 冻结契约及 `SHA256SUMS`。
- 禁止泄露凭据、弱化 `LogRingBuffer` 脱敏规则或破坏 `/sim/v1` 与 204 条旧契约。

### 1.3 已核实的代码位置与关键约束
| 模块 | 核实文件 | 关键发现与约束 |
|---|---|---|
| SPI 接口 | `v2/adapter/{DeviceProtocolGateway,PeerProtocolGateway,MediaSessionGateway,PreviewStreamGateway}.java` | `MediaSessionGateway` 为 `@FunctionalInterface`，既有测试使用 Lambda 实现，扩展必须仅通过 `default` 方法保持源码与二进制 100% 兼容。 |
| 控制面装配 | `v2/V2Application.java`、`web/SimulatorCli.java` | `V2Application` 6 参构造被多处既有单测调用，必须默认保持隔离 Mock 网关；`SimulatorCli.serve` 未在 shutdown hook 中调用 `v2.close()`，需补齐以确保异常停机释放资源。 |
| 设备与物理态 | `v2/domain/{DeviceService,PhysicalStateService}.java` | `applyActiveConfigOrRollback` 在应用失败时恢复 `previousActive` 并递增 `revision`；需支持协议移除时的停止清理及物理态变更（PTZ/报警/故障）同步至协议栈。 |
| 测试端与实验室 | `v2/peer/PeerService.java`、`v2/lab/{LabService,PreviewService}.java` | `LabService.query`/`remotePtz`/`play`/`stopSession` 目前未全部下沉至网关；需在保留 Mock 默认行为的同时将真实查询、远控 PTZ、点播与停播桥接至 `PeerProtocolGateway` / `MediaSessionGateway`。 |
| 既有 GB/Peer 底座 | `gb/{GbEngine,GbService,GbDialogs,GbOffer,GbPtz,GbXml}.java`、`peer/{SipLabPeer,LabSessions}.java` | `SipLabPeer` 使用 `CustomerSipListener.getInstance()` 单例和 `SipLayer` 单监听映射，不能在同一 JVM 多实例并行；多实例 `GB_UPPER` 必须按实例持有独立 `DatagramSocket` 并复用 `Sip-Proxy` 的 `SipRequestBuilderFactory`/`SipRequestUtils`/`SipDigestUtils`/`DigestServerAuthenticationHelper` 及 `LabSessions` 会话模型。 |
| 既有 ONVIF 底座 | `onvif/{OnvifEngine,OnvifBinding,ExtendedStartup,SharedControls,SharedCamera}.java` | `Onvif-Proxy 0.1.4` 原生支持多实例 `OnvifServer`、`OnvifServerGroup`、`Discovery.unicast`、`OnvifClient`、`PtzPort`、`EventSource`、`MediaProvider`、`DeviceManagement`，可直接桥接 V2 共享物理态。 |
| 既有媒体底座 | `media/{DeviceMedia,RtspServer,RtspPull,Packets,Video}.java`、`gb/media/LocalPsFixtureProvider.java` | `Video.java` 与 `LocalPsFixtureProvider` 依赖宿主机 `ffmpeg`；CI/最小化 Linux 环境可能未安装 `ffmpeg`。适配器需在有 `ffmpeg` 时启用动态编码/封装，在无 `ffmpeg` 时使用纯 Java RFC 合规 H.264 Annex-B + MPEG-2 PS + RTP + RTSP/1.0 + fMP4/WAV/JPEG 引擎，保证 100% 离线确定性收发与解码校验。 |

### 1.4 兼容风险与缓解
1. **端口冲突风险**：既有单测与并发运行可能不指定 `sipPort`/`onvifPort`，若硬编码 5060/8080 会冲突。缓解：未显式指定端口时在 `127.0.0.1` 绑定端口 `0`（由 OS 分配空闲端口）并在运行时登记实际监听地址；显式指定端口被占用时立即抛出异常触发 `DeviceService` 配置回滚。
2. **单测行为漂移风险**：既有 13 个 V2 测试类依赖默认隔离 Mock 网关的无套接字确定性响应。缓解：`V2Application` 默认（未配置 `v2.adapters=loopback`）仍注入 `defaultLocalGateway()`/`defaultSyntheticGateway()`；仅在 `SimulatorCli.serve`、显式 `v2.adapters=loopback` 或 `V2Application.createWithLoopbackAdapters(...)` 时启用真实回环适配器。
3. **线程与句柄泄漏风险**：多设备/多上级/多会话并行时，若 `close()` 未等待工作线程和套接字关闭会造成端口残留。缓解：所有执行器使用命名 daemon 线程并由 `V2AdapterBundle.close()` 统一关闭，所有 `DatagramSocket`/`ServerSocket`/`OnvifServer` 在 `stop*` 与 `close()` 时幂等关闭并经单元测试验证实际关闭计数归零。

---

## 2. 总体架构与包模块设计

### 2.1 适配器拓扑

```mermaid
flowchart TD
    V2["V2Application (M1-M7 控制面)"] --> BUNDLE["V2AdapterBundle (mock | loopback)"]
    BUNDLE --> REG["LoopbackProtocolRegistry (127.0.0.1 端点/凭据/故障/解码缓存注册表)"]

    V2 --> DEVGW["LoopbackDeviceProtocolGateway"]
    V2 --> PEERGW["LoopbackPeerProtocolGateway"]
    V2 --> MEDIAGW["LoopbackMediaSessionGateway"]
    V2 --> PREVGW["LoopbackPreviewStreamGateway"]

    DEVGW --> GBDEV["GbDeviceRuntime (每设备独立 UDP + 多上级 GbUpperBindingSession)"]
    DEVGW --> ONVIFDEV["OnvifDeviceRuntime (OnvifServer / OnvifServerGroup + PtzPort/EventSource/MediaProvider)"]
    DEVGW --> RTSP["LoopbackRtspServer (127.0.0.1 RTSP/1.0 TCP/UDP 推流)"]

    PEERGW --> GBUP["LocalGbUpperRuntime (每实例独立 UDP + Digest 401/200 + 主动 Query/PTZ/INVITE/BYE)"]
    PEERGW --> GBLO["LocalGbLowerRuntime (级联下级: 多上级注册 + sharedSources 目录/点播转发)"]
    PEERGW --> ONVIFCLI["LocalOnvifClientRuntime (Discovery.unicast + OnvifClient SOAP + PTZ)"]

    MEDIAGW --> CODEC["SyntheticMediaCodec (H.264 Annex-B / MPEG-2 PS / RTP / PCMA / fMP4 / WAV / JPEG)"]
    MEDIAGW --> RX["LoopbackRtpReceiver (独立 UDP/RTSP 收包 + PS/H.264/PCMA 真实解复用与帧校验)"]
    PREVGW --> CODEC
    PREVGW --> RX
```

### 2.2 新增与修改类清单

| 类名 | 职责 |
|---|---|
| `v2.adapter.V2AdapterBundle` | 统一持有 4 个 SPI 网关实例及其生命周期 `close()`，提供 `mock()` 与 `loopback(DeploymentPolicy, LogRingBuffer)` 工厂方法。 |
| `v2.adapter.LoopbackProtocolRegistry` | 进程内受控注册表：记录活动本地设备 GB/ONVIF/RTSP 实际绑定端点、活动本地 Peer 端点与口令、设备物理态回调桥 `DeviceStateBridge`、活动故障标记（`STREAM_LOSS`/`NETWORK_LOSS`/`POWER_LOSS`）与按 `sessionId` 索引的接收端实收解码帧缓存。 |
| `v2.adapter.SyntheticMediaCodec` | 媒体编解码与封装工具：探测 `ffmpeg` 可用性；提供 RFC 合规 H.264 Annex-B（SPS/PPS/SEI/IDR）、MPEG-2 PS（Pack/SystemHeader/PSM+CRC32/PES）、RFC 3550 RTP 组包与拆包、H.264 Annex-B 帧校验解析、G.711 A-law（PCMA）编解码、标准 ISO BMFF 分片 fMP4（`ftyp+moov+moof+mdat`）、16-bit 8kHz PCM WAV 及 `BufferedImage` JPEG 快照生成。 |
| `v2.adapter.LoopbackRtspServer` | 面向 V2 设备的轻量 `127.0.0.1` RTSP/1.0 服务器（兼容 `media/RtspServer` 协议语义，支持 `OPTIONS`/`DESCRIBE`/`SETUP` TCP interleaved 与 UDP/`PLAY`/`PAUSE`/`TEARDOWN`），按需拉起真实 H.264 RTP 帧发送，并与 `OnvifServer` `MediaProvider.stream()` 无缝集成。 |
| `v2.adapter.LoopbackDeviceProtocolGateway` | 实现 `DeviceProtocolGateway`：多上级 GB28181（`Sip-Proxy 1.8.12` 组包/解析/Digest/PTZ 解码 + 心跳定时 + `MANUAL_OFF` 抑制 + 授权目录过滤 + INVITE/200/ACK/BYE 真实媒体发送）与 ONVIF 服务（`Onvif-Proxy 0.1.4` `OnvifServer`/`OnvifServerGroup` + `PtzPort`/`EventSource`/`MediaProvider`/`DeviceManagement`）+ 最小影响热更新与回滚 + NVR `ONVIF_RTSP` 7 阶段真实拉流探针。 |
| `v2.adapter.LoopbackPeerProtocolGateway` | 实现 `PeerProtocolGateway`：多实例 `LocalGbUpperRuntime`（Digest 鉴权、独立会话与心跳表、主动 SIP Query/PTZ/INVITE/BYE/SUBSCRIBE）、`LocalGbLowerRuntime`（级联多上级注册与按绑定目录/媒体转发）、`LocalOnvifClientRuntime`（获准单播 `Discovery`、SOAP Device/Media/PTZ 查询与控制）。 |
| `v2.adapter.LoopbackMediaSessionGateway` | 实现 `MediaSessionGateway`：编排真实 GB28181（SIP INVITE/200/ACK + 127.0.0.1 PS/RTP UDP 发送 + 独立 UDP 接收解复用）与 ONVIF（GetStreamUri + RTSP DESCRIBE/SETUP/PLAY + TCP/UDP RTP 接收解复用）；严格按实测计数生成 5 阶段观测，支持 `SIGNAL_ONLY`、外部 `UNCONFIRMED`、断流 `TIMEOUT` 与 `stopSession` 真实 `BYE`/`TEARDOWN` 释放。 |
| `v2.adapter.LoopbackPreviewStreamGateway` | 实现 `PreviewStreamGateway`：严格隔离 `LOCAL`（设备本地动态源/FFmpeg 或纯 Java fMP4/JPEG）、`RECEIVER`（仅读 `sessionId` 实收已解码帧，无帧拒绝回退）、`AUDIO`（双向真实 PCMA→PCM WAV 或本地测试音）；支持 `onLeaseReleased` 资源回收。 |

---

## 3. 核心交互与状态机细化

### 3.1 GB28181 多上级注册、`MANUAL_OFF` 与配置最小影响
- 每个运行中的 GB 设备拥有唯一 `DatagramSocket`（绑定 `bindIp:sipPort` 或 `127.0.0.1:0`），维护 `Map<bindingId, GbUpperBindingSession>`。
- **注册流**：发送 `REGISTER` → 收到 `401 Unauthorized`（提取 `WWW-Authenticate` `realm`/`nonce`/`algorithm`/`qop`）→ 使用 `SipDigestUtils` 计算 Digest 摘要重发带 `Authorization` 的 `REGISTER` → 收到 `200 OK` 后置 `REGISTERED` 并启动定时 `Keepalive` 任务。凭据错误收 `403` 置 `REJECTED` 且不重试；无应答超时置 `RECONNECTING` 并返回 `issue`。
- **`MANUAL_OFF` 抑制**：`unregisterBinding` 立即置 `manualOff = true`、取消心跳和重连定时器、发送 `REGISTER (Expires: 0)`；当前 `generation` 内任何配置更新或后台维护均跳过该 `bindingId`，直至显式再次调用 `registerBinding`。
- **最小影响配置更新**：
  - 对比 `previousActive` 与 `nextActive`：仅当 `network`（`bindIp`/`sipPort`/`onvifPort`/`mode`/`listenerId`）或 `identity` 变更时重建监听套接字；若新端口绑定失败，保持原监听不中断并抛异常由 `DeviceService` 原子回滚。
  - 若仅 `uppers` 列表变更：注销被移除的上级，保持未变更上级在线，仅重连参数变化的上级（且跳过 `MANUAL_OFF`）。
  - 若仅 `name`/`channels`/`alarmRules`/`clock` 变更：热更新内存快照与 ONVIF scopes，零协议中断。

### 3.2 5 阶段媒体会话诚实状态机
| 场景 | `SIGNAL` | `SEND` | `FIRST_PACKET` | `DECODE` | `PRESENT` | `receiverObservation` | `receiver` 字段 |
|---|---|---|---|---|---|---|---|
| `SIGNAL_ONLY` | `SUCCEEDED` | `SKIPPED` | `SKIPPED` | `SKIPPED` | `SKIPPED` | `NOT_APPLICABLE` | 省略（不分配媒体端口） |
| 本地正常直播/回放/对讲 | `SUCCEEDED` | `SUCCEEDED`（实发包>0） | `SUCCEEDED`（实收匹配 SSRC/PT 包>0） | `SUCCEEDED`（实际解出完整 SPS+PPS+IDR 或 PCMA 帧>0） | `UNCONFIRMED` | `OBSERVED` | 真实收包/字节/解码帧 |
| 本地断流/无首包超时 | `SUCCEEDED` | `SUCCEEDED` 或 `FAILED` | `TIMEOUT`（含 `windowMs` 与 `issue`） | `NOT_STARTED` | `NOT_STARTED` | `OBSERVED` | `packets=0, decodedFrames=0` |
| 外部不可观测对端 | `SUCCEEDED` | `SUCCEEDED` | `UNCONFIRMED` | `UNCONFIRMED` | `UNCONFIRMED` | `UNAVAILABLE` | **完全省略（严禁补 0）** |
| 信令被拒（403/404/488/不可达） | `FAILED` | `NOT_STARTED` | `NOT_STARTED` | `NOT_STARTED` | `NOT_STARTED` | `OBSERVED`/`UNAVAILABLE` | 省略 |

### 3.3 运行入口开关与清理保证
- **`V2Application` 构造策略**：
  - `new V2Application(stateDir, runId, token, pageToken, web, config)`：读取 `config.getProperty("v2.adapters", "mock")`；默认 `"mock"` 保持全部既有单元测试隔离无套接字；传入 `"loopback"`（或 `"real"`）时自动装配 `V2AdapterBundle.loopback(...)`。
  - 新增静态工厂 `V2Application.withLoopbackAdapters(stateDir, runId, token, pageToken, web, config)` 供真实回环集成测试和生产入口清晰调用。
- **`SimulatorCli.serve`（`run` / `run --web`）**：
  - 支持配置项 `v2.adapters`（默认 `loopback`，可显式设为 `mock`）以及 CLI 选项 `--v2-adapters <loopback|mock>`（兼容旧选项，不破坏 `CoreWeb` 校验）。
  - JVM `shutdownHook` 与 `try-with-resources` 均调用 `v2.close()`。
- **`V2Application.close()` 释放顺序**：
  1. 停止所有场景的活跃媒体会话（发送 `BYE`/`TEARDOWN` 并关闭 RTP/RTSP 套接字）；
  2. 停止所有设备的 GB/ONVIF 协议监听（发送 `Expires: 0` 注销并关闭 UDP/HTTP/RTSP 监听）；
  3. 停止所有本地 Peer（关闭 `GB_UPPER`/`GB_LOWER` UDP 套接字与执行器）；
  4. 调用 4 个网关的 `close()` 并清空 `ResourceRegistry`；
  5. 关闭 `OperationEngine` 线程池。

---

## 4. SDK 能力边界与诚实声明（锁定版本）

| 协议 / 档位 | 锁定 SDK | 本阶段回环适配器实装范围 | 诚实分级与限制 |
|---|---|---|---|
| GB/T 28181—2016 / 2022 | `Sip-Proxy 1.8.12` | REGISTER + 401 Digest (MD5/SM3)、Keepalive、Catalog（含按上级授权与别名）、DeviceInfo/DeviceStatus/RecordInfo、PTZ（A.3 16 进制解码）、Notify/Alarm、INVITE/200/ACK/BYE/INFO（MANSRTSP）、PS/RTP UDP & PCMA 语音 | `CONDITIONAL`（回环自测范围；实机/外部平台兼容需独立联调取证） |
| GB/T 28181—2011 | `Sip-Proxy 1.8.12` | 保持未独立验证 | `UNVERIFIED` |
| ONVIF Profile S / G | `Onvif-Proxy 0.1.4` | 单播 WS-Discovery、GetDeviceInformation、GetServices、GetProfiles、GetStreamUri、PTZ（GetStatus/ContinuousMove/AbsoluteMove/Stop/Preset）、PullPoint 事件、RTSP H.264 实时与模拟回放 | `CONDITIONAL`（回环自测范围） |
| ONVIF Profile T / M | `Onvif-Proxy 0.1.4` | Media2/H.265 扩展与 Profile M 元数据流不在 `0.1.4` 提供范围内 | `UNSUPPORTED` / `UNVERIFIED`（兼容性任务标 `SKIPPED`） |
