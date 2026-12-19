# 候选媒体实现与核对范围

扩展候选与锁定版本分开维护。最新 [逐项复核](../acceptance/remaining-33.md)、[构建与配置](extended-build.md)、[Onvif-Proxy 开发提示词](onvif-handoff.md)和 [Sip-Proxy 开发提示词](sip-handoff.md)已更新。下文保留此前记录。

本次涉及 [媒体矩阵](../capabilities/media-matrix.md) 的 28 项设备能力。MEDIA-RTSP-004 属于外部平台。候选入口是 [DeviceMedia](../../src/main/java/io/github/lunasaw/devicesimulator/media/DeviceMedia.java)，每台设备的每次开机只创建一个。旧手动模式保留 LocalPsFixtureProvider 及 MP4。下表记录实现位置，验收标准仍按[逐条 TC](../acceptance/media-cases.md)。本轮只允许接口自测，编译、配置回读和检索不能证明播放、收音、封片或容量。

| 任务与编号 | 实际路径 | 尚需独立验证 |
| --- | --- | --- |
| T-MEDIA-SOURCE · MEDIA-SOURCE-001 至 MEDIA-SOURCE-006 | [Video](../../src/main/java/io/github/lunasaw/devicesimulator/media/Video.java) 从部署引用选择合成图、文件、受控输入，按源版本、角色、姿态、机位与时段共享编码块。支持 H.264、H.265，文件先探测再转码 | 文件循环、动态机位、主辅规格与首个 GOP，十读者实际复用。锁定 ONVIF SDK 的固定 Profile 仅支持 H.264，内置出口拒绝 HEVC |
| T-MEDIA-SESSION · MEDIA-SESSION-001 至 MEDIA-SESSION-005 | [Stream](../../src/main/java/io/github/lunasaw/devicesimulator/media/Stream.java) 在 ACK 或 PLAY 后独立启动，租约持有读引用、时钟、SSRC 和传输。故障触发按会话释放，新入口提供本机 JPEG，预览 MP4 仅原单机入口 | 读者相互隔离、迟到 ACK/BYE、断流、慢读者、释放和重开 |
| T-MEDIA-RTP · MEDIA-RTP-001 至 MEDIA-RTP-005 | [Packets](../../src/main/java/io/github/lunasaw/devicesimulator/media/Packets.java) 封装 PS，或独立分片 H.264/HEVC。 [Transport](../../src/main/java/io/github/lunasaw/devicesimulator/media/Transport.java) 支持 UDP 和两种 TCP 角色。显式协商时处理 UDP、TCP 视频及 UDP 对讲 SR/RR，RTSP 使用协商的反馈通道 | 未验时钟回绕、重组解码、RTCP 统计、错误来源和监听释放。Rtcp 按每个报告块的 SSRC 过滤，反向广播无 RTCP |
| T-MEDIA-ARCHIVE · MEDIA-ARCHIVE-001 至 MEDIA-ARCHIVE-006 | [Archive](../../src/main/java/io/github/lunasaw/devicesimulator/media/Archive.java) 保存预制文件或按需合成时间线，支持连续区间检索、手动与计划录制、配额和读保护。Stream 按内容时间调度暂停、继续、定位、倍率与下载，GbDialogs 区分自然结束和取消 | 未验时码、跨片、实际停录封片、重启与满盘覆盖。ArchiveFixture 支持离线生成和摘要核对，合成时间线按需编码 |
| T-MEDIA-RTSP · MEDIA-RTSP-001 至 MEDIA-RTSP-003 | [RtspServer](../../src/main/java/io/github/lunasaw/devicesimulator/media/RtspServer.java) 绑定回环，支持单轨、TCP 交织、显式许可的 UDP 端口对及录像 UTC 范围。 [RtspPull](../../src/main/java/io/github/lunasaw/devicesimulator/media/RtspPull.java) 只连获准回环或显式私网端点 | 未验读者、时窗、EOF。LiveInput 按源共享持续连接，慢读者可能丢弃旧帧。未实现完整 ONVIF 回放扩展 |
| T-MEDIA-AUDIO · MEDIA-AUDIO-001 至 MEDIA-AUDIO-003 | Stream 和 Packets 处理 UDP PCMA 收发、抖动队列、解码采样计数与峰值。PS 可选同一视频时基的合成音 | 未验单双向频率、时长、音画偏差及漂移。独立合成轨道使用设备开机相位与统一 RTCP CNAME |

## 历史路径

在当前工作树以指定提交只读查阅，未检出分支或启动实验。

- 3d6224fde5c5d35f2a9b869a7a587d0a700b3b15 的 GbMediaScaleSmoke 分离每路资源。本次每个 Stream 保存独立租约和计数，设备实例间只共享不可变素材。16 路实测属于历史验证器。
- 495a1d01376ffa6693a4741f30de8575cc334621 的协商、54c21f8ce1b77a2aa7f149b483e2472a2af0ec8a 的预约和 a0373c08af7d0e9e8d1bd31dcef0f9fbe515ec5f 的 LocalGbPlaybackDecodeIT 分离会话准备、ACK、发送、停止。当前改为真实时间窗与首帧预备，沿用 ACK 前无包和释放后静默的验收条件，未运行旧回环解码器。
- c573163c6365d11c24542f950a2a516b0b745562 的双路验证与 9f8d16aa40d452236284ce823033a292de96358a 的整片归档采用颜色和独立读取。当前将颜色、机位和 UTC 对应到一个设备的多通道与片段索引，不引入实验中继制品。历史 3 帧、18 帧均不作候选结果。
