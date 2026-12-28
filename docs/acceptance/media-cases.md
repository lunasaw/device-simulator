# 媒体独立接收与解码用例

本轮范围、各 TC 的 Mock 输入和预期见[逐项契约](remaining-33.md#逐项复核)。下方保留原专项流程，须用户另行要求才运行。

使用[媒体索引](../capabilities/media-matrix.md)中的每条 TC 断言和下列同组步骤。输入必须带已知轨道、帧号、机位和期望时间，接收进程与发送进程独立。记录 FFmpeg/FFprobe 版本、轨道、字节、连续帧、首尾时钟和退出状态。

TC-MEDIA-ARCHIVE-002 补充封装时长检查。单独运行 `mvn -Dtest=ArchiveMuxTimeIT test`，分别用本机 FFmpeg 生成一秒 H.264 和 H.265 测试帧，经实际录制封装器写入 MKV 后，要求可解码且探测时长为 1000 毫秒。连续录制时还应确认前一段的结束时间没有阻止下一次录像启动。

| 组 | 操作 | 通过条件与反例 | 结束检查 |
| --- | --- | --- | --- |
| T-MEDIA-SOURCE | 同源开两读者，另开主辅和 C2，跨循环，模拟缺编码器 | 对照实测规格和标记，预生成只编码一次，缺依赖明确拒绝 | 引用归零、无工作子进程 |
| T-MEDIA-RTP | UDP 及 TCP 两角色分别收包，重建 PS，跨循环和回绕 | SSRC 与序号正确，SCR、PTS 和音轨时钟可解释；半包合包不丢帧 | 停止后静默、端口可复用 |
| T-MEDIA-SESSION | 延迟 ACK，同时点播，设置一慢读者，停一路再立刻重开 | ACK 前无数据，另一路持续，旧 ACK/BYE 不串台，MP4 独立标为本机 | 所有租约和发送任务清空 |
| T-MEDIA-RTSP | 按 token 直连主辅源，两个读者选不同范围，另测停一路 | 实际解码及颜色时码命中，URI 有效但无帧仍失败 | TEARDOWN 后本次读者释放，其他读者继续。代理另验 |
| T-MEDIA-ARCHIVE | 按[录像样本](../media/recording-engine.md)跨段、暂停、跳转、变速、下载、中断。可写模式另验新片与配额回收 | 核画面时钟、速率和 EOF，空洞无流，读中片不被覆盖 | 释放游标，检查临时片和索引 |
| T-MEDIA-AUDIO | 两端各发不同频率，配合每秒脉冲和闪屏，持续观测 | 核频谱、时长、单向无反向包、双向均可解，按约定阈值核偏差 | 收发两端静默、进程退出 |

现有 JAR 用 SingleGbLiveIT 做基础回归。对已授权无凭据合成 RTSP 流，可在独立接收端用 `ffprobe -v error -rtsp_transport tcp -show_streams "$LAB_URI"` 和 `ffmpeg -nostdin -v error -rtsp_transport tcp -i "$LAB_URI" -map 0:v:0 -frames:v 10 -f framemd5 -` 复核轨道和十帧变化。调用方设总截止，无凭据以外的地址不进入命令记录。十帧短测不能覆盖循环或历史定位。
