# Sip-Proxy 接入边界与上游候选

当前 [POM](../../pom.xml) 使用 Sip-Proxy 1.8.12。四个制品的摘要与两轮设备契约结果见[全量 Mock 验收报告](../acceptance/full-204.md)。

## 1.8.10 历史调查与调用路线

调查时模拟器与 Voglander 的 sip-gateway 均依赖 1.8.10。比较用 [Sip-Proxy master 553ac85f](https://github.com/lunasaw/Sip-Proxy/tree/553ac85f27f09732d4cf8783f1251d40b4634bf7) 是同版本源码，库中的版本递增提交不能单独证明已经发布。下表链接指向 Maven Central 元数据，调查时四项 release 均为 1.8.10。分别读取中央仓对应的 1.8.10 JAR 并计算 SHA-256，四项与本机缓存一致。由此确认制品来源和版本。源码仅用于对照，未做逐字节源码重建。

| 1.8.10 制品 | 本机文件 SHA-256 | 已核实角色 |
| --- | --- | --- |
| [gb28181-client](https://repo.maven.apache.org/maven2/io/github/lunasaw/gb28181-client/maven-metadata.xml) | 9ac1dd5e00594412700ddb50334f56f0307aabd2cdc2483db6295b572cf56ce8 | SIP 下级设备端，处理上级命令，发送注册、数据与通知 |
| [gb28181-server](https://repo.maven.apache.org/maven2/io/github/lunasaw/gb28181-server/maven-metadata.xml) | 5e0ba57daf8283a75da66b0595d359fea6349f20a4f49d7e6bb3e9e32c780a1a | 上级注册、发送查询和邀请、接收结果 |
| [gb28181-common](https://repo.maven.apache.org/maven2/io/github/lunasaw/gb28181-common/maven-metadata.xml) | 1dfa2654474a0d1f53a51ad432301f22b87fb73fad543f789cdafbfeba061187 | JAXB 实体、PTZ、SDP、MANSRTSP |
| [sip-common](https://repo.maven.apache.org/maven2/io/github/lunasaw/sip-common/maven-metadata.xml) | ebfd347162049dbcc1e26cf3fe13a2feccae7f74eb4161dd86672e61e020cd91 | 事务、JAIN SIP、消息构造和对话工具 |

[ClientListenerAdapter](https://github.com/lunasaw/Sip-Proxy/blob/553ac85f27f09732d4cf8783f1251d40b4634bf7/sip-gb28181/gb28181-client/src/main/java/io/github/lunasaw/gbproxy/client/eventbus/internal/ClientListenerAdapter.java) 消费 Spring 事件，按类型交 QueryListener、ControlListener、NotifyListener、ConfigListener 和 SubscribeListener。部分查询在监听器返回后交 ClientCommandSender 自动发送。该调用依赖应用上下文和设备 supplier。模拟器 GbEngine 自管 UDP，复用消息构造及 SDP，未自动进入这些 Spring 处理器。引入新实体前需比较原始字节及回包行为，严禁同一事务同时交两套接收器。上级 ServerCommandSender 组装请求，ServerListenerAdapter 向平台分派，不能将上级能发命令登记成设备可执行。

## 需要先复现实测的接口缺口

以下为上游建议，未声明这些新接口已经存在。保持原构造器和缺省行为，显式注入新策略。协议层只交付解析和发送，模板、状态变更、录像游标、媒体字节仍由模拟器负责。

| 关联任务与证据 | 建议扩展及兼容影响 | 上游独立验收 |
| --- | --- | --- |
| T-GB-REG、T-GB-QUERY，ClientRegisterResponseProcessor.processReAuthentication 按 supplier 取本地身份，原事务不可用时默认 3600 秒 | 增加显式绑定上下文的注册、挑战与回包重载，按请求带上身份、字符集、有效期和会话键。不得临时修改全局身份 | 双设备同端口并发挑战，错序回包、认证注销保留 0。保留 RegistrationFlowTest、XGbVerHeaderFlowTest 和 MessageHandlerRequestScopeTest |
| T-GB-CATALOG、T-GB-PLAYBACK，DeviceResponse 与 DeviceRecord 的列表使用 XmlElementWrapper，批次方法返回首 Call-ID | 给列表补线级 Num 属性及单批确认回调，支持先等上一批响应再发下一批。原 List API 保留，先验序列化结果 | RecordInfoFlowTest 外加跨三批丢中间响应、总数、空集无列表、回收在途。按原生 XML 校验而非只读 Java 对象 |
| T-GB-CONFIG、T-GB-PTZ，onConfigDownloadQuery 经 DeviceConfigResponse 发出，独立 sendConfigDownloadResponse 有另一模型。DeviceControlMessageHandler 匹配 IFameCmd | 补类型明确的 ConfigDownload 回调和标准 IFrameCmd 识别，旧拼写受策略约束。复用 PTZInstructionFormat，控制事件携目标通道 | DeviceConfigFlowTest、IFrameDragFlowTest、PTZInstructionFormatTest 加真实平台字段、控制状态回读及多通道隔离 |
| T-GB-LIVE、T-GB-PLAYBACK，InviteEntity、GbUtil.genSsrc 和 SipUtils.toNtpTimestamp 有[方言差异](../protocols/gb28181/recording-and-playback.md) | 按绑定选择标准和旧兼容模式，明确时区、UNIX 或 NTP、Playback 大小写、十位 SSRC、streamnumber。旧方法保持序列化行为 | 分别取两套 INVITE 字节，验同一 UTC 区间和 SSRC，非法时间不能自动变 0 |
| T-GB-PLAYBACK，ClientInfoEvent 仅携 userId、内容类型、正文和解析结果，InfoRequestProcessor 发布事件后通常回空 200 | 新增携对话键和内外 CSeq 的异步结果处理，能返回拒绝或内层 MANSRTSP 应答。旧监听器无回执时保持原路径 | InfoMansrtspFlowTest 增同通道两对话暂停隔离、超时、错误体、重复 seek。结束通知另验平台并发关闭范围 |
| T-GB-EVENT、T-GB-GPS，SubscribeRegistry 按设备单键，目录和位置发送助手用 MESSAGE，位置 DTO 为顶层单点 | 新增按双 tag、Call-ID、Event/id 操作的订阅句柄，支持对话内 NOTIFY、续订、终止与多项位置模型。保留旧 MESSAGE 方法 | SubscribeRefreshFlowTest、CatalogSubscribeFlowTest、AlarmSubscribeFlowTest 加同设备双上级不同包、到期、旧 CSeq、独立位置采集时间 |
| T-GB-TALK，广播有处理器，Talk 具备上级邀请构造与回答处理 | 补设备端音频方向、PT、应答端口、反向呼叫和 ACK/BYE 关联回调。避免将 Talk 作为所有设备的标准缺省 | 在 BroadcastFlowTest、TalkInviteResponseTest 外验证双流程和直接呼叫各一组，录取线级方向和双向解码证据 |

上述测试名是源码检索入口，本轮没有运行上游回归。优先用已发布类型和公开 API，在模拟器适配层实现设备状态。若类型缺字段或回调无事务身份，先提供最小上游复现，按批准版本重新配对。历史 [native SDK 清单](../../loadtest/native-sip/sdk-provenance.json) 的 sip-common 摘要不同。上游 origin/fix/native-register-preserve-challenged-expiry 在 b2ee1b2adbc8a9365d0447104c245330adf2ccda，origin/perf/reuse-typed-jaxb-read-context 在 8d70675d7c857aa66cf74de10ef16a8d74491d57，均未合入本次比对的 master。只能选取复现思路，不能直接替换应用依赖或继承吞吐数据。
