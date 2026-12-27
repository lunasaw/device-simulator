# 协议与媒体契约 · DS2 2.0.0-rc.4

适用范围为模拟 IPC、NVR、国标测试上级、模拟下级和 ONVIF 测试客户端。依据本仓[国标设计](../../protocols/gb28181/README.md)、[ONVIF 设计](../../protocols/onvif/README.md)、[媒体模型](../../media/media-session.md)、[能力矩阵](../../capabilities/README.md)和 [POM](../../../pom.xml)。控制 HTTP 和协议端口独立。以下是候选约定与合成报文，所有目标组合尚待各自验收。

## 角色与方向

| 调试对象 | 谁能发起操作 | 另一侧提供的依据 | 明确禁止 |
|---|---|---|---|
| 本地设备 → 本地国标上级 | 设备发注册、保活、事件。上级发查询、点播、云台、订阅、语音。 | 双方分别记录事务、业务、媒体和读回，可用共同对话关联。 | 收到注册即宣称所有通道可点播。 |
| 本地设备或下级 → 外部上级 | 本地只控制自己的注册、共享和状态，外部平台通过其业务入口请求。 | 记录实际收到的命令、对端确认和本地发流。 | 由模拟设备代上级发送邀请、代选平台记录、替平台确认出画。 |
| 外部设备或下级 → 本地测试上级 | 本地上级在对端授权范围内请求，外部自行注册和配置。 | 按真实返回的目录、媒体及协议错误判断。 | 对外部目标执行本地启停、改身份、注入故障。 |
| 本地模拟下级 → 测试上级 | 下级先发布选定通道，再按每个上级的共享映射响应。 | 核对源通道、下级共享通道、对上级公布的编码及独立会话。 | 共享范围跨上级复用或扩大，未共享通道泄露。 |
| 本地 ONVIF 客户端 → 本地或外部设备 | 客户端发现或选获准地址，按服务与能力调用。 | 读服务、Profile、事件、录像和实际 RTSP 证据。 | 将发现视为纳管，向 ONVIF 发送注册，猜测私有厂商行为。 |

`Pair.initiator` 指关系方向。国标设备或下级指向上级，ONVIF 客户端指向设备。点播等具体动作的发起端按消息定义重新判断，不能沿用关系箭头。关系保留 UNTRIED、READY、FAILED、OFFLINE、EXPIRED、UNCONFIRMED。多个匹配项必须显式选定，唯一项可直接打开。不存在匹配本地端时只有 quickPair 可按需创建。配对只选择和准备对象，不等于注册、授权或点播完成。

[rc.4 原生向量](rc4-wire/README.md)按交互方向记录请求、应答和观测要求。建立配对时，控制方为外部只能观察，双方均为外部、同向、跨协议或角色冲突拒绝。协议操作前按当前代次重新检查。缺通道可查目录或 Profile，不能触发点播或云台。外部发起的对话即使没有打开页面，也能在会话和操作列表查到。上级和客户端的操作者不能接管外部控制意图。

本地上级、模拟下级、ONVIF 客户端通过 `PeerCreate.source=LOCAL` 建立。`GB_LOWER` 在 `peer.status.bindings` 读取绑定，再按下级和绑定调用 `lowerRegistration`。generation 为 0 说明尚未启动。对同一场景内多个目录源，按 peerId、bindingId 和 channelId 查共享关系，不能跨绑定复用权限。

