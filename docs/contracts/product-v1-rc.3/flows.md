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
| 证据过期 | `timeline.initial`、`timeline.expired`、`extract.missing`、`previewContent.expired`、`previewContent.wrongView` | 空场景、记录范围缺失、租约失效与跨视图越权独立判断，不生成伪记录或旧画面。 |
| 报告比较 | `report.pressure`、`report.fresh`、`compareReports.identity`、`report.failure`、`compareReports.regression`、`retest.missingScene` | 先提示 RP1 与 RP4 的身份策略差异；原场景已删除时报告仍可读，但复测拒绝。另一组兼容性比较中，R2 的新增失败可定位到 i2。 |

全部选择值、HTTP 状态及响应见 [mock.json](mock.json)。按精确值命中单一端点，不能只按状态码匹配。`.ok` 对写入表示正常受理，`.plan` 是预览的固定结果，`.empty` 是有界列表空页。互斥结果分别测试，示例中的标识不能硬编码进真实回归。二进制预览只模拟失效与越权 JSON。有效流按协议单独验收。

## 从录制到复测

1. 以 `ds.v2.labs.pairing` 查场景 S1 的实验室 L1 和视图 V1。`ds.v2.startCapture.ok` 只代表受理，`ds.v2.operation.capture` 给出 captureId=K1。用 `ds.v2.capture.recording` 查到查询与点播。录制期间不自动注入心跳或其他标签动作。
2. 停止点播后再停止录制。按 labId、viewId、operationId=op-play 和 state=STOPPED 查 `ds.v2.captures.complete`，与 `ds.v2.capture.complete` 交叉核对。`ds.v2.extract.recording` 按 seq 给出 query、play、stopSession。`capture.ok` 及 `captures.ok` 是另一条只选取点播的短记录，分开核对。
3. 从 `parameters` 重建各位置的输入，按同版 Schema 校验。跨轮复测以当轮的 sceneId、labId、operationId 和 sessionId 替换路径值，新的 stopSession 绑定新的播放结果。历史超时保留在 observed，预期按测试意图重定。缺记录时分别用 `ds.v2.extract.partial`、`ds.v2.extract.missing`，不猜参数。
4. 另一组合 L2/V2 演示外部平台登录过期。`ds.v2.endpoints.platform` 给出 `embedSupport=SUPPORTED` 与脱敏 `diagnosticViewUrl`，前端面板通过 `ds.v2.labExternalView.ok` 与 `ds.v2.operation.externalView` 仅同步粗粒度状态（`EXPIRED`），再以 `ds.v2.noteManualStep.ok`、`ds.v2.operation.manual` 和 `ds.v2.extract.manual` 留存人工核对项，外部呈现仍未确认。登录、选档和播放由平台用户独立完成。

## 同一对象的不同读回

| 场景 | 样例链与检查方式 |
|---|---|
| 双上级授权 | `ds.v2.device.grants` 为 N3。`ds.v2.queryResult.upperA` 只给 C1 的别名，`ds.v2.queryResult.upperB` 给 C1、C2。使用甲请求 C2 应选 `ds.v2.play.denied`。注销 B1 后，`ds.v2.device.upperAOff` 的 B2 保持注册，`ds.v2.session.upperB` 的 M5 保持活动。 |
| 混合来源与复制 | `ds.v2.device.nvr` 的 C1 直接关联 D7，C11 在播，C12 协议关联 D7 且 SETUP 失败。`ds.v2.scene.nvrCopy`、`ds.v2.device.nvrCopy` 读 S2/N2，关联全部改指 D8，旧运行代、会话及故障未被复制。`ds.v2.channel.sourceFailed` 另配 createDevice 的 nvr 样例，使用三路中的 C3。 |
| 混合导入 | 先选 stageFile 的 inventory 请求，`ds.v2.operation.inventory` 给出文件标识。选 batch 的 import 请求。实际执行分支 `ds.v2.operation.batch` 返回 J0 的部分失败。`ds.v2.task.batch` 和 `ds.v2.taskItems.batch` 指向清单第 3 行 i2。`ds.v2.retryItems.failed` 只重试 i2。预览发现重复编码时另选 `ds.v2.batch.duplicate`，该分支不提交。 |
| 已有设备恢复 | `ds.v2.task.restoreFailed` 的 J2 业务项已通过，D8 本轮开机后恢复失败。按 `ds.v2.taskItems.restoreFailed` 和 remaining 找 i2。以 CLEANUP 重试，`ds.v2.operation.cleanupRetry` 关联 op-existing，`ds.v2.task.cleanupRetry`、`ds.v2.taskItems.cleanupRetry` 表明 J3 仅恢复这一台。旧任务结论保留。 |
| 压测与外部观测 | startPressure 的 invite 请求对应 `ds.v2.metrics.invite`，检查请求并发、接收测量数、首包与解码。passive 对应 `ds.v2.metrics.passive`，不可观测时不虚构首包数量且省略 `successRate`。压力观测不证明平台兼容或容量。 |

