# 联调回读链和界面契约

用[三端操作表](operations.md)确定方法与路径，用 [OpenAPI](openapi.json) 的请求示例填正文。以下 `ds.v2.*` 值只放在 Apifox Mock 的 `X-Voglander-Scenario` 头。控制服务不识别这个头，不能用它伪造测试结果。固定样例只返回指定事实，流程顺序、变量和断言由调用者控制。

## 断流与恢复

| 顺序 | 操作与精确选择值 | 应核对的字段 |
|---|---|---|
| 1 | `play` · `ds.v2.play.ok` | 202，requestId=req-play，operationId=op-play，state=ACCEPTED。此时无首帧结论。 |
| 2 | `byRequest` · `ds.v2.byRequest.timeout` | 按 req-play 找回同一操作，sessionId=M1，SIGNAL 成功、SEND 成功、FIRST_PACKET 超时。 |
| 3 | `session` · `ds.v2.session.timeout` | 读取 S1/M1，发送 10 包，接收 0 包，首包观察窗 3000 ms，解码、呈现尚未开始。 |
| 4 | `timeline` · `ds.v2.timeline.ok` | 按 operationId 和 sessionId 看 E1，仅有本地 SENT，不能当作对端已收到。 |
| 5 | `extract` · `ds.v2.extract.timeout` | observed 保留超时，suggestions 仍建议验证首包到达。提取不重发请求。 |
| 6 | `stopSession` · `ds.v2.stopSession.ok`，`operation` · `ds.v2.operation.released`，`session` · `ds.v2.session.released` | 以 M1 精确清理，local=RELEASED，remote=CONFIRMED。结束后旧的超时证据仍可核对。 |
| 7 | 另有本轮故障时调用 `recoverFault` · `ds.v2.recoverFault.ok`，再查 `ds.v2.faults.recovered` | 只释放本轮拥有的故障。示例 F9 是独立的指定绑定心跳故障，不能据它推断媒体超时原因。 |
| 8 | `play` · `ds.v2.play.new`，`operation` · `ds.v2.operation.recovered`，`session` · `ds.v2.session.recovered` | 明确新一轮 req-play2，得到 op-play2 和 M2，首包与解码成功。未观察播放器呈现，不能报已呈现。真实执行结束时再释放 M2。 |

另一路使用 `ds.v2.operation.unknown` 和 `ds.v2.session.unknown`。发送侧有证据，接收侧不可观测，响应中没有 receiver。它与 0 包超时是互斥情形，不能拼为同一轮的不同阶段。

## 其他正反例

| 检查项 | 选择值，均加前缀 `ds.v2.` | 判据 |
|---|---|---|
| 列表和歧义 | `devices.empty`、`resolve.ambiguous` | 0 项成功与读取失败分开。两个同名对象必须给出场景及标识。 |
| 创建与幂等 | `createDevice.ok`、`createDevice.replay`、`createDevice.mismatch`、`operation.created` | 首次和重试只占用一个操作号，改参 409，成功目标 D7。 |
| 部分接入 | `device.rejected`、`registration.ok`、`device.registered` | B2 单独重试，B1 的代次、租约与会话保持。 |
| 并发与回滚 | `configureDevice.plan`、`configureDevice.conflict`、`configureDevice.blocked`、`device.pending`、`operation.rollback`、`device.rollback` | 412 的旧版本、200 不可执行预览和已保存待应用分开测。回退后原运行值保留，新版本防止误覆盖。 |
| 状态未生效 | `createDevice.persistence`、`play.denied`、`peerPower.external` | 保存失败、未共享目标、外部服务控制分别拒绝，effect=NONE。 |
| 明确确认 | `deleteScene.plan`、`deleteScene.stale`、`factoryReset.stale`、`restore.stale` | 变更影响集后旧计划不能执行。 |
| 压测 | `startPressure.plan`、`startPressure.ok`、`startPressure.replay`、`operation.pressure`、`task.ok`、`metrics.ok` | 先预览身份，重复受理仍为同一任务。 |
| 清理 | `task.unconfirmed`、`task.restoreFailed`、`task.clean` | 三种独立结果，区分远端未确认、原状态恢复失败与清理完成。按 taskItems 中的失败键重试。 |
| 证据过期 | `timeline.expired`、`extract.missing`、`previewContent.expired` | 记录范围缺失与媒体租约失效独立判断，不生成伪记录或旧画面。 |
| 报告比较 | `compareReports.regression` | 先提示 FIXED 与 FRESH 差异，再列新增失败项。 |