外部目标用 `source=EXTERNAL`，不接受本地应答策略、autoStart 或宿主机网络参数。可使用允许范围内的 targetRef；外部国标对端可选指定 SIP `transport`（UDP/TCP）和 `realm`，凭据别名通过只读 `credentials` 发现。国标目标也可选经授权的 address.ip 和 port。仅国标设备或下级允许只填上级与本机编号，以该上级的有效注册寻址。ONVIF_DEVICE 也可直接给出 address，包括 IPv4、端口、HTTP/HTTPS 和可选服务路径（允许包含 `.` 如 `/onvif/device_service.cgi`，禁止 `..` 路径穿越）。未给路径按 `/onvif/device_service` 解析。发现结果、重定向、返回的服务和流地址每次都须复核部署授权，不因保存目标或发现服务而扩展可访问范围。导入文件中的外部对象只认已授权的别名。缺少凭据时返回待补字段，不发起访问。若部署允许同窗嵌入外部平台诊断页，`Endpoint` 暴露 `embedSupport` 与脱敏 `diagnosticViewUrl`（不含令牌或会话），由 `Lab.externalViewUrl` 透出；前端面板仅通过 `labExternalView` 同步粗粒度可见状态，不向模拟器传递任何登录态或平台记录。

## 能力与版本门槛

`capabilities` 按目标、动作、角色、标准版本或 Profile、网络模式分别返回 support 和 available。支持等级含 SUPPORTED、CONDITIONAL、UNVERIFIED、UNSUPPORTED。未验证或缺少前提时返回 reason 和可检查项，禁止静默回退版本。可用性以当前实例实际结果为准。专门验证可在授权隔离环境内对已具备底层动作、尚待核对组合的目标取证。未实现项不可伪造，记录跳过及原因。所有矩阵记录至少带协议、版本、双方角色、动作、方向、通道、网络模式、执行时间、制品版本、正反例证据 ID 和释放结果。

| 目标档 | 适用动作与差异 | 本候选边界 |
|---|---|---|
| GB/T 28181—2011 | 设备/下级向上注册保活，上级按交集查目录、设备信息、点播及停播。单独记录旧版字段、编码和无版本头情况。 | UNVERIFIED。无版本头记 unknown，禁止据此自动认定旧版兼容。2016/2022 扩展不下放。 |
| GB/T 28181—2016 | 按本仓 2016 档核对 GB2312 字节、基本注册、查询、点播、回放、PTZ、事件、位置和语音。 | 目标 CONDITIONAL，按下表单项取证。旧设备端 Mock 未覆盖本次新增的全部上级、级联和网络组合。 |
| GB/T 28181—2022 | 按 2022 档核对 GB18030、双方版本信息、中文报文长度、位置列表、通道和主辅选流。 | 目标 CONDITIONAL。版本声明、中文、媒体传输和控制能力分别验，单个版本头不代替其他验证。 |
| ONVIF S | 客户端发现、设备服务、Media1 基本选流及适用的 PTZ、音频。 | 基础互操作候选，条件能力逐项确认。不可据一次 GetProfiles 判定整档兼容。 |
| ONVIF T | Media2、主辅编码、运动/遮挡事件、适用的音频与控制。 | 编码查询、实际解码、双向音频独立取证。未提供的项目显示不支持。 |
| ONVIF G | 设备录像服务、Search、Replay，按 UTC 窗口、缺口、定位及释放核对。 | 只验证模拟索引和回放，禁止据此宣称设备录制或平台云录像可用。 |
| ONVIF M | 仅将实际声明的标准元数据与事件列入发现和兼容性检查。 | UNVERIFIED。未提供的元数据流、分析服务返回不支持，禁止用本地报警替代。 |

ONVIF 服务命名空间与 Profile 资格分开记录。沿用仓库服务设计中的 Core/Streaming 26.06、Media1 24.12 参考档，Media2 等按所选服务的 WSDL 与实际返回版本分列。没有锁定 WSDL/XSD 原件、摘要或受测实现的服务保持未验证。协议角色、端口、版本与档位缺一不计兼容。非标准报文注入、厂商模板、历史可选方言均不进入本版标准通过项。

## 国标交互

下表中 D 是设备或获授权的模拟下级，U 是上级。应答按相反方向。参照 ID 用于定位[既有证据](../../acceptance/contracts/full-1.tsv)，不代表本版通过。含本地模拟/真实外部两种角色的方向分别核对。

