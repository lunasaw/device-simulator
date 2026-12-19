# 设备查询与多通道目录

**新增配置入口**　GbService 在已登记上级和当前注册代次内按设备编号、通道编号及 XML 目标分派。GbCommands 支持 DeviceInfo、DeviceStatus、ConfigDownload、Catalog、RecordInfo、PresetQuery、移动位置、看守位、巡航、PTZPosition 和存储卡读回。分批按编码字节数限长，总截止 12 秒。空目录只含 SumNum，超时计入 incompleteResponses。[实现与未验范围](../../roadmap/gb-progress.md)

## 基线与设计依据

T-GB-QUERY、T-GB-CATALOG 共同扩展 [GbEngine.handleQuery](../../../src/main/java/io/github/lunasaw/devicesimulator/gb/GbEngine.java#L646)。当前 Request-URI 和 XML 标识均需指向注册设备，只识别 Catalog 和 DeviceStatus。其他合法设备级查询返回 501，发给不存在的通道 URI 可能先返回 404。查询上限 8192 字节。真实通道路由必须在单设备标识相等判断前核对隶属关系。

## 流程

独立上级直接发出 Query。下表的入口后缀仅对应 Voglander 的 POST /device-cmd，用于联调定位。按 9.5 先向上级确认 MESSAGE，拟对已接受请求冻结目标设备版本，返回 Response/同 CmdType、SN、DeviceID，经独立 MESSAGE 取得事务结果。超出响应预算将此次快照记不完整，允许新查询，无需重建注册。Voglander 在 Gb28181ProtocolHandler 按 Response 事件回填，先核对对应身份，再观察平台字段。

| 入口后缀 | 设备响应来源和动作 | 上级确认与失败判定 |
| --- | --- | --- |
| query-info | DeviceInfo 读型号、厂商、固件、名称、Channel 数和 Result。复用 DeviceInfoQueryMessageClientHandler 与 DeviceInfo | handleDeviceInfo 更新设备信息，中文和总数匹配。不可用字段按版本省略，不能填假设备 |
| query-status | DeviceStatus 从在线状态、故障、设备时钟、录像和布防快照构造。当前始终 ONLINE、OK | handleDeviceStatus 回读扩展状态，断电后上级靠超时判断，离线设备不主动回在线 |
| query-catalog | Catalog 中 SumNum 是全量条目数，DeviceList 的 Num 是本包条数。每 Item 含 ID、Name、Manufacturer、Model、CivilCode、Parental、ParentID、RegisterWay、Secrecy、Status 等 | handleCatalog 调 batchUpsertWithStatus，读通道集合和状态。空结果不等同平台删除旧记录，删除另验通知 |
| query-preset、config/download | 按目标通道取 [预置位](ptz.md)，按 ConfigType 取[参数](device-control.md) | 校验 response 类型与设备扩展字段，不能只看命令已下发 |
| alarm/query、query-mobile-position | Alarm 条件与 [MobilePosition](mobile-position.md) 见[事件](subscription-and-events.md) | 区分历史结果、一次查询和实时通知。对未定义的查询应答先取平台样本 |
| 独立对端 | 2022 A.2.4.10～14 中看守位、巡航列表/轨迹、PTZ 精准位置、存储卡状态。SDK 对应 QueryMessageClientHandler 与 ClientCommandSender | 核对轨迹 ID、状态量纲及存储容量。平台部分仅记录日志，单独标协议通过 |

## 批次一致性

D7 的 C1、C2 在快照 V1 分两批返回，第二批前把 C2 离线并新增 C3。V1 仍有两项，随后再查 V2 才有三项且 C2 为 OFF。设备台账持有通道顺序，ID 不依赖列表下标。按附录 M 固定 SN 和总数，单批不超过 10000 项，先按编码后字节数和链路预算分包，消息超过 MTU 优先走已获准 TCP。无结果仅 SumNum 为 0，省略列表。每批等前一批 SIP 应答再续发，队列有上界，超时释放快照并标最后已确认批次。

对端按上级、设备、SN 与通道键去重，乱序不能提前计齐。对比第一批丢应答、重复第二批、内容冲突、另一设备复用相同 SN。应分别得到超时、集合不膨胀、冲突诊断和互不串台。SDK 的 sendCatalogCommandBatched 是拆分参考，单独核实其 XML Num 和逐批事务确认。目录异动不直接覆盖在传快照，设备提交变更后按订阅会话排队，溢出请求重新同步。
