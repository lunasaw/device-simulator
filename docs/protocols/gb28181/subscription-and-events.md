# 订阅、反向通知与告警

**新增配置入口**　GbEvents 使用当前绑定、目标、Call-ID、双方 tag、Event 和 id 管理最多 32 个活动订阅。目录、报警、移动及 PTZ 位置按各自条件发 NOTIFY。主动报警的 MESSAGE 终响应和业务回执分列。报警源采用 motion、video-loss、tamper 和 storage。独立 MESSAGE Query Alarm 保持 501。双方明确启用时可使用[历史报警查询扩展](#历史报警查询扩展)。在部署文件中用 gb.lab.additionalTargets=backup 为 lab 追加上级。每台最多四个独立上级，要求相同站点时区、不同上级号和不同注册端点，每个分别维护租期和筛选条件，禁用嵌套。[实现与未验范围](../../roadmap/gb-progress.md)

## 基线与设计依据

T-GB-EVENT。原有单机 GbEngine 未分派 SUBSCRIBE 和 NOTIFY，新配置入口将请求交给 GbService 和 GbEvents。Voglander 通过 PUT /api/v1/device/subscription/toggle、DeviceSubscriptionService 与 VoglanderServerSubscribeCommand 建立订阅，后续按 Call-ID 刷新或退订。拟在设备协议适配器中持有每上级的对话，设备状态中心仅持有事件事实。

## 订阅与反向链路

```mermaid
sequenceDiagram
    participant P as 订阅上级
    participant D as D7订阅适配器
    participant S as C1事件状态
    P->>D: SUBSCRIBE Event及id Expires Query
    D->>D: 原子安装租约
    D-->>P: 200 接受期限
    D->>P: 初始NOTIFY
    P-->>D: 200
    S->>D: 版本化状态变更
    D->>P: NOTIFY 相同包标识 新CSeq
    P-->>D: 200
    P->>D: 同对话 SUBSCRIBE Expires为0
    D-->>P: 200
    D->>P: 最后NOTIFY terminated
    P-->>D: 200
```

依据 9.11、附录 N 和 [RFC 6665](https://www.rfc-editor.org/rfc/rfc6665.html)。订阅方须容忍初始通知先于订阅响应到达。订阅键由绑定、代际、目标、Call-ID、双方 tag、Event 类型和 id 构成，XML SN 不替代事件 id。接受期从协商值按秒计时，接受响应与首次有效通知分开记录。续订可无 XML，按既有对话继承筛选条件，新 CSeq 才刷新。旧 CSeq、错 tag 或错包不改租期。初始 Expires=0 是单次状态请求，已建租约中表示撤销。退订或超时先冻结待发队列，再发终止状态并取消定时器。保留有限重传窗口，收到 481 停止发送，超时对账不得无限重发。

| 包及输入 | 模拟器生成 | 观察点与限制 |
| --- | --- | --- |
| Catalog，Event 的 id 为数字，Query 指定目录范围 | 首次通知离线和异常目录。后续按版本顺序发送 ON、OFF、VLOST、DEFECT、ADD、DEL、UPDATE。按 N.4.3.2 单通知 SumNum 等于本批 Num，ADD 和 UPDATE 补条目字段 | 平台 handleCatalogNotifyUpdate 对 ADD、UPDATE 主要修补在线状态，DEL 删除，VLOST/DEFECT 未见对应分支。另发全量 Catalog 对账，不能把状态修补算作新增建档 |
| Alarm，级别区间、AlarmMethod、AlarmType、起止时间 | 筛选事件源和租期内的事件，Notify 按 A.2.5.3 构造 | 检查消费端写入、重复计数、别的订阅者未收到越界消息 |
| MobilePosition，Interval 秒 | [周期位置](mobile-position.md)按订阅独立调度 | 多个订阅各自退订，无事件时不能虚增更新计数 |
| PTZPosition | 按 9.11.2 使用 A.2.6.15 位置信息，运动时采样，停止后收敛 | 独立上级验证，尚无本轮平台端到端证据 |

SDK SubscribeRegistry 为静态设备键，不能当多订阅权威表。sendCatalogChangeNotify、sendMobilePositionCommand 实际调用 MESSAGE，XML Notify 与 SIP NOTIFY 必须分别取证。对兼容平台显式选择 MESSAGE 档，不能记为标准订阅通过。对标准档验证订阅内 NOTIFY 的 Event、Subscription-State、身份和确认。

## 主动报警与恢复

9.4 的主动报警采用 MESSAGE，Notify/Alarm 含 SN、DeviceID、AlarmPriority、AlarmMethod、AlarmTime 以及经纬度、Info 下类型等。上级回空 200 后另以 MESSAGE 发送业务应答，设备确认接收。兼容端若仅 200，标记缺业务回执。Voglander handleAlarm 读入站事件映射并设置本地入库时间，检查级别、类型、描述和 alarm.new，保留原始发生时刻另验。

拟把移动侦测、视频丢失、遮挡、存储故障映射为模板明确支持的报警方式和类型。触发后记 eventId、源版本、时间、开始或恢复、锁存状态。按布防和上报开关选择主动上报或订阅通道。相同事件重投保留关联，按订阅分开计数，队列满拒绝新注入并记录缺口。消除故障只撤物理条件，A.2.5.3 的方式 2 设备报警还需 ResetAlarm 才能再次上报。无明确恢复消息的类型仅更新内部状态和可查询状态，不能虚构通用恢复码。断电离线由上级检测失联。Voglander 的 alarm/query 仍使用旧命令，SDK ClientListenerAdapter 据此调用可返回单条 DeviceAlarmNotify 的 onAlarmQuery。该路径缺少历史列表语义。

## 历史报警查询扩展

GB-EVENT-010 在候选 Sip-Proxy 中采用独立的 `MESSAGE Query/AlarmHistory` 和 `MESSAGE Response/AlarmHistory`，方言字段固定为 `sip-proxy-1`。这是双方约定的可选扩展。GB/T 28181—2022 A.2.4.6 描述报警订阅请求，A.2.5.3 描述报警通知，A.2.6.3 的 Result 用于通知应答。旧的 SUBSCRIBE Alarm、实时 MESSAGE/NOTIFY、确认和复位均独立处理。

**启用方式**　保留正式依赖 Sip-Proxy 1.8.10。通过 [build-extended.sh](../../../scripts/build-extended.sh) 构建独立候选，或只把候选 gb28181-common 中 `io/github/lunasaw/gb28181/common/history/` 的全部类打成附加 JAR，加入模拟器类路径。只给已约定的上级设置 `gb.lab.alarmHistory=true`，其他目标保持默认关闭。缺少扩展或方言不符时，显式启用会在检查配置时失败。关闭时收到该命令返回 501。不能靠 2022 版本头或传输类型启用此能力。构建方式与 SDK 双端示例见[交接说明](../../roadmap/sip-handoff.md)。

**记录边界**　开机后，设备在布防时每次提交 motion、video-loss、tamper 或 storage 状态变化，当前上级绑定的 GbAlarmHistory 保存一条快照。重复状态、单纯复位和撤防期间的变化不进入索引。报警发生和解除分别为 active 和 cleared，方式与类型依次为 5/2、2/1、5/13、6/1，默认级别为 1。每次变化有单独的递增 EventID。该序号只在本次开机、本绑定内有效。使用同一设备状态来源，历史查询不重放通知，也不改变锁存或订阅。注册中断和重连保留记录，关机清空。每个启用的绑定只保留最近 256 条。窗口起点不晚于已淘汰记录的最晚时刻时，保守拒绝并返回 480。控制面以 `alarmHistoryEnabled`、`alarmHistorySize` 和 `alarmHistoryEvicted` 表示开关、当前数量和累计淘汰数，多上级时分别查看 `gb.bindings.<目标>`。

**筛选和交付**　按配置校验上级、请求地址和 XML 目标归属。设备级查询覆盖本机通道，通道级查询只取该通道。UTC 时间窗左闭右开，最长 31 天，级别上下界均包含，方式可用斜杠组合，类型非零时只能选单一适用方式。SDK 生成同一 SN、目标及 SumNum 的独立响应事务，每页最多两条。空集显式返回一页，SumNum 和 AlarmList 的 Num 均为 0。模拟器每页收到 2xx 才发送下一页，沿用 12 秒响应预算，缺页可见 `incompleteResponses`。上级按设备、SN、目标、序号及内容核对完整性，缺页到期后以失败结束。事务确认、列表交付和平台持久化须分开举证。

本轮证据限于编译和内存 Mock。旧平台命令未迁移，标准设备兼容、真实 SIP 事务与真实平台消费均未验。