| 控制动作与方向 | 线上交互和状态 | 失败、清理及验收证据 | 参照 ID |
|---|---|---|---|
| registration、lowerRegistration，D → U | REGISTER，可选鉴权挑战后按凭据重发。当前代最终 2xx 和有效租期才 REGISTERED。续期刷新该绑定。 | 挑战与最终拒绝分记。拒绝无媒体租约，另一上级不变。Expires=0 注销，超时只报远端未确认。 | GB-REG-001、002、003、005、009、010、011 |
| 保活，D → U | MESSAGE / Notify Keepalive，记录 SN、发送、匹配应答和最近有效时间。 | 事务成功独立于注册租约。过期、停心跳、恢复和断网重连隔离核对。 | GB-REG-004、006、007、008 |
| query，U → D → U | MESSAGE / Query DeviceInfo、DeviceStatus、Catalog、RecordInfo、MobilePosition 等，D 另发 Response MESSAGE。 | SIP 200 仅收件。按 SN、目标、SumNum 与分批条目判业务完整，未共享不得返回。重复批次不重计。 | GB-QUERY-001、GB-CATALOG-002、003、GB-GPS-002 |
| play，U → D，媒体 D → U | INVITE Play，核对目标、SDP、媒体地址和租约，成功后 ACK 开流。 | ACK 前静默，488 协商拒绝、资源耗尽、迟到 ACK、CANCEL/487 分别测。BYE 仅释放本对话。 | GB-LIVE-001、002、003、004、015 |
| play、playbackControl，U → D | Playback 或 Download 协商窗口，回放 INFO 携控制意图。 | 查询不跨缺口拼接。定位失败保持游标，暂停/继续/变速核对时间戳。结束通知、主动停止和端口回收各自留证。 | GB-PLAYBACK-003、004、005、006、010、013 |
| remotePtz、remoteDevice，U → D | MESSAGE / Control，按支持的 DeviceControl、预置位、巡航、扫描或重启处理。 | 无授权拒绝。应答与姿态/预置位/新代读回分别记录。未支持的远控操作不以本地调用替代。 | GB-PTZ-006、007、009、011、012、GB-CONFIG-003 |
| subscribe，U → D，通知 D → U | SUBSCRIBE Alarm、Catalog 或 MobilePosition。NOTIFY 对话通知与主动 MESSAGE 报警分列。 | 核对 Event、双方 tag、Subscription-State、到期、续订、退订和最终通知。旧租约无新数据。 | GB-EVENT-001、002、003、004、005、006、008、009 |
| play，广播 U → D，对讲双向 | 广播通知和反向邀请按角色关联，Talk 独立协商音轨。 | 对话成功、方向、收发字节、音频电平、试听和释放独立核实。一条音轨不能算双向。 | GB-TALK-001、005、006、008 |
| 级联 D → U | 先按授权建立源通道与对外编码映射，后续所有动作按当前绑定映射。 | 对甲乙分别查目录、点播未授权通道、撤订、断开。核对映射前后源通道和对端证据。 | AC-05、AC-13、AC-36，新增组合待验 |

仅接受已配置来源及协议身份。事务按绑定、运行代、Via branch、Call-ID、CSeq 数值和方法关联。对话追加双方 tag。跨 MESSAGE 按角色、CmdType、目标和 SN 关联，分批还核对条目集合。重传复用响应，重复控制不能再次改变物理状态。媒体预留超时、拒绝、早期取消释放自己的租约。成功后用 BYE 结束，已成立的会话不受另一个 CANCEL 影响。

## ONVIF 与 RTSP

