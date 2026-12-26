# 对照 PRD 的契约审核与修订 · 2.0.0-rc.3

对照[指定 PRD v1.0](https://github.com/lunasaw/device-simulator/blob/4f0b78b4e90a1f06f36c7878b222872d7bf8890e/docs/product/device-simulator-prd.md)，本文件先后记录 [PR #19](https://github.com/lunasaw/device-simulator/pull/19) 的 `rc.1 → rc.2` 修订与本轮 `rc.2 → rc.3` 完整契约审核修订。

**评审结论（`2.0.0-rc.3`）**　在 `rc.2` 基础上针对权限归属、外部同窗视图、持久规则边界、实例级报告路由、局部配置补丁、凭据别名发现、统计口径与协议原生样例完成全量收口。[回归校验](check_review.py)由 37 项扩展至 54 项全部通过，[回读链校验](check_chains.py)由 107 项扩展至 110 项全部通过，[原生协议样例](check_wire.py)由 16 份扩展至 32 份全部通过。逐条验收条件与选择值见[追溯表](traceability.md)，实际执行记录与待完成 Apifox 同步项见[交接页](review.md)。

## `rc.2 → rc.3` 审核修订要点

| 级别 | 修订项 | 契约变更与验收依据 |
|---|---|---|
| P0-1 | 外部诊断视图入口与状态来源闭环 | `DS2Endpoint` 新增 `diagnosticViewUrl`/`embedSupport`，`DS2Lab` 新增 `externalViewUrl`，新增 `POST /sim/v2/scenes/{sceneId}/labs/{labId}/external-view`（`labExternalView`）仅同步粗粒度可见状态，不传递任何登录态或令牌。 |
| P0-2 | 独占预览视图校验与浏览器流式解码 | `preview` 与 `previewContent` 新增必填 Query `viewId` 校验租约归属（`previewContent.wrongView` 403）；`previewContent` 200 支持 `video/mp4`（fMP4）、`audio/mp4`、`audio/wav` 及可选头 `X-DS-Media-Codec`。 |
| P0-3 | 禁止经 `applyTemplate` 持久化 `SESSION` 故障 | 新增 `DS2PersistentFaultScope`（排除 `SESSION`）供 `applyTemplate.faultScope` 使用，并补齐回归反例。 |
| P0-4 | 报告路由提升为实例级，解决删场景父路径冲突 | 单报告 8 个端点由 `/scenes/{sceneId}/reports/{reportId}...` 统一提升至 `/reports/{reportId}...`，保留 `DS2Report.sceneId` 归属；原场景已删时可读、可导出、可删除，但 `retest` 返 `422 MISSING_REFERENCE`。 |
| P1-1 | 局部覆盖与批量编辑补丁模型 | 拆分 `DS2IdentityOverrides`、`DS2MediaPatch`、`DS2ArchivePatch`、`DS2ClockPatch`，使新建单字段覆盖身份和批量局部修改媒体/录像/时钟无需重传全量必填子对象。 |
| P1-2 | 凭据别名发现与国标上级传输/域约束 | 新增只读 `GET /sim/v2/credentials`（`credentials`）；`DS2Upper` 与外部国标 `PeerConfig` 新增可选 `transport`、`realm`；锁定 `uppers[].peerId` 唯一性与 `bindingId` 稳定性。 |
| P1-3 | `DS2Error` 语义与 `play.oldRun` 修正 | 明确 `DS2Error.runId` 始终为当前响应进程运行代（修正 `play.oldRun` 为 `run2`），只读接口报错返回服务端追踪 `requestId`。 |
| P1-4 | `importScene` 补齐身份策略 | `importScene` 新增可选 `identity`（`REALLOCATE` 默认 / `PRESERVE`），与 `copyScene` 对齐。 |
| P1-5 | 修正 `metrics.passive` 的 `successRate` 口径 | `successRate` 按已确认项 `passed / (passed + failed)` 计算；全未确认或无已确认项时省略（移除 `metrics.passive` 的 `successRate: 0`）。 |
| P1-6 | 扩展 `wire/` 原生协议样例至 32 份 | 补齐 GB REGISTER/401/200/403/注销、Keepalive、SUBSCRIBE/NOTIFY、PTZ、MANSRTSP INFO、2022 GB18030、ONVIF WS-Discovery/PullPoint 与 RTSP SETUP/TEARDOWN 脱敏合成报文。 |
| P2/P3 | 清理冗余、收紧 Schema 与补齐高频错误 Mock | `restore` 移除不可变备份 `If-Match`；`apply*` 明确头与正文 revision 一致校验；`DS2EventPage` 支持空场景 `earliestSeq=0`；`logs`/`notifications` 明确 `after` 与 `cursor` 互斥；`DS2Alarm` 移除旧空字段 `notifications`；收紧空白名称、ONVIF 路径 `.` 支持、`DS2Target` 父归属、`DS2File` 0 字节、移除未用 `DELETE`/`EXPORT` 枚举；补齐 `operation.created.deviceId` 与高频错误具名 Mock；同步 `agent/SKILL.md` 与 `flows.md`。 |

## 需要调用方调整的地方（含 `rc.2` 与 `rc.3`）

- 相对 `rc.2`：新增 `GET /sim/v2/credentials` 与 `POST /sim/v2/scenes/{sceneId}/labs/{labId}/external-view`；单报告 8 个端点路径由 `/sim/v2/scenes/{sceneId}/reports/{reportId}...` 变更为 `/sim/v2/reports/{reportId}...`；`preview` 与 `previewContent` 须传必填 Query `viewId`；`restore` 不再传 `If-Match`；`DS2Alarm` 移除冗余字段 `notifications`，统一读取 `deliveries`。
- 相对 `rc.1`：保留 `captures` 与 `noteManualStep`；新建、编辑、模板默认值及局部补丁范围已拆开；请求示例取 [OpenAPI](openapi.json) 的 `example`，同动作的其他合法组合取 `x-ds-request-examples`。
- 读回按场景、视图、运行代和本轮对象 ID 核对。接收端不可见时，首包、首帧与无已确认样本的 `successRate` 均省略，以 `receiverObservation` 及实际阶段解释。任务未开始、主动跳过、已执行未确认、清理失败分别展示。
- 本次沿用 `/sim/v2` 候选命名空间。旧 `/sim/v1`、原生协议版本、现行 CLI 和能力验收记录未变。`rc.3` 尚待同步 Apifox AI 分支并由提供方与消费方共同确认后冻结为 `2.0.0`。

## 功能决策复核

下表按 [PRD 功能决策](../../product/device-simulator-prd.md#功能决策)分组。每一行给出可定位的差异或保留的约束。操作名均可查[操作表](operations.md)。

| 决策 | 原稿风险或关键边界 | rc.2 的判据与入口 |
|---|---|---|
| F01、F02、F29 | 编辑可携带固有身份或改设备类型，公共模板可携带场景对象。新建失败与启动失败容易混淆。 | `DeviceOverrides` 仅新建，`DevicePatch` 禁止更换类型和身份，`TemplateDefaults` 不携带凭据和场景关联。`operation.partialStart` 与 `device.rejected` 分开看保存、协议和绑定。重启保身份，单机复制重新分配。 |
| F03、F04 | 关联 IPC 的 ONVIF/RTSP 故障只看在线值无法定位。 | `channel.sourceFailed` 定位失败阶段。按 channelId 单独读能力、来源、会话和状态，拒绝静默换源。`device.nvr` 与 `device.nvrCopy` 检查 16 路与副本内重连。 |
| F05、F06、F07 | 多上级的授权、注销抑制和异常恢复不能借用另一连接的状态。 | 按 bindingId、generation、共享通道和租约核对。`play.denied`、`device.manualOff`、`registration.onvif` 分别验证未共享、主动注销和错误协议方向。 |
| F08 | 只给目标 ID 无法核实当前值、受影响会话和回退范围。 | 计划列明受影响对象、版本与会话。`device.pending`、`operation.rollback`、`device.rollback` 分开核对 saved、active、revision 和实际状态。 |
| F09、F10 | 素材、协议出流、播放和呈现可能混为一谈。录像查询原可不传时间。 | `query` 的 RECORDINGS 必须有窗口。`session.signalOnly`、`segments.gap`、`session.replay`、`playbackControl.gap` 区分仅信令、缺口、回放与越界定位。 |
| F11、F14 | 控制操作号不能代替查询操作号。语音双向观测与试听缺少区分。 | `remotePtz` 本地读 channel，外部另发 PTZ_STATUS，按查询号查 queryResult。`session.talk` 分别看收发与电平，`openPreview` 的 AUDIO 明确试听方向。 |
| F12、F13、F15 | 报警触发和对端确认容易混淆。故障范围与触发器可错配，轨迹可缺终点。 | 报警逐目标读 deliveries 和通知序号。轨迹按固定、手动、随机、路线校验并可读当前进度。按设备、协议、绑定、通道、会话限制故障类型，临时会话禁止落盘。 |
| F16、F17 | 模拟下级注册前缺绑定信息。外部目标可误设本地自动应答，指定地址接入缺入参。 | `peer.lower` 先取绑定，按代注册。外部对象只接受授权连接配置。ONVIF 指定地址和目标别名互斥。`operation.unreachable`、`operation.auth`、`operation.unsupported` 分开定位。 |
| F18、F19 | 标签、预览、录制和证据缺少足够的归属。 | `labView` 返回 viewId 与独占预览。按场景、操作、会话和可靠关联号读时序。`session.timeout` 有零包观察窗，`session.unknown` 缺接收方证据。 |
| F20、F31 | Agent 无法列出用户录制，外部人工操作容易丢失，参数类型和来源难以还原。 | `captures` 定位后读 `capture`、`extract`。参数保留位置、类型和 JSON Pointer。`noteManualStep` 只记意图，呈现结论仍待外部核对。[候选 Skill](agent/SKILL.md)使用同一组操作。用例执行由 Apifox 编排。 |
| F21 | 保存的生成规则缺复用入口，同批次 NVR 引用尚无设备 ID 的 IPC 缺寻址。 | `batch` 可按 recipeId 与 recipeRevision 生成。`generation.links` 使用扁平批次序号。清单按真实 CSV 表头核对。按 itemId、rowId 读失败和重试。 |
| F22 | 角色可反向施压，未观测可能伪装成零，已有设备恢复缺重试键。 | `startPressure` 约束协议、执行方和负载模式。`metrics.invite` 与 `metrics.passive` 分开。`taskItems.restoreFailed` 保留前后值，按 `cleanup.remaining[].itemId` 重试清理。 |
| F23 | 报告、清理与接收结果容易相互替代。 | `report.pressure`、`findings.failure`、`findings.skipped`、`compareReports.regression` 核对角色、版本、执行计数、清理、策略差异和失败证据。收藏与导出保留，回归编排不进入产品。 |
| F24、F25、F30 | 切视图、复制、导入不能触发注册、复制运行态或继承平台权限。 | `scene.copy`、`runScene.occupied` 检查新 ID、停止状态、冲突对象。视图操作仅改变本地选择。管理入口限制本机，平台认证独立，无产品账号和场景成员。 |
| F26、F27、F28 | 独立 IP 和共享监听可缺定位参数，设置冲突及版本能力缺证据。 | 网络模式分别要求 bindIp 或 listenerId。`workspace.conflict`、`ports.conflict`、`settings.rollback` 反查归属。能力按版本、角色、方向和网络组合核验，未覆盖的组合保留待验证。 |
| F32、F33 | 旧版本写入和响应丢失后的重试需要可区分的结果。 | 412 返回当前版本与差异。创建、点播、压测分别校验同键回原操作、异参 409 和按请求键接续。旧进程请求不得落到新运行代。 |
| F34、F35 | 页面退出应只释放独占预览。未确认和已确认但范围变化需区分。 | `previewContent.expired` 与 `task.ok` 分别取证。删除场景、恢复出厂和覆盖恢复缺必要计划或确认返回 428，计划过时返回 409，二者均无副作用。 |
| F36 | 旧示例编辑、删除内置模板，且容易将模板更新当成已应用设备更新。 | 自定义模板用 `entryCustom`，内置模板只读。显式应用时核对版本及影响，轨迹、故障与设备配置独立保存。 |

## 页面决策复核

[交互约束](flows.md#web-专属行为和三端边界)与业务契约一起评审。验收时应同时检查可见变化与没有发生的副作用。

| 页面决策 | 接口证据与验收方法 | 仍须通过界面核对 |
|---|---|---|
| P01、P17 | `workspace` 的配置总数取 0、1、2、8、9，另测失败与过滤空页。NVR 计一台，任务临时设备排除。 | 自动布局阈值、每场景偏好、筛选和刷新时保持视图。 |
| P02、P03 | 内置模板最小创建、手工地址冲突、保存成功但启动或接入失败、待应用与回退分别回读。 | 抽屉保留输入，按能力显隐，恢复后焦点和选中通道不漂移。 |
| P04、P05、P06 | 用 `relations` 取候选和实际连接。按视图、两端与通道读 labs，外部登录过期单独标示。 | 列表和图一致。拖动、切换标签或切专项不改注册、不发控制、不停止其他会话。 |
| P07、P08 | 按序号、方向和操作读时序，区分录制中、停止、选段、历史残缺与过期。 | 暂停跟随仍收集。录制不混入其他标签。建议断言和历史事实分区。 |
| P09、P10 | TEMPORARY 与 EXISTING 分别检验临时隔离、已有状态恢复、同轮重试、跨轮 FIXED 和 FRESH。 | 切换来源后隐藏无关字段，启动前展示占用来源和档案影响。 |
| P11、P12 | 只有本地副本和导入。复制使用 REALLOCATE 或 PRESERVE，关联改指副本，重检冲突。 | 无单独场景导出。保留身份时展示冲突，不允许带冲突启动。 |
| P13、P14 | 显式应用模板快照，所有通道、回放和任务共用内置素材但独占游标和网络资源。 | 在使用位置管理模板，提示影响范围，删除模板不清空已有配置。 |
| P15、P16、P18 | 全局异常可按 owner 定位，预览按 viewId 释放。16 路 NVR 的 C11 与 C12 状态独立。 | 跨场景下钻后返回原筛选。核对 1、4、9 分屏、翻页清空隐藏目标、树选跳页和放大还原。 |

## 如何复查

1. [逐项验收表](traceability.md)列出 AC-01 至 AC-87 和 EXT-01 至 EXT-09。以一行的操作顺序核对依赖，每个选择值在自己的接口使用。相互排斥的分支独立运行。`.ok` 可能只说明受理或查询成功。
2. [回读链](flows.md)给出请求、操作、会话、任务、录制和报告之间的示例连接。对每次真实调用，只使用当轮返回的 ID、版本与范围。样例中的 HTTP 200、202 不代表设备效果、平台确认或播放器呈现。
3. [业务规则](domain.md)和[协议边界](protocols.md)补充结构校验不能证明的跨字段关系。对象归属、真实资源占用、并发原子性、租约、重启恢复、平台独立授权和接收端证据均需实现侧验证。
4. 本次仅评审候选契约与静态 Mock。CLI 校验解析示例，不运行候选 JAR。交互行为、真实设备、SDK 互通、媒体质量、容量、Voglander 联调与独立 QA 均不计入本次通过数。