全部选择值、HTTP 状态及响应见 [mock.json](mock.json)。按精确值命中单一端点，不能只按状态码匹配。`.ok` 对写入表示正常受理，`.plan` 是预览的固定结果，`.empty` 是有界列表空页。互斥结果分别测试，示例中的标识不能硬编码进真实回归。二进制预览只模拟失效 JSON。有效流按协议单独验收。

## Web 专属行为和三端边界

| 入口 | 行为与不可越过的边界 | 对应决策 |
|---|---|---|
| 工作台 | 配置总数 0 空态、1 单机、2 至 8 卡片、至少 9 列表。NVR 算一台，临时设备不计。加载、错误、筛选无结果分别显示。手动卡片/列表按实例和场景记忆。筛选、刷新和上下线不自动换布局。 | P01、15、17 |
| 模拟设备 | 模板抽屉常用字段优先，失败定位字段并保留输入。开机、注册、媒体状态分列。非中断保存保留通道、预览与焦点。危险动作先显示范围，取消不提交。 | P02、03、13、14 |
| 预览 | 单机及详情自动预览当前可用通道。卡片静态，点一张只开该张。列表默认不播。NVR 按 1、4、9 分屏，页数向上取整。树选中时跳到对应页，手动翻页后选中项不可见则清空控制目标。放大还原保留原页和选中通道。 | P16、18 |
| 测试端 | 同一批测试端在列表及关系图展示。筛选、拖动、缩放、平移不配置授权或修改注册目标。键盘可经列表完成业务操作。 | P04 |
| 协议实验室 | 标签复用键为视图、场景、协议、双方 ID、选中通道。更换任何对象时取消未提交的命令。已提交结果只回原标签或原历史。切专项不点播、不退订、不自动注入故障。 | P05、06 |
| 时间线 | 先看按操作聚合的结果，展开一条可定位原文、阶段、方向、耗时、最近已知消息和证据缺口。暂停跟随后保持阅读位置，后台继续收集。录制按当前标签起止边界仅纳入主动操作。 | P07、08 |
| 测试中心 | 默认临时生成与固定身份，已有设备不露出换号选项。区分已执行、未开始、跳过、失败、未确认和待清理。停止后禁止新增负载。 | P09、10 |
| 场景管理 | 只提供本地另存、复制、导入和启停。无场景包下载。并行副本默认换身份，原值模式显示冲突并禁止带冲突启动。 | P11、12 |
| 运行中心、系统设置 | 全局故障下钻不切换当前场景，返回保持原筛选。网络、日志、媒体、资源、存储、启动、备份恢复按范围预览。 | F26、27、35 |

八个一级入口固定为工作台、模拟设备、测试端、协议实验室、测试中心、场景管理、运行中心、系统设置。设备模板在模拟设备中管理，轨迹和故障模板在相应配置内管理。布局、焦点、手势、筛选位置、屏幕适配是视觉交互要求，CLI/API 对应业务操作和结果。普通按钮只在范围内松开或键盘激活时提交，按下移出取消，进行中防重复。支持可见焦点、文字状态、减弱动效、增强对比、窄屏双侧切换且保持对象身份。关闭面板恢复焦点不会撤销已发操作。

外部平台拥有自己的登录和诊断页面。外部用户独立选择记录与授权。平台不支持同窗、未登录或访问过期时，本端保持可操作，另一侧缺项未确认。缺少平台证据的单侧展示不能通过同窗验收。视图仅承载已获准的诊断入口，不向模拟器传递平台登录态或控制凭据。
