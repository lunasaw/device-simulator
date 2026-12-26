# DS2 2.0.0-rc.4 原生协议评审包

Phase 0 · 2026-12-26 · **评审输入，待提供方与消费者确认**。依据[设计 §1–10，重点 §6](../../../superpowers/specs/2026-12-26-peer-role-and-lab-pairing-design.md)和[计划 Task 2](../../../superpowers/plans/2026-12-26-peer-lab.md)。基线 `db31bb581b9c076c26a6367efd602259b01f76b6`，设计原始 SHA-256 为 `f9d587671729c13d89a19e9cecd8eee520ad56058547ccbcd6f43ce904330854`。

本包只约定协议方向、关联条件、原生样例和可接受证据。样例全部合成，未发送请求。文中的应答和状态是验收期望。未签收运行时、控制面、独立 QA、外部平台、解码器或容量。旧 [rc.3 协议](../protocols.md)与 [32 份样例](../wire/)只读复用。新控制字段、错误及读回语义以正式评审结果为准。

| 对照项 | 评审入口 | 后续执行方 |
| --- | --- | --- |
| §6.1–3、§6.4 信令 | [GB 与 SIP 时序](gb.md) · [UDP/TCP 报文](sip/) · [断连、入站样例](traces.tsv) | Task 3/4/6 上级、设备、下级适配器与注册表 |
| §6.4–5 媒体 | [ZLM 版本、调用和证据](media.md) · [原生 HTTP](zlm/control.http) · [统计与 Hook](zlm/evidence.http) · [SDP](zlm/) | Task 4/5 媒体会话、预览与接收观察器 |
| §6.6 ONVIF | [服务与归属](onvif.md) · [SOAP 及 RTSP 报文](onvif/) | Task 7 客户端、设备端及读者 |
| 依赖 | [六个 JAR 的原始 SHA-256](sdk.sha256) · [上游源码和 WSDL 摘要](sources.sha256) | 各 SDK 提供方确认，模拟器按制品单独复核 |

## 离线复核

从本目录运行，使用 Python 3.11 标准库、JDK 17 的 `javap` 及本机 Maven 缓存。非默认缓存用 `M2_REPO` 指向仓库根。全部命令只读检查，不会刷新锁、联网或启动服务。

```sh
shasum -a 256 -c SHA256SUMS
python3 -B ../check_wire.py
python3 -B -m unittest discover -v
```

- `SHA256SUMS` 按本目录相对路径锁本包和所依赖的旧报文。摘要文件自身的 SHA-256 随候选交接。另两份清单分别描述本机 SDK 和外部原件。离线用例不下载、重验上游网页。
- 预期旧报文 32 份。新增用例 23 项，SDK 1、SIP 7、ONVIF 6、ZLM 5、跨协议时序 4。空选、跳过、输入漂移均需复核。可在仓根另用 `mvn -o -B -ntp dependency:tree` 对照实际解析链。
- 报文按 UTF-8、LF 存档。`### 名称` 是分段索引，不属于线上字节。逐段读取，分支独立。SIP、SDP 和 RTSP 转为 CRLF，无体头部补空行。SIP XML 按声明编码，`Content-Length` 计线上字节。HTTP 一段一问一答，紧随单行正文的换行仅作分隔。SOAP 一段一个 Envelope。未保留认证头、凭据或真实标识。HTTP 文件只供解析，禁止当作请求脚本执行。
- [traces.tsv](traces.tsv) 每行一组有序事实。小写名对应 HTTP 段或 SDP 文件名，含 `rtp` 的小写段是一次 API 查询。大写为额外假设的信令、观测或故障注入，详见两份时序说明。它们不写入线上字段。断言检查样例字节、关联、顺序和分支约束。主会话仍须用相同输入，对真实候选调用、拒绝副作用、超时和清理结果独立断言。

## 依赖与适用范围

[本仓 POM](../../../../pom.xml) 和离线依赖树给出下列结果。`io.github.lunasaw` 下六个制品与[历史制品摘要](../../../acceptance/contracts/full-1.txt)一致。用 `javap -public` 检查入口，用 `javap -c -p` 核对下述分支。没有加载 SDK 应用。

| 制品 | 可复用入口及实查边界 |
| --- | --- |
| `gb28181-common:1.8.12` → `sip-common:1.8.12` → `javax.sip:jain-sip-ri:1.3.0-91` | 前者直接依赖，后两者为 compile 传递依赖。可见 `Gb28181SdpParser.parse`、`StreamModeEnum`、`SipLayer.getUdpSipProvider/getTcpSipProvider/addListeningPoint`、`SipMessageTransmitter.transmitStateful`。SDK 有 TCP provider 不等于 DS2 已绑定连接代次或完成双向分帧。 |
| `gb28181-client:1.8.12` | `ClientCommandSender.sendRegisterCommand/sendKeepaliveCommand/sendCatalogCommandBatched/sendAlarmNotify/sendUnregisterCommand`。有 ACK、BYE、CANCEL、INFO 与订阅处理类。下级共享、租约归属、端口回收和证据仍属模拟器。 |
| `gb28181-server:1.8.12` | `ServerCommandSender.deviceCatalogQuery/deviceControlPtzCmd/deviceInvitePlay/deviceAck/deviceBye`。核对 `InviteEntity.getInvitePlayBody`，媒体模式 TCP_PASSIVE、TCP_ACTIVE 分别生成 passive、active 与 connection:new。SDK 可列多种 PT，样例收窄到 PS/96，不能据枚举推断媒体 I/O。 |
| `onvif-client:0.1.4` | `Discovery.unicast`、`OnvifClient.deviceInformation/services/mediaCapability/mediaService/profiles/streamUri`、`PtzClient.stop/status`、`EventClient.subscribe/pullDetailed/renew/unsubscribe`、`RecordingClient.search/replayUri`。Media1 限制、地址及订阅边界见 [ONVIF](onvif.md)。 |
| `onvif-server:0.1.4` | `OnvifServer.start(Config, Identity, Extensions)/subscriptionCount/close`，可注入 `PtzPort/EventSource/RecordingProvider/MediaProvider`。服务端 `OnvifMedia` 含 Media1/2 分派。发布 URI 与 RTSP 读者、实际出流分别取证。 |
| ZLM | POM 未引入 ZLM Starter。可选引擎按固定上游 HTTP 与 Hook 格式交接，密钥、节点和资源归属由适配器持有。 |

如需复核字节码，在 Maven 缓存的 `io/github/lunasaw` 下对相应 JAR 使用 `javap -c -p -classpath <jar> <class>`。关键类为 `io.github.lunasaw.gbproxy.server.entity.InviteEntity` 和 `io.github.lunasaw.onvif.client.OnvifClient`、同包 `EventClient`。SDK 限制用最小输入、版本、期望及实际拒绝向上游交接。保持原行为直到新制品独立核验，不复制协议栈。

评审变更时重核输入版本、原件摘要和受影响时序。未开放阶段在能力查询与执行端共同拒绝。回退保留原始证据，停新写入和相关租约，恢复匹配的 rc.3 契约、客户端、服务端和配置。禁止旧进程解释新配置、沿用旧租约或运行中切换证据来源。
