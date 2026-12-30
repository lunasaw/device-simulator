# MEDIA 能力与验收索引

由 [capabilities.yaml](../capabilities/capabilities.yaml) 生成，修改源后重新生成。设备 Mock 契约使用 Sip-Proxy 1.8.12 和 Onvif-Proxy 0.1.4。

状态范围见[两轮全量 Mock 报告](../acceptance/full-204.md)、[默认版本历史报告](../acceptance/device-report.md)和[历史基线](../acceptance/baseline.md)。按行查看归属和[开发阶段](../roadmap/implementation-phases.md)，测试与外部行单列。用例按[前置与清理](../acceptance/media-cases.md)执行。

| 当前状态 | 条数 |
| --- | --- |
| 已实现且已验证 | 28 |
| 已实现但未验证 | 0 |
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
| MEDIA-SOURCE-001 合成 H.264 · lavfi testsrc2 | 设备 · 2 | 国标直播 | LocalPsFixtureProvider / Video.Block | 已实现且已验证 · 两轮 Mock · MediaContracts · TC-MEDIA-SOURCE-001 | 核对编码计划及内存访问单元 | TC-MEDIA-SOURCE-001 Mock 契约核对检查 H.264 编码参数、两周期访问单元和缺帧拒绝。可选专项观察为跨周期解出 160×90 变化帧且无子进程遗留 |
| MEDIA-SOURCE-002 预编码共享 · 只读 GOP 缓存 | 设备 · 2 | 多设备压测 | Video.Read / Video.Job | 已实现且已验证 · 两轮 Mock · MediaContracts · TC-MEDIA-SOURCE-002 | 核对编码计划及内存访问单元 | TC-MEDIA-SOURCE-002 Mock 契约核对十读者只提交一次编码，提前退出不影响同伴，最后退出取消待编码任务。可选专项观察为十个读者共一份编码，关闭其一不影响其他 |
| MEDIA-SOURCE-003 文件循环 · 关键帧重入 | 设备 · 2 | 长时直播 | Video.Source.local / Block.encode | 已实现且已验证 · 两轮 Mock · MediaContracts · TC-MEDIA-SOURCE-003 | 核对编码计划及内存访问单元 | TC-MEDIA-SOURCE-003 Mock 契约核对三轮非整块文件游标按时长回绕，检查转码与关键帧重入参数。可选专项观察为非闭合 GOP 输入受控规范化，三轮连续播放 |
| MEDIA-SOURCE-004 独立通道与主辅 · 双规格编码 | 设备 · 2 | 选流 | DeviceMedia.source / Video.Block / v2.media.SourceCatalog | 已实现且已验证 · 两轮 Mock · MediaContracts · TC-MEDIA-SOURCE-004 | Apple 芯片 Mac 互动演示绑定 21 个机位、27 张图与 23 段 MP4。DeviceMaterialSnapshotTest 核对快照、主辅视频和接收端隔离。只有 P0 第一路发布给平台 | TC-MEDIA-SOURCE-004 Mock 契约核对主辅流和第二通道独立选源，错误绑定保留原素材及规格。可选专项观察为选 C1 主辅与 C2 可区分标记和规格 |
| MEDIA-SOURCE-005 H.265 · HEVC | 设备 · 2 | 高清预览 | Video.Block / Packets.ps / Packets.video | 已实现且已验证 · 两轮 Mock · MediaContracts · TC-MEDIA-SOURCE-005 | 核对编码计划及内存访问单元 | TC-MEDIA-SOURCE-005 Mock 契约核对核对 HEVC 选择、PS 映射、FU 重组及编码失败回收。可选专项观察为首个 GOP 可解且 probe 为 HEVC，缺依赖拒绝 |
| MEDIA-SOURCE-006 图像联动 · 裁切与缩放 | 设备 · 3 | PTZ 可视化 | VirtualDevice.Boot.tick / Stream.frame / Video.Block | 已实现且已验证 · 两轮 Mock · MediaContracts · TC-MEDIA-SOURCE-006 | 核对编码计划及内存访问单元 | TC-MEDIA-SOURCE-006 Mock 契约核对云台方向和变焦改变裁切参数，姿态稳定且非法设置不污染配置。可选专项观察为移动后特征点偏移符合方向，停止后保持 |

## T-MEDIA-SESSION · 多路会话

