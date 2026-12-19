# 录像检索、回放控制与下载

**新增配置入口**　GbCommands 可对父设备或其通道进行 RecordInfo 检索，按时间交集和类型过滤。GbOffer 对 Playback 和 Download 解析秒级区间，最长 24 小时，仅接受连续可读取内容。GbDialogs 使用 SDK ManSrtspParser 校验对话内暂停、恢复、倍率、NPT 定位和结束。自然 EOF 才提交 MediaStatus，未验证真实读者的文件或帧。[实现与未验范围](../../roadmap/gb-progress.md)

## 基线与设计依据

T-GB-PLAYBACK 目标为同一内容时间线可定位、回放和下载。现有设备级 RecordInfo 样例返回 501。平台父设备 URI 搭配 XML 通道 ID 时，GbEngine.handleQuery 第 659 行提前返回，按源码将表现为超时。parseQuery 也尚未保留时间范围与 Type 字段。直播入口拒绝 Playback，未分派 INFO。历史 3d6224f 是固定样片验证。云端录制、平台转存和级联鉴权由 Voglander 及媒体节点负责。

## 检索与时间基准

POST /api/v1/playback/records 经 DeviceRecordingService、ChannelArchiveCommand.sendQuery，SIP MESSAGE 送父设备 D7，Query/RecordInfo 的 DeviceID 为 C1。SN 701 为讲解示例，实测记录平台 reserveQuerySn 生成值。StartTime 与 EndTime 用无时区本地时间，按该绑定设置的站点时区转为 UTC，Type 过滤录像类型，额外条件按双方约定校验。按 9.7 和附录 M 先回 200，再回同 SN 的 Response，SumNum 为总段数，RecordList 的 Num 是本批数，Item 写 DeviceID、Name、StartTime、EndTime、Type、Secrecy 等字段。按稳定片段 ID 去重，空集 SumNum=0 并省略列表。串行收齐各批 200 后释放查询快照。缺批或超时保留未完成诊断，不能回空成功。

平台 handleRecordInfo 写 RecordInfoCacheManager 并发 LocalRecordInfoEvent。DeviceRecordingService 限制 16 个并发查询，每 200 ms 检查一次，至多 12 秒，校验父设备与 SN 键、总数，再过滤通道或父 ID、截取相交窗口、按起止去重排序。拟在该预算内确认每批，检查跨日和空洞。平台按相同起止时间去重可能合并不同素材，应用独立对端另验真实文件集合。

| 字段 | 2022 附录 G 与 9.8、9.9 | 1.8.10 与兼容提案 |
| --- | --- | --- |
| s、u | Playback 或 Download，简写 u=通道ID:类型，0 全部、1 手动、2 报警、3 定时 | InviteSessionNameEnum 用 PlayBack，显式允许该拼法。u 只作索引，不发起任意 URL 请求 |
| t | 附录 G 指明 UNIX 秒。R17 站点固定 UTC，2026-12-01 00:01:00 至 00:03:00 取 1796083260 和 1796083380 | 通用 [SDP](https://datatracker.ietf.org/doc/html/rfc4566) 采用 NTP 秒。InviteEntity 调 SipUtils.toNtpTimestamp 将无时区文本按 UTC 加 2208988800，得到 4005072060 和 4005072180。SDK 档先扣偏移复原无时区文本，再按约定站点区解释。解析失败产生的 0 不能转直播 |
| y、m、a | 历史标志为 1，按实际媒体端口和 PT 选 PS。下载可给整数 downloadspeed，filesize 单位字节 | GbUtil.genSsrc 生成域片段和四位随机尾部，可能只有九位。兼容档保留线值并按会话类型区分，标准档拒绝不合规值。端口规则同[直播](live-stream.md) |

上述偏差需显式按上级版本选择，禁止按时间数字大小静默猜错年代。与 ONVIF 共用 UTC 半开区间索引，精确到可解码点并报告实际第一帧。索引冻结引用，循环覆盖不可删除在读段。缺文件、全空时间窗在建会话前明确失败，缺中间片段默认只播放连续段并报告结束，允许跨洞的场景应单独约定跳转时间和画面标记。

## 对话和命令

POST /api/v1/playback/start 或 /session 进入平台历史流程，目标为 ChannelArchiveCommand.invite 指向通道，按 INVITE、最终应答、ACK 启动独立游标。POST /api/v1/playback/control 按 streamId 查历史会话，GbDeviceCommandService 将命令交 ArchiveInfoTransport 在原 Call-ID 对话内发 INFO，等待至多 7 秒。标准 9.8.3.2、附录 B 用 Application/MANSRTSP 载荷，属于 [legacy INFO](https://datatracker.ietf.org/doc/html/rfc6086) 用法。内层起始行是方法和 RTSP/1.0，内层 CSeq 与外层 SIP CSeq 分别保存。拟将 ManSrtspParser 的宽松解析结果再校验，原子提交后应答。可带内层状态行、同 CSeq、定位后的 RTP-Info。SDK 默认发送空 200 仅证实事务。

| 平台动作 | 线上命令 | 设备效果及验证 |
| --- | --- | --- |
| PLAY_RESUME | PAUSE，PauseTime 为 now | SDK 枚举名易误读，实际暂停。冻结游标，清待发媒体，计时观察无后续数据 |
| PLAY_NOW | PLAY，Range 为 npt=now- | 保留倍率，从冻结点恢复，避免补发暂停期间内容 |
| PLAY_RANGE | PLAY，Range 为 npt=60- | 本例定位窗口起点后 60 秒，即 00:02:00。平台接受 0 至 86400 秒，设备还需检查窗口和空洞。从前一可解码点预读，丢弃旧队列，校验标记。smpte 格式列为额外兼容验收 |
| PLAY_SPEED | PLAY，Scale 浮点值 | 平台可传 0.25 至 8，按实际支持集合验证。用已解码帧的内容时间差除墙钟差分别检验 0.5、2 倍。倒放需要逆向索引，各阶段不默认承诺 |
| 停止 | 平台 /stop 或独立对端 TEARDOWN | TEARDOWN 结束发送，BYE 终止 SIP 对话。任一路由先到都应取消排队、读引用及端口租用，等待 BYE 有上限 |

同一 SIP 事务重复时重发旧应答，不再次 seek。对话外、过时 CSeq、无效 Scale、越界 Range 不修改游标。每次成功改变游标增加媒体代际，旧解码回调无权发包。下载由独立对端发 Download INVITE，接收 RTP 保存文件并校验窗口、解码末帧和大小。平台是否提供相应下载入口待确认。

## 自然结束及集成风险

A.2.5.4 规定历史媒体发送完成用 MESSAGE、Notify/MediaStatus、SN、DeviceID、NotifyType=121。回放和下载按各自对话关联，同一自然结束仅生成一次业务事件，事务可重传。主动停播或源丢失不能冒充完整下载。等 200 与 BYE 分别记录，超时本地仍必须回收。Voglander 当前 MediaSessionManager.onMediaStatus 调用 onBye(deviceId)，按设备或通道匹配未关闭会话。平台多路并存时存在误关风险，先在隔离实例并行播一路直播和一路历史，核对终态隔离，再决定是否需要平台按对话关联。单路通过不能外推并发。
