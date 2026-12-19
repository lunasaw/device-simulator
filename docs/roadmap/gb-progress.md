# 新入口的国标适配记录

> 本文保留历史版本的接口与差异记录。当前 SDK、构建和运行开关见[发布版说明](extended-build.md)。

扩展候选与锁定版本分开维护。最新 [逐项复核](../acceptance/remaining-33.md)、[构建与配置](extended-build.md)、[Onvif-Proxy 开发提示词](onvif-handoff.md)和 [Sip-Proxy 开发提示词](sip-handoff.md)已更新。下文保留此前记录。

基线为 `771a18f724f90403186984019ae6fd2735aa6fe1`。本轮保留 SingleGbMain 的旧参数、SingleGbSession、LabLiveDispatcher 和批量 UDP 入口。新配置入口通过 [GbBinding](../../src/main/java/io/github/lunasaw/devicesimulator/gb/GbBinding.java) 持有一次开机的 DevicePort。以下记录代码可达范围，逐项状态、用例编号和遗留条件以[国标矩阵](../capabilities/gb28181-matrix.md)为准。共 98 条设备项。JDK 17 编译完成。本轮没有执行独立 SIP、RTP、解码、RTSP、容量或平台实验。接口级读数仅证明候选设备返回的状态。

## 按任务检查

| 任务及范围 | 代码与本次动作 | 仍需的证据或缺口 |
| --- | --- | --- |
| T-GB-REG · GB-REG-001 至 GB-REG-011 | [GbEngine](../../src/main/java/io/github/lunasaw/devicesimulator/gb/GbEngine.java) 保留 Sip-Proxy REGISTER、Digest、CSeq 和事务期限。GbBinding 独立维护开机租期、保活、暂停、退避、拒绝和退场。GbTcp 使用连接内 Content-Length 分帧，GbXml 按绑定字符集读写 | 对端检查 Contact、挑战、零租期、断链与过期，TCP 和中文原始字节未验。版本头仅按显式档位声明并记录对端结果 |
| T-GB-QUERY · GB-QUERY-001 至 GB-QUERY-005 | [GbCommands](../../src/main/java/io/github/lunasaw/devicesimulator/gb/GbCommands.java) 按快照生成设备信息、状态、录像和布防信息，查询看守位与虚拟存储 | 需对端验证时区、字段和存储变化。未启用写录配额时无虚拟卡 |
| T-GB-CATALOG · GB-CATALOG-001 至 GB-CATALOG-005 | 设备和通道分开寻址，冻结目录，按编码后预算分批。[GbService](../../src/main/java/io/github/lunasaw/devicesimulator/gb/GbService.java) 等上一批 2xx 后再发。GbEvents 比对前后通道状态 | 空集、丢批、快照一致性待验。运行时允许开关通道。DS-004 已验证在线增删读回，ADD、DEL 通知未验 |
| T-GB-LIVE · GB-LIVE-001 至 GB-LIVE-016 | [GbOffer](../../src/main/java/io/github/lunasaw/devicesimulator/gb/GbOffer.java) 用 SDK 解析 SDP，限定单媒体段、授权 IP 和端口，支持 PS、主辅、UDP、主动或被动 TCP。[GbDialogs](../../src/main/java/io/github/lunasaw/devicesimulator/gb/GbDialogs.java) 按对话预留、ACK 后开流，处理 CANCEL、超时、BYE、迟到和重邀 | 必须验多路首帧、SSRC 和时钟、停止静默与端口释放。RTCP 限显式独立授权端口，UDP 与 TCP 支持复合包，TCP 不重试初连 |
| T-GB-PLAYBACK · GB-PLAYBACK-001 至 GB-PLAYBACK-013 | RecordInfo 按通道、时间、类型检索。独立 Playback 与 Download 租约。ManSrtspParser 解析 INFO，校验内外 CSeq 后暂停、恢复、变速、按 NPT 定位、结束。自然结束触发一次 MediaStatus | 仅连续且格式一致的完整窗口，跨洞拒绝。需核独立收流、首尾时码与通知因果关系 |
| T-GB-CONFIG · GB-CONFIG-001 至 GB-CONFIG-010 | 读写 BasicParam，按设备快照保存，TeleBoot 异步重启虚拟设备。Guard、ResetAlarm、Record 和 StopRecord 调用实际设备或录制引擎。[GbPlan](../../src/main/java/io/github/lunasaw/devicesimulator/gb/GbPlan.java) 校验并恢复每周主流录像计划，按站点时区映射 UTC 区间 | 只支持已列配置类型。源编码路径每个访问单元为 IDR，IFrameCmd 提前调度下一个自含关键帧，检查参数集和 IDR。实际文件写入、封口、跨日和故障回滚待验 |
| T-GB-PTZ · GB-PTZ-001 至 GB-PTZ-015 | [GbPtz](../../src/main/java/io/github/lunasaw/devicesimulator/gb/GbPtz.java) 复用 PTZInstructionFormat，校验 A5、版本校验位、地址 1、校验和与轴向冲突。CameraHead 处理方向、镜头、停止、预置位、巡航、扫描、辅助开关及看守位 | 须用命令实包与状态回查验证，姿态坐标不代表接收端画面变化，辅助输出限开关 |
| T-GB-EVENT · GB-EVENT-001 至 GB-EVENT-011 | [GbEvents](../../src/main/java/io/github/lunasaw/devicesimulator/gb/GbEvents.java) 按对话维护 Catalog、Alarm、MobilePosition 和 PTZPosition 的订阅与通知，记录续期、退订、到期。主动告警分开统计事务和业务回执 | GbBindings 为同一设备的不同目标分别创建引擎、对话和过滤器，复用同一份录像计划。已从 HTTP 核对两个上级的状态和去重计数。需验通知次序、筛选、回执和复位。历史报警查询无明确列表契约，保留 501 |
| T-GB-GPS · GB-GPS-001 至 GB-GPS-004 | Track 提供采集时刻、坐标和速度，GbCommands.positions 生成单点或 2022 位置列表。设备级和通道级查询只返回当次数据 | 明确配置通道路线时逐通道采样。未指定镜头朝向时省略 Direction。需核上级消费、不同订阅周期和跨日 |
| T-GB-TALK · GB-TALK-001 至 GB-TALK-008 | 广播接受后先预留收音端口，业务 Response 获确认才发反向 INVITE。支持上级发起的 PCMA 单向或双向 Talk、同通道双 Play 配对和超时清理 | 广播限单个预配置 SourceID，信令仍经已授权上级。需分别验收音频方向、抖动、端口和频率。PS 合成音使用视频时基，独立合成音视频使用同一开机基准和 RTCP CNAME，未测实际偏移 |

