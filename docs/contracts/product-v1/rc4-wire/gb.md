# §6.1–3 与 §6.4 国标信令

D 是设备，L 是下级，U 是上级。配对为 D/L → U，查询和邀请方向相反。使用 [SIP/2.0 事务及对话](https://www.rfc-editor.org/rfc/rfc3261.html) 和[仓内国标版本约定](../../../protocols/gb28181/README.md)。2016 档按 GB2312，2022 档按 GB18030，注册请求、挑战与终态分别记录 `X-GB-Ver`（2.0、3.0）。缺头为 unknown，不据此降级。2011 未验证。样例的传输与版本可以独立选取，无整档互通结论。

| 路径 | 可发起的动作与可见端 | 失败断言 |
| --- | --- | --- |
| C1 本地 D → 本地 U | D 注册、心跳和报警，U 查询、PTZ、订阅、点播，双方各自取证 | 无有效绑定或跨通道不许由本地状态补成功 |
| C2 本地 D → 外部 U | D 管理注册和心跳，只承接真实外部请求，核对发送与释放 | 主动代播拒绝。入站可发流但外部接收不可见 |
| C3 外部 D → 本地 U | 真实入站租约定位 D，U 选择获准通道，接收方在本地 | D 无本地实例不妨碍接收。禁止虚构 sender |
| C4 本地 L → 本地 U | 逐上级注册，L 代理获准的源通道，各自保留映射 | 甲撤权后乙的目录、订阅和对话仍有效 |
| C5 本地 L → 外部 U | L 向获准 U 注册，观察 U 的请求、L 的响应和转发 | 不从本地代发外部动作或判定外部呈现 |
| C6 外部 L → 本地 U | U 按租约向 L 查分批目录，按公布编码寻址 | 不把 L 的平台编码或 U 自身当通道 |

## 启动、注册与重入

1. 读取 active 配置。U 核服务器编码、realm（缺省编码前十位）、策略、凭据、传输和监听。按 bindIp、传输、端口查占用，固定地址与通配监听冲突都拒绝，保持旧配置。Via / Contact 使用可达 advertisedIp，SDP 独立选择接收地址。外联别名或直连地址、入站来源、媒体目标逐次授权，通配地址不能作为目的。
2. D 用 registration，L 按 bindingId 用 lowerRegistration。先校验部署，再 OPEN 或 ALLOWLIST，最后认证。空清单不得放行。旧配置默认 Digest，指定别名失效不降级。明确 NONE 需部署允许、无口令或别名冲突。认证材料只读配置状态，不进报文归档、时间线和导出。注册不授予控制或发流权限。
3. UDP 对照[初始注册](../wire/register-01-initial.sip)、[挑战](../wire/register-02-challenge.sip)、[成功](../wire/register-03-ok.sip)、[拒绝](../wire/register-03-rejected.sip)、[注销](../wire/register-04-unregister.sip)。TCP 的 [registration.sip](sip/registration.sip) 中 `initial → challenge(401) → retry → accepted(200)`，retry 复用 Call-ID，增加 CSeq，换 branch。401 和认证重发均删除认证头，只供事务核对。另一条 `initial → none` 直接成功并记录 authenticated=false。REJECT_AUTH 对应 denied(403)，REJECT_BUSY 对应 busy(486)，挑战与拒绝只进 Case，不建立或延长租约。
4. 按 `sceneId + upperPeerId + deviceGbId` 唯一定位关系，`runId + upperGeneration + leaseId` 限定有效期。身份冲突不覆盖。200 且有效期为正才入在线，同租约 refresh → renewed，重传不增加关系。有效来源 [Keepalive](../wire/keepalive.sip) 只更新活跃时间，暂停和恢复不延期。报警按有效租约去重，仅匹配应答更新 lastAckAt。租约过期、logout(Expires=0) → gone、上级停止或重启均失效，清本代目录、订阅与资源，保留终态。重入使用新租约，旧引用和迟到响应不复活。
5. 快照在 registrations、relations、PeerState 合并去重。同号双上级各有独立租约。来源 LOCAL_DEVICE、LOCAL_LOWER、EXTERNAL_PEER、DYNAMIC_EXTERNAL 逐事件留证。未建档先只给临时 PEER 引用，显式确认角色后使用或幂等保存。拒绝、冲突、未匹配留在对应上级 Case，不按 IP 或时间猜路由。记录 runId、sceneId、seq、方向、观察者及可靠的关联键。

## UDP 与 TCP 的边界

Phase 1/2 仅 SIP UDP，TCP 未开放前应拒绝。Phase 3 同时核 D/L 客户端和 U 服务端。UDP 按数据报校验长度和来源，事务重传复用应答。样例在 Request-URI 明示 `transport=tcp`。TCP 建链 → 注册 → 保活 → 查询及反向业务 MESSAGE → 邀请、ACK、BYE。按已核实的连接、身份、bindingId 和代次分派，同连接回包，不按远端端口选首条绑定。不在 TCP 上套 UDP 的重传。读取时按头结束符和 Content-Length 字节分帧，处理跨段头、正文半包与连续多包，不先按 UTF-8 解码。缺长度、冲突长度、超限或半包 EOF 不进入业务。重连重新注册，丢弃旧连接残帧和回调。[reconnect](traces.tsv) 的 @7、@8 是连接观察标识，未写入 SIP。

[本仓现有上级和下级](../../../../src/main/java/io/github/lunasaw/devicesimulator/v2/adapter/LoopbackPeerProtocolGateway.java) 使用 DatagramSocket，[序列化入口](../../../../src/main/java/io/github/lunasaw/devicesimulator/v2/adapter/LoopbackSipSupport.java) 传 UDP。[live.sip](sip/live.sip) 使用 TCP 信令与 UDP 媒体，媒体验证另见[媒体时序](media.md)。样例不代表现有网关能走 TCP。

## 寻址、业务响应与控制

- U 先核当前租约，设备级查询用 D/L 编码。通道操作使用该绑定的共享编码和实际注册地址。无明确通道或映射返回 `422 PRECONDITION`，已知未共享 `403 NOT_SHARED`，未获部署授权 `403 TARGET_DENIED`，均不发控制。无路由、超时、被拒按 UNREACHABLE、TIMEOUT、PEER_REJECTED 留证，不以本地缓存回填确认。
- 查询时 U → D/L 发 Query MESSAGE，D/L → U 回事务 200，再独立发 Response MESSAGE，U 回 200。[旧目录](../wire/catalog-query.sip)与[反向答复](../wire/catalog-response.sip)对照 [messages.sip](sip/messages.sip)。按上级、租约、代次、来源身份、CmdType、目标、SN 匹配。DeviceInfo、DeviceStatus、RecordInfo、MobilePosition 等同样单独等业务体。目录以 SumNum 和各批 Num 汇集，按通道去重。SN 706 下 page2 → page1 → page2 只得两项。只有 page1 或未收业务体时 complete=false，保留已收项。独立分支 empty 明确零项才 complete=true。SN 701、旧租约、其他上级或迟到批次不得混入。
- [PTZ](../wire/ptz-control.sip) 的 200 仅为事务证据，另查姿态。控制拒绝或重复不改物理状态。remoteDevice 的重启、校时、恢复出厂仅针对已确认的本地可控目标。回放/下载独立核录像窗口、游标和 [INFO 控制](../wire/playback-info.sip)，失败保留原位置。广播按通知与反向邀请关联，对讲逐方向取证。
- [SUBSCRIBE](../wire/subscribe-alarm.sip) → 受理 → [NOTIFY](../wire/notify-alarm.sip) → 200，按双方 tag、Event、Subscription-State 与有效期续订或 Expires=0 退订，终止通知后不得派新事件。独立报警 MESSAGE 与对话 NOTIFY 分记。撤权、到期和停机仅回收本代订阅。

## 外部入站与级联

[UDP 成功 INVITE](../wire/01-invite.sip) → [200](../wire/02-accepted.sip) → [ACK](../wire/03-ack.sip) → 媒体 → [BYE](../wire/04-bye.sip) → [200](../wire/05-released.sip)。另测 [488](../wire/02-rejected.sip) 与[失败 ACK](../wire/03-rejected-ack.sip)、[早期 CANCEL](sip/cancel.sip)。事务键为 runId、sceneId、bindingId、generation、Via branch、Call-ID、CSeq 数字与方法，成立后用双方 tag 锁定对话。

- 本地代外部上级发 query、play、PTZ、订阅或回放控制均为 `422 ROLE_MISMATCH`，无会话、无发送。真实入站不依赖视图。有效 INVITE 一次性登记内部 requestId、operationId、sessionId，initiatedBy=EXTERNAL_INBOUND，NEGOTIATING。无视图省略 labId，多个视图共享同一事实。operation/byRequest、session、timeline 可回查。提取标明 owner=PLATFORM、client=EXTERNAL，人工记录单列 MANUAL。
- [inbound](traces.tsv) 重传复用 200 和预留。ACK 前无 TX，有效 ACK 后 ACTIVE。迟到 CANCEL 不终止已成立对话。早期 CANCEL 先回 200，原邀请 487 后失败 ACK。拒绝、ACK 超时或早期取消释放预留。匹配 BYE、停机、断连、撤权、超时只清理自身媒体和计时器，核实后 RELEASED，记录 cleanup.local、remote、remaining。重复停止读原结果，旧代不能回收新会话。
- [lower.sip](sip/lower.sip) 中 L 为 34020000002000000009。甲、乙来源分别是 127.0.0.1 和 127.0.0.2，同用 5060。按身份、获准来源、连接与代次唯一匹配。源设备和 sourceChannelId → L 的 channelId → 各上级独立 bindingId 与共享编码。重排不换绑定，同上级不得重复。授权取有效源和 grants 交集，省略为全部有效源，空数组为零，未绑定无权。编码依次取 grant.gbId、sharedSources[].gbId、稳定分配值，绑定内唯一、20 位且映射不悬挂。
- 甲获 C1/C2，乙获 C2/C3。C2 分别公布 34020000001310000102 和 34020000001310000202。目录、查询、录像、PTZ、点播、语音、报警、订阅及通知都按本绑定解析。甲的目录不能出现 C3，越权控制在报文样例回 SIP 403。并行点播 C2 各持映射快照、游标、SSRC 与端口。撤甲 C2 只清甲侧对应代理、订阅和缓存，乙会话和共享物理姿态保留。
