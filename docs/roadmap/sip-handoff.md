# GB-EVENT-010 · Sip-Proxy 开发与交接

## 可直接交给上游 Codex 的提示词

> 请在授权的 Sip-Proxy 独立工作树中完成并审查 GB-EVENT-010 历史报警查询。先查看仓库和上级工作区约束、当前分支与已有差异。本轮开发基线为 origin/dev 的 060bab1ee5a32613cc614449b9f19bb1010e9d40。候选 codex/device-simulator-capabilities 已提交到指向 dev 的 PR #82。复用并修正现有实现，避免再造第二套接口。不得改其他仓库或覆盖原有改动。本任务只做 Java 17 编译及列明的纯内存 Mock 契约，禁止真实服务、SIP 端口、真实设备、平台、集成、压测和 QA。在已有开发授权内提交到原分支，更新草稿 PR #82，不合并、发布或更换依赖版本。
>
> 请核对仓内 doc/protocol/2016/GB28181-2016.pdf 第 47、66、70 个 PDF 页面，以及 doc/protocol/2022/GBT-28181-2022.pdf 第 89、93、97 个 PDF 页面。区分报警订阅、报警通知、通知应答和独立历史查询。复现旧路径 ServerCommandSender.deviceAlarmQuery → AlarmQueryMessageClientHandler → ClientListenerAdapter → QueryListener.onAlarmQuery。该回调只能返回单个 DeviceAlarmNotify，非空时会经 sendAlarmCommand 走实时通知。历史查询必须返回明确列表和空集，禁止把旧接口的事务 200、单条 Notify 或超时当成检索成功。
>
> 在 sip-gb28181 的 common、client 和 server 三个模块维护显式可选的 MESSAGE Query/Response AlarmHistory 方言 sip-proxy-1，详见 doc/architecture/ALARM-HISTORY.md。保持 deviceAlarmQuery、onAlarmQuery、SUBSCRIBE、主动报警、网关 gb28181.Query.AlarmQuery 的默认行为和签名。缺独立命令时不得自动降级成 Alarm。使用既有 CommandStrategy、设备寻址、MessageHandler 和 Listener。禁止复制 SIP 栈。
>
> 在 common/history 提供只依赖 JDK 的强类型 Query、Item、Page、Result 和严格 XML 编解码。保留 AlarmHistoryXml.answer(String, String, List, Instant) 与 AlarmHistory.Item(long, String, Instant, int, int, int, String) 的公开签名，模拟器附加包按该边界加载。校验 UTC 时间窗、优先级、方式、类型、设备和通道、数量及序号。左闭右开最多 31 天，每页两条，最多 256 条。显式空集占一页。拒绝矛盾的重复页、错误方言、超限和无法保证完整性的查询，禁止截断后返回成功。
>
> 下级唯一 QueryListener 显式覆盖 onAlarmHistoryQuery。默认不支持返回 501，拒绝越权，业务无法取得完整历史时返回不可答。上级通过 deviceAlarmHistoryQuery 显式发起，按来源设备、SN 和目标关联，完整收齐后才交付 DeviceResponseListener.onAlarmHistoryResponse 和完成阶段。错源、冲突、缺页、超时、传输失败、SN 复用都要有边界。历史记录绝不能投递给 DeviceNotifyListener。保留独立的应用授权检查和上级目标限制。
>
> 只在上游仓库根运行下方列出的编译和 Mock 命令。连续执行两轮 Mock 契约，契约通过即验收通过。检查四份测试报告，给出实际执行数、失败、错误与跳过数、基线和修改文件。没有实际执行的协议、网络与平台行为必须列为未验。若发现消费者仍使用旧网关路径，说明新增独立业务命令、结果读取及权限检查所需的后续改动，禁止私自切换原有业务接口。

## 最小复现与接入判断

Voglander 55bdcf6d 中 `DeviceCmdController.alarmQuery` 经 `GbDeviceCommandService.queryAlarm`、`VoglanderServerAlarmCommand.queryDeviceAlarm` 发送 QUERY_ALARM。Sip-Proxy 的 `Gb28181WhitelistHandlers.alarmQuery` 调用旧 `deviceAlarmQuery`。即使同一窗口出现三次变化，该回调的返回类型最多能表达一条通知，无法描述由三条组成的结果、空集或分批终止。2016 的报警查询用于订阅流程，2022 A.2.4.6 标题为报警订阅请求。2022 A.2.6.3 只有通知回执语义。此处根据原文和源码识别缺口，未运行旧平台请求。

候选提供独立扩展，未切换 Voglander 或原网关白名单。上级应用如需使用，须明确调用新方法，先按配置确认对端支持并校验当前操作者、设备和通道权限。平台后续若通过网关提供同一能力，需新增独立命令和结果读取契约，应区分受理、失败、完整空集与完整非空集，不能用于生成实时报警。