主阶段 2 · P0 · [设计](../media/media-session.md) · [任务](../roadmap/development-backlog.md#t-media-session)

| 编号 / 操作 | 归属 · 阶段 | 使用场景 | 实现位置 | 状态 / 证据 | 缺口或适用边界 | 验收用例与断言 |
| --- | --- | --- | --- | --- | --- | --- |
| MEDIA-SESSION-001 单租约 · reserve/start/release | 设备 · 2 | 直播启停 | DeviceMedia.reserve / Stream.start / Stream.finish | 已实现且已验证 · 两轮 Mock · MediaContracts · TC-MEDIA-SESSION-001 | 内存传输、租约与模拟时钟 | TC-MEDIA-SESSION-001 Mock 契约核对预留至启动前静默，停止释放且旧会话不能再次发送。可选专项观察为ACK 前无包，BYE 后可绑端口，重开旧包无效 |
| MEDIA-SESSION-002 并发多路 · 独立游标与端口 | 设备 · 2 | 多通道 | DeviceMedia.open / Stream / Transport | 已实现且已验证 · 两轮 Mock · MediaContracts · TC-MEDIA-SESSION-002 | 内存传输、租约与模拟时钟 | TC-MEDIA-SESSION-002 Mock 契约核对并行主辅租约端口和 SSRC 独立，冲突与超额拒绝，单路释放无串流。可选专项观察为两路以上独立解码，单路停播不串流 |
| MEDIA-SESSION-003 断流恢复 · 源替换与重建 | 设备 · 2 | 播放恢复 | DeviceMedia.interrupt / DeviceMedia.offline | 已实现且已验证 · 两轮 Mock · MediaContracts · TC-MEDIA-SESSION-003 | 内存传输、租约与模拟时钟 | TC-MEDIA-SESSION-003 Mock 契约核对断流记录终止原因，离线拒绝新会话，恢复换源仅新租约可用。可选专项观察为断流可观测，源恢复仅新合法会话出流 |
| MEDIA-SESSION-004 背压 · 限时队列 | 设备 · 2 | 慢读者 | Stream.watch / Video.Read | 已实现且已验证 · 两轮 Mock · MediaContracts · TC-MEDIA-SESSION-004 | 内存传输、租约与模拟时钟 | TC-MEDIA-SESSION-004 Mock 契约核对模拟阻塞写触发慢读者回收，正常旁路持续发包，满队列可重试。可选专项观察为拥塞时队列有界，旁路帧连续 |
| MEDIA-SESSION-005 本地预览 · fragmented MP4 | 设备 · 2 | 手动调试 | LocalPsFixtureProvider.previewMp4、DeviceManager.snapshotJpeg | 已实现且已验证 · 两轮 Mock · MediaContracts · TC-MEDIA-SESSION-005 | 内存传输、租约与模拟时钟 | TC-MEDIA-SESSION-005 Mock 契约核对核对 MP4 活跃租约门控、惰性缓存和退订隔离，快照离线及编码异常拒绝。可选专项观察为只能在活动租约读到可解 MP4，关闭预览不停流 |

## T-MEDIA-RTP · 传输与时钟

主阶段 2 · P0 · [设计](../media/ps-rtp.md) · [任务](../roadmap/development-backlog.md#t-media-rtp)

| 编号 / 操作 | 归属 · 阶段 | 使用场景 | 实现位置 | 状态 / 证据 | 缺口或适用边界 | 验收用例与断言 |
| --- | --- | --- | --- | --- | --- | --- |
| MEDIA-RTP-001 跨循环 PS 时钟 · SCR PTS DTS | 设备 · 2 | 长时点播 | Stream.video / Packets.ps | 已实现且已验证 · 两轮 Mock · MediaContracts · TC-MEDIA-RTP-001 | 内存包序列与虚拟时钟 | TC-MEDIA-RTP-001 Mock 契约核对解析 PS 的 SCR 和 PTS，验证跨二十秒边界及三十三位回绕连续。可选专项观察为20 秒边界前后无时间倒退且持续解码 |
| MEDIA-RTP-002 分片发送 · PS over UDP | 设备 · 2 | 实时播放 | Packets.ps / Transport.Udp | 已实现且已验证 · 两轮 Mock · MediaContracts · TC-MEDIA-RTP-002 | 内存包序列与虚拟时钟 | TC-MEDIA-RTP-002 Mock 契约核对逐包核对 SSRC、序号和时戳，按 PES 长度重组并检查数据与缺包。可选专项观察为按 SSRC 拼回 PS，序号连续、帧独立可解 |
| MEDIA-RTP-003 主动 TCP · setup active | 设备 · 2 | TCP 点播 | Transport.Tcp.start / send | 已实现且已验证 · 两轮 Mock · MediaContracts · TC-MEDIA-RTP-003 | 内存包序列与虚拟时钟 | TC-MEDIA-RTP-003 Mock 契约核对主动连接适配器只走拨号，校验 RFC4571 连续帧与超长拒绝。可选专项观察为独立监听端能解分帧并正常回收 |
| MEDIA-RTP-004 被动 TCP · setup passive | 设备 · 2 | TCP 点播 | Transport.Tcp.start / send | 已实现且已验证 · 两轮 Mock · MediaContracts · TC-MEDIA-RTP-004 | 内存包序列与虚拟时钟 | TC-MEDIA-RTP-004 Mock 契约核对被动连接适配器只走接收，拒绝异源并核对分帧及回收。可选专项观察为合法对端连接后才发，断开释放监听 |
| MEDIA-RTP-005 接收反馈 · SR/RR | 设备 · 2 | 收流质量 | Packets.senderReport、Rtcp、Stream、Transport | 已实现且已验证 · 两轮 Mock · MediaContracts · TC-MEDIA-RTP-005 | 反向广播不协商反馈 | TC-MEDIA-RTP-005 Mock 契约核对解析 SR 时间和计数，RR 回绕、重排、异源和停机后反馈不串流。可选专项观察为比对双方计数和 NTP 映射，结束无反馈残留 |

## T-MEDIA-ARCHIVE · 设备归档

主阶段 2 · P0 · [设计](../media/recording-engine.md) · [任务](../roadmap/development-backlog.md#t-media-archive)

| 编号 / 操作 | 归属 · 阶段 | 使用场景 | 实现位置 | 状态 / 证据 | 缺口或适用边界 | 验收用例与断言 |
| --- | --- | --- | --- | --- | --- | --- |
| MEDIA-ARCHIVE-001 按时检索 · UTC 区间 | 设备 · 2 | 设备录像查询 | Archive.query / DeviceMedia.query | 已实现且已验证 · 两轮 Mock · MediaContracts · TC-MEDIA-ARCHIVE-001 | 内存存储与合成录像片段 | TC-MEDIA-ARCHIVE-001 Mock 契约核对跨日、半开边界、空洞和分页快照集合一致，重复或重叠片段拒绝。可选专项观察为跨天、边界、空洞与分页集合一致 |
| MEDIA-ARCHIVE-002 实时录制 · 关键帧封片 | 设备 · 3 | 设备录像 | Archive.Recorder / Archive.seal | 已实现且已验证 · 两轮 Mock · MediaContracts · TC-MEDIA-ARCHIVE-002 | 内存存储与合成录像片段 | TC-MEDIA-ARCHIVE-002 Mock 契约核对模拟写入、封存发布和失败，未封口不可查，失败不发布半片。可选专项观察为停录后片可解，未封口不展示，10 帧/秒时每 10 帧封装时长为 1 秒 |
| MEDIA-ARCHIVE-003 循环覆盖 · 配额回收 | 设备 · 3 | 存储管理 | Archive.retain / Archive.release / Archive.seal | 已实现且已验证 · 两轮 Mock · MediaContracts · TC-MEDIA-ARCHIVE-003 | 内存存储与合成录像片段 | TC-MEDIA-ARCHIVE-003 Mock 契约核对配额耗尽保护在读和预置片，释放后重试按最早自有片回收。可选专项观察为读中片不删，满盘失败后可恢复 |
| MEDIA-ARCHIVE-004 历史预生成 · 带时码分段 | 设备 · 2 | 合成取证 | ArchiveFixture、Archive.mux、Video.Block | 已实现且已验证 · 两轮 Mock · MediaContracts · TC-MEDIA-ARCHIVE-004 | 内存存储与合成录像片段 | TC-MEDIA-ARCHIVE-004 Mock 契约核对预生成计划绑定 UTC、颜色和机位，拒绝越界帧和无效片名。可选专项观察为按时间命中正确色块和机位 |
| MEDIA-ARCHIVE-005 回放控制 · seek pause scale | 设备 · 2 | 历史播放 | Stream.control / Stream.frame | 已实现且已验证 · 两轮 Mock · MediaContracts · TC-MEDIA-ARCHIVE-005 | 内存存储与合成录像片段 | TC-MEDIA-ARCHIVE-005 Mock 契约核对虚拟时钟核对暂停冻结、跳转第二片、倍速间隔与非法操作不改状态。可选专项观察为暂停冻结，跳转到 B，倍速按标记验算 |
| MEDIA-ARCHIVE-006 下载与结束 · EOF、区间导出 | 设备 · 2 | 录像下载 | Stream.video / GbDialogs.end | 已实现且已验证 · 两轮 Mock · MediaContracts · TC-MEDIA-ARCHIVE-006 | 内存存储与合成录像片段 | TC-MEDIA-ARCHIVE-006 Mock 契约核对按下载窗口核对首尾包、时长与单次 EOF，提前关闭不触发完成回调。可选专项观察为首尾和时长命中，早停不能报完成 |

## T-MEDIA-RTSP · 受控流入口

主阶段 2 · P1 · [设计](../media/rtsp.md) · [任务](../roadmap/development-backlog.md#t-media-rtsp)

| 编号 / 操作 | 归属 · 阶段 | 使用场景 | 实现位置 | 状态 / 证据 | 缺口或适用边界 | 验收用例与断言 |
| --- | --- | --- | --- | --- | --- | --- |
| MEDIA-RTSP-001 主辅流发布 · DESCRIBE/SETUP/PLAY | 设备 · 2 | ONVIF 预览 | RtspServer.Client / Packets.video | 已实现且已验证 · 两轮 Mock · MediaContracts · TC-MEDIA-RTSP-001 | 内存 RTSP 对端和媒体适配器 | TC-MEDIA-RTSP-001 Mock 契约核对内存 DESCRIBE、SETUP、PLAY 核对主辅规格及会话隔离，停一路不影响另一路。可选专项观察为主辅读者均收到正确像素，最后读者退出可回收 |
| MEDIA-RTSP-002 外部输入 · 受控拉流 | 设备 · 2 | 转送 | RtspPull / LiveInput / Video.Block | 已实现且已验证 · 两轮 Mock · MediaContracts · TC-MEDIA-RTSP-002 | 内存 RTSP 对端和媒体适配器 | TC-MEDIA-RTSP-002 Mock 契约核对内存拉流检查授权轨道、断流重建、跨源和错误编码拒绝。可选专项观察为拉流中断可见，恢复不越出原授权目标 |
| MEDIA-RTSP-003 按时回放 · PLAY Range clock | 设备 · 2 | 历史定位 | ReplayRequest、Stream.replayWindow | 已实现且已验证 · 两轮 Mock · MediaContracts · TC-MEDIA-RTSP-003 | 按模拟帧时间检查，正向连续区间 | TC-MEDIA-RTSP-003 Mock 契约核对双回放租约时间窗独立，立即定位、时戳、CSeq 和越界拒绝。可选专项观察为两读者不同时间窗首帧均命中 |
| MEDIA-RTSP-004 平台代理回收 · 代理源和输出流 | 外部 · 2 | 播放代理 | 外部平台代理 | 不适用 · 见 V 场景 | 设备只提供源，平台管理代理 | TC-MEDIA-RTSP-004 核对代理关闭且源按归属保留 |

## T-MEDIA-AUDIO · 音频管道

主阶段 3 · P2 · [设计](../media/ps-rtp.md) · [任务](../roadmap/development-backlog.md#t-media-audio)

| 编号 / 操作 | 归属 · 阶段 | 使用场景 | 实现位置 | 状态 / 证据 | 缺口或适用边界 | 验收用例与断言 |
| --- | --- | --- | --- | --- | --- | --- |
| MEDIA-AUDIO-001 合成音频 · G.711 PCMA | 设备 · 3 | 语音 | Packets.tone / Stream.audio | 已实现且已验证 · 两轮 Mock · MediaContracts · TC-MEDIA-AUDIO-001 | 合成音调、PCMA 和虚拟时钟 | TC-MEDIA-AUDIO-001 Mock 契约核对从 A 律样本测算音调频率、脉冲节律和周期回绕。可选专项观察为独立端解出节律和预期频率 |
| MEDIA-AUDIO-002 双向音轨 · RTP 收发 | 设备 · 3 | 语音对讲 | Stream.audio / Transport.Udp | 已实现且已验证 · 两轮 Mock · MediaContracts · TC-MEDIA-AUDIO-002 | 合成音调、PCMA 和虚拟时钟 | TC-MEDIA-AUDIO-002 Mock 契约核对双向 PCMA 各自时钟、解码及乱序丢包统计，单向限制和停止隔离。可选专项观察为两端不同音调互收，任一端停后各自回收 |
| MEDIA-AUDIO-003 音画同步 · 时钟映射 | 设备 · 3 | 有声播放 | DeviceMedia.firstVideoSlot / audioPhase、Rtcp | 已实现且已验证 · 两轮 Mock · MediaContracts · TC-MEDIA-AUDIO-003 | 合成音调、PCMA 和虚拟时钟 | TC-MEDIA-AUDIO-003 Mock 契约核对比对视频标记与音频脉冲的虚拟时钟偏差、累计漂移及同一 PS 内 PTS。可选专项观察为对照脉冲和画面，报告偏差与累计漂移 |