## Web 专属行为和三端边界

| 入口 | 行为与不可越过的边界 | 对应决策 |
|---|---|---|
| 工作台 | 配置总数 0 空态、1 单机、2 至 8 卡片、至少 9 列表。NVR 算一台，临时设备不计。加载、错误、筛选无结果分别显示。手动卡片/列表偏好由 Vben 前端按 `instanceId + sceneId` 保存在浏览器本地存储（非服务端字段）。筛选、刷新和上下线不自动换布局。 | P01、15、17 |
| 模拟设备 | 模板抽屉常用字段优先，失败定位字段并保留输入。开机、注册、媒体状态分列。非中断保存保留通道、预览与焦点。危险动作先显示范围，取消不提交。 | P02、03、13、14 |
| 预览 | 单机及详情自动预览当前可用通道。卡片静态，点一张只开该张。列表默认不播。NVR 按 1、4、9 分屏，页数向上取整。树选中时跳到对应页，手动翻页后选中项不可见则清空控制目标。放大还原保留原页和选中通道。 | P16、18 |
| 测试端 | 同一批测试端在列表及关系图展示。筛选、拖动、缩放、平移不配置授权或修改注册目标。键盘可经列表完成业务操作。 | P04 |
| 协议实验室 | 标签复用键为视图、场景、协议、双方 ID、选中通道。更换任何对象时取消未提交的命令。已提交结果只回原标签或原历史。切专项不点播、不退订、不自动注入故障。 | P05、06 |
| 时间线 | 先看按操作聚合的结果，展开一条可定位原文、阶段、方向、耗时、最近已知消息和证据缺口。暂停跟随后保持阅读位置，后台继续收集。录制按当前标签起止边界仅纳入主动操作。 | P07、08 |
| 测试中心 | 默认临时生成与固定身份，已有设备不露出换号选项。区分已执行、未开始、跳过、失败、未确认和待清理。停止后禁止新增负载。 | P09、10 |
| 场景管理 | 只提供本地另存、复制、导入和启停。无场景包下载。并行副本默认换身份，原值模式显示冲突并禁止带冲突启动。 | P11、12 |
| 运行中心、系统设置 | 全局故障下钻不切换当前场景，返回保持原筛选。网络、日志、媒体、资源、存储、启动、备份恢复按范围预览。 | F26、27、35 |

八个一级入口固定为工作台、模拟设备、测试端、协议实验室、测试中心、场景管理、运行中心、系统设置。设备模板在模拟设备中管理，轨迹和故障模板在相应配置内管理。布局、焦点、手势、筛选位置、屏幕适配是视觉交互要求，CLI/API 对应业务操作和结果。普通按钮只在范围内松开或键盘激活时提交，按下移出取消，进行中防重复。支持可见焦点、文字状态、减弱动效、增强对比、窄屏双侧切换且保持对象身份。关闭面板恢复焦点不会撤销已发操作。

外部平台拥有自己的登录和诊断页面。外部用户独立选择记录与授权。平台不支持同窗、未登录或访问过期时，本端保持可操作，另一侧缺项未确认。缺少平台证据的单侧展示不能通过同窗验收。视图仅承载部署核准的 `diagnosticViewUrl`（透出至 `Lab.externalViewUrl`），仅通过 `labExternalView` 同步粗粒度可见状态，绝不向模拟器传递平台登录态、令牌或控制凭据。