```java
var query = new AlarmHistory.Query("701", "34020000001310000007",
        Instant.parse("2026-12-19T00:00:00Z"), Instant.parse("2026-12-20T00:00:00Z"),
        1, 4, "5", 2);
var ticket = serverCommandSender.deviceAlarmHistoryQuery("34020000001320000007", query);
var completion = ticket.result();
```

下级应用通过 `QueryListener.onAlarmHistoryQuery(platformId, query)` 返回经授权的本地事件快照，默认 null 拒绝该扩展。上级也可通过 `DeviceResponseListener.onAlarmHistoryResponse(deviceId, result)` 读完整结果。两种结果入口不得重复入库。上级等待 30 秒，结束后同一设备保留 32 秒 SN 防重窗口。

## 构建及 Mock 契约

在 Sip-Proxy 工作树根目录使用 Java 17。下列命令仅选择 3 个测试名，同名监听器测试分属两个模块。依赖模块允许无匹配用例，须另外核对执行报告，不能只看 Maven 返回值。

```sh
mvn -ntp -pl :gb28181-client,:gb28181-server -am -DskipTests test-compile
mvn -ntp -pl :gb28181-client,:gb28181-server -am \
  -Dtest=AlarmHistoryTest,AlarmHistoryRequestsTest,AlarmHistoryListenerTest \
  -Dsurefire.failIfNoSpecifiedTests=false test
```

本机以独立 Maven settings 访问中央仓库，未改全局 Maven 配置。首次 Mock 冒烟的 common 4 项、client 2 项、server 3 项全部通过，失败、错误与跳过均为 0。测试覆盖 XML 往返、筛选、空集与淘汰、乱序重组、冲突及跨设备拒绝、发送失败、旧监听器缺省关闭与回调隔离。报告位于三个模块的 `target/surefire-reports/TEST-*AlarmHistory*.xml`。未运行完整套件、网络 SIP、真实业务或性能验收。

## 模拟器如何兼容已发布 SDK

模拟器继续依赖 1.8.10，候选上游工作树的项目版本为 1.8.8。不要用整套旧版制品覆盖正式依赖。模拟器的 [build-extended.sh](../../scripts/build-extended.sh) 从候选源码仅引入 history 包，独立构建 `target/extended/device-simulator.jar`。若只需国标附加包，完成上述编译后，在模拟器根目录将 `SIP_TREE` 指向已构建的候选工作树，单独提取纯 JDK 包即可。

```sh
jar --create --file target/sip-alarm-history.jar \
  -C "$SIP_TREE/sip-gb28181/gb28181-common/target/classes" \
  io/github/lunasaw/gb28181/common/history
```

只用单独附加包时，类路径为 `target/classes:target/lib/*:target/sip-alarm-history.jar`，主类为 `io.github.lunasaw.devicesimulator.gb.SingleGbMain`。只给已约定的上级增加 `gb.lab.alarmHistory=true`。缺候选或方言不兼容时拒绝启用，关闭时不加载该包。上级开发应用需要配套的候选 common 与 server，下级 SDK 应用需要配套的候选 common 与 client。正式发布版本具备同一接口后可移除模拟器的临时附加包。

[GbAlarmHistory](../../src/main/java/io/github/lunasaw/devicesimulator/gb/GbAlarmHistory.java) 按开机及绑定隔离，在设备提交布防事件时采样实际状态。记录本次开机最近 256 次变化，注销重注册保留，关机清空。查询使用冻结副本，淘汰边界不满足则拒绝。编码、过滤及分页委托给候选 SDK，不增加 HTTP 历史查询或 JSON Mock。更多限制见[设备端协议说明](../protocols/gb28181/subscription-and-events.md#历史报警查询扩展)。当前仅覆盖约定方言，标准历史列表与真实平台消费仍需独立确认。

### 模拟器离线复核

[GbAlarmHistoryMock](../../scripts/GbAlarmHistoryMock.java) 仅用内存设备状态和候选编解码器，未创建 SIP 引擎。模拟器标准构建和独立候选构建均完成后，在模拟器根目录执行以下命令。

```sh
javac --release 17 -proc:none -cp 'target/extended/device-simulator.jar:target/extended/lib/*' \
  -d target/gb-history-mock scripts/GbAlarmHistoryMock.java
java -cp 'target/gb-history-mock:target/extended/device-simulator.jar:target/extended/lib/*' \
  io.github.lunasaw.devicesimulator.gb.GbAlarmHistoryMock
java -cp 'target/gb-history-mock:target/classes:target/lib/*' \
  io.github.lunasaw.devicesimulator.gb.GbAlarmHistoryMock --no-sdk
```

候选和缺包两种模式均已通过首次冒烟，分别验证通道与绑定隔离、布防变化、空集、时间边界、记录淘汰和完整 128 页重组，以及缺少候选时的默认关闭和显式启用拒绝。这里的页数只验证内存重组逻辑，不能推导网络吞吐或时限内的交付能力。