| 控制动作与方向 | 线上交互 | 判据、拒绝及清理 | 参照 ID |
|---|---|---|---|
| discover，客户端 → 设备 | WS-Discovery Probe / ProbeMatches，必要时 Resolve。指定地址可直接访问。 | 匹配 MessageID 与 RelatesTo、EPR 和 XAddr。无响应、身份不符、鉴权失败分列。组播须单独获准。 | ONVIF-DISCOVERY-001、002、003、006、007 |
| query，客户端 → Device | GetSystemDateAndTime、GetServices、GetCapabilities、GetDeviceInformation | 逐个核对请求和 Body 命名空间、服务地址、时钟与序列号。HTTP 成功并不排除 SOAP Fault。 | ONVIF-DEVICE-001、002、003、004 |
| query、play，客户端 → Media1/2 | 按服务获取 GetProfiles、GetStreamUri、GetSnapshotUri，解析设备与通道专属 token。 | URI 不包含凭据。取得地址后仍需测试端建立实际 RTSP 会话。选流错误不改选其他 token。 | ONVIF-MEDIA-001、002、004、007、008、009 |
| remotePtz，客户端 → PTZ | GetStatus、ContinuousMove、AbsoluteMove、Stop、GetPresets、SetPreset、GotoPreset、RemovePreset | 先核节点、轴与范围。结束读取设备姿态，重复移动限时停止，跨协议读回同一预置位。 | ONVIF-PTZ-001、004、005、008、011、012 |
| subscribe，客户端 → Events，设备 → 客户端 | CreatePullPointSubscription，PullMessages 的响应承载事件。Renew、Unsubscribe 使用所属端点。 | 空拉取不等于报警恢复。过滤、到期、续订、并发订阅隔离、停止拉取和资源回收单列。 | ONVIF-EVENT-001、002、003、004、005、009 |
| query、play，客户端 → Recording / Search / Replay | 获取录像、FindRecordings、GetRecordingSearchResults、EndSearch、GetReplayUri，随后 RTSP。 | 匹配 SearchToken、录像 token 和 UTC 区间。空结果、分页、结束、过期、缺口定位与释放可核对。 | ONVIF-REPLAY-002、004、005、006、007、009 |
| remoteDevice，客户端 → Device | 仅能力可用、受控且确认后才允许 SetSystemDateAndTime、SystemReboot、SetSystemFactoryDefault。 | 校时局部生效，重启后读新代。恢复出厂缺能力或范围变化时不得执行。 | ONVIF-DEVICE-004、008，恢复出厂另验 |
| 实时与回放，读者 → RTSP 发布者 | DESCRIBE、SETUP、PLAY、按能力 PAUSE/Range/Scale、TEARDOWN。 | 核对 CSeq、Session、Track、Transport、RTP-Info。454 不可续用旧会话，读者断开释放本读者。 | MEDIA-RTSP-001、003、ONVIF-MEDIA-013 |

按 EPR、服务命名空间、消息关联及设备专有 token 定位。地址、SOAP Action、Body 不一致或未知 token 按对应协议错误处理，禁止跨设备读取。鉴权失败不得泄露凭据。仅保留经过清洗的请求/响应、必要字段和阶段。ONVIF 没有 SIP 注册操作。

### 控制与读回的关联

- `remotePtz` 先核对姿态控制的事务结果。对本地受控通道再读 `channel` 和 `timeline`，对外部目标可另发支持的 `query`，类型 PTZ_STATUS。`queryResult` 只能接收这次查询的 operationId。对端未提供状态读取能力时保留观测缺口。`remoteDevice` 仅面向本地受控设备，按新代设备状态及时间线核实。
- NVR 的 DIRECT 来源直接共享本地 IPC 状态。ONVIF_RTSP 由 NVR 访问同场景关联 IPC，按实际路径记录 DISCOVERY 或 ADDRESS、AUTH、PROFILE、STREAM_URI、SETUP、FIRST_PACKET、DECODE。失败时用 `sourceStages` 标明首个失败阶段和未执行项。该链路与外部客户端点播 NVR 的会话分开，禁止退回 DIRECT。`channel.sourceFailed` 演示 SETUP 失败。
- 对登录态失效、外部选取记录或需要平台确认的事项，仅记录选取依据、脱敏操作意图与证据缺口。`labExternalView` 只同步粗粒度视图可见态，`noteManualStep` 不代用户控制外部系统。`owner=MANUAL` 和 `owner=PLATFORM` 都不能仅凭本地保存成功而推断外部结果。

## 媒体、证据与释放

