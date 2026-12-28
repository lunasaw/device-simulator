# GB 能力与验收索引

由 [capabilities.yaml](../capabilities/capabilities.yaml) 生成，修改源后重新生成。设备 Mock 契约使用 Sip-Proxy 1.8.12 和 Onvif-Proxy 0.1.4。

状态范围见[两轮全量 Mock 报告](../acceptance/full-204.md)、[默认版本历史报告](../acceptance/device-report.md)和[历史基线](../acceptance/baseline.md)。按行查看归属和[开发阶段](../roadmap/implementation-phases.md)，测试与外部行单列。用例按[前置与清理](../acceptance/gb28181-cases.md)执行。

| 当前状态 | 条数 |
| --- | --- |
| 已实现且已验证 | 98 |
| 已实现但未验证 | 0 |
| 部分实现 | 0 |
| SDK已支持但未接入 | 0 |
| 实验分支已有 | 0 |
| 尚未实现 | 0 |
| 依赖上游扩展 | 0 |
| 不适用 | 0 |
| 待确认 | 0 |

## T-GB-REG · 国标接入

主阶段 1 · P0 · [设计](../protocols/gb28181/registration.md) · [任务](../roadmap/development-backlog.md#t-gb-reg)

| 编号 / 操作 | 归属 · 阶段 | 使用场景 | 实现位置 | 状态 / 证据 | 缺口或适用边界 | 验收用例与断言 |
| --- | --- | --- | --- | --- | --- | --- |
| GB-REG-001 UDP 注册 · REGISTER | 设备 · 1 | 设备上线 | GbBinding、GbEngine.manualRegister、V2 设备页注册与绑定选择 | 已实现且已验证 · 两轮 Mock · GbRegistrationContracts · TC-GB-REG-001 | 模拟注册上级、传输与时钟 | TC-GB-REG-001 Mock 契约核对UDP 注册核对 Contact、租期、事务完成与唯一在线身份。可选专项观察为对端确认 D7 Contact 和正租期且仅一条绑定 |
| GB-REG-002 摘要认证 · 401 Digest | 设备 · 1 | 设备注册 | GbEngine.authorization | 已实现且已验证 · 两轮 Mock · GbRegistrationContracts · TC-GB-REG-002 | 模拟注册上级、传输与时钟 | TC-GB-REG-002 Mock 契约核对两设备独立挑战与认证，拒绝不污染已注册设备。可选专项观察为双设备独立挑战及凭据，拒绝后不上线 |
| GB-REG-003 续期 · REGISTER refresh | 设备 · 1 | 设备保活 | GbBinding.maintain、GbEngine.untilRenewalNanos | 已实现且已验证 · 两轮 Mock · GbRegistrationContracts · TC-GB-REG-003 | 模拟注册上级、传输与时钟 | TC-GB-REG-003 Mock 契约核对心跳不推迟协商续期点，续期新事务完成后重新计算截止时间。可选专项观察为短租前发新事务，心跳不推迟续期 |
| GB-REG-004 心跳 · MESSAGE Keepalive | 设备 · 1 | 在线时间 | GbBinding.pauseHeartbeat、GbEngine.tick | 已实现且已验证 · 两轮 Mock · GbRegistrationContracts · TC-GB-REG-004 | 模拟注册上级、传输与时钟 | TC-GB-REG-004 Mock 契约核对三次心跳的身份、状态、递增序号和逐笔成功回执。可选专项观察为对端连续匹配至少三次身份和状态 |
| GB-REG-005 主动注销 · REGISTER expires=0 | 设备 · 1 | 设备离线 | GbBinding.logout、GbEngine.manualUnregister | 已实现且已验证 · 两轮 Mock · GbRegistrationContracts · TC-GB-REG-005 | 模拟注册上级、传输与时钟 | TC-GB-REG-005 Mock 契约核对注销挑战前后均为零租期，成功后停止心跳并释放绑定。可选专项观察为注销挑战后仍为零，对端绑定消失 |
| GB-REG-006 过期离线 · 租期与保活计时 | 设备 · 1 | 设备离线 | GbEngine.registered、GbService.withdraw | 已实现且已验证 · 两轮 Mock · GbDialogContracts · TC-GB-REG-006 | 模拟注册上级、传输与时钟 | TC-GB-REG-006 Mock 契约核对模拟租期到期使身份离线并清退原有媒体租约。可选专项观察为租期后查询不报在线，旧媒体停止 |
| GB-REG-007 网络恢复重连 · REGISTER | 设备 · 1 | 恢复在线 | GbBinding.lost、GbBinding.maintain | 已实现且已验证 · 两轮 Mock · GbRegistrationContracts · TC-GB-REG-007 | 模拟注册上级、传输与时钟 | TC-GB-REG-007 Mock 契约核对断线重连，显式注销后取消重试，再次注册分配新连接。可选专项观察为恢复后新注册，注销取消重试 |
| GB-REG-008 重复注册 · REGISTER CSeq | 设备 · 1 | 去重 | GbBinding.register、Devices.uniqueGb | 已实现且已验证 · 两轮 Mock · GbRegistrationContracts · TC-GB-REG-008 | 模拟注册上级、传输与时钟 | TC-GB-REG-008 Mock 契约核对并行重复注册、旧 CSeq 和重复成功响应不产生第二绑定。可选专项观察为重放旧 CSeq 不生成第二绑定 |
| GB-REG-009 TCP 信令 · REGISTER over TCP | 设备 · 1 | 持久连接 | GbTcp、GbEngine.acceptFrame、V2 SipTcpTransport、单外部上级固定源端口与断线重注册 | 已实现且已验证 · 两轮 Mock · GbRegistrationContracts · TC-GB-REG-009 | 持久连接按绑定管理，模拟分段与重连 | TC-GB-REG-009 Mock 契约核对TCP 分段、粘包、截断和重复长度校验，断线回收旧连接后重新注册。可选专项观察为分段信令正确重组，断线重注册旧连接回收 |
| GB-REG-010 版本互认 · X-GB-Ver | 设备 · 1 | 设备兼容 | GbEngine.registrationRequest、GbEngine.acceptFrame | 已实现且已验证 · 两轮 Mock · GbRegistrationContracts · TC-GB-REG-010 | 按配置选择版本，不自动降级 | TC-GB-REG-010 Mock 契约核对区分挑战和最终版本，缺失时保持 unknown。可选专项观察为401 和成功响应分别记录，缺失不猜 |
| GB-REG-011 中文信令 · GB18030 或 GB2312 | 设备 · 1 | 中文设备名 | GbXml.read、GbEngine.encodeXml | 已实现且已验证 · 两轮 Mock · GbRegistrationContracts · TC-GB-REG-011 | 模拟注册上级、传输与时钟 | TC-GB-REG-011 Mock 契约核对2016 和 2022 中文消息按字节计长并由接收端解析还原。可选专项观察为中文名跨包读回，长度按字节 |

## T-GB-QUERY · 设备信息与状态

主阶段 1 · P0 · [设计](../protocols/gb28181/query-and-catalog.md) · [任务](../roadmap/development-backlog.md#t-gb-query)

| 编号 / 操作 | 归属 · 阶段 | 使用场景 | 实现位置 | 状态 / 证据 | 缺口或适用边界 | 验收用例与断言 |
| --- | --- | --- | --- | --- | --- | --- |
| GB-QUERY-001 设备信息 · DeviceInfo | 设备 · 1 | query-info | GbCommands.query、DeviceInfo | 已实现且已验证 · 两轮 Mock · GbControlContracts · TC-GB-QUERY-001 | 内存 SIP 对端和设备快照 | TC-GB-QUERY-001 Mock 契约核对按 GB18030 回读中文名称、型号、通道数，拒绝未知编号与重复 SN。可选专项观察为SN、型号、中文名和通道数一致 |
| GB-QUERY-002 基本状态 · DeviceStatus | 设备 · 1 | query-status | GbCommands.query | 已实现且已验证 · 两轮 Mock · GbControlContracts · TC-GB-QUERY-002 | 内存 SIP 对端和设备快照 | TC-GB-QUERY-002 Mock 契约核对通道离线时状态变为 OFFLINE 和 ERROR，未知通道无业务应答。可选专项观察为在线取回同 SN 和状态，掉线不误报 |
| GB-QUERY-003 动态状态 · DeviceStatus | 设备 · 3 | 布防故障状态 | GbCommands.query、DeviceMedia.recording | 已实现且已验证 · 两轮 Mock · GbControlContracts · TC-GB-QUERY-003 | 内存 SIP 对端和设备快照 | TC-GB-QUERY-003 Mock 契约核对录制、撤防和报警后读回动态状态，录像不串通道。可选专项观察为录像和布防改变后反查对应字段 |
| GB-QUERY-004 看守位查询 · HomePositionQuery | 设备 · 3 | 设备扩展日志 | GbPtz.read、CameraHead.tick | 已实现且已验证 · 两轮 Mock · GbControlContracts · TC-GB-QUERY-004 | 内存 SIP 对端和设备快照 | TC-GB-QUERY-004 Mock 契约核对拒绝未定义的看守点，启用后回读目标与间隔，到期回位。可选专项观察为看守位启停各返回同 SN 的业务应答，再读回启用、间隔与目标位 |
| GB-QUERY-005 存储卡状态 · SDCardStatus | 设备 · 3 | 存储状态日志 | GbCommands.query、DeviceMedia.storage | 已实现且已验证 · 两轮 Mock · GbControlContracts · TC-GB-QUERY-005 | 内存 SIP 对端和设备快照 | TC-GB-QUERY-005 Mock 契约核对模拟缺卡、占用和满盘故障，核对容量、非负余量和错误状态。可选专项观察为写入后余量变化，故障状态可见 |

## T-GB-CATALOG · 多通道目录

主阶段 1 · P0 · [设计](../protocols/gb28181/query-and-catalog.md) · [任务](../roadmap/development-backlog.md#t-gb-catalog)

| 编号 / 操作 | 归属 · 阶段 | 使用场景 | 实现位置 | 状态 / 证据 | 缺口或适用边界 | 验收用例与断言 |
| --- | --- | --- | --- | --- | --- | --- |
| GB-CATALOG-001 单通道目录 · Catalog | 设备 · 1 | query-catalog | GbCommands.catalogItem | 已实现且已验证 · 两轮 Mock · GbControlContracts · TC-GB-CATALOG-001 | 模拟目录查询和通知事务，已移除编号在同一代内保留 | TC-GB-CATALOG-001 Mock 契约核对独立目录核对通道和父设备编号，缺失通道返回 404。可选专项观察为D7 独立返回 C1 及正确 ParentID |
| GB-CATALOG-002 多通道 NVR · Catalog DeviceList | 设备 · 1 | 通道管理 | GbCommands.query、GbCommands.catalogItem | 已实现且已验证 · 两轮 Mock · GbControlContracts · TC-GB-CATALOG-002 | 模拟目录查询和通知事务，已移除编号在同一代内保留 | TC-GB-CATALOG-002 Mock 契约核对NVR 按目标与全量查询交叉核对父子归属、在线状态和码流列表。可选专项观察为多通道父子及 ON/OFF 与设备台账一致 |
| GB-CATALOG-003 目录分批 · Catalog SumNum/Num | 设备 · 1 | 目录同步 | GbCommands.pages、GbService.batch | 已实现且已验证 · 两轮 Mock · GbControlContracts · TC-GB-CATALOG-003 | 模拟目录查询和通知事务，已移除编号在同一代内保留 | TC-GB-CATALOG-003 Mock 契约核对冻结三批同 SN 目录，逐批确认才续发，拒绝时中止并计数，空集不带列表。可选专项观察为逐批收到 SIP 200 后发送且同 SN，空集无列表 |
| GB-CATALOG-004 目录变更 · ADD/DEL/UPDATE | 设备 · 3 | 通道增删改 | VirtualDevice.update、GbEvents | 已实现且已验证 · 两轮 Mock · GbControlContracts · TC-GB-CATALOG-004 | 模拟目录查询和通知事务，已移除编号在同一代内保留 | TC-GB-CATALOG-004 Mock 契约核对目录增删改与单通道回读一致，重复状态无新增通知。可选专项观察为增删改回读差异，重复消息不多增 |
| GB-CATALOG-005 通道状态通知 · ON/OFF/VLOST/DEFECT | 设备 · 3 | 通道在线 | GbEvents.catalog | 已实现且已验证 · 两轮 Mock · GbControlContracts · TC-GB-CATALOG-005 | 模拟目录查询和通知事务，已移除编号在同一代内保留 | TC-GB-CATALOG-005 Mock 契约核对视频丢失、存储故障和上下线按通道生成 VLOST、DEFECT、OFF、ON 差量。可选专项观察为视频丢失与恢复更新目标通道 |

## T-GB-LIVE · 直播协商

主阶段 2 · P0 · [设计](../protocols/gb28181/live-stream.md) · [任务](../roadmap/development-backlog.md#t-gb-live)

| 编号 / 操作 | 归属 · 阶段 | 使用场景 | 实现位置 | 状态 / 证据 | 缺口或适用边界 | 验收用例与断言 |
| --- | --- | --- | --- | --- | --- | --- |
| GB-LIVE-001 实时邀请 · INVITE Play | 设备 · 2 | live/start | GbOffer.parse、GbDialogs.handle | 已实现且已验证 · 两轮 Mock · GbDialogContracts · TC-GB-LIVE-001 | 信令和 PS/RTP 使用内存对端，编码器输出合成访问单元 | TC-GB-LIVE-001 Mock 契约核对合法 INVITE 获得设备 tag 和匹配 SDP，协商本地动态端口。可选专项观察为合法请求获得 SDP 及设备 tag |
| GB-LIVE-002 确认开流 · ACK | 设备 · 2 | 播放会话 | GbDialogs.answer、GbDialogs.handle | 已实现且已验证 · 两轮 Mock · GbDialogContracts · TC-GB-LIVE-002 | 信令和 PS/RTP 使用内存对端，编码器输出合成访问单元 | TC-GB-LIVE-002 Mock 契约核对错误 tag 的 ACK 无效，匹配和重复 ACK 只提交一个发送者。可选专项观察为ACK 前静默，匹配后仅一个发送者 |
| GB-LIVE-003 主动停播 · BYE | 设备 · 2 | live/stop | GbDialogs.remove、Stream.finish | 已实现且已验证 · 两轮 Mock · GbDialogContracts · TC-GB-LIVE-003 | 信令和 PS/RTP 使用内存对端，编码器输出合成访问单元 | TC-GB-LIVE-003 Mock 契约核对BYE 后会话与输出端口释放、发送速率清零。可选专项观察为停流静默且源端口可重绑 |
| GB-LIVE-004 早期取消 · CANCEL | 设备 · 2 | 撤销点播 | GbDialogs.reserve、GbDialogs.fail | 已实现且已验证 · 两轮 Mock · GbDialogContracts · TC-GB-LIVE-004 | 信令和 PS/RTP 使用内存对端，编码器输出合成访问单元 | TC-GB-LIVE-004 Mock 契约核对预留期间 CANCEL 返回 200 和 487，迟到的端口分配立即回收。可选专项观察为预留中撤销返回 200 与 INVITE 487，迟到分配回收 |
| GB-LIVE-005 媒体标识 · SDP y= SSRC | 设备 · 2 | ZLM 收流 | GbOffer.parse、DeviceMedia.open | 已实现且已验证 · 两轮 Mock · GbDialogContracts · TC-GB-LIVE-005 | 信令和 PS/RTP 使用内存对端，编码器输出合成访问单元 | TC-GB-LIVE-005 Mock 契约核对RTP 包头 SSRC 与十进制协商值一致，零值、错位、错误历史位拒绝。可选专项观察为包头 SSRC 等于协商数值且拒绝异常值 |
| GB-LIVE-006 动态端口和分端口 · SDP m=、Via | 设备 · 2 | 媒体节点 | GbSettings、GbEngine.acceptFrame、V2 DeploymentPolicy、ResourceRegistry、RtpSockets | 已实现且已验证 · 两轮 Mock · GbDialogContracts · TC-GB-LIVE-006 | 信令和 PS/RTP 使用内存对端，编码器输出合成访问单元 | TC-GB-LIVE-006 Mock 契约核对动态端口严格限制目标地址与范围，注册事务拒绝独立命令端口回执。可选专项观察为范围外拒绝，命令端口不能确认注册 |
| GB-LIVE-007 UDP 直播 · PS/90000 H.264 | 设备 · 2 | 实时预览 | GbOffer、Transport.Udp | 已实现且已验证 · 两轮 Mock · GbDialogContracts · TC-GB-LIVE-007 | 信令和 PS/RTP 使用内存对端，编码器输出合成访问单元 | TC-GB-LIVE-007 Mock 契约核对UDP 模拟接收端重组跨编码块的 PS 帧，序号与 90 kHz 时钟连续。可选专项观察为跨循环顺序和钟连续，独立解码变化帧 |
| GB-LIVE-008 设备主动 TCP · setup:active | 设备 · 2 | TCP 收流 | GbOffer、Transport.Tcp | 已实现且已验证 · 两轮 Mock · GbDialogContracts · TC-GB-LIVE-008 | 信令和 PS/RTP 使用内存对端，编码器输出合成访问单元 | TC-GB-LIVE-008 Mock 契约核对上级 passive 对应设备主动 TCP，核对目标、媒体帧和释放。可选专项观察为设备连接获准被动端并解码 |
| GB-LIVE-009 设备被动 TCP · setup:passive | 设备 · 2 | TCP 收流 | GbOffer、Transport.Tcp | 已实现且已验证 · 两轮 Mock · GbDialogContracts · TC-GB-LIVE-009 | 信令和 PS/RTP 使用内存对端，编码器输出合成访问单元 | TC-GB-LIVE-009 Mock 契约核对上级 active 对应设备被动 TCP，核对 SDP、媒体帧和释放。可选专项观察为上级主动连接授权端口，结束可重绑 |
| GB-LIVE-010 传输质量反馈 · RTCP SR/RR | 设备 · 2 | 媒体监控 | GbOffer、Transport、Rtcp、Stream | 已实现且已验证 · 两轮 Mock · GbDialogContracts · TC-GB-LIVE-010 | 信令和 PS/RTP 使用内存对端，编码器输出合成访问单元 | TC-GB-LIVE-010 Mock 契约核对协商 RTCP 端口，发送报告映射原包时间戳，接收报告读回丢包与抖动。可选专项观察为发送时钟映射正确，丢包可观测 |
| GB-LIVE-011 主辅切换 · streamnumber 或 streamprofile | 设备 · 2 | 预览选择 | GbOffer、DeviceMedia.source | 已实现且已验证 · 两轮 Mock · GbDialogContracts · TC-GB-LIVE-011 | 信令和 PS/RTP 使用内存对端，编码器输出合成访问单元 | TC-GB-LIVE-011 Mock 契约核对同一通道默认主流与 streamnumber 子流映射至各自编码源。可选专项观察为两档分别解出正确画面和分辨率 |
| GB-LIVE-012 HEVC 视频 · PS 内 H.265 | 设备 · 2 | 高效视频 | Video、Packets.ps | 已实现且已验证 · 两轮 Mock · GbDialogContracts · TC-GB-LIVE-012 | 信令和 PS/RTP 使用内存对端，编码器输出合成访问单元 | TC-GB-LIVE-012 Mock 契约核对HEVC 主流经 PS 封装由 Mock 接收端识别关键帧。可选专项观察为独立解码确认 HEVC 和参数集 |
| GB-LIVE-013 多路并发 · 多 INVITE | 设备 · 2 | 并发预览 | GbDialogs、DeviceMedia.open | 已实现且已验证 · 两轮 Mock · GbDialogContracts · TC-GB-LIVE-013 | 信令和 PS/RTP 使用内存对端，编码器输出合成访问单元 | TC-GB-LIVE-013 Mock 契约核对双会话端口、SSRC 和发送游标隔离，停止一路后另一路继续输出。可选专项观察为两路同时解码，停一路另一路连续 |
| GB-LIVE-014 重播与去重 · 新旧 Call-ID | 设备 · 2 | 立即重播 | GbService.tx、GbDialogs.handle | 已实现且已验证 · 两轮 Mock · GbDialogContracts · TC-GB-LIVE-014 | 信令和 PS/RTP 使用内存对端，编码器输出合成访问单元 | TC-GB-LIVE-014 Mock 契约核对重复邀请复用回执，重开后旧 ACK 与 BYE 不影响新会话。可选专项观察为迟到 ACK 和 BYE 不影响新流 |
| GB-LIVE-015 握手超时 · INVITE 无 ACK | 设备 · 2 | 失败回收 | GbDialogs.tick、Stream.watch | 已实现且已验证 · 两轮 Mock · GbDialogContracts · TC-GB-LIVE-015 | 信令和 PS/RTP 使用内存对端，编码器输出合成访问单元 | TC-GB-LIVE-015 Mock 契约核对ACK 截止后释放名额与端口，迟到 ACK 不再开流。可选专项观察为超时后名额及端口均释放 |
| GB-LIVE-016 断流恢复 · BYE 或重邀 | 设备 · 2 | 播放恢复 | GbDialogs.tick、Stream.watch | 已实现且已验证 · 两轮 Mock · GbDialogContracts · TC-GB-LIVE-016 | 信令和 PS/RTP 使用内存对端，编码器输出合成访问单元 | TC-GB-LIVE-016 Mock 契约核对断源后原租约失效，恢复后仅新邀请拥有会话。可选专项观察为断源可见，旧流清理后新邀请可解码 |

## T-GB-PLAYBACK · 国标回放

主阶段 2 · P0 · [设计](../protocols/gb28181/recording-and-playback.md) · [任务](../roadmap/development-backlog.md#t-gb-playback)

| 编号 / 操作 | 归属 · 阶段 | 使用场景 | 实现位置 | 状态 / 证据 | 缺口或适用边界 | 验收用例与断言 |
| --- | --- | --- | --- | --- | --- | --- |
| GB-PLAYBACK-001 录像检索 · RecordInfo | 设备 · 2 | playback/records | GbCommands.query、DeviceMedia.query、V2 GbRecordingWindow、按设备时区查询 | 已实现且已验证 · 两轮 Mock · GbDialogContracts · TC-GB-PLAYBACK-001 | 预置跨日片段、模拟时钟与内存接收端 | TC-GB-PLAYBACK-001 Mock 契约核对通道地址校验，同 SN 返回时间窗内相交的两段录像。可选专项观察为按通道和时间交集回同 SN |
| GB-PLAYBACK-002 录像分页 · RecordList Num | 设备 · 2 | 录像列表 | GbCommands.pages、GbService.batch | 已实现且已验证 · 两轮 Mock · GbDialogContracts · TC-GB-PLAYBACK-002 | 预置跨日片段、模拟时钟与内存接收端 | TC-GB-PLAYBACK-002 Mock 契约核对逐页核对总数、条数、顺序和重传一致性，失败回执中断后续分页并计数。可选专项观察为核同 SN、总数及各批条目，重传内容一致，缺批或超时留未完成结果 |
| GB-PLAYBACK-003 空洞与跨日 · RecordInfo 时间窗 | 设备 · 2 | 录像时间轴 | GbCommands.millis、Archive.select | 已实现且已验证 · 两轮 Mock · GbDialogContracts · TC-GB-PLAYBACK-003 | 预置跨日片段、模拟时钟与内存接收端 | TC-GB-PLAYBACK-003 Mock 契约核对跨 UTC 日期区间可检索，紧邻末段右边界的空窗返回零条。可选专项观察为空窗 SumNum=0，跨日两段内容正确 |
| GB-PLAYBACK-004 录像回放 · INVITE Playback | 设备 · 2 | playback/start | GbOffer、GbDialogs、Archive.retain | 已实现且已验证 · 两轮 Mock · GbDialogContracts · TC-GB-PLAYBACK-004 | 预置跨日片段、模拟时钟与内存接收端 | TC-GB-PLAYBACK-004 Mock 契约核对核对回放时间窗、每帧 PS 结构、时钟、末帧内容时间。可选专项观察为指定窗口解码时间标记正确 |
| GB-PLAYBACK-005 文件下载 · INVITE Download | 设备 · 2 | 独立下载验收 | GbOffer、Stream.video | 已实现且已验证 · 两轮 Mock · GbDialogContracts · TC-GB-PLAYBACK-005 | 预置跨日片段、模拟时钟与内存接收端 | TC-GB-PLAYBACK-005 Mock 契约核对跨片段下载重组 320 个模拟访问单元，核对总字节和末帧。可选专项观察为文件可完整解码，大小和末帧可核验 |
| GB-PLAYBACK-006 暂停 · INFO PAUSE | 设备 · 2 | PLAY_RESUME | GbDialogs.control、Stream.control | 已实现且已验证 · 两轮 Mock · GbDialogContracts · TC-GB-PLAYBACK-006 | 预置跨日片段、模拟时钟与内存接收端 | TC-GB-PLAYBACK-006 Mock 契约核对INFO 暂停期间推进虚拟时钟 500 毫秒，时标不前进且无包。可选专项观察为暂停后无新媒体且时标冻结 |
| GB-PLAYBACK-007 续播 · INFO PLAY now | 设备 · 2 | PLAY_NOW | GbDialogs.control、Stream.control | 已实现且已验证 · 两轮 Mock · GbDialogContracts · TC-GB-PLAYBACK-007 | 预置跨日片段、模拟时钟与内存接收端 | TC-GB-PLAYBACK-007 Mock 契约核对原位置续播保留倍速，未跳过首帧。可选专项观察为首帧承接暂停点，原速率不丢 |
| GB-PLAYBACK-008 快放 · PLAY Scale | 设备 · 2 | PLAY_SPEED | GbDialogs.control、Stream.video | 已实现且已验证 · 两轮 Mock · GbDialogContracts · TC-GB-PLAYBACK-008 | 预置跨日片段、模拟时钟与内存接收端 | TC-GB-PLAYBACK-008 Mock 契约核对两倍速下 20 帧的首末包间隔为 950 毫秒。可选专项观察为2 倍下内容推进与墙钟比约 2 |
| GB-PLAYBACK-009 慢放 · PLAY Scale | 设备 · 2 | PLAY_SPEED | GbDialogs.control、Stream.video | 已实现且已验证 · 两轮 Mock · GbDialogContracts · TC-GB-PLAYBACK-009 | 预置跨日片段、模拟时钟与内存接收端 | TC-GB-PLAYBACK-009 Mock 契约核对半速下 20 帧的首末包间隔为 3800 毫秒。可选专项观察为0.5 倍下内容推进与墙钟比约 0.5 |
| GB-PLAYBACK-010 拖动定位 · PLAY Range | 设备 · 2 | PLAY_RANGE | GbDialogs.control、Stream.control | 已实现且已验证 · 两轮 Mock · GbDialogContracts · TC-GB-PLAYBACK-010 | 预置跨日片段、模拟时钟与内存接收端 | TC-GB-PLAYBACK-010 Mock 契约核对拖动至第 60 秒，越界请求返回 400，保留末段 20 帧。可选专项观察为偏移 60 秒命中目标画面，越界不移动 |
| GB-PLAYBACK-011 回放结束 · MediaStatus 121 | 设备 · 2 | 历史会话关闭 | GbDialogs.end、Stream.video | 已实现且已验证 · 两轮 Mock · GbDialogContracts · TC-GB-PLAYBACK-011 | 预置跨日片段、模拟时钟与内存接收端 | TC-GB-PLAYBACK-011 Mock 契约核对自然结束只发送一次 121 通知，同通道直播继续。可选专项观察为仅自然结束时在原 INVITE 对话内通知一次，旁路直播不受影响 |
| GB-PLAYBACK-012 下载结束 · MediaStatus 121 | 设备 · 2 | 独立下载验收 | GbDialogs.end、Stream.video | 已实现且已验证 · 两轮 Mock · GbDialogContracts · TC-GB-PLAYBACK-012 | 预置跨日片段、模拟时钟与内存接收端 | TC-GB-PLAYBACK-012 Mock 契约核对完整下载仅末段完成后发出 121 通知，中断下载无完成回执。可选专项观察为仅最后一段完成后在原 INVITE 对话内通知，残缺文件失败 |
| GB-PLAYBACK-013 主动停止 · INFO TEARDOWN 或 BYE | 设备 · 2 | playback/stop | GbDialogs.control、GbDialogs.remove | 已实现且已验证 · 两轮 Mock · GbDialogContracts · TC-GB-PLAYBACK-013 | 预置跨日片段、模拟时钟与内存接收端 | TC-GB-PLAYBACK-013 Mock 契约核对BYE 先于 EOF，迟到回调不会生成完成通知。可选专项观察为先停后到 EOF 回调不重复通知 |

## T-GB-CONFIG · 配置与远控

主阶段 3 · P1 · [设计](../protocols/gb28181/device-control.md) · [任务](../roadmap/development-backlog.md#t-gb-config)

| 编号 / 操作 | 归属 · 阶段 | 使用场景 | 实现位置 | 状态 / 证据 | 缺口或适用边界 | 验收用例与断言 |
| --- | --- | --- | --- | --- | --- | --- |
| GB-CONFIG-001 设备配置查询 · ConfigDownload | 设备 · 1 | config/download | GbCommands.query | 已实现且已验证 · 两轮 Mock · GbControlContracts · TC-GB-CONFIG-001 | 按设备映射范围核对命令与回读 | TC-GB-CONFIG-001 Mock 契约核对读取 BasicParam 名称和注册心跳参数，拒绝未知配置类别。可选专项观察为BasicParam 与运行版本对应 |
| GB-CONFIG-002 基础参数修改 · Control DeviceConfig | 设备 · 3 | config/set | GbCommands.control、VirtualDevice.configure | 已实现且已验证 · 两轮 Mock · GbControlContracts · TC-GB-CONFIG-002 | 按设备映射范围核对命令与回读 | TC-GB-CONFIG-002 Mock 契约核对配置整组校验，非法租期不改名，模拟重启后从保存快照回读。可选专项观察为改名写后读回，重启保留，非法值整组拒绝 |
| GB-CONFIG-003 远程重启 · TeleBoot Boot | 设备 · 3 | device-cmd/reboot | GbService.message、VirtualDevice.Boot.reboot | 已实现且已验证 · 两轮 Mock · GbControlContracts · TC-GB-CONFIG-003 | 按设备映射范围核对命令与回读 | TC-GB-CONFIG-003 Mock 契约核对TeleBoot 在应答后调用重启端口，原事务及同 SN 重放均只重启一次。可选专项观察为重复控制只增一代，重注册后身份一致 |
| GB-CONFIG-004 布防 · GuardCmd SetGuard | 设备 · 3 | device-cmd/guard | GbCommands.control、VirtualDevice.Boot.change | 已实现且已验证 · 两轮 Mock · GbControlContracts · TC-GB-CONFIG-004 | 按设备映射范围核对命令与回读 | TC-GB-CONFIG-004 Mock 契约核对目标布防后状态可查，运动侦测经主动报警端口发出。可选专项观察为结果成功后状态可读，注入事件可达 |
| GB-CONFIG-005 撤防 · GuardCmd ResetGuard | 设备 · 3 | device-cmd/guard | GbCommands.control、VirtualDevice.Boot.change | 已实现且已验证 · 两轮 Mock · GbControlContracts · TC-GB-CONFIG-005 | 按设备映射范围核对命令与回读 | TC-GB-CONFIG-005 Mock 契约核对撤防只影响指定通道，抑制后续主动报警，拒绝无效命令。可选专项观察为撤防后指定布防类事件被抑制 |
| GB-CONFIG-006 报警复位 · AlarmCmd ResetAlarm | 设备 · 3 | alarm/control | GbCommands.control、GbEvents | 已实现且已验证 · 两轮 Mock · GbControlContracts · TC-GB-CONFIG-006 | 仅支持已映射的报警类型 | TC-GB-CONFIG-006 Mock 契约核对按通道、方式及类型复位锁存，其他报警保留，未知组合被拒绝。可选专项观察为仅匹配方式和类型的锁存被清除 |
| GB-CONFIG-007 启动手动录像 · RecordCmd Record | 设备 · 3 | record/start | GbCommands.control、Archive.start | 已实现且已验证 · 两轮 Mock · GbControlContracts · TC-GB-CONFIG-007 | 按设备映射范围核对命令与回读 | TC-GB-CONFIG-007 Mock 契约核对手录指令仅打开一次模拟写入端口，重复投递不建新段，拒绝子码流。可选专项观察为响应后写入量递增，重复请求不重复建段 |
| GB-CONFIG-008 停止手动录像 · RecordCmd StopRecord | 设备 · 3 | record/stop | GbCommands.control、Archive.cancel | 已实现且已验证 · 两轮 Mock · GbControlContracts · TC-GB-CONFIG-008 | 按设备映射范围核对命令与回读 | TC-GB-CONFIG-008 Mock 契约核对停录后读取模拟封口片段起止时间，按通道和录像类型隔离。可选专项观察为封口后检索到本段并解码末帧 |
| GB-CONFIG-009 强制关键帧 · IFrameCmd | 设备 · 3 | 独立对端 | DeviceMedia.keyframe、Stream.control / video | 已实现且已验证 · 两轮 Mock · GbControlContracts · TC-GB-CONFIG-009 | 限当前直播的随机访问点 | TC-GB-CONFIG-009 Mock 契约核对标准和兼容拼写分别到达关键帧端口，非 SDK 档兼容拼写及离线请求被拒绝。可选专项观察为标准指令与兼容指令分别取到新关键帧 |
| GB-CONFIG-010 录像计划 · DeviceConfig VideoRecordPlan | 设备 · 3 | 设备参数扩展 | GbPlan、VirtualDevice.Boot.change、Archive.schedule | 已实现且已验证 · 两轮 Mock · GbControlContracts · TC-GB-CONFIG-010 | 按设备映射范围核对命令与回读 | TC-GB-CONFIG-010 Mock 契约核对跨午夜录像计划下发 UTC 时段，校验拒绝与调度回滚，恢复后滚动到下周并可取消。可选专项观察为跨日计划定时开停并生成两侧正确时间索引 |

## T-GB-PTZ · 云台、镜头和预置位

主阶段 3 · P1 · [设计](../protocols/gb28181/ptz.md) · [任务](../roadmap/development-backlog.md#t-gb-ptz)

| 编号 / 操作 | 归属 · 阶段 | 使用场景 | 实现位置 | 状态 / 证据 | 缺口或适用边界 | 验收用例与断言 |
| --- | --- | --- | --- | --- | --- | --- |
| GB-PTZ-001 基础方向 · PTZCmd 01/02/04/08 | 设备 · 3 | ptz/control | GbPtz.decode、CameraHead.tick、V2 LoopbackDeviceProtocolGateway、设备地址与通道编码校验 | 已实现且已验证 · 两轮 Mock · GbControlContracts · TC-GB-PTZ-001 | 内存云台、镜头和预置配置 | TC-GB-PTZ-001 Mock 契约核对四方向真实指令驱动云台至限位，另一轴和其他通道不动，坏校验被拒绝。可选专项观察为四方向分别改变目标轴并受限位保护 |
| GB-PTZ-002 组合方向 · PTZCmd 方向位组合 | 设备 · 3 | ptz/control | GbPtz.decode、CameraHead.tick | 已实现且已验证 · 两轮 Mock · GbControlContracts · TC-GB-PTZ-002 | 内存云台、镜头和预置配置 | TC-GB-PTZ-002 Mock 契约核对斜向向量按不同速度移动两轴，左右和上下冲突均拒绝。可选专项观察为斜向同时改变两轴，反向冲突拒绝 |
| GB-PTZ-003 变倍 · PTZCmd 10/20 | 设备 · 3 | ptz/control | GbPtz.decode、CameraHead.tick | 已实现且已验证 · 两轮 Mock · GbControlContracts · TC-GB-PTZ-003 | 内存云台、镜头和预置配置 | TC-GB-PTZ-003 Mock 契约核对变倍按高四位速度单调放大和缩小，双向限位及冲突命令均生效。可选专项观察为放大缩小单调且不越界 |
| GB-PTZ-004 聚焦 · PTZCmd 41/42 | 设备 · 3 | 独立对端 | GbPtz.decode、CameraHead.tick | 已实现且已验证 · 两轮 Mock · GbControlContracts · TC-GB-PTZ-004 | 内存云台、镜头和预置配置 | TC-GB-PTZ-004 Mock 契约核对聚焦正反向改变焦点，FI 停止后保持，拒绝双向冲突。可选专项观察为方向反转后焦点反向，40 停止 |
| GB-PTZ-005 光圈 · PTZCmd 44/48 | 设备 · 3 | 独立对端 | GbPtz.decode、CameraHead.tick | 已实现且已验证 · 两轮 Mock · GbControlContracts · TC-GB-PTZ-005 | 内存云台、镜头和预置配置 | TC-GB-PTZ-005 Mock 契约核对光圈开合改变镜头读数且不影响方位与焦点，拒绝冲突位。可选专项观察为开合改变目标字段且不改变方位 |
| GB-PTZ-006 停止 · PTZCmd 00/40 | 设备 · 3 | ptz/stop | GbPtz.decode、CameraHead.stop | 已实现且已验证 · 两轮 Mock · GbControlContracts · TC-GB-PTZ-006 | 内存云台、镜头和预置配置 | TC-GB-PTZ-006 Mock 契约核对00 停 PTZ 保留 FI，40 停 FI 保留 PTZ，跨看门狗期限姿态稳定。可选专项观察为停后两次读数相同，旧定时器无效 |
| GB-PTZ-007 设置预置位 · PTZCmd 81 | 设备 · 3 | ptz/preset | GbPtz.decode、CameraHead.command | 已实现且已验证 · 两轮 Mock · GbControlContracts · TC-GB-PTZ-007 | 内存云台、镜头和预置配置 | TC-GB-PTZ-007 Mock 契约核对同编号覆盖保留令牌，重复设置不重复保存，重建机头后预置位仍可读。可选专项观察为同编号再次设置只更新一次 |
| GB-PTZ-008 预置位查询 · PresetQuery | 设备 · 3 | query-preset | GbPtz.read | 已实现且已验证 · 两轮 Mock · GbControlContracts · TC-GB-PTZ-008 | 内存云台、镜头和预置配置 | TC-GB-PTZ-008 Mock 契约核对分通道核对预置位编号、名称和列表数量，其他通道无该项。可选专项观察为编号和名称与保存结果一致，空通道也返回 SumNum 和带 Num 的 PresetList |
| GB-PTZ-009 调用预置位 · PTZCmd 82 | 设备 · 3 | ptz/preset | GbPtz.decode、CameraHead.go | 已实现且已验证 · 两轮 Mock · GbControlContracts · TC-GB-PTZ-009 | 内存云台、镜头和预置配置 | TC-GB-PTZ-009 Mock 契约核对偏离后调用预置位，读回保存的水平角、垂直角与倍率。可选专项观察为离开后调用回到保存位置和倍率 |
| GB-PTZ-010 删除预置位 · PTZCmd 83 | 设备 · 3 | ptz/preset | GbPtz.decode、CameraHead.command | 已实现且已验证 · 两轮 Mock · GbControlContracts · TC-GB-PTZ-010 | 内存云台、镜头和预置配置 | TC-GB-PTZ-010 Mock 契约核对拒绝删除巡航引用点，解除引用后可删除，再调用被拒且不移动。可选专项观察为删除后列表无此项，再调用不移动 |
| GB-PTZ-011 巡航 · PTZCmd 84 至 88 | 设备 · 3 | 独立对端 | GbPtz.decode、CameraHead.tick | 已实现且已验证 · 两轮 Mock · GbControlContracts · TC-GB-PTZ-011 | 内存云台、镜头和预置配置 | TC-GB-PTZ-011 Mock 契约核对双点巡航按序驻留并到达，停止后不再切点，拒绝未知组。可选专项观察为按序访问两点，驻留可量测，停止无后续动作 |
| GB-PTZ-012 自动扫描 · PTZCmd 89/8A | 设备 · 3 | 独立对端 | GbPtz.decode、CameraHead.tick | 已实现且已验证 · 两轮 Mock · GbControlContracts · TC-GB-PTZ-012 | 内存云台、镜头和预置配置 | TC-GB-PTZ-012 Mock 契约核对缺扫描边界时拒绝启动，设定后两端换向并可停止。可选专项观察为到左右边界换向且停止生效 |
| GB-PTZ-013 辅助开关 · PTZCmd 8C/8D | 设备 · 3 | 独立对端 | GbPtz.decode、CameraHead.command | 已实现且已验证 · 两轮 Mock · GbControlContracts · TC-GB-PTZ-013 | 内存云台、镜头和预置配置 | TC-GB-PTZ-013 Mock 契约核对重复辅助开关指令幂等，关闭可读，编号零被拒绝。可选专项观察为指定开关正确变化，重复包不重复步进 |
| GB-PTZ-014 巡航信息 · CruiseTrackListQuery、CruiseTrackQuery | 设备 · 3 | 轨迹日志 | GbPtz.read | 已实现且已验证 · 两轮 Mock · GbControlContracts · TC-GB-PTZ-014 | 内存云台、镜头和预置配置 | TC-GB-PTZ-014 Mock 契约核对巡航总表与明细组名、点序、驻留和速度一致，其他通道不泄露。可选专项观察为列表与轨迹明细点序一致，查询速度为 1 至 15 |
| GB-PTZ-015 精准位置 · PTZPosition | 设备 · 3 | 设备扩展状态 | GbPtz.position | 已实现且已验证 · 两轮 Mock · GbControlContracts · TC-GB-PTZ-015 | 内存云台、镜头和预置配置 | TC-GB-PTZ-015 Mock 契约核对运动中精确位置按角度和倍率读回，停止后三个轴保持稳定。可选专项观察为运动中变化，停止后稳定 |

## T-GB-EVENT · 事件与订阅

主阶段 3 · P1 · [设计](../protocols/gb28181/subscription-and-events.md) · [任务](../roadmap/development-backlog.md#t-gb-event)

| 编号 / 操作 | 归属 · 阶段 | 使用场景 | 实现位置 | 状态 / 证据 | 缺口或适用边界 | 验收用例与断言 |
| --- | --- | --- | --- | --- | --- | --- |
| GB-EVENT-001 目录订阅 · SUBSCRIBE Catalog | 设备 · 3 | device/subscription/toggle | GbEvents.subscribe、GbEvents.catalog | 已实现且已验证 · 两轮 Mock · GbControlContracts · TC-GB-EVENT-001 | 模拟订阅者、事件分发与定时器 | TC-GB-EVENT-001 Mock 契约核对目录首包只报异常，状态不变无新增，单次多页通知仅末页终止。可选专项观察为首次通知异常目录，后续只发差量 |
| GB-EVENT-002 报警订阅 · SUBSCRIBE Alarm | 设备 · 3 | device/subscription/toggle | GbBindings、GbEvents.subscribe / alarm | 已实现且已验证 · 两轮 Mock · GbControlContracts · TC-GB-EVENT-002 | 模拟订阅者、事件分发与定时器 | TC-GB-EVENT-002 Mock 契约核对两个上级按方式、类型、优先级、通道和半开时间窗独立筛选告警。可选专项观察为两个上级不同筛选，各自只收符合条件事件 |
| GB-EVENT-003 移动订阅 · SUBSCRIBE MobilePosition | 设备 · 3 | device/subscription/toggle | GbEvents.reportPosition | 已实现且已验证 · 两轮 Mock · GbControlContracts · TC-GB-EVENT-003 | 模拟订阅者、事件分发与定时器 | TC-GB-EVENT-003 Mock 契约核对移动位置双周期分别触发，取消短周期后长周期仍按原时刻通知。可选专项观察为按各自周期发送，取消一方不影响另一方 |
| GB-EVENT-004 续订 · SUBSCRIBE 正 Expires | 设备 · 3 | refresh | GbEvents.subscribe | 已实现且已验证 · 两轮 Mock · GbControlContracts · TC-GB-EVENT-004 | 模拟订阅者、事件分发与定时器 | TC-GB-EVENT-004 Mock 契约核对同对话新 CSeq 延长租期，拒绝旧序号，重放不改变到期时刻。可选专项观察为新 CSeq 续期，同包重放不重复延长 |
| GB-EVENT-005 退订 · SUBSCRIBE Expires=0 | 设备 · 3 | unsubscribe | GbEvents.subscribe、GbEngine.notify | 已实现且已验证 · 两轮 Mock · GbControlContracts · TC-GB-EVENT-005 | 模拟订阅者、事件分发与定时器 | TC-GB-EVENT-005 Mock 契约核对退订发送最后一条通知，旧对话续订返回 481，后续无周期事件。可选专项观察为最后通知后静默，旧续订不能复活 |
| GB-EVENT-006 自然到期 · Subscription-State terminated | 设备 · 3 | 订阅刷新失败 | GbEvents.tick | 已实现且已验证 · 两轮 Mock · GbControlContracts · TC-GB-EVENT-006 | 模拟订阅者、事件分发与定时器 | TC-GB-EVENT-006 Mock 契约核对到期边界拒绝续订，终止通知只发一次，后续报警不命中过期租约。可选专项观察为超时取消计时，续期与到期互斥 |
| GB-EVENT-007 对话内事件 · NOTIFY | 设备 · 3 | 订阅通知 | GbEvents.send、GbEngine.notify | 已实现且已验证 · 两轮 Mock · GbControlContracts · TC-GB-EVENT-007 | 模拟订阅者、事件分发与定时器 | TC-GB-EVENT-007 Mock 契约核对NOTIFY 保留对话双标签与 Event 标识，事务重放去重，错标签拒绝，对端 481 释放订阅。可选专项观察为对端实际收到 NOTIFY，误路由拒绝，重发不重复消费 |
| GB-EVENT-008 主动报警 · MESSAGE Notify Alarm | 设备 · 3 | 告警列表 | GbEvents.alarm、GbEvents.acknowledge | 已实现且已验证 · 两轮 Mock · GbControlContracts · TC-GB-EVENT-008 | 模拟订阅者、事件分发与定时器 | TC-GB-EVENT-008 Mock 契约核对主动告警按事件去重，核对级别、方式和采集时刻，业务回执与未确认分别计数。可选专项观察为独立上级核同一事件的重传关联、级别与时间，设备不重复生成事件 |
| GB-EVENT-009 报警恢复 · 告警源状态变化 | 设备 · 3 | 告警恢复 | GbEvents.changed、VirtualDevice.Boot.change | 已实现且已验证 · 两轮 Mock · GbControlContracts · TC-GB-EVENT-009 | 模拟订阅者、事件分发与定时器 | TC-GB-EVENT-009 Mock 契约核对视频丢失解除不虚构恢复报警，锁存期间抑制再报，复位后可再次触发。可选专项观察为按类型恢复，设备报警锁存等待复位 |
| GB-EVENT-010 历史报警查询 · Query AlarmHistory | 设备 · 3 | 双方显式接入的历史查询 | AlarmHistoryXml、AlarmHistoryRequests、GbAlarmHistory | 已实现且已验证 · 两轮 Mock · GbAlarmHistoryMock · TC-GB-EVENT-010 | 仅双方约定 sip-proxy-1，每绑定每代最近 256 条。旧 Query Alarm 和网关不切换 | TC-GB-EVENT-010 Mock 契约核对验证告警历史的时间窗、方式过滤、分页、绑定隔离、越界及 256 条保留上限。可选专项观察为取得契约后按时间及方式核对集合 |
| GB-EVENT-011 精准位置变化 · SUBSCRIBE PTZPosition | 设备 · 3 | 独立对端 | GbEvents.reportPosition | 已实现且已验证 · 两轮 Mock · GbControlContracts · TC-GB-EVENT-011 | 模拟订阅者、事件分发与定时器 | TC-GB-EVENT-011 Mock 契约核对精准位置订阅报告运动增量，静止去重，到期后继续移动不再通知。可选专项观察为订阅中位置可见，到期不再发送 |

## T-GB-GPS · 轨迹上报

主阶段 3 · P1 · [设计](../protocols/gb28181/mobile-position.md) · [任务](../roadmap/development-backlog.md#t-gb-gps)

| 编号 / 操作 | 归属 · 阶段 | 使用场景 | 实现位置 | 状态 / 证据 | 缺口或适用边界 | 验收用例与断言 |
| --- | --- | --- | --- | --- | --- | --- |
| GB-GPS-001 固定位置 · MESSAGE MobilePosition | 设备 · 3 | 设备地图 | GbCommands.positions、GbEvents.changed | 已实现且已验证 · 两轮 Mock · GbControlContracts · TC-GB-GPS-001 | 模拟轨迹、时间和位置订阅 | TC-GB-GPS-001 Mock 契约核对固定位置按站点时区上报经纬度，身份正确且不同事务序号独立。可选专项观察为对端核对时间、经纬度、身份及 SN |
| GB-GPS-002 一次位置请求 · Query MobilePosition | 设备 · 3 | query-mobile-position | GbCommands.query、GbCommands.positions | 已实现且已验证 · 两轮 Mock · GbControlContracts · TC-GB-GPS-002 | 模拟轨迹、时间和位置订阅 | TC-GB-GPS-002 Mock 契约核对一次位置查询按原 SN 返回，零租期应答后无定时任务，未知目标拒绝。可选专项观察为与周期订阅区分，一次请求不永久建租约 |
| GB-GPS-003 轨迹移动 · MobilePosition | 设备 · 3 | 移动轨迹 | Track、GbCommands.positions | 已实现且已验证 · 两轮 Mock · GbControlContracts · TC-GB-GPS-003 | 模拟轨迹、时间和位置订阅 | TC-GB-GPS-003 Mock 契约核对真实轨迹跨日期变更线按短弧东行再转北，核对速度、方向与静止读数。可选专项观察为轨迹转弯和停止时方向速度正确 |
| GB-GPS-004 位置列表 · MobilePosition DeviceList | 设备 · 3 | 多通道位置 | GbCommands.positions、VirtualDevice.Boot.tick | 已实现且已验证 · 两轮 Mock · GbControlContracts · TC-GB-GPS-004 | 镜头方位无值时省略 | TC-GB-GPS-004 Mock 契约核对2022 列表独立采样两条通道路线，核对采集时间、坐标及按通道过滤。可选专项观察为两项位置独立采集时间及坐标均可回读 |

## T-GB-TALK · 广播和对讲

主阶段 3 · P2 · [设计](../protocols/gb28181/audio-and-talk.md) · [任务](../roadmap/development-backlog.md#t-gb-talk)

| 编号 / 操作 | 归属 · 阶段 | 使用场景 | 实现位置 | 状态 / 证据 | 缺口或适用边界 | 验收用例与断言 |
| --- | --- | --- | --- | --- | --- | --- |
| GB-TALK-001 广播通知 · MESSAGE Broadcast | 设备 · 3 | device-cmd/broadcast | GbDialogs.broadcast、GbDialogs.reverse | 已实现且已验证 · 两轮 Mock · GbDialogContracts · TC-GB-TALK-001 | 内存 PCMA 采样与会话，限协商方向 | TC-GB-TALK-001 Mock 契约核对广播目标通道反邀指定音源，同 SN 重发不会引起第二次呼叫。可选专项观察为SourceID 和 TargetID 对应，重复不双呼 |
| GB-TALK-002 广播收音 · 设备发起音频 INVITE | 设备 · 3 | 广播设备 | GbDialogs.connected、Stream.audio | 已实现且已验证 · 两轮 Mock · GbDialogContracts · TC-GB-TALK-002 | 内存 PCMA 采样与会话，限协商方向 | TC-GB-TALK-002 Mock 契约核对反向广播接收 PCMA，先静音后音调，采样数与峰值可查。可选专项观察为设备收到可识别合成音且静音段正确 |
| GB-TALK-003 双流程对讲 · 实时点播和广播 | 设备 · 3 | 独立对端 | GbDialogs.partner、Stream.audio | 已实现且已验证 · 两轮 Mock · GbDialogContracts · TC-GB-TALK-003 | 内存 PCMA 采样与会话，限协商方向 | TC-GB-TALK-003 Mock 契约核对独立上下行呼叫成对退出，核对双向 440 和 880 Hz 采样。可选专项观察为上下行用不同频率均可识别，终止无残留 |
| GB-TALK-004 单向 Talk · INVITE Talk sendonly | 设备 · 3 | live/talk | GbOffer、Stream.audio | 已实现且已验证 · 两轮 Mock · GbDialogContracts · TC-GB-TALK-004 | 内存 PCMA 采样与会话，限协商方向 | TC-GB-TALK-004 Mock 契约核对单向 Talk 仅接收 PCMA，无回送音频包。可选专项观察为只接收对端 PCMA 且不反发 |
| GB-TALK-005 双向 Talk · INVITE Talk sendrecv | 设备 · 3 | live/talk | GbOffer、Stream.audio | 已实现且已验证 · 两轮 Mock · GbDialogContracts · TC-GB-TALK-005 | 内存 PCMA 采样与会话，限协商方向 | TC-GB-TALK-005 Mock 契约核对双向 Talk 分别统计发送、接收与解码，错误 SSRC 不计入。可选专项观察为两方向分别解码和统计，错源无效 |
| GB-TALK-006 音频 RTP · PCMA/8000 | 设备 · 3 | 对讲帧 | Stream.audio、Packets.decode | 已实现且已验证 · 两轮 Mock · GbDialogContracts · TC-GB-TALK-006 | 内存 PCMA 采样与会话，限协商方向 | TC-GB-TALK-006 Mock 契约核对PCMA 每包 160 个样本，时钟每包推进 160，丢包后继续解码。可选专项观察为每包 160 样本，丢包后时钟恢复 |
| GB-TALK-007 音画同步 · PS 时间轴或 RTCP SR | 设备 · 3 | 音视频预览 | DeviceMedia、Stream、Packets.ps / senderReport | 已实现且已验证 · 两轮 Mock · GbDialogContracts · TC-GB-TALK-007 | 内存 PCMA 采样与会话，限协商方向 | TC-GB-TALK-007 Mock 契约核对虚拟时钟对比音频脉冲与视频闪帧、累计漂移和 PS 内 PTS。可选专项观察为合成闪帧和脉冲偏移在约定阈值内 |
| GB-TALK-008 音频释放 · BYE 和租约超时 | 设备 · 3 | 停止对讲 | GbDialogs.remove、Stream.finish | 已实现且已验证 · 两轮 Mock · GbDialogContracts · TC-GB-TALK-008 | 内存 PCMA 采样与会话，限协商方向 | TC-GB-TALK-008 Mock 契约核对释放后复用原端口，新会话计数清零，结束后无发送者。可选专项观察为停止后无音频，端口可复用，迟到包不污染新会话 |
