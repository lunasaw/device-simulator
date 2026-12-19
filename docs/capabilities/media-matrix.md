# MEDIA 能力与验收索引

由 [capabilities.yaml](../capabilities/capabilities.yaml) 生成，修改源后重新生成。

状态范围见[扩展候选 Mock 报告](../acceptance/remaining-33.md)、[默认版本历史报告](../acceptance/device-report.md)和[历史基线](../acceptance/baseline.md)。按行查看归属和[开发阶段](../roadmap/implementation-phases.md)，测试与外部行单列。用例按[前置与清理](../acceptance/media-cases.md)执行。

| 当前状态 | 条数 |
| --- | --- |
| 已实现且已验证 | 1 |
| 已实现但未验证 | 27 |
| 部分实现 | 0 |
| SDK已支持但未接入 | 0 |
| 实验分支已有 | 0 |
| 尚未实现 | 0 |
| 依赖上游扩展 | 0 |
| 不适用 | 1 |
| 待确认 | 0 |

## T-MEDIA-SOURCE · 素材目录

主阶段 2 · P0 · [设计](../media/media-source.md) · [任务](../roadmap/development-backlog.md#t-media-source)

| 编号 / 操作 | 归属 · 阶段 | 使用场景 | 实现位置 | 状态 / 证据 | 缺口或适用边界 | 验收用例与断言 |
| --- | --- | --- | --- | --- | --- | --- |
| MEDIA-SOURCE-001 合成 H.264 · lavfi testsrc2 | 设备 · 2 | 国标直播 | LocalPsFixtureProvider / Video.Block | 已实现但未验证 · B2 旧 160×90，候选仅编译 | 新入口用带通道和时码的合成图，未验跨周期解码 | TC-MEDIA-SOURCE-001 跨周期解出 160×90 变化帧且无子进程遗留 |
| MEDIA-SOURCE-002 预编码共享 · 只读 GOP 缓存 | 设备 · 2 | 多设备压测 | Video.Read / Video.Job | 已实现但未验证 · 只读块与共享任务代码 | 未验十读者并发及最后读者退出 | TC-MEDIA-SOURCE-002 十个读者共一份编码，关闭其一不影响其他 |
| MEDIA-SOURCE-003 文件循环 · 关键帧重入 | 设备 · 2 | 长时直播 | Video.Source.local / Block.encode | 已实现但未验证 · 探测、转码和独立文件游标 | 未验循环、末段与非闭合输入 | TC-MEDIA-SOURCE-003 非闭合 GOP 输入受控规范化，三轮连续播放 |
| MEDIA-SOURCE-004 独立通道与主辅 · 双规格编码 | 设备 · 2 | 选流 | DeviceMedia.source / Video.Block | 已实现但未验证 · DS-009、HTTP 主辅源别名及拒绝后原值核对 | 未验多通道像素及客户端识别 | TC-MEDIA-SOURCE-004 选 C1 主辅与 C2 可区分标记和规格 |
| MEDIA-SOURCE-005 H.265 · HEVC | 设备 · 2 | 高清预览 | Video.Block / Packets.ps / Packets.video | 已实现但未验证 · libx265 选择和 HEVC 分片代码 | 未验 HEVC 首 GOP，ONVIF 固定 Profile 仅支持 H.264 | TC-MEDIA-SOURCE-005 首个 GOP 可解且 probe 为 HEVC，缺依赖拒绝 |
| MEDIA-SOURCE-006 图像联动 · 裁切与缩放 | 设备 · 3 | PTZ 可视化 | VirtualDevice.Boot.tick / Stream.frame / Video.Block | 已实现但未验证 · 云台姿态写入裁切参数 | 按视频块更新，未验特征点 | TC-MEDIA-SOURCE-006 移动后特征点偏移符合方向，停止后保持 |

## T-MEDIA-SESSION · 多路会话

主阶段 2 · P0 · [设计](../media/media-session.md) · [任务](../roadmap/development-backlog.md#t-media-session)

| 编号 / 操作 | 归属 · 阶段 | 使用场景 | 实现位置 | 状态 / 证据 | 缺口或适用边界 | 验收用例与断言 |
| --- | --- | --- | --- | --- | --- | --- |
| MEDIA-SESSION-001 单租约 · reserve/start/release | 设备 · 2 | 直播启停 | DeviceMedia.reserve / Stream.start / Stream.finish | 已实现但未验证 · B1、B2 仅旧方式 | 新路径 ACK 前静默、停发及端口重用未验 | TC-MEDIA-SESSION-001 ACK 前无包，BYE 后可绑端口，重开旧包无效 |
| MEDIA-SESSION-002 并发多路 · 独立游标与端口 | 设备 · 2 | 多通道 | DeviceMedia.open / Stream / Transport | 已实现但未验证 · 按 SSRC 和读者分配独立租约 | 未验并行收流、丢包和停止隔离 | TC-MEDIA-SESSION-002 两路以上独立解码，单路停播不串流 |
| MEDIA-SESSION-003 断流恢复 · 源替换与重建 | 设备 · 2 | 播放恢复 | DeviceMedia.interrupt / DeviceMedia.offline | 已实现但未验证 · 按会话、通道释放并记录原因 | 需重新协商，未验接收侧 | TC-MEDIA-SESSION-003 断流可观测，源恢复仅新合法会话出流 |
| MEDIA-SESSION-004 背压 · 限时队列 | 设备 · 2 | 慢读者 | Stream.watch / Video.Read | 已实现但未验证 · 每路写超时、有限编码队列 | 未验慢读者和断连恢复 | TC-MEDIA-SESSION-004 拥塞时队列有界，旁路帧连续 |
| MEDIA-SESSION-005 本地预览 · fragmented MP4 | 设备 · 2 | 手动调试 | LocalPsFixtureProvider.previewMp4、DeviceManager.snapshotJpeg | 已实现但未验证 · DS-009、HTTP JPEG 和离线拒绝 | 旧 MP4 与实际画面未验，JPEG 不等同 ONVIF 快照 | TC-MEDIA-SESSION-005 只能在活动租约读到可解 MP4，关闭预览不停流 |

## T-MEDIA-RTP · 传输与时钟

主阶段 2 · P0 · [设计](../media/ps-rtp.md) · [任务](../roadmap/development-backlog.md#t-media-rtp)

| 编号 / 操作 | 归属 · 阶段 | 使用场景 | 实现位置 | 状态 / 证据 | 缺口或适用边界 | 验收用例与断言 |
| --- | --- | --- | --- | --- | --- | --- |
| MEDIA-RTP-001 跨循环 PS 时钟 · SCR PTS DTS | 设备 · 2 | 长时点播 | Stream.video / Packets.ps | 已实现但未验证 · B2 旧 VOB，候选单调时基 | 无 B 帧，未验时钟连续性和回绕 | TC-MEDIA-RTP-001 20 秒边界前后无时间倒退且持续解码 |
| MEDIA-RTP-002 分片发送 · PS over UDP | 设备 · 2 | 实时播放 | Packets.ps / Transport.Udp | 已实现但未验证 · 旧 SingleGbLiveIT，新代码分片 | 候选接收与重组未验 | TC-MEDIA-RTP-002 按 SSRC 拼回 PS，序号连续、帧独立可解 |
| MEDIA-RTP-003 主动 TCP · setup active | 设备 · 2 | TCP 点播 | Transport.Tcp.start / send | 已实现但未验证 · 主动连接与 RFC 4571 长度前缀 | 未验对端分帧与断线 | TC-MEDIA-RTP-003 独立监听端能解分帧并正常回收 |
| MEDIA-RTP-004 被动 TCP · setup passive | 设备 · 2 | TCP 点播 | Transport.Tcp.start / send | 已实现但未验证 · 被动监听与对端 IP 校验 | 未验实际连接和旧端口重用 | TC-MEDIA-RTP-004 合法对端连接后才发，断开释放监听 |
| MEDIA-RTP-005 接收反馈 · SR/RR | 设备 · 2 | 收流质量 | Packets.senderReport、Rtcp、Stream、Transport | 已实现但未验证 · 已编译，未测时钟映射 | GB 正向协商 UDP、TCP 或 RTSP，反向广播不协商反馈，未验对端 | TC-MEDIA-RTP-005 比对双方计数和 NTP 映射，结束无反馈残留 |

## T-MEDIA-ARCHIVE · 设备归档

主阶段 2 · P0 · [设计](../media/recording-engine.md) · [任务](../roadmap/development-backlog.md#t-media-archive)

| 编号 / 操作 | 归属 · 阶段 | 使用场景 | 实现位置 | 状态 / 证据 | 缺口或适用边界 | 验收用例与断言 |
| --- | --- | --- | --- | --- | --- | --- |
| MEDIA-ARCHIVE-001 按时检索 · UTC 区间 | 设备 · 2 | 设备录像查询 | Archive.query / DeviceMedia.query | 已实现但未验证 · DS-011、HTTP 两片半开区间与空集 | 多协议分页、实片和跨日专项未验 | TC-MEDIA-ARCHIVE-001 跨天、边界、空洞与分页集合一致 |
| MEDIA-ARCHIVE-002 实时录制 · 关键帧封片 | 设备 · 3 | 设备录像 | Archive.Recorder / Archive.seal | 已实现但未验证 · 合成或文件源、任务控制和原子封片代码 | 未验新片首尾、掉电及录制时间 | TC-MEDIA-ARCHIVE-002 停录后片可解，未封口不展示 |
| MEDIA-ARCHIVE-003 循环覆盖 · 配额回收 | 设备 · 3 | 存储管理 | Archive.retain / Archive.release / Archive.seal | 已实现但未验证 · 按设备限额回收自有无读者片段 | 未验满盘和读者竞争 | TC-MEDIA-ARCHIVE-003 读中片不删，满盘失败后可恢复 |
| MEDIA-ARCHIVE-004 历史预生成 · 带时码分段 | 设备 · 2 | 合成取证 | ArchiveFixture、Archive.mux、Video.Block | 已实现但未验证 · 离线生成入口已编译 | 需 FFmpeg 和可写目录，未执行生成、色块和首尾解码验收 | TC-MEDIA-ARCHIVE-004 按时间命中正确色块和机位 |
| MEDIA-ARCHIVE-005 回放控制 · seek pause scale | 设备 · 2 | 历史播放 | Stream.control / Stream.frame | 已实现但未验证 · 速率、暂停、定位和代次检查 | 限连续窗口和正向速率，未验时码及定位误差 | TC-MEDIA-ARCHIVE-005 暂停冻结，跳转到 B，倍速按标记验算 |
| MEDIA-ARCHIVE-006 下载与结束 · EOF、区间导出 | 设备 · 2 | 录像下载 | Stream.video / GbDialogs.end | 已实现但未验证 · 下载游标，正常 EOF 与提前关闭分支 | 未验接收文件完整性和结束 ACK | TC-MEDIA-ARCHIVE-006 首尾和时长命中，早停不能报完成 |

## T-MEDIA-RTSP · 受控流入口

主阶段 2 · P1 · [设计](../media/rtsp.md) · [任务](../roadmap/development-backlog.md#t-media-rtsp)

| 编号 / 操作 | 归属 · 阶段 | 使用场景 | 实现位置 | 状态 / 证据 | 缺口或适用边界 | 验收用例与断言 |
| --- | --- | --- | --- | --- | --- | --- |
| MEDIA-RTSP-001 主辅流发布 · DESCRIBE/SETUP/PLAY | 设备 · 2 | ONVIF 预览 | RtspServer.Client / Packets.video | 已实现但未验证 · 设备回环 RTSP 出口，独立读者 | 未验实际播放及像素 | TC-MEDIA-RTSP-001 主辅读者均收到正确像素，最后读者退出可回收 |
| MEDIA-RTSP-002 外部输入 · 受控拉流 | 设备 · 2 | 转送 | RtspPull / LiveInput / Video.Block | 已实现但未验证 · 持续 TCP 拉取、同源共享解码、慢读者丢旧帧 | 最多两个并行输入，源中断后新会话重试，未验实流 | TC-MEDIA-RTSP-002 拉流中断可见，恢复不越出原授权目标 |
| MEDIA-RTSP-003 按时回放 · PLAY Range clock | 设备 · 2 | 历史定位 | ReplayRequest、Stream.replayWindow | 已实现且已验证 · 两轮 Mock · ReplayWindowMock · 两个读者各自定位并命中请求窗口首帧标记 | 按模拟帧时间检查，正向连续区间 | TC-MEDIA-RTSP-003 Mock 契约核对两个读者各自定位并命中请求窗口首帧标记。原专项观察项为两读者不同时间窗首帧均命中 |
| MEDIA-RTSP-004 平台代理回收 · 代理源和输出流 | 外部 · 2 | 播放代理 | 外部平台代理 | 不适用 · 见 V 场景 | 设备只提供源，平台管理代理 | TC-MEDIA-RTSP-004 核对代理关闭且源按归属保留 |

## T-MEDIA-AUDIO · 音频管道

主阶段 3 · P2 · [设计](../media/ps-rtp.md) · [任务](../roadmap/development-backlog.md#t-media-audio)

| 编号 / 操作 | 归属 · 阶段 | 使用场景 | 实现位置 | 状态 / 证据 | 缺口或适用边界 | 验收用例与断言 |
| --- | --- | --- | --- | --- | --- | --- |
| MEDIA-AUDIO-001 合成音频 · G.711 PCMA | 设备 · 3 | 语音 | Packets.tone / Stream.audio | 已实现但未验证 · 880 Hz 合成、8 kHz PCMA | 未验频率和节律 | TC-MEDIA-AUDIO-001 独立端解出节律和预期频率 |
| MEDIA-AUDIO-002 双向音轨 · RTP 收发 | 设备 · 3 | 语音对讲 | Stream.audio / Transport.Udp | 已实现但未验证 · 按方向收发、有限抖动缓存和 A 律解码计数 | 限单声道 160 样本，未验双端 | TC-MEDIA-AUDIO-002 两端不同音调互收，任一端停后各自回收 |
| MEDIA-AUDIO-003 音画同步 · 时钟映射 | 设备 · 3 | 有声播放 | DeviceMedia.firstVideoSlot / audioPhase、Rtcp | 已实现但未验证 · 同机 RTCP CNAME、单调时钟映射与 PS 同 PTS | 只对合成标记做对齐，未验对端时钟及漂移 | TC-MEDIA-AUDIO-003 对照脉冲和画面，报告偏差与累计漂移 |
