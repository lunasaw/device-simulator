# 单点、轨迹与位置订阅

**新增配置入口**　GbCommands.positions 支持一次请求和按订阅采样。实验和 SDK 档提供顶层单点，2022 档返回带采集时间的 DeviceList。按设备配置的独立通道路线可以分别采样。未提供的镜头朝向不由轨迹推测。[实现与未验范围](../../roadmap/gb-progress.md)

## 基线与设计依据

T-GB-GPS。当前 [GbEngine.reportSyntheticPosition](../../../src/main/java/io/github/lunasaw/devicesimulator/gb/GbEngine.java#L328) 只允许在线设备手工发送固定合成坐标，经度 −140、纬度 0。按站点 Clock 生成秒级本地时间，DEVICE_SIMULATOR_POSITION_ZONE 缺省取系统时区。SingleGbWebIT 只验证对端收到该种 MESSAGE 与时间。Voglander handleMobilePosition 用事件设备标识、空通道调用 devicePositionManager.record，刷新订阅、发布 device.mobileposition 和级联本地事件。地图显示及坐标投影由平台负责。

| 请求与版本 | 设备方案 | 验收边界 |
| --- | --- | --- |
| 手动推送，SDK 兼容 | 沿用 Notify/MobilePosition，Time、Longitude、Latitude 和可选 Speed、Direction、Altitude 在顶层，独立 MESSAGE 事务 | 独立上级校验字节与时间。平台联调另检落库时刻和位置。缺采集时刻不能替换成当前时刻冒充成功 |
| POST /api/v1/device-cmd/query-mobile-position | SDK DeviceMobileQueryMessageClientHandler 接受一次 Query，ClientListenerAdapter 在有返回时发送 MobilePositionNotify。拟返回最新有效点并关联原 SN，过期则报告无有效点 | 一次查询不能新建周期任务。平台兼容语义和过期反馈待独立对端确认 |
| 2022 A.2.4.9、A.2.5.6 订阅 | SUBSCRIBE Query 的 Interval 单位秒，缺省 5。按对话 NOTIFY，Time 为上报时刻，SumNum 与 DeviceList、Num 和各 Item 的 DeviceID、CaptureTime、坐标对应 | SDK MobilePositionNotify 只有平铺坐标，需上游增加列表模型及回调。只通过单点不能认定支持 2022 多点 |

## 可复现轨迹提案

每通道独立保存轨迹版本、起点 UTC、采样间隔、回放倍率及单调时钟起点。虚拟时刻由起始时间加单调增量乘倍率计算，与上报网络延迟解耦。生成器对相邻 WGS-84 点按经过时间插值，跨经度边界走短弧。姿态与行驶方向分开，Direction 为镜头相对正北顺时针角度，范围 [0,360)，未给镜头方向时不擅用路线方向。速度单位 km/h，海拔米，未知可选量省略。静止点速度为零，回放到终点默认停在末点。

上报按[订阅租约](subscription-and-events.md)独立调度。超时不重复推进轨迹，队列积压合并最新快照并报告跳样数。历史补传保留采集时间和原事件键。退订仅清对应发送任务，设备下线释放全部任务。验证同一轨迹以 1 秒和 5 秒两路订阅经过两次转弯、一次驻留和跨日，比较每个采集时刻和插值结果。注入重复、乱序和旧代样本，导出独立报文、平台轨迹及最后通知时间。
