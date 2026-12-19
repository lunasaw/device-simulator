# Onvif-Proxy 的版本证据和扩展边界

> 本文保留历史版本的接口与差异记录。当前 SDK、构建和运行开关见[发布版说明](extended-build.md)。

按[四阶段计划](implementation-phases.md)依次推进身份和服务、媒体与回放、控制与事件、规模验证。依赖清单见 [模拟器 POM](../../pom.xml)，线级行为见 [ONVIF 专项](../protocols/onvif/README.md)。以下建议未批准。所有外部仓库仅作源码比对。

## 版本来源

| 对象 | 证据与实现 | 如何使用 |
| --- | --- | --- |
| `io.github.lunasaw:onvif-client` 和 `onvif-server` | [客户端中央仓元数据](https://repo.maven.apache.org/maven2/io/github/lunasaw/onvif-client/maven-metadata.xml) 与 [服务端中央仓元数据](https://repo.maven.apache.org/maven2/io/github/lunasaw/onvif-server/maven-metadata.xml) 调查时均列出 0.1.0、0.1.2、0.1.3 | 当前模拟器和 Voglander 工作树的 `voglander-web/pom.xml` 都用 0.1.2。仓库根 POM 的开发占位版本不作为发布依据 |
| [v0.1.2](https://github.com/lunasaw/Onvif-Proxy/tree/30d10fd30fdb8b3d0b3cb0577e1dececbb6dd2ec) | `30d10fd30fdb8b3d0b3cb0577e1dececbb6dd2ec`。`onvif-client` 下 Discovery、OnvifClient、PtzClient、EventClient、RecordingClient。`onvif-server` 下 OnvifServer、OnvifWire、OnvifPtz、OnvifEvents、OnvifReplay、OnvifRecordingSearch、OnvifRecordingJob | 默认入口 `web.Main` 同时读取 `DS_ONVIF_RTSP_MAIN` 和 `DS_ONVIF_RTSP_SUB` 才构造引擎。现有两个 Compose 均未传入这对变量。手动指定源之前不应期待控制台能创建 ONVIF 相机 |
| [master 与 v0.1.3](https://github.com/lunasaw/Onvif-Proxy/tree/60ed21cdf3449266626c40930aebf33888da3172) | `60ed21cdf3449266626c40930aebf33888da3172`。与上个 tag 的 Git 文件树差异仅新增客户端 `DeviceReplaySession.java`，支持单读者串行 RTSP/TCP、已授权区间内 PLAY 及取包 | 可单独用作回放验证客户端，调用者提供连接、已核准 URI 和授权逻辑。没有新增设备回放服务，也没有自动集成到 Voglander |
| [PR4 固定源码](https://github.com/lunasaw/Onvif-Proxy/tree/b204db920407cbc37d19b6e90b53a1bb442e4821) | `b204db920407cbc37d19b6e90b53a1bb442e4821` 非 master 祖先。另带 `OnvifServer.Identity`、`OnvifServerGroup`。模拟器 [配对说明](../onvif-paired-pr4.md) 使用私有构建号 `0.1.2-pr4-b204db9` | 需显式 profile 和 PairedMain。共享 HTTP 路由 `/cameras/{uuid}/onvif/…`，按设备分配 UDP Channel，共用 Selector。Group 限回环、无组播和受管归档。库入参最大 1024，模拟器配对引擎仍限定 32，均非容量成绩 |

## 当前调用链和证据标记

1. `OnvifClient.call` 负责 SOAP 传输，`Xml` 读取 XML。SDK 服务端 `OnvifServer.handle` 解析请求并分派，`OnvifWire` 封装 XML 及 Fault。服务端传给 `Consumer<String>` 的操作摘要适合计数，当前引擎传空回调。它不传递可控设备物理状态，不能用于向 SDK 注入事件。保留 SDK 做协议解析和序列化，领域状态由模拟器持有。
2. `OnvifEngineTest` → `OnvifEngineCheck` 的两台回环实测有 UDP、SOAP、主辅 URI、停启隔离，未解码 RTSP。另在主干同提交 `771a18f` 使用独立客户端临时运行上游 `scripts/ControlCheck.java` 的无认证适配，验证位移、预置和 motion PullPoint。矩阵的“控制补测”指这一记录。复验时在临时夹具创建默认引擎，以其已启动 `endpoint(id).soap()` 作为测试输入，认证对象置空。不得将此作为仓内现成测试命令。
3. 上游另有 `scripts/ReplayCheck.java`、`RecordingSearchCheck.java`、`RecordingJobCheck.java` 及 `scripts/smoke.py`、`control-smoke.py`。用作接口语义和负例参考，不等同当前项目验收。配对检查见 [PairedOnvifEngineCheck](../../src/test/java/io/github/lunasaw/devicesimulator/onvif/PairedOnvifEngineCheck.java)。
4. `OnvifScaleCheck` 在上述主干、macOS、JDK 17 曾两次启动失败，另一次单独运行 32 台，完成 960 次轮询，观测 379 个活动 Java 线程，退出后相关监听工作线程清空。前两次与 Maven 集成测试并行，原因未确定。先补分段耗时和失败码，分别记录 UDP 首个响应、EPR 匹配、SOAP 响应、队列、FD、调度延迟和 JVM 暂停。对照冷启动和预热、不同并发及单独运行，保留首轮失败，禁止通过扩大超时事后抹去样本。默认每相机一个 HTTP 服务、UDP 监听和 8 工作线程的池，非全部立即创建。默认容量 16，构造上限 32，探测并发上限 4。

## 拟议接口和交接次序

下表接口名均为建议。由 Onvif-Proxy 负责线级交互、兼容与扩展点。设备身份、通道、状态、可见性、录制内容和配额由模拟器注入。先保留默认和配对的独立编译检查，再在上游发布或锁定明确实验版本后接入。失配时报不支持，禁止靠反射偷偷切换实现。

| 交付项 | 可复用与拟新增接口 | 兼容影响、独立验收及回退 |
| --- | --- | --- |
| 发现和可信身份 | 复用 Config 中的认证和单机组播。上游评估合入 Identity 重载及 Group，补 `EndpointPolicy` 分离绑定和允许的发布地址、`DeviceMetadata` 映射型号和序列号。补 Scopes 匹配与 Hello、Bye、Resolve | 保留原随机身份工厂，原配置仍走回环。新客户端检验同身份跨重绑、不同命名空间隔离、注册设备切换、端点释放及受保护查询。共享传输不得隐式开放组播 |
| 设备管理与认证 | 上游拟加 `DeviceManagementProvider` 和显式认证能力选项，处理网络读写、重启、HTTP Digest 等。模拟器只提供虚拟配置和受控重启任务 | 缺 provider 不宣告功能。保留 WS-Security 与时钟引导，分别验证公开时钟、鉴权信息、模拟网卡读回和重启后旧代不可达 |
| 媒体与成像 | `MediaCatalog.profiles(channel)`、`resolve(profile, transport)`、`EncoderControl.apply`、`SnapshotProvider` 和 `ImagingControl` 对接模拟器素材与帧缓存。增补 Media2 客户端与服务端 | Media1 原 token 兼容。独立客户端按 WSDL 核对选项、写后读、授权、主辅差异、实际帧和停止，失败恢复上一版本。RTSP 出口和播放器另验 |
| 云台 | `PtzStatePort` 统一移动、停止、查询和预置点操作，令牌映射到实际通道云台。修复缺轴和移动中写预置差异 | 旧构造保留 SDK 本地模型。外部状态接入后只能使用一个写端。双客户端并发移动、分轴停止、重启持久化、相邻节点隔离 |
| 事件 | `EventSource` 提供当前值、增量和主题表。客户端新增富通知方法保留 Source、Key、PropertyOperation 与引用参数。按 Core 修正大 MessageLimit 处理 | 旧 Notification 返回形状不变。分别测过滤、排队、同步、过期、容量限制及取消在途拉取。无动态提供器时明确标为固定演示 |
| 录像与回放 | 先启用 SDK 固定归档或单任务，随后 `RecordingIndex`、`RecordingJobPort`、`ReplayResolver` 接入共用索引、授权和读者租约 | 保留旧 lab-replay 对照模式，新服务需多 token、空洞、并发检索、分页关闭。分别用 0.1.2 检索和受控 RTSP 客户端验证 Range，失败关闭新入口并清空读者，保留已封存素材 |

升级应先确认 SDK 上游测试、服务端与旧客户端互通、旧配置回归，再按 [专项边界](../protocols/onvif/README.md) 验本项目。版本回退只停止新增功能，持久映射和录像保留，旧引擎不能恢复同一身份时由操作者重新核验，禁止静默替换受信设备。
