# Web、CLI 与 HTTP 操作表

每行给出一个可调用的动作。CLI 在 `sim v2` 后接动作名，HTTP 路径统一加 `/sim/v2`。字段和请求示例见 [OpenAPI](openapi.json)。读成功退出 0。写入先读 operation，再按表回读。拒绝、回退、超时与清理对应[统一状态及退出码](README.md#退出码)。

V 核对 If-Match，P 先预览，C 明确确认。快速创建与批量删除的条件见正文。

## 工作台 · 实例与能力

| Web 操作 | CLI 动作 | HTTP | 前提与结果 | 约束 | 读回 |
|---|---|---|---|---|---|
| 选择实例与版本 | `instance` | `GET /instance` | 核对 instanceId、runId 和契约版本。重连先取当前代次。 | — | 直接返回 |
| 查可用动作与限制 | `capabilities` | `GET /capabilities` | 无目标时给出动作目录，指定目标后逐项核对角色、版本、网络和前置条件。 | — | 直接返回 |
| 按名称或标识定位对象 | `resolve` | `GET /objects` | 返回全部候选和归属。名称仅用于搜索，写入始终用标识。 | — | 直接返回 |
| 当前场景概况 | `workspace` | `GET /scenes/{sceneId}/workspace` | 按已配置设备计数，排除临时设备。仅返回影响本场景的异常。 | — | 直接返回 |
| 读取操作进度与效果 | `operation` | `GET /operations/{operationId}` | 200 只保证读到记录。按 state、effect、阶段与清理项判定业务结果。 | — | 直接返回 |
| 找回原请求 | `byRequest` | `GET /requests/{requestId}` | 用原 Idempotency-Key 读取已受理操作。响应丢失时先查此处。 | — | 直接返回 |
| 检索跨入口操作 | `operations` | `GET /operations` | 按受理时间和操作标识排序，保留原目标。 | — | 直接返回 |
| 检查身份及端口预分配 | `allocations` | `GET /plans/{planId}/allocations` | 预览不占用资源，计划失效后重新预览。 | — | 直接返回 |
| 立即体验 | `demo` | `POST /experiences` | 创建隔离场景、示例 IPC、内置素材和本地测试端，返回场景及实验室。失败只重试本次缺项。 | — | scene labView |
| 重置本次体验 | `resetDemo` | `POST /scenes/{sceneId}/reset` | 限体验场景。清理本体验，保留长期场景和另存副本。 | VPC | scenes |

## 场景管理 · 导入与复制

| Web 操作 | CLI 动作 | HTTP | 前提与结果 | 约束 | 读回 |
|---|---|---|---|---|---|
| 列出场景 | `scenes` | `GET /scenes` | 切换选中项只更改客户端上下文。 | — | 直接返回 |
| 核对场景及自启动 | `scene` | `GET /scenes/{sceneId}` | 配置与运行分别读取。停止状态也能编辑。 | — | 直接返回 |
| 按内置场景模板创建 | `createScene` | `POST /scenes` | 默认空场景。初始停止，大规模模板只写生成和压力参数。 | — | scene |
| 重命名与设置自启动 | `editScene` | `PUT /scenes/{sceneId}` | 不改变当前运行状态。 | V | scene |
| 导入本地场景定义 | `importScene` | `POST /scenes/import` | 按文件格式检查引用、身份、端口和凭据。支持重分配或保留原值，原子导入为停止的新场景。 | P | scene |
| 复制或另存场景 | `copyScene` | `POST /scenes/{sceneId}/copies` | 预览旧值、新值及引用重映射。保留原值可带占用警告保存，启动仍须重检。 | VP | scene devices |
| 启动或停止场景 | `runScene` | `POST /scenes/{sceneId}/lifecycle` | 仅处理该场景，启动前整体检查冲突。返回逐项结果和受影响会话。 | VP | scene devices peers |
| 删除场景 | `deleteScene` | `POST /scenes/{sceneId}/delete` | 确认关联、任务和会话。先停止并清理，保留独立报告和平台档案。 | VPC | scenes |

## 模拟设备 · 设备树与配置

| Web 操作 | CLI 动作 | HTTP | 前提与结果 | 约束 | 读回 |
|---|---|---|---|---|---|
| 查看设备分组 | `groups` | `GET /scenes/{sceneId}/groups` | 仅本场景，支持同一设备在多个分组。 | — | 直接返回 |
| 新建设备分组 | `createGroup` | `POST /scenes/{sceneId}/groups` | 仅关联已有日常设备。 | — | groups |
| 调整分组与成员 | `editGroup` | `PUT /scenes/{sceneId}/groups/{groupId}` | 全量替换成员，原设备继续运行。 | V | groups |
| 删除分组 | `deleteGroup` | `POST /scenes/{sceneId}/groups/{groupId}/delete` | 列出引用该分组的规则。移除成员关系，保留设备。 | VPC | groups |
| 查设备及各协议状态 | `devices` | `GET /scenes/{sceneId}/devices` | 筛选不改变工作台的设备总数。临时压测实例从任务项读取。 | — | 直接返回 |
| 查看设备配置与运行值 | `device` | `GET /scenes/{sceneId}/devices/{deviceId}` | 对照 active、saved、status 和 revision。 | — | 直接返回 |
| 按模板创建设备 | `createDevice` | `POST /scenes/{sceneId}/devices` | 单选模板可直接创建，缺省自动开机。指定外部目标或手动端口需先预览。开机失败保留设备。 | 按需 P | device |
| 复制单台设备 | `copyDevice` | `POST /scenes/{sceneId}/devices/{deviceId}/copies` | 新身份、新端口，初始关机。关联 IPC 仍引用同场景已有对象。 | VP | device |
| 预览并修改设备配置 | `configureDevice` | `PATCH /scenes/{sceneId}/devices/{deviceId}/config` | 版本基于 saved。返回受影响绑定、通道及会话。失败恢复有效值。 | VP | device |
| 应用或放弃待生效设备配置 | `applyDevice` | `POST /scenes/{sceneId}/devices/{deviceId}/pending` | 仅限当前待生效版本。重新核对运行范围和占用。 | VP | device |
| 开关机或重启 | `power` | `POST /scenes/{sceneId}/devices/{deviceId}/power` | 正常停止先结束本机媒体并注销，重启建立新代。NVR 不管理被引用 IPC 的电源。 | — | device |
| 单独启停协议 | `protocolPower` | `POST /scenes/{sceneId}/devices/{deviceId}/protocols/{protocol}/lifecycle` | 仅作用于已启用的协议，另一协议和公共状态保持。 | — | device |
| 注册、手动注销与保活 | `registration` | `POST /scenes/{sceneId}/devices/{deviceId}/bindings/{bindingId}/registration` | 仅针对已配置上级。手动注销抑制自动重连，显式注册解除抑制。 | — | device timeline |
| 校准模拟设备时钟 | `clock` | `POST /scenes/{sceneId}/devices/{deviceId}/clock` | 只更新指定设备时钟偏移，运行计时与其他设备不变。 | V | device |
| 恢复设备出厂设置 | `factoryReset` | `POST /scenes/{sceneId}/devices/{deviceId}/factory-reset` | 停机、撤销待应用配置和本机运行资源。保留固有身份和对象标识。 | VPC | device |
| 删除模拟设备 | `deleteDevice` | `POST /scenes/{sceneId}/devices/{deviceId}/delete` | 先处理 NVR 引用和活动会话。仅释放本地对象，引用未解除时拒绝。 | VPC | devices |

## 模拟设备 · 通道与物理状态

| Web 操作 | CLI 动作 | HTTP | 前提与结果 | 约束 | 读回 |
|---|---|---|---|---|---|
| 读取选中通道 | `channel` | `GET /scenes/{sceneId}/devices/{deviceId}/channels/{channelId}` | 按通道标识读取来源、可用能力及出流状态。 | — | 直接返回 |
| 切换通道在线状态 | `channelPower` | `POST /scenes/{sceneId}/devices/{deviceId}/channels/{channelId}/state` | 仅切换此通道门控，关联 IPC 离线时不能强制显示在线。 | — | channel |
| 控制本地云台和预置位 | `ptz` | `POST /scenes/{sceneId}/devices/{deviceId}/channels/{channelId}/ptz` | 按通道能力执行。控制共享物理姿态，读回位置，不修改视频。 | — | channel |
| 手动更新设备位置 | `position` | `POST /scenes/{sceneId}/devices/{deviceId}/position` | 限可移动设备。切换到手动运行模式，按当前有效订阅通知。 | — | device |
| 控制移动轨迹 | `track` | `POST /scenes/{sceneId}/devices/{deviceId}/trajectory` | 先由设备配置保存轨迹。暂停保留游标，停止后回到起点。 | — | device timeline |
| 导入坐标轨迹 | `importTrack` | `POST /scenes/{sceneId}/devices/{deviceId}/trajectory/import` | 只接受轨迹 JSON 或 CSV，不要求地图服务。无效行按字段报错。 | VP | device |
| 查询报警与通知 | `alarms` | `GET /scenes/{sceneId}/devices/{deviceId}/channels/{channelId}/alarms` | 区分触发、发出和已确认。 | — | 直接返回 |
| 触发或恢复报警 | `alarm` | `POST /scenes/{sceneId}/devices/{deviceId}/channels/{channelId}/alarms` | 恢复仅对本通道已触发的事件生效，通知受共享和订阅限制。 | — | alarms notifications |
| 查看生效故障与恢复记录 | `faults` | `GET /scenes/{sceneId}/devices/{deviceId}/faults` | 包含剩余时长和影响对象，关闭实验室仍可查。 | — | 直接返回 |
| 施加受控故障 | `injectFault` | `POST /scenes/{sceneId}/devices/{deviceId}/faults` | 限模拟对象。预览明确影响、触发时间和关联会话。 | P | faults |
| 恢复指定故障 | `recoverFault` | `POST /scenes/{sceneId}/devices/{deviceId}/faults/{faultId}/recover` | 撤销该故障与后续触发，其他故障继续生效。 | — | faults device |
| 检索模拟录像区间 | `segments` | `GET /scenes/{sceneId}/devices/{deviceId}/channels/{channelId}/recordings` | 只返回请求范围与可用窗口的交集，扣除全部缺口。 | — | 直接返回 |
| 获取本地静态图 | `snapshot` | `GET /scenes/{sceneId}/devices/{deviceId}/channels/{channelId}/snapshot` | 通道在线且素材可用时返回 JPEG，不产生点播。 | — | 直接返回 |
| 打开独占预览或试听 | `openPreview` | `POST /scenes/{sceneId}/previews` | 本地预览不发协议点播。接收画面只取指定会话的真实解码帧。 | — | preview |
| 读取预览租期和媒体路径 | `preview` | `GET /scenes/{sceneId}/previews/{previewId}` | 路径相对当前实例，按同源、viewId 与实例约束访问。接收端无证据时不给画面。 | — | 直接返回 |
| 读取独占视听流 | `previewContent` | `GET /scenes/{sceneId}/previews/{previewId}/content` | 校验 viewId 归属与租期。视频返回分片 MP4，音频返回分片 MP4 或 WAV。失效后须重新开预览。 | — | 直接返回 |
| 续租或关闭独占预览 | `previewLease` | `POST /scenes/{sceneId}/previews/{previewId}/lease` | 仅租约所属视图可操作，关闭不停止协议会话。 | — | preview |

## 模拟设备 · 全局模板

| Web 操作 | CLI 动作 | HTTP | 前提与结果 | 约束 | 读回 |
|---|---|---|---|---|---|
| 查内置与自定义模板 | `templates` | `GET /templates` | 只看模板不会改变对象。 | — | 直接返回 |
| 查看模板内容 | `template` | `GET /templates/{templateId}` | 核对版本和设备、轨迹或故障类型。 | — | 直接返回 |
| 保存自定义模板 | `createTemplate` | `POST /templates` | 模板不得包含具体场景的运行资源或登录态。 | — | template |
| 复制模板 | `copyTemplate` | `POST /templates/{templateId}/copies` | 可复制内置模板，新模板独立演进。 | V | template |
| 更新自定义模板 | `editTemplate` | `PUT /templates/{templateId}` | 仅影响后续应用。禁止直接修改内置模板。 | V | template |
| 重新应用指定版本模板 | `applyTemplate` | `POST /scenes/{sceneId}/devices/{deviceId}/templates` | 设备模板替换可配置默认值，轨迹替换轨迹，故障追加持久规则（禁止 SESSION）。保留身份及独立引用。 | VP | device |
| 删除自定义模板 | `deleteTemplate` | `POST /templates/{templateId}/delete` | 既有设备继续使用自己的配置快照。 | VPC | templates |

## 测试端 · 上下级与客户端

| Web 操作 | CLI 动作 | HTTP | 前提与结果 | 约束 | 读回 |
|---|---|---|---|---|---|
| 查看本地与外部测试端 | `peers` | `GET /scenes/{sceneId}/peers` | 这里只列持久对象。待确认的外部注册在所属上级的 registrations 中查看。 | — | 直接返回 |
| 查看测试端配置和运行值 | `peer` | `GET /scenes/{sceneId}/peers/{peerId}` | 外部目标的运行状态只展示最近可观测证据。 | — | 直接返回 |
| 创建测试角色或保存外部目标 | `createPeer` | `POST /scenes/{sceneId}/peers` | 本地默认停止。国标目标使用授权引用、部署允许的地址或所属上级下的被动身份。注册引用按当前租约核验。外部保存不联网。 | — | peer |
| 更新连接与分上级共享范围 | `configurePeer` | `PUT /scenes/{sceneId}/peers/{peerId}/config` | 不可更换角色或来源。口令省略保留，清除后重验凭据。LATER 不改变当前有效配置。撤权仅中断对应绑定和通道。 | VP | peer relations |
| 处理待生效测试端配置 | `applyPeer` | `POST /scenes/{sceneId}/peers/{peerId}/pending` | 重新检查绑定影响，失败保留原有效版本。 | VP | peer |
| 启停本地测试端 | `peerPower` | `POST /scenes/{sceneId}/peers/{peerId}/lifecycle` | 外部角色拒绝。停止只清理该角色负责的资源。 | — | peer |
| 控制模拟下级的注册 | `lowerRegistration` | `POST /scenes/{sceneId}/peers/{peerId}/bindings/{bindingId}/registration` | 限本地下级的指定上级，暂停心跳不改其他绑定。 | — | registrations |
| 移除本地测试端或目标引用 | `deletePeer` | `POST /scenes/{sceneId}/peers/{peerId}/delete` | 引用未解除时拒绝。外部目标不调用关机或平台删除。 | VPC | peers |
| 读取注册及心跳证据 | `registrations` | `GET /scenes/{sceneId}/peers/{peerId}/registrations` | 按上级、国标身份和租约合并。未确认角色不推断。免鉴权记录 authenticated=false，目录完整性单独回读。 | — | 直接返回 |
| 查看获准地址和发现结果 | `endpoints` | `GET /endpoints` | 只返回可选别名、脱敏地址与同窗能力声明，无凭据值。发现不等于鉴权。 | — | 直接返回 |
| 查看部署级凭据别名 | `credentials` | `GET /credentials` | 只读返回部署配置中已登记的凭据别名及就绪状态，严禁返回口令或密钥值。 | — | 直接返回 |
| ONVIF 单播或范围发现 | `discover` | `POST /scenes/{sceneId}/peers/{peerId}/discovery` | 限就绪的本地 ONVIF 客户端，targetRef 指向获准单地址或发现范围。 | — | endpoints |
| 查看方向与配对候选 | `relations` | `GET /scenes/{sceneId}/relations` | 保留失败与过期关系。选择对象时包含可用候选，不发出命令。 | — | 直接返回 |

## 协议实验室 · 信令与媒体

| Web 操作 | CLI 动作 | HTTP | 前提与结果 | 约束 | 读回 |
|---|---|---|---|---|---|
| 定位调试会话 | `labs` | `GET /scenes/{sceneId}/labs` | 按两端和通道稳定定位，关闭后在留存期内可追溯。 | — | 直接返回 |
| 查看配对和关联会话 | `labView` | `GET /scenes/{sceneId}/labs/{labId}` | 只读取当前组合，不推断外部平台对象。 | — | 直接返回 |
| 打开或复用调试组合 | `openLab` | `POST /scenes/{sceneId}/labs` | 同视图同组合及租约可复用。动态注册在 pair.managedRole 明确角色。仅查看不建档。失效租约拒绝，不自动切换。 | — | labView |
| 准备本地对端并配对 | `quickPair` | `POST /scenes/{sceneId}/labs/quick-pair` | 按用户选定角色准备本地服务并打开标签，保留外部关系。注册和访问需另行发起。 | — | labView peer |
| 关闭观察视图 | `closeLab` | `POST /scenes/{sceneId}/labs/{labId}/close` | 只回收本视图预览，不停止媒体、订阅、任务、设备或故障。 | — | labView |
| 上报外部诊断视图可见状态 | `labExternalView` | `POST /scenes/{sceneId}/labs/{labId}/external-view` | 仅由所属视图同步外部平台面板粗粒度状态，不传递登录态、令牌或平台记录 ID。本地对端拒绝。 | — | labView |
| 发送协议查询 | `query` | `POST /scenes/{sceneId}/labs/{labId}/queries` | 仅就绪的本地主控可发起。按租约及授权查询，目录缺批或无业务应答不得回读为完整空列表。 | — | queryResult timeline |
| 读取目录、能力或录像结果 | `queryResult` | `GET /scenes/{sceneId}/labs/{labId}/queries/{operationId}` | 只读已收到的响应。按 complete 区分对端缺批和本地分页。 | — | 直接返回 |
| 由测试端发起云台操作 | `remotePtz` | `POST /scenes/{sceneId}/labs/{labId}/ptz` | 要求可控且已授权。本地查 channel。外部另发 PTZ_STATUS 查询，以新查询的 operationId 查 queryResult。 | — | timeline channel |
| 协议校时、重启或恢复出厂 | `remoteDevice` | `POST /scenes/{sceneId}/labs/{labId}/device-control` | 仅允许本实例受控设备和支持的协议动作。按新代状态、时间或身份读回。 | PC | timeline device |
| 发起点播、回放、下载或语音 | `play` | `POST /scenes/{sceneId}/labs/{labId}/sessions` | 本地主控须明确选择授权通道。国标默认 BUILTIN UDP。TCP_PASSIVE 或 TCP_ACTIVE 按接收方确定，旧 TCP 需明确方向。未获支持返回 422，不降级。 | — | session timeline |
| 本地查看或下载模拟录像 | `localPlayback` | `POST /scenes/{sceneId}/devices/{deviceId}/channels/{channelId}/playback` | 只使用可用索引区间，不向对端发请求，不计入协议指标。下载完成后用 session.fileId 读取文件。 | — | session segments file |
| 按对象查询媒体会话 | `sessions` | `GET /scenes/{sceneId}/sessions` | 区分发送端、接收端与本地回放，保留近期已释放终态。 | — | 直接返回 |
| 读取媒体阶段和释放状态 | `session` | `GET /scenes/{sceneId}/sessions/{sessionId}` | 未观测时省略计数。只认本次会话与代次。 | — | 直接返回 |
| 暂停、继续、调速或定位 | `playbackControl` | `POST /scenes/{sceneId}/sessions/{sessionId}/controls` | 仅适用可控回放。落入缺口或越界时拒绝，保留原游标。 | — | session |
| 结束本轮媒体会话 | `stopSession` | `POST /scenes/{sceneId}/sessions/{sessionId}/stop` | 按精确 sessionId 停止。未知会话不视为已释放，已释放会话返回原清理结果。 | — | session |
| 订阅报警、事件、目录或位置 | `subscribe` | `POST /scenes/{sceneId}/labs/{labId}/subscriptions` | 按角色和共享范围建立独立租约。位置上报周期为正数。 | — | subscriptions notifications |
| 查看订阅和到期时间 | `subscriptions` | `GET /scenes/{sceneId}/subscriptions` | 租约和最近通知分别判定。 | — | 直接返回 |
| 续订或退订 | `subscriptionControl` | `POST /scenes/{sceneId}/subscriptions/{subscriptionId}/control` | 限原订阅，退订或过期后不再产生本租约的新通知。 | — | subscriptions |
| 核对实际收到的通知 | `notifications` | `GET /scenes/{sceneId}/subscriptions/{subscriptionId}/notifications` | 按租约和递增 seq 核对，退订不删除历史。after 与 cursor 互斥，无新通知不代表已解除报警。 | — | 直接返回 |

## 协议实验室 · 时间线与录制

| Web 操作 | CLI 动作 | HTTP | 前提与结果 | 约束 | 读回 |
|---|---|---|---|---|---|
| 续读脱敏信令与媒体时序 | `timeline` | `GET /scenes/{sceneId}/events` | 按场景单调序号增量读。断开后用 nextAfter 续查，缺失区间显式返回。 | — | 直接返回 |
| 查看单条消息和关联 | `evidence` | `GET /scenes/{sceneId}/events/{evidenceId}` | 提供时间、双方、方向、原文与解析字段。无证据时不可补写。 | — | 直接返回 |
| 开始本标签操作录制 | `startCapture` | `POST /scenes/{sceneId}/labs/{labId}/captures` | 每个调试标签可独立录制。仅记录动作意图和脱敏观测，不录音视频。 | — | capture |
| 检索本标签的录制记录 | `captures` | `GET /scenes/{sceneId}/labs/{labId}/captures` | 按操作归属、时间窗和状态定位。关闭标签后在留存期内可读，不恢复旧租约。 | — | 直接返回 |
| 读取录制状态与动作 | `capture` | `GET /scenes/{sceneId}/labs/{labId}/captures/{captureId}` | 按操作受理顺序返回标识。 | — | 直接返回 |
| 结束录制 | `stopCapture` | `POST /scenes/{sceneId}/labs/{labId}/captures/{captureId}/stop` | 只冻结录制范围，协议会话继续。 | — | capture extract |
| 标注外部人工步骤 | `noteManualStep` | `POST /scenes/{sceneId}/labs/{labId}/manual-steps` | 只在本地追加脱敏意图。外部目标须已由用户选择。无代操作、无平台登录态，观测保持未确认。 | — | extract timeline |
| 提取动作、观测与断言建议 | `extract` | `POST /scenes/{sceneId}/labs/{labId}/extract` | 只读，以原顺序返回。过期和人工步骤保留缺项，不重放，不写入 Apifox。 | — | 直接返回 |
| 导出选中操作或完整脱敏记录 | `exportHistory` | `POST /scenes/{sceneId}/labs/{labId}/exports` | 只生成本地 JSON，明确实际可用范围。 | — | file |

## 测试中心 · 批量生成与规则

| Web 操作 | CLI 动作 | HTTP | 前提与结果 | 约束 | 读回 |
|---|---|---|---|---|---|
| 批量生成、导入、修改、分组或启停 | `batch` | `POST /scenes/{sceneId}/batches` | 按直接参数或已保存 GENERATION 版本生成。预览解析 Excel 或 CSV、固定成员和冲突行。仅删除需明确确认。 | P / 删除 C | task taskItems |
| 查看已保存规则与压测参数 | `recipes` | `GET /scenes/{sceneId}/recipes` | 仅包含规则，不含运行会话。 | — | 直接返回 |
| 保存生成规则或压力参数 | `saveRecipe` | `POST /scenes/{sceneId}/recipes` | 固定身份持久保存 seed、编号规则和模板快照，不保存临时实例。 | — | recipes |
| 调整已保存参数 | `editRecipe` | `PUT /scenes/{sceneId}/recipes/{recipeId}` | 不改变已启动任务。更换规则须重新核对身份。 | V | recipes |
| 删除生成或压力配置 | `deleteRecipe` | `POST /scenes/{sceneId}/recipes/{recipeId}/delete` | 保留运行中任务和历次报告。 | VPC | recipes |
| 导出设备清单 | `exportInventory` | `POST /scenes/{sceneId}/inventory` | 只含选定设备清单和标识，不含场景包、凭据或运行会话。 | — | file |

## 测试中心 · 专项任务

| Web 操作 | CLI 动作 | HTTP | 前提与结果 | 约束 | 读回 |
|---|---|---|---|---|---|
| 预览并启动单实例压测 | `startPressure` | `POST /scenes/{sceneId}/pressure` | 只对授权目标执行。校验角色、身份、速率、资源上限。外部上级点播只被动统计。 | P | task taskItems metrics |
| 批量验证协议兼容性 | `checkCompatibility` | `POST /scenes/{sceneId}/compatibility` | 预览逐项返回适用动作与缺失条件。只执行选定目标和标准专项。 | P | task taskItems report findings |
| 查询全实例任务 | `tasks` | `GET /tasks` | 每项含场景归属。客户端离线不会取消任务。 | — | 直接返回 |
| 读取进度及清理结果 | `task` | `GET /scenes/{sceneId}/tasks/{taskId}` | 同任务标识跨入口回读，区分未执行和执行失败。 | — | 直接返回 |
| 查看任务设备和失败行 | `taskItems` | `GET /scenes/{sceneId}/tasks/{taskId}/items` | 可按单台临时设备、来源行或待清理项定位，失败项保留前后值。 | — | 直接返回 |
| 读取历史负载与资源采样 | `metrics` | `GET /scenes/{sceneId}/tasks/{taskId}/metrics` | 按采样时间递增。上级实际请求数独立于模拟设备数量。 | — | 直接返回 |
| 取消或紧急停止任务 | `stopTask` | `POST /scenes/{sceneId}/tasks/{taskId}/stop` | 先关闭新负载入口，再结束本轮资源。紧急停止中断在途项，仍保留清理报告。 | — | task taskItems |
| 仅重试失败行或恢复项 | `retryItems` | `POST /scenes/{sceneId}/tasks/{taskId}/retries` | 批量失败项使用原行键。清理仅限未恢复项。禁止重启整轮压测。 | P | task taskItems |

## 测试中心 · 本地报告

| Web 操作 | CLI 动作 | HTTP | 前提与结果 | 约束 | 读回 |
|---|---|---|---|---|---|
| 检索报告与收藏 | `reports` | `GET /reports` | 实例级检索，原场景已删除时仍可用原 sceneId 过滤。 | — | 直接返回 |
| 查看测试条件与计数 | `report` | `GET /reports/{reportId}` | 只读本地实例级报告，不依赖原场景仍存在，保留原身份与运行条件。 | — | 直接返回 |
| 核对专项结果 | `findings` | `GET /reports/{reportId}/items` | 实际执行和缺少证据逐项列明。 | — | 直接返回 |
| 读取留存证据 | `reportEvidence` | `GET /reports/{reportId}/evidence` | 按报告快照读取脱敏交互，不依赖原实例或原场景仍在线。 | — | 直接返回 |
| 保存手动调试或专项报告 | `saveReport` | `POST /scenes/{sceneId}/reports` | 保存观测、条件及证据，不保存实际音视频。任务自动报告可另存。 | — | report findings |
| 收藏报告或标记基准 | `markReport` | `PUT /reports/{reportId}` | 只改索引属性，不改历史事实。 | V | report |
| 导入离线报告 | `importReport` | `POST /scenes/{sceneId}/reports/import` | 只接受同主版本报告 JSON，按新标识隔离，不启动测试。 | — | report |
| 导出离线报告 | `exportReport` | `POST /reports/{reportId}/exports` | JSON 使用 DS2ReportDocument。脱敏后生成本地文件，不携带脚本、登录态或媒体。 | — | file |
| 比较基准与本轮趋势 | `compareReports` | `GET /reports/{reportId}/comparison` | 先展示条件差异，再比较同目标和动作。不可比较项单列。 | — | 直接返回 |
| 复测所选兼容性失败项 | `retest` | `POST /reports/{reportId}/retests` | 重新校验原场景、目标和能力，只接受失败专项，原场景或目标已删除时拒绝；新建任务和报告，原记录不变。 | P | task report |
| 删除本地报告 | `deleteReport` | `POST /reports/{reportId}/delete` | 仅移除本地快照和独占证据。 | VPC | reports |

## 运行中心 · 归属与日志

| Web 操作 | CLI 动作 | HTTP | 前提与结果 | 约束 | 读回 |
|---|---|---|---|---|---|
| 查看启动自检、服务及资源 | `runtime` | `GET /runtime` | 返回全实例采样，不更改当前场景。 | — | 直接返回 |
| 按地址与端口反查占用 | `ports` | `GET /runtime/ports` | 共享监听列所有归属。外部占用仅显示可确认信息，不抢占。 | — | 直接返回 |
| 追溯全局会话与媒体流 | `streams` | `GET /runtime/sessions` | 按设备、任务或会话定位，两端传输观测分列。 | — | 直接返回 |
| 查询系统日志 | `logs` | `GET /runtime/logs` | 按 seq 递增。after 与 cursor 互斥，实例级记录不伪造场景归属。 | — | 直接返回 |

## 系统设置 · 配置与备份

| Web 操作 | CLI 动作 | HTTP | 前提与结果 | 约束 | 读回 |
|---|---|---|---|---|---|
| 读取有效与待应用设置 | `settings` | `GET /settings` | 仅实例级默认值和限额，已有具体值保留。 | — | 直接返回 |
| 预检并保存系统设置 | `configureSettings` | `PUT /settings` | 检查现有占用、服务、受影响会话和生效方式。写入失败不覆盖原值。 | VP | settings runtime ports |
| 处理待应用设置 | `applySettings` | `POST /settings/pending` | 复查运行范围，应用失败回退。 | VP | settings runtime |
| 查看实例级备份 | `backups` | `GET /backups` | 只列本实例完整备份，无单场景打包入口。 | — | 直接返回 |
| 创建完整本地备份 | `backup` | `POST /backups` | 仅备份本地持久数据和引用，排除凭据、登录态与运行会话。 | — | backups |
| 覆盖恢复实例备份 | `restore` | `POST /backups/{backupId}/restore` | 核对版本、摘要、全部受影响对象和会话，由计划绑定当前实例版本。原子替换，回滚或报告遗留。 | PC | settings scenes runtime |
| 删除指定备份 | `deleteBackup` | `POST /backups/{backupId}/delete` | 只删除指定备份，活动环境不变。 | VPC | backups |
| 暂存受限导入文件 | `stageFile` | `POST /files` | 只暂存。JSON 分别使用 DS2SceneDocument、DS2Track、DS2ReportDocument，清单按 DS2InventoryRow 解列。无自动导入或协议交互。 | — | operation |
| 读取脱敏导出或下载文件 | `file` | `GET /files/{fileId}` | 仅允许未过期的本轮输出。校验摘要和长度。 | — | 直接返回 |