| 点播阶段 | 满足条件 | 不足时 |
|---|---|---|
| REQUEST、SIGNAL、BUSINESS | 实际发出请求、收到当前事务响应、完成业务协商或得到目标业务体，按动作分别取证。 | 只确认最后一个有证据的阶段。业务体未到不可从事务应答推断。 |
| SEND | 属于本会话和方向的发送包数或字节递增。 | 只看到分配、SDP 或预览仍为未开始或等待。 |
| FIRST_PACKET | 本次接收者收到与协商传输、端口、SSRC 或轨道匹配的媒体包。 | 实际观察完整窗口且为零才 TIMEOUT。没有接收端证据则 UNCONFIRMED。 |
| DECODE | 对应接收者实际解出首个匹配通道的完整帧。 | 收包但未解出帧单列。首包超时则后续 NOT_STARTED。 |
| PRESENT | 与会话、画面和时间相符的播放器呈现观测。 | 无播放器证据时未确认。解码和呈现分开。 |
| STOP、RELEASE、RESTORE | 停止请求、远端结果、本地端口/读者/订阅归还和已有设备状态恢复。 | 缺少对端确认只影响 remote，不把本地释放记作失败。 |

- 国标候选 PS/RTP 视频按协商的 payload type 和 90 kHz 时钟，UDP、设备主动 TCP、设备被动 TCP 分开验。TCP 连接方向与媒体方向分开。按序号、时间戳、SSRC、分包和 RTCP 反馈核对。H.264、H.265 分开按能力开放。媒体档位参照 MEDIA-RTP-001 至 005、GB-LIVE-007 至 012。
- RTSP 按 SDP 的轨道映射建立 UDP 或 TCP 交织传输。音频独立方向、时钟与电平，PCMA 等编码以协商为准。单路流失败不终止其他租约。播放结束或超时回收读者、计时器、会话、音频、媒体名额和端口。
- 对于本地受控设备向本地读者的实时点播，默认完成目标是解码首帧。无播放器时 PRESENT 未确认不影响解码这一目标。仅信令档只对信令判定。预期接收端不可观测时媒体目标未确认。断流用例的预期由外部用例定义，不能更改事实。观测窗口从本轮请求起算，超时后的迟到记录只追加到原会话。
- 各时序项带 runId、sceneId、seq、发送方和接收方。可用时附 operationId、labId、sessionId、bindingId、subscriptionId、taskId 和 phase，用 relatedId 指向直接相关记录，correlation 表示有可靠依据的同组交互。局部观测 `SENT` 不自动变成 `RECEIVED`。无可靠共同标识时并列展示，禁止按时间靠近拼接。上游或外部结果不可见时保持未确认。
- 时间线按场景单调递增，`after` 为排他下界。尚无事件的新场景返回 `items=[]`、`earliestSeq=0`、`lastSeq=0`、`nextAfter=0` 并省略 `fromTime`/`toTime`。心跳过滤不改变保活本身。`nextAfter` 表示已扫描上界，空页也可前进。客户端按 runId、sceneId、seq 去重。短轮询或最长 30 秒长轮询，断开后从最后应用的 nextAfter 续查。早期记录已裁剪时 history=PARTIAL 或 EXPIRED，返回可用边界。实例重启禁止跨 runId 复用旧游标。

## 制品与原生样例

生产实现沿用 `io.github.lunasaw` 的 `gb28181-common / gb28181-client / gb28181-server / sip-common:1.8.12` 与 `onvif-client / onvif-server:0.1.4`。前者 sip-common 为运行时传递依赖。设备状态由模拟器持有，协议 SDK 各自拥有编解码、请求、事务和协议响应。现有制品与历史摘要见[历史运行输入](../../acceptance/contracts/full-1.txt)。本次没有新 SDK 方法、依赖升级或跨仓改动。缺少接口时先向对应 SDK 交接版本、最小输入、期望和实得，再单独锁定新制品。

