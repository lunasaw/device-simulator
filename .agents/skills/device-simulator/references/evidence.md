# 从哪里读到测试结果

以下是已知实例的只读观测点。区分控制台、独立上级和目标平台。先核对实例归属、版本与运行号。只问能力时用文档和代码即可，无需访问实例。

| 来源 | 可以读到 | 解释边界 |
| --- | --- | --- |
| 统一控制台 `GET /manual/api/status`，独立单机页 `GET /api/status` | demo、registration、media、onlineMs、reconnects、最近 30 个心跳和 100 条信令事件、stream 的 elapsedMs、bytesSent、kbps | demoPackets 是内置演示上级的收包计数。发送码率含 RTP 头，单机历史随进程结束消失 |
| 批量控制台 `GET /api/status` | runId、state、gb、onvif、initialized、registered、observed、failed、released、allocated、inFlight、remoteUnconfirmed、verdict | registered 统计两类引擎启动成功，可能尚未完成首次 tick。observed 是最近 15 秒有成功观测且仍在线的设备总数。两者都不能直接作混跑中的 GB 在线数 |
| 独立 GB 上级 `GET /api/evidence` | stack、registerAccepted、registeredUnique、activeRegistrations、heartbeatAccepted、heartbeatUnique、online、onlineIdsSha256、expired、unregisterAccepted、authFailures | stack 标注实验上级的 sip-common 版本，缺少版本信息时显示 `Sip-Proxy unknown`。online 要求有效租约和近期心跳。累计事务取本轮增量，累计唯一数不能简单相减推算复用身份，当前身份集合按摘要核对 |
| 原生控制台 `GET /api/native/status` | profile、runId、phase、progress 中的轮次、连接、acks、misses、p99Ms，verdicts 中的 signal、pointplay、cleanup、memory、udpCold | 进度用于观察，最终按各分项和独立校验判定。reportReady 为真时可查 `GET /api/native/report`，历史结果按运行号取 |
| 目标 Voglander、ZLM、独立接收器与播放器 | 实际设备、通道、在线时间、平台流标识、接收轨道、解码帧、首次出画和停止后的回读 | 按设备、通道、对话、流和时间关联各端。没有到达目标的证据时只报已观察到的部分 |

## 怎样解读结果

- **能承受多少台**。按每个稳态采样时刻的目标身份集合、实测在线数、最差窗口和连续覆盖时长报告。例如同批同一组 1,000 台 GB 设备在上级均有有效租约，online 为 970，才可判断该时刻有 30 台缺少新鲜心跳。如果只有控制台 registered 和上级 online 两个数字，先对齐批次、协议、身份和时间，再查租约、过期与心跳，不能直接判掉线。无连续样本不能声称持续在线。
- **压测延迟好不好**。原生报告的 wire.jsonl 区分计划、实发、确认、未发和超时，pointplay.jsonl 与 SDK 日志关联 INVITE、ACK、BYE。区分调度迟到、网络往返和完整对话耗时。样本分布合并后算总体 P99，另报最差轮。普通 UDP 生命周期采样没有等价的逐事务延迟分布。
- **停止后是否干净**。核对本地 allocated、inFlight、remoteUnconfirmed 和对端 online、activeRegistrations，区分主动注销与过期。原生另查会话和对话、FD、线程、堆与 RSS。只清理本轮资源，保留不明任务的运行标记。
- **如何判定通过**。Coordinator 正常完成也可能显示 UNVERIFIED，表示仍需独立证据。采样器的 pass_lifecycle_only 只覆盖所测生命周期。失败、漏采、未启用和未执行分别说明。报告要能回答哪个版本、哪一端、多少设备或流、持续多久、实际结果、缺什么证据和有无残留。

字段依据见[单机状态](../../../../src/main/java/io/github/lunasaw/devicesimulator/gb/SingleGbWeb.java)、[批量调度](../../../../src/main/java/io/github/lunasaw/devicesimulator/core/Coordinator.java)、[上级统计](../../../../src/main/java/io/github/lunasaw/devicesimulator/peer/LabSessions.java)和[原生任务](../../../../src/main/java/io/github/lunasaw/devicesimulator/web/NativeRuns.java)。
