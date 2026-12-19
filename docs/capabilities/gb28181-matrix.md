# GB 能力与验收索引

由 [capabilities.yaml](../capabilities/capabilities.yaml) 生成，修改源后重新生成。

状态范围见[扩展候选 Mock 报告](../acceptance/remaining-33.md)、[默认版本历史报告](../acceptance/device-report.md)和[历史基线](../acceptance/baseline.md)。按行查看归属和[开发阶段](../roadmap/implementation-phases.md)，测试与外部行单列。用例按[前置与清理](../acceptance/gb28181-cases.md)执行。

| 当前状态 | 条数 |
| --- | --- |
| 已实现且已验证 | 1 |
| 已实现但未验证 | 97 |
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
| GB-REG-001 UDP 注册 · REGISTER | 设备 · 1 | 设备上线 | GbBinding、GbEngine.manualRegister | 已实现但未验证 · DS-005、006，HTTP 本地上级状态读回，未验 SIP 实包 | 新路径需对端核 Contact 及租期 | TC-GB-REG-001 对端确认 D7 Contact 和正租期且仅一条绑定 |
| GB-REG-002 摘要认证 · 401 Digest | 设备 · 1 | 设备注册 | GbEngine.authorization | 已实现但未验证 · DS-005、006，HTTP 本地上级状态读回，未验 SIP 实包 | 需补 407 与拒绝消歧 | TC-GB-REG-002 双设备独立挑战及凭据，拒绝后不上线 |
| GB-REG-003 续期 · REGISTER refresh | 设备 · 1 | 设备保活 | GbBinding.maintain、GbEngine.untilRenewalNanos | 已实现但未验证 · 新绑定已编译，未跑信令专项 | 需对端核短租续期与并发保活 | TC-GB-REG-003 短租前发新事务，心跳不推迟续期 |
| GB-REG-004 心跳 · MESSAGE Keepalive | 设备 · 1 | 在线时间 | GbBinding.pauseHeartbeat、GbEngine.tick | 已实现但未验证 · DS-005、006，HTTP 本地上级状态读回，未验 SIP 实包 | 需对端核连续应答与超时阈值 | TC-GB-REG-004 对端连续匹配至少三次身份和状态 |
| GB-REG-005 主动注销 · REGISTER expires=0 | 设备 · 1 | 设备离线 | GbBinding.logout、GbEngine.manualUnregister | 已实现但未验证 · DS-005、006，HTTP 本地上级状态读回，未验 SIP 实包 | 需对端核带挑战注销及未知状态 | TC-GB-REG-005 注销挑战后仍为零，对端绑定消失 |
| GB-REG-006 过期离线 · 租期与保活计时 | 设备 · 1 | 设备离线 | GbEngine.registered、GbService.withdraw | 已实现但未验证 · 新绑定已编译，未跑信令专项 | 需核过期时旧媒体静默 | TC-GB-REG-006 租期后查询不报在线，旧媒体停止 |
| GB-REG-007 网络恢复重连 · REGISTER | 设备 · 1 | 恢复在线 | GbBinding.lost、GbBinding.maintain | 已实现但未验证 · 新绑定已编译，未跑信令专项 | 需核断连重建与注销抢占 | TC-GB-REG-007 恢复后新注册，注销取消重试 |
| GB-REG-008 重复注册 · REGISTER CSeq | 设备 · 1 | 去重 | GbBinding.register、Devices.uniqueGb | 已实现但未验证 · 新绑定已编译，未跑信令专项 | 需对端重放过期事务 | TC-GB-REG-008 重放旧 CSeq 不生成第二绑定 |
| GB-REG-009 TCP 信令 · REGISTER over TCP | 设备 · 1 | 持久连接 | GbTcp、GbEngine.acceptFrame | 已实现但未验证 · 新绑定已编译，未跑信令专项 | 持久连接单绑定，半包与重连待验 | TC-GB-REG-009 分段信令正确重组，断线重注册旧连接回收 |
| GB-REG-010 版本互认 · X-GB-Ver | 设备 · 1 | 设备兼容 | GbEngine.registrationRequest、GbEngine.acceptFrame | 已实现但未验证 · 新绑定已编译，未跑信令专项 | 显式版本策略，无自动降级 | TC-GB-REG-010 401 和成功响应分别记录，缺失不猜 |
| GB-REG-011 中文信令 · GB18030 或 GB2312 | 设备 · 1 | 中文设备名 | GbXml.read、GbEngine.encodeXml | 已实现但未验证 · 新绑定已编译，未跑信令专项 | GB18030、GB2312、UTF-8 需对照原字节 | TC-GB-REG-011 中文名跨包读回，长度按字节 |

## T-GB-QUERY · 设备信息与状态