## 锁定 SDK 的最小复现条件

对照 [SDK 版本清单](gb-sdk.md) 和 Sip-Proxy `553ac85f27f09732d4cf8783f1251d40b4634bf7`。本机制品 gb28181-client、gb28181-server、gb28181-common、sip-common 的四个 1.8.10 JAR 均复核 SHA-256，与清单一致。以下是源码差异和后续上游复现输入，未运行上游专项。

| 输入与期望 | 1.8.10 可见路径与兼容处理 |
| --- | --- |
| D7、D8 分别收到 401，再分别认证注销，身份独立且 Expires 保持 0 | 原生注册重试读取共享 supplier。模拟器继续使用独立 FromDevice 与显式到期值。建议保留旧 API 并增加按原请求传入身份和到期值的重载 |
| 两项目录和录像，要求每页 Num 匹配 Item 数，第一页无确认时停止 | DeviceResponse 和 DeviceRecord 的 XmlElementWrapper 未携批次属性，批量方法缺逐批确认回调。适配器按冻结快照写 Num 并走 SDK MESSAGE。建议增加带 Num 的包装对象和逐页 Future |
| 单个 D7 的两个回放对话各发内层 CSeq 1 的 PAUSE | ClientInfoEvent 缺对话键。当前直接在既有 JAIN 请求处理器按 Call-ID 与双 tag 定位，再复用 SDK ManSrtspParser。建议增加可返回拒绝或 MANSRTSP 应答的对话处理器 |
| 两份 Catalog 订阅仅换 Event id，取消其一，另一份需保持有效 | SubscribeRegistry 按设备键管理，便捷通知方法发 MESSAGE。候选复用 SDK NOTIFY 构造器设置 Event、Subscription-State 与双 tag。建议提供独立的对话句柄 |
| 同一通道发 Query Alarm，要求时间过滤、历史列表及空集，不新增实时告警 | 固定版 ClientListenerAdapter.onAlarmQuery 分支接收单个 DeviceAlarmNotify 并调用 sendAlarmCommand。2022 A.2.4.6 描述报警订阅，A.2.6.3 为通知回执。缺历史列表模型及明确的消费者约定。需提供实际历史查询请求、空集与多条应答，再由上游加入独立查询回调。GB-EVENT-010 不发送虚构的新告警 |
| 查询 R17 的 00:01 至 00:03，或发送 IFrameCmd 和带两个采样时刻的位置列表 | InviteEntity 使用 PlayBack 与 NTP 时间。标准档使用 Playback 和 UNIX 秒，SDK 档显式处理时间差。IFrameCmd 与 IFameCmd 仅按配置兼容。MobilePositionNotify 仅一项，适配器写 2022 列表。建议 SDK 提供显式时间策略、兼容别名与列表实体 |

## 历史实验迁移

按[固定提交表](historical-branch-review.md)只读查阅。495a1d0 的 LabPlaybackNegotiation 用 SDK 提取单媒体段和 SSRC，目标改为部署授权元组与真实 UTC 区间。54c21f8 的 LabPlaybackDispatcher 预约、ACK、超时和撤销机制移入多对话分派。a0373c0 的固定四秒样片及独立解码流程保留为对照，实际内容改用 [统一媒体引擎](media-progress.md)。7ab52c0 的全局身份反例用于约束本次身份选择。没有切换分支或重跑旧实验，历史结果仅供选择专项用例。
