# 同一份设备指标

[Metrics.sum](../../src/main/java/io/github/lunasaw/devicesimulator/core/Metrics.java) 在同一份设备快照上聚合。sample 为本轮采样序号，at 为 UTC。target、initialized 按当前选择的配置计，批次分母另看 batch.target。started 按物理设备计一次。注册与心跳分别看有效租约和最近成功应答距今是否在 1.5 个间隔内。多上级设备均满足才记一台，事务计数累加。onvifReady 含启动自检，不表示外部客户端访问。SDK 未暴露时 subscriptions、timeouts 和 inFlight 为 null，单独的 GB 字段可读。kbps 为活动会话最近 1000 ms 的 RTP 字节乘 8 除以 1000。未筛选时累计数按当前媒体实例计，过滤后只合计保留的匹配会话。firstPacketMs 和信令时延看明细。unreleased 计设备停止过渡与未运行设备上的活动媒体，remoteUnconfirmed 单列。receiverPackets、decodedFrames、platformDisplayed 固定为未观测。

设备进程负责计数和计算。CLI 读取机器结果，Web 展示摘要、趋势和明细。联调脚本可以保存快照并与真实对端关联。设备无需查询任何厂商的业务数据库。

## 当前能读到什么

| 入口 | 现有字段与出处 | 解释限制 |
| --- | --- | --- |
| 单机手动页 | [SingleGbWeb](../../src/main/java/io/github/lunasaw/devicesimulator/gb/SingleGbWeb.java) 的 registration、media、onlineMs、reconnects、stream。[SingleGbMonitor](../../src/main/java/io/github/lunasaw/devicesimulator/gb/SingleGbMonitor.java) 保留最近 30 个心跳样本和 100 条事件 | stream.bytesSent 记录发送字节，kbps 按最近一秒 RTP 字节计算。demoPackets 只来自内置演示上级 |
| 批量入口 | [Coordinator](../../src/main/java/io/github/lunasaw/devicesimulator/core/Coordinator.java) 的 initialized、registered、observed、failed、released、allocated、inFlight、remoteUnconfirmed | registered 合计两种引擎成功启动数，observed 为在线且最近 15 秒有成功观测的设备数。二者均不能直接标为 GB 在线数 |
| 原生 SDK 工具 | 固定档位、连接、心跳、点播信令、原生报告 | 独立进程，无视频。单列制品与时间范围，不计入模拟设备数量和媒体吞吐 |

## 目标快照与计算方法

一次采样带实例、开机代次、样本序号、UTC 时刻、窗口和范围。按协议、设备、通道、用途和会话逐级查看。状态是当前值，累计量从本次启动或该会话开始，窗口统计保留样本数。设备内部用单调时钟算间隔。

| 问题 | 拟提供指标 | 计算与判读 |
| --- | --- | --- |
| 启动了多少 | 目标、已启动、失败、已停止、未确认，单位台 | 按设备标识去重。双协议设备总数只算一台，协议分母各算一次。批次进度按目标集合展示 |
| 国标接入是否稳定 | 有效注册数、心跳新鲜数、在线时长、重连次数、最近心跳 RTT 和超时次数 | 成功终响应且租期有效记注册。新鲜数还要求最近一次保活成功在配置窗口内。RTT 单位 ms，仅用有回执样本，超时另计。首个心跳前标等待 |
| ONVIF 可用吗 | 已监听、自检通过、最近外部 Probe 和 SOAP 请求时刻及结果 | 本机探测和外部访问分开。没有外部请求只表示未观测，不能推断对方已登记或离线 |
| 命令走到哪 | 按方法计收到、拒绝、已应答、失败、超时、重传和耗时 | 事务与业务结果分列，重传不重复计动作。成功率同时给成功数与已结束样本数，零分母留空 |
| 视频有数据吗 | 活动会话数、媒体方向、发送包数及字节、发送 kbps、首包耗时、最后发包距今、异常停流数 | 按会话取最近一秒发送字节 × 8 / 1000。首包从有效 ACK 或 PLAY 到首次成功发送。直播、回放、下载分列。RTSP 出口缺读者统计时留空，不能用源发布量冒充读者流量 |
| 设备动作生效吗 | 云台位置与运动、活动告警、订阅数及到期、最后通知、可检索片数、录制状态、对讲收发字节 | 物理事件与各协议投递分开。回放按内容时刻和速率显示。双向声音按方向分列 |
| 停干净了吗 | 在途数、仍占用的会话和端口、待退出进程、已释放数、远端未确认数、释放耗时 | 只算本轮实际分配的资源。常驻外部源单列，远端缺证据记未知。本地完成不能推定平台读者已清空 |

窗口统计注明起止时间，样本不足不报分位数。计数器重置时从新代次重新计算。汇总发送速率只加相同窗口的独立发送会话，共享编码器和各读者不能重复相加。趋势只保留最近有限样本，接口读取不触发探测、发包或状态变更。长时间采样、资源曲线和报告由外部采集器完成。

## 读数示例与验收

- 国标已注册，未收到 INVITE。先看对方是否向本次通道发起点播。已收到 INVITE 但尚无 ACK，等待阶段保持零发送。已发包而对方黑屏，下一步需接收端检查收包和解码。
- ONVIF 能取 URI 但读者数未知。确认对方是否实际连接对应 RTSP 出口。不能用 GetStreamUri 的成功次数估算观看人数。
- 同一实例、同一采样序号和过滤范围，CLI 与页面的数量、错误和单位换算应一致。相邻样本按时间对齐。停止轮询后设备仍运行，恢复读取时不补造缺失窗口。

日志只保留时间、方向、方法、脱敏关联标识、结果、耗时和必要的本地原因。身份凭据、原始认证头、带签名的 URI 和真实坐标不进入页面历史、脚本输出或报告。详细失败定位见[验收标准](../acceptance/acceptance-standard.md)。