主阶段 1 · P0 · [设计](../protocols/gb28181/query-and-catalog.md) · [任务](../roadmap/development-backlog.md#t-gb-query)

| 编号 / 操作 | 归属 · 阶段 | 使用场景 | 实现位置 | 状态 / 证据 | 缺口或适用边界 | 验收用例与断言 |
| --- | --- | --- | --- | --- | --- | --- |
| GB-QUERY-001 设备信息 · DeviceInfo | 设备 · 1 | query-info | GbCommands.query、DeviceInfo | 已实现但未验证 · 新绑定已编译，未跑信令专项 | 需实包核中文名及型号 | TC-GB-QUERY-001 SN、型号、中文名和通道数一致 |
| GB-QUERY-002 基本状态 · DeviceStatus | 设备 · 1 | query-status | GbCommands.query | 已实现但未验证 · 新绑定已编译，未跑信令专项 | 需实包核离线与错误身份 | TC-GB-QUERY-002 在线取回同 SN 和状态，掉线不误报 |
| GB-QUERY-003 动态状态 · DeviceStatus | 设备 · 3 | 布防故障状态 | GbCommands.query、DeviceMedia.recording | 已实现但未验证 · 新绑定已编译，未跑信令专项 | 需核录像与布撤防交叉回读 | TC-GB-QUERY-003 录像和布防改变后反查对应字段 |
| GB-QUERY-004 看守位查询 · HomePositionQuery | 设备 · 3 | 设备扩展日志 | GbPtz.read、CameraHead.tick | 已实现但未验证 · 新绑定已编译，未跑信令专项 | 需核看守位效果 | TC-GB-QUERY-004 读回启用、间隔与目标位 |
| GB-QUERY-005 存储卡状态 · SDCardStatus | 设备 · 3 | 存储状态日志 | GbCommands.query、DeviceMedia.storage | 已实现但未验证 · 新绑定已编译，未跑信令专项 | 虚拟配额按 MiB 整数换算，需满盘夹具 | TC-GB-QUERY-005 写入后余量变化，故障状态可见 |

## T-GB-CATALOG · 多通道目录

主阶段 1 · P0 · [设计](../protocols/gb28181/query-and-catalog.md) · [任务](../roadmap/development-backlog.md#t-gb-catalog)

| 编号 / 操作 | 归属 · 阶段 | 使用场景 | 实现位置 | 状态 / 证据 | 缺口或适用边界 | 验收用例与断言 |
| --- | --- | --- | --- | --- | --- | --- |
| GB-CATALOG-001 单通道目录 · Catalog | 设备 · 1 | query-catalog | GbCommands.catalogItem | 已实现但未验证 · 新绑定已编译，未跑信令专项 | 需核显式父子编号 | TC-GB-CATALOG-001 D7 独立返回 C1 及正确 ParentID |
| GB-CATALOG-002 多通道 NVR · Catalog DeviceList | 设备 · 1 | 通道管理 | GbCommands.query、GbCommands.catalogItem | 已实现但未验证 · 新绑定已编译，未跑信令专项 | 需核多通道变更与隔离 | TC-GB-CATALOG-002 多通道父子及 ON/OFF 与设备台账一致 |
| GB-CATALOG-003 目录分批 · Catalog SumNum/Num | 设备 · 1 | 目录同步 | GbCommands.pages、GbService.batch | 已实现但未验证 · 新绑定已编译，未跑信令专项 | 需核丢包、逐批确认和空集 | TC-GB-CATALOG-003 逐批收到 SIP 200 后发送且同 SN，空集无列表 |
| GB-CATALOG-004 目录变更 · ADD/DEL/UPDATE | 设备 · 3 | 通道增删改 | VirtualDevice.update、GbEvents | 已实现但未验证 · DS-004 在线增删与 HTTP 重复冲突 | 同代移除的编号不能重用，未核对独立 NOTIFY 和重复报文 | TC-GB-CATALOG-004 增删改回读差异，重复消息不多增 |
| GB-CATALOG-005 通道状态通知 · ON/OFF/VLOST/DEFECT | 设备 · 3 | 通道在线 | GbEvents.catalog | 已实现但未验证 · 新绑定已编译，未跑信令专项 | 目前按通道可用性发 ON 或 OFF | TC-GB-CATALOG-005 视频丢失与恢复更新目标通道 |

## T-GB-LIVE · 直播协商

主阶段 2 · P0 · [设计](../protocols/gb28181/live-stream.md) · [任务](../roadmap/development-backlog.md#t-gb-live)

| 编号 / 操作 | 归属 · 阶段 | 使用场景 | 实现位置 | 状态 / 证据 | 缺口或适用边界 | 验收用例与断言 |
| --- | --- | --- | --- | --- | --- | --- |
| GB-LIVE-001 实时邀请 · INVITE Play | 设备 · 2 | live/start | GbOffer.parse、GbDialogs.handle | 已实现但未验证 · 新绑定已编译，未跑信令专项 | 合法 SDP 与目标拒绝需线级验证 | TC-GB-LIVE-001 合法请求获得 SDP 及设备 tag |
| GB-LIVE-002 确认开流 · ACK | 设备 · 2 | 播放会话 | GbDialogs.answer、GbDialogs.handle | 已实现但未验证 · 新绑定已编译，未跑信令专项 | ACK 前后需独立收包 | TC-GB-LIVE-002 ACK 前静默，匹配后仅一个发送者 |
| GB-LIVE-003 主动停播 · BYE | 设备 · 2 | live/stop | GbDialogs.remove、Stream.finish | 已实现但未验证 · 新绑定已编译，未跑信令专项 | 待核 BYE 静默和端口释放 | TC-GB-LIVE-003 停流静默且源端口可重绑 |
| GB-LIVE-004 早期取消 · CANCEL | 设备 · 2 | 撤销点播 | GbDialogs.reserve、GbDialogs.fail | 已实现但未验证 · 新绑定已编译，未跑信令专项 | 需复现异步预留期间 CANCEL | TC-GB-LIVE-004 预留中撤销返回 200 与 INVITE 487，迟到分配回收 |
| GB-LIVE-005 媒体标识 · SDP y= SSRC | 设备 · 2 | ZLM 收流 | GbOffer.parse、DeviceMedia.open | 已实现但未验证 · 新绑定已编译，未跑信令专项 | 需核 SSRC 冲突及 RTP 字节 | TC-GB-LIVE-005 包头 SSRC 等于协商数值且拒绝异常值 |
| GB-LIVE-006 动态端口和分端口 · SDP m=、Via | 设备 · 2 | 媒体节点 | GbSettings、GbEngine.acceptFrame | 已实现但未验证 · 新绑定已编译，未跑信令专项 | 有界 IPv4，需核端口越界拒绝 | TC-GB-LIVE-006 范围外拒绝，命令端口不能确认注册 |
| GB-LIVE-007 UDP 直播 · PS/90000 H.264 | 设备 · 2 | 实时预览 | GbOffer、Transport.Udp | 已实现但未验证 · 新绑定已编译，未跑信令专项 | 实际接收和跨循环解码未验 | TC-GB-LIVE-007 跨循环顺序和钟连续，独立解码变化帧 |
| GB-LIVE-008 设备主动 TCP · setup:active | 设备 · 2 | TCP 收流 | GbOffer、Transport.Tcp | 已实现但未验证 · 新绑定已编译，未跑信令专项 | 未配初连重试，需核主动连接 | TC-GB-LIVE-008 设备连接获准被动端并解码 |
| GB-LIVE-009 设备被动 TCP · setup:passive | 设备 · 2 | TCP 收流 | GbOffer、Transport.Tcp | 已实现但未验证 · 新绑定已编译，未跑信令专项 | 仅核来端 IP，需验监听和消费 | TC-GB-LIVE-009 上级主动连接授权端口，结束可重绑 |
| GB-LIVE-010 传输质量反馈 · RTCP SR/RR | 设备 · 2 | 媒体监控 | GbOffer、Transport、Rtcp、Stream | 已实现但未验证 · 已编译，未验线级反馈 | 显式独立端口，未验双方时钟与丢包 | TC-GB-LIVE-010 发送时钟映射正确，丢包可观测 |
| GB-LIVE-011 主辅切换 · streamnumber 或 streamprofile | 设备 · 2 | 预览选择 | GbOffer、DeviceMedia.source | 已实现但未验证 · 新绑定已编译，未跑信令专项 | 需独立核两档帧 | TC-GB-LIVE-011 两档分别解出正确画面和分辨率 |
| GB-LIVE-012 HEVC 视频 · PS 内 H.265 | 设备 · 2 | 高效视频 | Video、Packets.ps | 已实现但未验证 · 新绑定已编译，未跑信令专项 | 需实流核 HEVC 及参数集 | TC-GB-LIVE-012 独立解码确认 HEVC 和参数集 |
| GB-LIVE-013 多路并发 · 多 INVITE | 设备 · 2 | 并发预览 | GbDialogs、DeviceMedia.open | 已实现但未验证 · 新绑定已编译，未跑信令专项 | 待核并发读者与清理 | TC-GB-LIVE-013 两路同时解码，停一路另一路连续 |
| GB-LIVE-014 重播与去重 · 新旧 Call-ID | 设备 · 2 | 立即重播 | GbService.tx、GbDialogs.handle | 已实现但未验证 · 新绑定已编译，未跑信令专项 | 需重放过时 ACK、BYE 和重复邀请 | TC-GB-LIVE-014 迟到 ACK 和 BYE 不影响新流 |
| GB-LIVE-015 握手超时 · INVITE 无 ACK | 设备 · 2 | 失败回收 | GbDialogs.tick、Stream.watch | 已实现但未验证 · 新绑定已编译，未跑信令专项 | 采用有界实验超时，需核回收 | TC-GB-LIVE-015 超时后名额及端口均释放 |
| GB-LIVE-016 断流恢复 · BYE 或重邀 | 设备 · 2 | 播放恢复 | GbDialogs.tick、Stream.watch | 已实现但未验证 · 新绑定已编译，未跑信令专项 | 断源后重邀，未验下游失流 | TC-GB-LIVE-016 断源可见，旧流清理后新邀请可解码 |

## T-GB-PLAYBACK · 国标回放

主阶段 2 · P0 · [设计](../protocols/gb28181/recording-and-playback.md) · [任务](../roadmap/development-backlog.md#t-gb-playback)

| 编号 / 操作 | 归属 · 阶段 | 使用场景 | 实现位置 | 状态 / 证据 | 缺口或适用边界 | 验收用例与断言 |
| --- | --- | --- | --- | --- | --- | --- |
| GB-PLAYBACK-001 录像检索 · RecordInfo | 设备 · 2 | playback/records | GbCommands.query、DeviceMedia.query | 已实现但未验证 · 新绑定已编译，未跑信令专项 | 需核父信令地址加通道 XML | TC-GB-PLAYBACK-001 按通道和时间交集回同 SN |
| GB-PLAYBACK-002 录像分页 · RecordList Num | 设备 · 2 | 录像列表 | GbCommands.pages、GbService.batch | 已实现但未验证 · 新绑定已编译，未跑信令专项 | 等每批终响应，实包待验 | TC-GB-PLAYBACK-002 核同 SN、总数及各批条目，重传内容一致，缺批或超时留未完成结果 |
| GB-PLAYBACK-003 空洞与跨日 · RecordInfo 时间窗 | 设备 · 2 | 录像时间轴 | GbCommands.millis、Archive.select | 已实现但未验证 · 新绑定已编译，未跑信令专项 | 空洞与跨日需样本实测 | TC-GB-PLAYBACK-003 空窗 SumNum=0，跨日两段内容正确 |
| GB-PLAYBACK-004 录像回放 · INVITE Playback | 设备 · 2 | playback/start | GbOffer、GbDialogs、Archive.retain | 已实现但未验证 · 新绑定已编译，未跑信令专项 | 仅完整连续片，时窗首帧未核 | TC-GB-PLAYBACK-004 指定窗口解码时间标记正确 |
| GB-PLAYBACK-005 文件下载 · INVITE Download | 设备 · 2 | 独立下载验收 | GbOffer、Stream.video | 已实现但未验证 · 新绑定已编译，未跑信令专项 | 需核接收文件和最后一帧 | TC-GB-PLAYBACK-005 文件可完整解码，大小和末帧可核验 |
| GB-PLAYBACK-006 暂停 · INFO PAUSE | 设备 · 2 | PLAY_RESUME | GbDialogs.control、Stream.control | 已实现但未验证 · 新绑定已编译，未跑信令专项 | 需核暂停后无新增包 | TC-GB-PLAYBACK-006 暂停后无新媒体且时标冻结 |
| GB-PLAYBACK-007 续播 · INFO PLAY now | 设备 · 2 | PLAY_NOW | GbDialogs.control、Stream.control | 已实现但未验证 · 新绑定已编译，未跑信令专项 | 需核恢复游标及速率 | TC-GB-PLAYBACK-007 首帧承接暂停点，原速率不丢 |
| GB-PLAYBACK-008 快放 · PLAY Scale | 设备 · 2 | PLAY_SPEED | GbDialogs.control、Stream.video | 已实现但未验证 · 新绑定已编译，未跑信令专项 | 需按内容时码核倍率 | TC-GB-PLAYBACK-008 2 倍下内容推进与墙钟比约 2 |
| GB-PLAYBACK-009 慢放 · PLAY Scale | 设备 · 2 | PLAY_SPEED | GbDialogs.control、Stream.video | 已实现但未验证 · 新绑定已编译，未跑信令专项 | 需按内容时码核慢放 | TC-GB-PLAYBACK-009 0.5 倍下内容推进与墙钟比约 0.5 |
| GB-PLAYBACK-010 拖动定位 · PLAY Range | 设备 · 2 | PLAY_RANGE | GbDialogs.control、Stream.control | 已实现但未验证 · 新绑定已编译，未跑信令专项 | 支持 NPT，未验边界定位 | TC-GB-PLAYBACK-010 偏移 60 秒命中目标画面，越界不移动 |
| GB-PLAYBACK-011 回放结束 · MediaStatus 121 | 设备 · 2 | 历史会话关闭 | GbDialogs.end、Stream.video | 已实现但未验证 · 新绑定已编译，未跑信令专项 | 需实包核仅自然 EOF 一次通知 | TC-GB-PLAYBACK-011 仅自然结束一次，旁路直播不受影响 |
| GB-PLAYBACK-012 下载结束 · MediaStatus 121 | 设备 · 2 | 独立下载验收 | GbDialogs.end、Stream.video | 已实现但未验证 · 新绑定已编译，未跑信令专项 | 需核完整下载及异常中断区别 | TC-GB-PLAYBACK-012 仅最后一段完成后通知，残缺文件失败 |
| GB-PLAYBACK-013 主动停止 · INFO TEARDOWN 或 BYE | 设备 · 2 | playback/stop | GbDialogs.control、GbDialogs.remove | 已实现但未验证 · 新绑定已编译，未跑信令专项 | 需核 TEARDOWN 与 BYE 竞态 | TC-GB-PLAYBACK-013 先停后到 EOF 回调不重复通知 |

## T-GB-CONFIG · 配置与远控

主阶段 3 · P1 · [设计](../protocols/gb28181/device-control.md) · [任务](../roadmap/development-backlog.md#t-gb-config)

| 编号 / 操作 | 归属 · 阶段 | 使用场景 | 实现位置 | 状态 / 证据 | 缺口或适用边界 | 验收用例与断言 |
| --- | --- | --- | --- | --- | --- | --- |
| GB-CONFIG-001 设备配置查询 · ConfigDownload | 设备 · 1 | config/download | GbCommands.query | 已实现但未验证 · 新绑定已编译，未跑信令专项 | BasicParam 和 VideoRecordPlan，其他类型未接 | TC-GB-CONFIG-001 BasicParam 与运行版本对应 |
| GB-CONFIG-002 基础参数修改 · Control DeviceConfig | 设备 · 3 | config/set | GbCommands.control、VirtualDevice.configure | 已实现但未验证 · 新绑定已编译，未跑信令专项 | 需核持久化与租期切换 | TC-GB-CONFIG-002 改名写后读回，重启保留，非法值整组拒绝 |
| GB-CONFIG-003 远程重启 · TeleBoot Boot | 设备 · 3 | device-cmd/reboot | GbService.message、VirtualDevice.Boot.reboot | 已实现但未验证 · 新绑定已编译，未跑信令专项 | 未验跨重启重复投递 | TC-GB-CONFIG-003 重复控制只增一代，重注册后身份一致 |
| GB-CONFIG-004 布防 · GuardCmd SetGuard | 设备 · 3 | device-cmd/guard | GbCommands.control、VirtualDevice.Boot.change | 已实现但未验证 · 新绑定已编译，未跑信令专项 | 需注入事件核布防 | TC-GB-CONFIG-004 结果成功后状态可读，注入事件可达 |
| GB-CONFIG-005 撤防 · GuardCmd ResetGuard | 设备 · 3 | device-cmd/guard | GbCommands.control、VirtualDevice.Boot.change | 已实现但未验证 · 新绑定已编译，未跑信令专项 | 需注入事件核撤防 | TC-GB-CONFIG-005 撤防后指定布防类事件被抑制 |
| GB-CONFIG-006 报警复位 · AlarmCmd ResetAlarm | 设备 · 3 | alarm/control | GbCommands.control、GbEvents | 已实现但未验证 · 新绑定已编译，未跑信令专项 | 仅支持已映射的报警类型 | TC-GB-CONFIG-006 仅匹配方式和类型的锁存被清除 |
| GB-CONFIG-007 启动手动录像 · RecordCmd Record | 设备 · 3 | record/start | GbCommands.control、Archive.start | 已实现但未验证 · 新绑定已编译，未跑信令专项 | 实际成片待验 | TC-GB-CONFIG-007 响应后写入量递增，重复请求不重复建段 |
| GB-CONFIG-008 停止手动录像 · RecordCmd StopRecord | 设备 · 3 | record/stop | GbCommands.control、Archive.cancel | 已实现但未验证 · 新绑定已编译，未跑信令专项 | 停录和检索分开，待验封片 | TC-GB-CONFIG-008 封口后检索到本段并解码末帧 |
| GB-CONFIG-009 强制关键帧 · IFrameCmd | 设备 · 3 | 独立对端 | DeviceMedia.keyframe、Stream.control / video | 已实现但未验证 · 已编译，未发指令 | 仅当前直播，唤醒下一帧并校验 IDR、SPS、PPS，未验对端解码 | TC-GB-CONFIG-009 标准指令与兼容指令分别取到新关键帧 |
| GB-CONFIG-010 录像计划 · DeviceConfig VideoRecordPlan | 设备 · 3 | 设备参数扩展 | GbPlan、VirtualDevice.Boot.change、Archive.schedule | 已实现但未验证 · 新绑定已编译，未跑信令专项 | 仅主码流，跨日与重启恢复未验 | TC-GB-CONFIG-010 跨日计划定时开停并生成两侧正确时间索引 |

## T-GB-PTZ · 云台、镜头和预置位

主阶段 3 · P1 · [设计](../protocols/gb28181/ptz.md) · [任务](../roadmap/development-backlog.md#t-gb-ptz)

| 编号 / 操作 | 归属 · 阶段 | 使用场景 | 实现位置 | 状态 / 证据 | 缺口或适用边界 | 验收用例与断言 |
| --- | --- | --- | --- | --- | --- | --- |
| GB-PTZ-001 基础方向 · PTZCmd 01/02/04/08 | 设备 · 3 | ptz/control | GbPtz.decode、CameraHead.tick | 已实现但未验证 · 新绑定已编译，未跑信令专项 | 需核轴向及限位 | TC-GB-PTZ-001 四方向分别改变目标轴并受限位保护 |
| GB-PTZ-002 组合方向 · PTZCmd 方向位组合 | 设备 · 3 | ptz/control | GbPtz.decode、CameraHead.tick | 已实现但未验证 · 新绑定已编译，未跑信令专项 | 需核正交和冲突指令 | TC-GB-PTZ-002 斜向同时改变两轴，反向冲突拒绝 |
| GB-PTZ-003 变倍 · PTZCmd 10/20 | 设备 · 3 | ptz/control | GbPtz.decode、CameraHead.tick | 已实现但未验证 · 新绑定已编译，未跑信令专项 | 需核倍率与边界 | TC-GB-PTZ-003 放大缩小单调且不越界 |
| GB-PTZ-004 聚焦 · PTZCmd 41/42 | 设备 · 3 | 独立对端 | GbPtz.decode、CameraHead.tick | 已实现但未验证 · 新绑定已编译，未跑信令专项 | 需核焦距读回 | TC-GB-PTZ-004 方向反转后焦点反向，40 停止 |
| GB-PTZ-005 光圈 · PTZCmd 44/48 | 设备 · 3 | 独立对端 | GbPtz.decode、CameraHead.tick | 已实现但未验证 · 新绑定已编译，未跑信令专项 | 需核光圈读回 | TC-GB-PTZ-005 开合改变目标字段且不改变方位 |
| GB-PTZ-006 停止 · PTZCmd 00/40 | 设备 · 3 | ptz/stop | GbPtz.decode、CameraHead.stop | 已实现但未验证 · 新绑定已编译，未跑信令专项 | 需核 PTZ 与 FI 分轴停止 | TC-GB-PTZ-006 停后两次读数相同，旧定时器无效 |
| GB-PTZ-007 设置预置位 · PTZCmd 81 | 设备 · 3 | ptz/preset | GbPtz.decode、CameraHead.command | 已实现但未验证 · 新绑定已编译，未跑信令专项 | 需核写入、重试及恢复 | TC-GB-PTZ-007 同编号再次设置只更新一次 |
| GB-PTZ-008 预置位查询 · PresetQuery | 设备 · 3 | query-preset | GbPtz.read | 已实现但未验证 · 新绑定已编译，未跑信令专项 | 需核列表和通道归属 | TC-GB-PTZ-008 编号和名称与保存结果一致 |
| GB-PTZ-009 调用预置位 · PTZCmd 82 | 设备 · 3 | ptz/preset | GbPtz.decode、CameraHead.go | 已实现但未验证 · 新绑定已编译，未跑信令专项 | 需核姿态返回 | TC-GB-PTZ-009 离开后调用回到保存位置和倍率 |
| GB-PTZ-010 删除预置位 · PTZCmd 83 | 设备 · 3 | ptz/preset | GbPtz.decode、CameraHead.command | 已实现但未验证 · 新绑定已编译，未跑信令专项 | 需核引用拒绝 | TC-GB-PTZ-010 删除后列表无此项，再调用不移动 |
| GB-PTZ-011 巡航 · PTZCmd 84 至 88 | 设备 · 3 | 独立对端 | GbPtz.decode、CameraHead.tick | 已实现但未验证 · 新绑定已编译，未跑信令专项 | 需核巡航序列和驻留 | TC-GB-PTZ-011 按序访问两点，驻留可量测，停止无后续动作 |
| GB-PTZ-012 自动扫描 · PTZCmd 89/8A | 设备 · 3 | 独立对端 | GbPtz.decode、CameraHead.tick | 已实现但未验证 · 新绑定已编译，未跑信令专项 | 需核扫描边界与停止 | TC-GB-PTZ-012 到左右边界换向且停止生效 |
| GB-PTZ-013 辅助开关 · PTZCmd 8C/8D | 设备 · 3 | 独立对端 | GbPtz.decode、CameraHead.command | 已实现但未验证 · 新绑定已编译，未跑信令专项 | 支持二值开关，未验雨刷 | TC-GB-PTZ-013 指定开关正确变化，重复包不重复步进 |
| GB-PTZ-014 巡航信息 · CruiseTrackListQuery、CruiseTrackQuery | 设备 · 3 | 轨迹日志 | GbPtz.read | 已实现但未验证 · 新绑定已编译，未跑信令专项 | 需核列表与明细一致 | TC-GB-PTZ-014 列表与轨迹明细点序一致 |
| GB-PTZ-015 精准位置 · PTZPosition | 设备 · 3 | 设备扩展状态 | GbPtz.position | 已实现但未验证 · 新绑定已编译，未跑信令专项 | 需核虚拟角度和倍率量纲 | TC-GB-PTZ-015 运动中变化，停止后稳定 |

## T-GB-EVENT · 事件与订阅

主阶段 3 · P1 · [设计](../protocols/gb28181/subscription-and-events.md) · [任务](../roadmap/development-backlog.md#t-gb-event)

| 编号 / 操作 | 归属 · 阶段 | 使用场景 | 实现位置 | 状态 / 证据 | 缺口或适用边界 | 验收用例与断言 |
| --- | --- | --- | --- | --- | --- | --- |
| GB-EVENT-001 目录订阅 · SUBSCRIBE Catalog | 设备 · 3 | device/subscription/toggle | GbEvents.subscribe、GbEvents.catalog | 已实现但未验证 · 新绑定已编译，未跑信令专项 | 需核首包及差量 | TC-GB-EVENT-001 首次通知异常目录，后续只发差量 |
| GB-EVENT-002 报警订阅 · SUBSCRIBE Alarm | 设备 · 3 | device/subscription/toggle | GbBindings、GbEvents.subscribe / alarm | 已实现但未验证 · HTTP multi-registrar 同机两绑定 | 仅显式部署的一至四个上级，未验筛选通知与重订 | TC-GB-EVENT-002 两个上级不同筛选，各自只收符合条件事件 |
| GB-EVENT-003 移动订阅 · SUBSCRIBE MobilePosition | 设备 · 3 | device/subscription/toggle | GbEvents.reportPosition | 已实现但未验证 · 新绑定已编译，未跑信令专项 | 需核周期与独立取消 | TC-GB-EVENT-003 按各自周期发送，取消一方不影响另一方 |
| GB-EVENT-004 续订 · SUBSCRIBE 正 Expires | 设备 · 3 | refresh | GbEvents.subscribe | 已实现但未验证 · 新绑定已编译，未跑信令专项 | 需验证重复续订 | TC-GB-EVENT-004 新 CSeq 续期，同包重放不重复延长 |
| GB-EVENT-005 退订 · SUBSCRIBE Expires=0 | 设备 · 3 | unsubscribe | GbEvents.subscribe、GbEngine.notify | 已实现但未验证 · 新绑定已编译，未跑信令专项 | 需核终止及后续静默 | TC-GB-EVENT-005 最后通知后静默，旧续订不能复活 |
| GB-EVENT-006 自然到期 · Subscription-State terminated | 设备 · 3 | 订阅刷新失败 | GbEvents.tick | 已实现但未验证 · 新绑定已编译，未跑信令专项 | 到期精度受调度影响 | TC-GB-EVENT-006 超时取消计时，续期与到期互斥 |
| GB-EVENT-007 对话内事件 · NOTIFY | 设备 · 3 | 订阅通知 | GbEvents.send、GbEngine.notify | 已实现但未验证 · 新绑定已编译，未跑信令专项 | 需对端观察双 tag 和 Event | TC-GB-EVENT-007 对端实际收到 NOTIFY，误路由拒绝，重发不重复消费 |
| GB-EVENT-008 主动报警 · MESSAGE Notify Alarm | 设备 · 3 | 告警列表 | GbEvents.alarm、GbEvents.acknowledge | 已实现但未验证 · 新绑定已编译，未跑信令专项 | 需实包核 SIP 与业务回执 | TC-GB-EVENT-008 独立上级核同一事件的重传关联、级别与时间，设备不重复生成事件 |
| GB-EVENT-009 报警恢复 · 告警源状态变化 | 设备 · 3 | 告警恢复 | GbEvents.changed、VirtualDevice.Boot.change | 已实现但未验证 · 新绑定已编译，未跑信令专项 | 无通用恢复码，需对端核复位行为 | TC-GB-EVENT-009 按类型恢复，设备报警锁存等待复位 |
| GB-EVENT-010 历史报警查询 · Query AlarmHistory | 设备 · 3 | 双方显式接入的历史查询 | AlarmHistoryXml、AlarmHistoryRequests、GbAlarmHistory | 已实现且已验证 · 两轮 Mock · AlarmHistory*Test / GbAlarmHistoryMock · 显式扩展的时间、方式、空集、分页、乱序和拒绝路径通过 | 仅双方约定 sip-proxy-1，每绑定每代最近 256 条。旧 Query Alarm 和网关不切换 | TC-GB-EVENT-010 Mock 契约核对显式扩展的时间、方式、空集、分页、乱序和拒绝路径通过。原专项观察项为取得契约后按时间及方式核对集合 |
| GB-EVENT-011 精准位置变化 · SUBSCRIBE PTZPosition | 设备 · 3 | 独立对端 | GbEvents.reportPosition | 已实现但未验证 · 新绑定已编译，未跑信令专项 | 需核位移变化及停止 | TC-GB-EVENT-011 订阅中位置可见，到期不再发送 |

## T-GB-GPS · 轨迹上报

主阶段 3 · P1 · [设计](../protocols/gb28181/mobile-position.md) · [任务](../roadmap/development-backlog.md#t-gb-gps)

| 编号 / 操作 | 归属 · 阶段 | 使用场景 | 实现位置 | 状态 / 证据 | 缺口或适用边界 | 验收用例与断言 |
| --- | --- | --- | --- | --- | --- | --- |
| GB-GPS-001 固定位置 · MESSAGE MobilePosition | 设备 · 3 | 设备地图 | GbCommands.positions、GbEvents.changed | 已实现但未验证 · 新绑定已编译，未跑信令专项 | 需核独立事务和时区 | TC-GB-GPS-001 对端核对时间、经纬度、身份及 SN |
| GB-GPS-002 一次位置请求 · Query MobilePosition | 设备 · 3 | query-mobile-position | GbCommands.query、GbCommands.positions | 已实现但未验证 · 新绑定已编译，未跑信令专项 | 单次回 Notify，未验对端消费 | TC-GB-GPS-002 与周期订阅区分，一次请求不永久建租约 |
| GB-GPS-003 轨迹移动 · MobilePosition | 设备 · 3 | 移动轨迹 | Track、GbCommands.positions | 已实现但未验证 · 新绑定已编译，未跑信令专项 | 速度和时刻已接入，镜头方位缺值省略 | TC-GB-GPS-003 轨迹转弯和停止时方向速度正确 |
| GB-GPS-004 位置列表 · MobilePosition DeviceList | 设备 · 3 | 多通道位置 | GbCommands.positions、VirtualDevice.Boot.tick | 已实现但未验证 · 新绑定已编译，未跑信令专项 | 2022 按显式通道路线组装多项，未验独立采样和读回 | TC-GB-GPS-004 两项位置独立采集时间及坐标均可回读 |

## T-GB-TALK · 广播和对讲

主阶段 3 · P2 · [设计](../protocols/gb28181/audio-and-talk.md) · [任务](../roadmap/development-backlog.md#t-gb-talk)

| 编号 / 操作 | 归属 · 阶段 | 使用场景 | 实现位置 | 状态 / 证据 | 缺口或适用边界 | 验收用例与断言 |
| --- | --- | --- | --- | --- | --- | --- |
| GB-TALK-001 广播通知 · MESSAGE Broadcast | 设备 · 3 | device-cmd/broadcast | GbDialogs.broadcast、GbDialogs.reverse | 已实现但未验证 · 新绑定已编译，未跑信令专项 | 限预配置 SourceID，需核重复和拒绝 | TC-GB-TALK-001 SourceID 和 TargetID 对应，重复不双呼 |
| GB-TALK-002 广播收音 · 设备发起音频 INVITE | 设备 · 3 | 广播设备 | GbDialogs.connected、Stream.audio | 已实现但未验证 · 新绑定已编译，未跑信令专项 | 需核来端过滤与解码 | TC-GB-TALK-002 设备收到可识别合成音且静音段正确 |
| GB-TALK-003 双流程对讲 · 实时点播和广播 | 设备 · 3 | 独立对端 | GbDialogs.partner、Stream.audio | 已实现但未验证 · 新绑定已编译，未跑信令专项 | 显式 pairAudio，两腿联动需实测 | TC-GB-TALK-003 上下行用不同频率均可识别，终止无残留 |
| GB-TALK-004 单向 Talk · INVITE Talk sendonly | 设备 · 3 | live/talk | GbOffer、Stream.audio | 已实现但未验证 · 新绑定已编译，未跑信令专项 | 需核单向无反发 | TC-GB-TALK-004 只接收对端 PCMA 且不反发 |
| GB-TALK-005 双向 Talk · INVITE Talk sendrecv | 设备 · 3 | live/talk | GbOffer、Stream.audio | 已实现但未验证 · 新绑定已编译，未跑信令专项 | 需双端解码和 SSRC 隔离核对 | TC-GB-TALK-005 两方向分别解码和统计，错源无效 |
| GB-TALK-006 音频 RTP · PCMA/8000 | 设备 · 3 | 对讲帧 | Stream.audio、Packets.decode | 已实现但未验证 · 新绑定已编译，未跑信令专项 | 需核 20ms 和丢包后时钟 | TC-GB-TALK-006 每包 160 样本，丢包后时钟恢复 |
| GB-TALK-007 音画同步 · PS 时间轴或 RTCP SR | 设备 · 3 | 音视频预览 | DeviceMedia、Stream、Packets.ps / senderReport | 已实现但未验证 · 已编译，合成音与闪帧共用设备时间基准 | 未测独立客户端的音画偏差与漂移 | TC-GB-TALK-007 合成闪帧和脉冲偏移在约定阈值内 |
| GB-TALK-008 音频释放 · BYE 和租约超时 | 设备 · 3 | 停止对讲 | GbDialogs.remove、Stream.finish | 已实现但未验证 · 新绑定已编译，未跑信令专项 | 需核 BYE、音频超时与晚包 | TC-GB-TALK-008 停止后无音频，端口可复用，迟到包不污染新会话 |