[原生样例目录](wire/) 共 32 份无凭据合成样例，换行以仓库 LF 保存，序列化 SIP/RTSP 时换为 CRLF，无消息体时在最后一个头后补一行空行。Content-Length 按线上消息体字节计算。样例文件之间有替代分支，不将成功和拒绝当作同一轮执行。

- **国标注册与保活**：[初始 REGISTER](wire/register-01-initial.sip)、[401 质询](wire/register-02-challenge.sip)、[200 成功](wire/register-03-ok.sip)、[403 拒绝](wire/register-03-rejected.sip)、[Expires=0 注销](wire/register-04-unregister.sip) 与 [Keepalive](wire/keepalive.sip)（均不含原始 `Authorization` 凭据）。
- **国标目录、订阅与控制**：[2016 目录查询](wire/catalog-query.sip) 与 [目录应答](wire/catalog-response.sip)（SN=701，ASCII 通道名示例 `Gate`，业务层按 Unicode 映射）、[2022 GB18030 目录查询](wire/catalog-2022.sip)、[报警订阅](wire/subscribe-alarm.sip) 与 [NOTIFY 通知](wire/notify-alarm.sip)、[云台控制](wire/ptz-control.sip)、[回放 MANSRTSP INFO](wire/playback-info.sip)。
- **国标点播与媒体**：[邀请](wire/01-invite.sip) 成功分支依次是 [200 与 SDP](wire/02-accepted.sip)、[ACK](wire/03-ack.sip)、[BYE](wire/04-bye.sip)、[结束响应](wire/05-released.sip)；拒绝分支用 [488](wire/02-rejected.sip) 和 [失败 ACK](wire/03-rejected-ack.sip)。[PS/RTP 前缀](wire/ps-rtp.hex) 只用于核对包头、SSRC 及 PS 起始码，不能作为解码成功证据。
- **ONVIF 与 RTSP**：[WS-Discovery Probe](wire/onvif-probe.xml) 与 [ProbeMatches](wire/onvif-probe-matches.xml)、[设备查询](wire/get-device-information.xml) 对应 [成功响应](wire/device-information.xml) 或 [鉴权 Fault](wire/not-authorized.xml)、[PullPoint 事件](wire/onvif-pull-messages.xml)。RTSP 包含 [SETUP](wire/rtsp-setup.rtsp)、[PLAY](wire/play.rtsp) 对应 [成功](wire/play-ok.rtsp) 或 [会话无效](wire/play-failed.rtsp) 以及 [TEARDOWN](wire/rtsp-teardown.rtsp)。本机地址与协议字段只作契约样例，禁止将其作为旧会话重放输入。

## 租约与证据补充

- 注册准入缺省为 OPEN。按部署授权、上级准入、认证的顺序独立核验。无有效租约不允许查询或控制。401、403、486 和注册成功分别留痕，只有成功建立或刷新租约。心跳仅更新活跃时间。注销或过期使旧寻址失效。
- 目录按当前上级、身份、租约、代次、CmdType、SN 和来源匹配。事务应答不产生业务结果。按 SumNum 去重汇集，明确返回的空目录才允许完整空集合。部分结果保留已收条目。换代后不再使用旧批次。
- INVITE 建立对话前按 Via branch、Call-ID、CSeq 和方法去重，对话按双方 tag 和绑定限定。ACK 前不发送。CANCEL 只取消未成立对话，BYE、撤权或停机仅回收所属会话。RTSP 按设备、代次和 Session 限定读者，PullPoint 逐订阅回收。
- 内置引擎只协商 UDP。ZLM 按接收方视角选 UDP、被动监听或主动连接。主动连接必先核实应答 SDP 的远端被动地址，再连接对应流。每次交互检查业务返回。闭流失败须报告剩余资源。详情见[媒体协商向量](rc4-wire/media.md)。
- 解复用通过 Evidence.checkpoint=DEMUX 附加取证。完整编码帧未经过解码器时不报告解码。只有可归属的解码输出或播放器实际呈现可分别确认 DECODE、PRESENT。无观测器时省略计数。原观测窗口结束后补到的数据只能追加，不能改变该窗口的结论。
