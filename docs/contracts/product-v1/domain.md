# 业务对象、状态与文件

本文补充 [OpenAPI](openapi.json) 无法单独表达的跨对象约束。动作名、路径和回读入口查[三端操作表](operations.md)。所有写入沿用[受理、执行与恢复](README.md#受理执行与恢复)。下列默认值、分配算法和文件布局属于评审建议。

## 归属和生命周期

| 标识 | 唯一性与归属 | 生命周期与重连 |
|---|---|---|
| instanceId、runId | 一套本地数据目录，一个当前进程 | 同实例重启 runId 改变，旧控制凭据失效。 |
| sceneId | 体验与长期场景分别分配 | 默认场景可为空。删除默认场景需事先在预览中列明替代的空默认场景。 |
| deviceId、channelId | 设备属于一个场景，通道在所属设备内唯一。通道次序来自配置数组 | 设备与每次启动代分离。更换通道来源提升运行代，旧回调只能清理自己的资源。 |
| peerId、bindingId | 测试端或外部引用属于场景。绑定属于设备或模拟下级和指定上级这一对对象 | 远端注册、鉴权、租期、心跳、目录共享、订阅、媒体、失败按绑定分别保存。编辑一条不波及其他绑定。 |
| groupId、templateId、recipeId | 设备分组及生成/压测规则属于场景。设备、轨迹、故障模板属于实例 | 模板和规则保存快照，不沿可变引用传播。场景复制重建内部引用。 |
| viewId、labId、previewId | 视图由客户端分配并保持稳定。实验室组合由服务分配，预览租约独占 | 关闭只释放本视图的预览。实验记录在历史期限内仍可检索。 |
| operationId、requestId | 服务端分配操作号，调用方分配请求键。一个已受理键对应一个操作 | 跨 Web、CLI、API 共查。只读查询不产生协议操作。写入可被多端同时观察。 |
| sessionId、subscriptionId、captureId | 分别指媒体、协议订阅、动作录制，不复用 labId | 各自显式停止、租约到期或所属运行代结束。不会因切换模式或关闭浏览器停止后台媒体。 |
| taskId、itemId、reportId | 任务含逐项结果。报告为持久快照 | 临时设备只能以 taskId 定位。报告能独立于任务和原场景读取。 |
| fileId、backupId | fileId 指向有用途限制的临时文件，backupId 指完整实例的本地备份 | 不接受宿主机文件路径。读取输出文件不延长输入授权。备份不可通过文件下载接口获取。 |

`DS2Target` 用 kind 和 id 确定对象。场景内对象带 sceneId。模拟设备通道与绑定用 `deviceId` 限定归属，测试端目录通道与下级绑定用 `peerId` 限定归属（二者同时出现时设备为来源，peerId 为访问对端）；故障（`FAULT`）附 `deviceId`，报警（`ALARM`）附 `deviceId` 与 `channelId`。协议动作同时保留协议、上级、bindingId 和 generation 中适用的字段。任务设备带 taskId。对外部记录只保留本地引用和可观测协议标识。不能用同 IP、显示名、相邻时间或同屏位置推断同一设备。

## 设备与网络

### 创建和修改

- `createDevice` 至少传 templateId。内置标识为 `fixed`、`ptz`、`mobile`、`nvr-4`、`nvr-8`、`nvr-16`。名称自动生成，模板填设备类型、能力、通道与媒体，按需覆盖。建议内置 IPC 和 NVR 缺省双协议，本地测试上级在本场景内复用或准备。仅内置模板且无手动网络、唯一身份、外部目标覆盖时可直接 EXECUTE。自定义模板、手动端口、指定 IP、共享监听、指定唯一编码或外部上级先预览。默认 `startNow=true`，`autoStart=false`。
- 至少启用一个协议。禁用国标时 uppers 为空，不注册。国标启用且未提供 uppers 时使用本地上级。ONVIF 启用时 profiles 非空。能力以模板、版本、目标和运行实现的交集为准，不因勾选 Profile 获得未核实能力。同一设备或模拟下级内 `uppers[].peerId` 必须唯一（重复返回 `400 INVALID_INPUT`），修改该上级参数或数组顺序时 `bindingId` 保持稳定，仅移除该上级后才释放对应绑定。凭据别名通过只读 `credentials`（`GET /sim/v2/credentials`）发现，严禁暴露口令值；`DS2Upper` 可选指定 `transport`（UDP/TCP）与 `realm`。
- 身份按实例分配唯一序列号、本地管理模拟 MAC、20 位国标设备及通道编码和 ONVIF UUID，未启用的协议身份允许省略。模板只给默认参数。指定唯一标识可通过新建 `overrides.identity`（`DS2IdentityOverrides`）局部传入待覆盖子字段并检查冲突，未传子字段仍由模板或实例分配。运行中更改显示名称与绑定别名需预览。单机复制总是重新分配唯一值。重启和恢复出厂保留对象标识及固有身份。恢复出厂撤销自定义绑定、规则、预置位和临时状态，重置为出厂能力默认值并保持关机。
- `createDevice` 的 SAVE、START、各绑定 REGISTER 和 ONVIF START 分开返回。保存失败不建对象。保存成功而开机或部分接入失败时保留 deviceId，按原 id 重试 power 或 registration。禁止重试整个创建动作作为协议故障修复。
- `DeviceOverrides` 仅新建使用。`DevicePatch` 用于 configureDevice 和批量 EDIT，两者均为非空顶层字段集合。编辑支持顶层局部覆盖，且 `media`、`archive`、`clock`（及新建时的 `identity`）采用局部补丁模型（`MediaPatch`/`ArchivePatch`/`ClockPatch`/`IdentityOverrides`），未传子字段保留原值；列表数组仍整项替换。清除用明确空数组或关闭规则，不用 null。编辑不能替换类型和固有身份，关机时同样适用。设备配置以最近 saved 合并，按实际字段差异计算影响。模板、协议、通道和网络配置合并后均须完整、无悬挂引用。
- `active` 表示当前采用的配置版本，`status` 表示实际运行。关机仍可读有效配置。在关机时 APPLY 只切换有效配置，不隐式开机。DISCARD 以当前 active 建新的已保存版本。只改名称、报警规则不打断媒体。只改乙的认证、地址或授权范围，不中断甲和 ONVIF。通道移除只结束所属流、预览和订阅，返回被移除标识，禁止将操作指向下一路。
- `OFF → STARTING → ON → STOPPING → OFF`。启动失败到 FAILED，明确重试从 STARTING 开始。正常停机尽力发送退订、停流和注销，意外断电到 LOST，断网只使 network=DOWN。意外中断不伪造正常退出包。存在生效中的 `POWER_LOSS` 故障时调用 `power START` 返回 `409 BUSY` 并指向对应 `faultId`，须先调用 `recoverFault` 恢复故障；恢复先检查电源、网络、有效配置和资源占用，再按绑定策略尝试重连。
- 每个协议服务独立 `STOPPED → STARTING → READY → STOPPING → STOPPED`，异常进入 FAILED。READY 的 ONVIF 服务只说明本地就绪。每条国标绑定 `IDLE → REGISTERING → REGISTERED`，被拒到 REJECTED，租约失效到 EXPIRED，允许重连时走 RECONNECTING。手动注销切到 MANUAL_OFF，即便重连或任务清理也不得自行恢复，显式 REGISTER 才解除该运行代的抑制。服务重启按自启动和持久配置重新判断。
- 注册成功以当前代有效的最终响应和租期为准。心跳 FRESH、STALE、PAUSED、NONE 独立判断。暂停特定绑定心跳可显式恢复，不得改整台设备网络。`expiresSeconds`、`heartbeatSeconds` 缺省取部署参数，实例通过 `capabilities` 返回适用的范围和默认值。

### 地址与资源

| 模式 | 配置与冲突键 | 约束 |
|---|---|---|
| SHARED_IP | 默认回环，按地址、传输、端口独立分配 | 省略端口表示自动。手动指定不得静默换号。 |
| DEDICATED_IP | 必填已有本机 bindIp，同端口不同地址仍核对通配监听 | 不创建地址、网卡或路由，无法绑定即拒绝。 |
| SHARED_LISTENER | 同一 listenerId、地址、协议、传输与端口，按可验证的协议身份或设备服务路径分流 | 须已具备对应路由能力且目标可唯一识别。冲突路由、未验证组合或丢失路由依据禁止共享。释放最后一个引用才关公共监听。 |

监听、发布和获准远端分别管理。SIP UDP/TCP、SOAP、发现、RTSP 与媒体端口分别登记。共享信令不共享 SSRC、媒体游标、RTP/RTCP 端口或接收统计。自动分配先尝试上次有效值，再按允许端口区间寻找可用值并披露变化。手动值或 PRESERVE 冲突返回 `RESOURCE_CONFLICT`，指出 owner、地址、传输和用途。关闭释放运行占用，删除释放配置保留。信令和媒体目的地受部署允许范围约束，不按任意输入地址或报文开放访问。

### 通道、共享与媒体

1. IPC 只有自身通道。NVR 可按 channelCount 生成虚拟通道或传显式 channels，二者同时给出须数量一致。`BUILTIN` 使用唯一动态测试素材。`IPC` 必须引用同场景模拟 IPC。省略 access 默认为 DIRECT，共用物理状态。ONVIF_RTSP 通过 `ChannelState.sourceStages` 逐段记录发现或地址、鉴权、Profile、取流、接收和解码。用 sourceTarget、generation 和 lastFrameAt 识别本代来源与最近帧。失败不回退到直连或内置素材，不接受外部直播源作为 NVR 通道。
2. 对每个 upper 省略 gbId 即继承本机编码，省略 grants 共享全部正常配置通道，`[]` 不共享任何通道。每个 grant 可另设通道编码。下级 `sharedSources` 把下级通道 ID 映射到源设备及源通道。目录项、点播、云台、语音、历史和通知均先按同一上级的授权判定。未共享时不泄露目录项，控制面 403 NOT_SHARED。外部协议拒绝依据[协议表](protocols.md)记录。
3. 主辅码流共用内容，叠加设备名、通道、模拟时间、递增帧号。ON_DEMAND 从本次请求开始，CONTINUOUS 从共享时间轴定位，各会话独立游标。SIGNAL_ONLY 不分配收发资源，媒体阶段 SKIPPED 并说明未发媒体。单独预览素材不能作为协议出画证据。
4. 模拟录像窗口排序合并后减去 gaps，再与请求区间求交。空交集返回空列表。跨缺口分段，新定位或下载不得越出可用段，失败不改原游标。`capacityBytes` 为模拟容量，FULL/ERROR 显示存储异常。实际输出可按需生成有界 MP4 片段，不落成真实录像档案。回放、广播、双向对讲、下载均用 sessionId 独立停止。
5. 本地和接收画面都经 `openPreview` 分配 previewId。`LOCAL` 只读设备源，`RECEIVER` 从指定会话已解码帧读取，`AUDIO` 从该会话实际音频试听，direction 选 FORWARD 或 REVERSE。实验室打开预览附 labId，校验 labId、viewId 和来源属于同一组合。`preview` 与 `previewContent` 均须传入 `viewId` 校验租约归属（不匹配返回 `403 TARGET_DENIED`）。关闭时按 `Lab.previewIds` 释放本视图独占租约。无画面给 UNAVAILABLE 或 OPENING 及原因，不回退到截图。租期建议 30 秒，按 expiresAt 提前 RENEW，关闭主动 RELEASE，断开后到期回收。GET content 走同源控制通道并附 `X-DS-Token` 与 `X-DS-Run`（禁止把凭据写进 URL）：视频返回分片 MP4（fMP4，`video/mp4`，可附 `X-DS-Media-Codec` 供浏览器 `fetch` + MSE 解码），音频返回分片 MP4（`audio/mp4`）或 WAV（`audio/wav`，供 Web Audio / CLI `--output`）。客户端中断只关该读者。
6. 语音使用内置轨或回声，电平为 dBFS，缺测省略。正向指会话定义的主发送方向，逆向单列。`BROADCAST` 只要求上级到设备，`TALK` 两个方向分别核对。无浏览器麦克风采集。

### 控制、事件、位置与故障

| 动作 | 前提与状态迁移 | 失败判定 |
|---|---|---|
| PTZ | MOVE 速度各轴归一化，明确 STOP 或 timeoutMs 到期归零。GOTO 使用角度及倍率。SAVE_PRESET 记当前位置，CALL_PRESET 恢复，CRUISE 逐点停留，SCAN 在左右界间往返。 | 越界、预置位缺失或无能力拒绝，姿态不变。两协议访问同一写入队列，视频不做物理裁切。 |
| 报警 | 手动 TRIGGER 产生 alarmId，CLEAR 带原 id。规则允许手动、指定时刻、周期、随机或场景事件，按 clearAfterSeconds 可自动恢复。 | `Alarm.state` 记录触发和解除。`deliveries` 按目标区分 SENT、CONFIRMED、UNCONFIRMED 等，`Notification.seq` 用于续读。无独立应答依据时不能填确认。有效租约、类型和共享范围均匹配才通知。退订后不再产生新通知。 |
| 位置 | WGS84 十进制度，经度在前。固定或手动恰好一点，随机需一个中心、正半径和正速度，路线至少两点和正速度。`status.trajectory` 返回当前进度，pointIndex 从 0 起。ONCE 到末点结束、LOOP 回首点、PING_PONG 反向，停留按点设置。 | 越界或轨迹文件错误不覆盖原值。地图不可用仍能导入坐标。校时不改变轨迹计时。 |
| 故障 | 设备可断电、断网、模拟存储异常。协议可断网，绑定可暂停心跳或拒绝鉴权。通道/会话可断流。支持 MANUAL、AT、RANDOM、TIMELINE，durationSeconds 缺省持续至恢复。 | 非法范围或外部目标拒绝。随机间隔 min≤max，时间线按相对规则启动毫秒升序且无重复。并存故障逐项撤销，恢复一项不解除其他故障。 |

SESSION 断流只允许本次注入，持久规则不能引用运行时会话（`applyTemplate` 使用 `DS2PersistentFaultScope` 同样禁止 `SESSION`）。持久规则只保存条件和参数。触发后记录 `faultId`、受影响对象、剩余时间、恢复结果。关闭视图不自动清除故障。服务重启清空临时故障和旧游标，已过期的定时点不追发。故障只能改变受控模拟对象，禁止主机网络变更和自定义报文。

## 场景、模板与文件格式

- 场景内置 EMPTY、DEMO、GB28181、ONVIF、DUAL、NVR、CASCADE、MOBILE、ALARM、FAULT、LOAD。立即体验走 demo，创建隔离标识和本地测试端，不访问真实登录态。重置仅清理该体验，另存使用 copyScene 创建长期副本。
- 场景主动 START 按依赖先准备测试端，再启动所选场景日常设备，最后启动依赖 IPC 的通道。停止先关闭新增任务入口，再清理该场景活动资源并记录残留。自启动和主动启动分离。服务重启只恢复配置，显式 autoStart 的场景或对象才启动。设置中的 autoStartSceneIds 与 scene.autoStart 是同一选择集合的两个视图，变更时同步校验关联版本。
- 复制与导入都先建源到目标的对象表，再重写分组、上级、授权、NVR 引用、下级共享与规则。新内部 ID 与原副本隔离。`copyScene` 与 `importScene` 均支持 `identity=REALLOCATE`（默认，重新分配对外身份和端口）或 `PRESERVE`（保留协议身份与端口，可带冲突警告保存停止副本）。启动重检实际占用。新副本默认停止，清除自启动，不拷贝注册、媒体、订阅、旧报告、临时故障、任务和登录态。
- 设备、轨迹和故障模板全局复用。应用按版本深拷贝。设备模板只填独立的 `TemplateDefaults`，通道槽位仅支持内置来源，禁止凭据、固有身份、分组和场景绑定。轨迹替换轨迹，故障模板需明确 `faultScope`（`DS2PersistentFaultScope`，禁止 `SESSION`，且须与故障类型兼容；对设备或轨迹模板传入 `faultScope` 时拒绝），追加规则不自动注入。更新、删除模板不改现有设备。保存规则时同样冻结所引用模板的有效参数。缺失引用在计划中逐条返回，禁止部分写入。
- 只接受本机选择的 UTF-8 JSON、带表头的 UTF-8 CSV 或无宏 XLSX。`stageFile` 与 `file` 下载均使用标准 Base64 和原始字节的 SHA-256，解码后单文件上限 16 MiB（JSON 包装上限 24 MiB）。`stageFile` 按 purpose 区分并拒绝空内容。禁用公式执行、宏、外链、档案路径和任意宿主机路径，拒绝重复列与重复 rowId。输入文件 15 分钟后清理，输出按 expiresAt，下载前核对摘要。超过单文件上限按时间或选中项拆分输出，不静默截断。`GET /snapshot` 仅返回瞬态 `fileId`，不在磁盘留存持久文件。
- 导入报告与另存场景总是生成新内部 ID。报告路由为实例级 `/sim/v2/reports/{reportId}`，场景删除后仍可检索、查看、收藏、对比、导出和删除；`retest` 须校验原场景与目标仍存在，否则返回 `422 MISSING_REFERENCE`。设备清单、脱敏记录、报告可以导出。无场景导出、文件分享或单独场景备份接口。系统备份只在实例内留存，覆盖恢复由预览计划绑定当前实例版本并检查摘要、文件版本和对象影响，先冻结新写入，再替换完整目录，失败切回原目录。旧会话不能复活。风险范围包括当前存在而备份中没有的对象。

| 用途 | 入口和格式 | 内容 |
|---|---|---|
| SCENE | importScene，JSON | `DS2SceneDocument`，formatVersion 为字符串 2。文件内 ID 仅供引用映射。外部目标只解析已授权别名，缺凭据标缺项，补齐前禁止启动。 |
| TRACK | importTrack，JSON 或 CSV | `DS2Track`，或 `longitude,latitude,altitudeM,dwellSeconds` 四列。CSV 依行顺序形成 ROUTE，默认 1 m/s、ONCE，海拔可空，停留缺省零。 |
| INVENTORY | batch IMPORT，CSV 或 XLSX 首表 | 对应 `DS2InventoryRow`。`rowId,name,templateId,groupId,startNow,overrides`，后三列可空。overrides 是单个 JSON 对象，引用同行集中 IPC 的 ipcId 用 rowId。所有编号按文本解析。缺省不自动开机。 |
| REPORT | importReport / exportReport | `DS2ReportDocument`，formatVersion 为字符串 2。导入只认 JSON，同一版本保留原始目标、证据和时间。导入时只使用已脱敏的本地快照，不凭历史 ID 自动解析或调用现有对象。HTML、PDF、XLSX 仅供离线查看。 |
| 调试记录与清单 | exportHistory / exportInventory | `DS2Extract` JSON 或 INVENTORY 同列的 CSV、XLSX。清单只保留可移植设备参数，不带外部授权、登录态或完整环境。 |

## 压测、兼容性与报告

### 身份与执行边界

`batch` 的 GENERATE 接受内联 generation 或一对 recipeId、recipeRevision，规则类型须为 GENERATION。`startPressure` 接受内联 pressure 或同样一对标识和版本，规则类型须为 PRESSURE。两种输入互斥。核对规则所属场景、冻结的模板快照和当前版本，类型错误或引用缺失不得以最新模板替代。两种动作分别预览。

临时生成按模板、数量、增量、前缀和 seed 确定设备序列。包含国标设备时必须给出 `generation.rule.startGbId`。ONVIF 单协议无需国标起始号。新建压测页面默认选择 TEMPORARY / FIXED，发请求时显式传 source。已有设备只接受当前场景的非空 deviceIds 或 groupIds，展开后按设备去重，拒绝重新生成身份。

1. 按 populations 顺序扁平化编号，ordinal 从 1 开始。国标起始值按十进制文本做 `start + (ordinal - 1) × increment`，结果保持 20 位且满足设备类型约束。通道按模板的通道段及顺序分配。`generation.links` 中的 nvrOrdinal 和 ipcOrdinal 以同一批次扁平序号寻址，必须分别是 NVR 和 IPC，channelId 是该 NVR 的槽位。同一槽位不可配置两条来源，不允许跨任务或跨场景引用。溢出、批内重复、使用中别名或端口冲突均定位到具体行。禁止自动顶替。
2. FIXED 将首轮完整身份分配表及分配规则版本绑定到 seed 和配置快照。相同规则和序号复用国标设备/通道编码、序列号、MAC、UUID。FRESH 每个新计划基于指定起始值和分配代生成一段新身份，展示实际起止值并提示外部档案可能增加。若该段有占用则阻止执行，不得借新身份策略跳过冲突。同轮重试复用计划内身份。预览不向上级注册、不占业务端口，提交时原子复查。如需重新分配必须重新预览。
3. 预览可通过 allocations 分页查看。已保存规则仅保留重建固定身份所需的映射和参数，任务明细按留存策略供查阅。不持久化临时运行设备，清理后报告保留脱敏结论。改变身份策略前提示可比性与平台档案由平台决定。
4. 设备与负载分开计数。点播、停播须能解析到本轮获授权的通道和会话。不能以 STOP 终止测试前已存在的会话。协议版本及能力按真实双方核对。仅单实例运行，不提供通用排程、断言引擎、回归执行或跨系统编排。

| pressure.role | 目标与控制方 | 允许的 load |
|---|---|---|
| GB_DEVICE | 本轮所选设备，peerId 是注册目标上级 | ACTIVE 可 REGISTER、HEARTBEAT、POSITION、ALARM、RECONNECT。外部上级发起的访问用 PASSIVE。 |
| GB_LOWER | lowerId 指本地模拟下级，peerId 指该下级连接的上级。按共享范围关联本轮设备 | 与 GB_DEVICE 同方向。先校验绑定、目录和授权。 |
| GB_UPPER | peerId 是本地测试上级，目标为本轮已授权的设备 | ACTIVE 的 QUERY、LIVE 或 STOP。不可替外部平台发起操作。 |
| ONVIF_CLIENT | peerId 是本地测试客户端，按 Profile 核对本轮设备 | ACTIVE 的 ACCESS、QUERY、LIVE 或 STOP，不能注册。 |
| ONVIF_DEVICE | peerId 指外部客户端，本端只记录对本轮设备的实际访问 | 仅 PASSIVE，指定 durationSeconds，禁止 action、速率和并发目标。 |

### 任务与清理

| 阶段 | 约束 |
|---|---|
| QUEUED | 冻结实际名单、模板版本、原设备电源、协议、手动注销状态和已有会话，记录本轮拥有的增量资源。 |
| RUNNING | ratePerSecond 限每秒起始数，concurrency 限在途数。持续时间从开始发起算，按单调时钟截至。资源预警独立标注。 |
| STOPPING | 受理 CANCEL 或 EMERGENCY 即停止新增。普通取消等待有界在途结果，紧急停止立即撤销可中止的在途项，不能把未执行记作通过。 |
| CLEANING | 仅结束本轮新增订阅与媒体。临时设备尽力注销后释放，已有设备只撤销本轮变更。若发现其他入口已改变同一状态，报告冲突，不强制覆盖。 |
| 终态 | SUCCEEDED、FAILED、PARTIAL、CANCELLED、UNCONFIRMED。保留 local、remote、restored 三列和 remaining 的原值、现值、原因。远端未确认不阻塞本地释放，也不允许删除平台档案。 |

批次逐行绑定 `taskId + itemId`，导入另保留 row、rowId。`taskItems` 可带 cleanupPending 筛选，恢复失败返回受影响对象、before、after 和失败原因。按 `cleanup.remaining[].itemId` 选中未清理的项。预览阶段结构性错误整批阻止。运行期部分失败保留成功行，FAILED_ITEMS 只接受原批次失败键，CLEANUP 只接受未恢复项。两者建立关联操作和新结果。兼容性 retest 只创建所选失败专项，绝不把整个压测作为自动重试。已成功对象和旧报告保持不变。

### 统计定义

- `planned = executed + skipped + notStarted`，`executed = passed + failed + unconfirmed + inProgress`。终态 inProgress 为零。按计划中的目标、通道、动作和序号计一项。批次取消前尚未调度的为 notStarted，前提不满足而有明确跳过证据的为 skipped。重传不新增计划项。
- 成功率 `successRate` 按已确认结果的执行项计算，即 `passed / (passed + failed)`。当 `passed + failed == 0`（如全在途或全为 `unconfirmed`）时省略 `successRate`，严禁将未确认项折算为 `0`。响应分位按已收到匹配终响应的样本排序，取向上取整的第 p×N 项。超时单计失败，缺测单计未确认。信令、首包与首帧分开统计，累计数按任务起点，CPU、带宽、并发和端口取 sampleAt 当前窗口。缺观测的阶段以 findings 和 stages 为准。
- `requestedConcurrency` 是主动请求目标，`requestConcurrency` 是实际在途请求，`concurrency` 是当前媒体并发。`receiverObservation` 为 OBSERVED 时以 receiverSamples 为可见样本数，PARTIAL 只统计可见子集并标明缺口，UNAVAILABLE 或 NOT_APPLICABLE 时省略 firstPackets、firstFrames。不能用发送成功、缺失值或未开始的任务补零。
- 报告优先比较协议、版本、角色、目标、通道、身份策略、网络与媒体条件。目标与专项可匹配才比较新增失败、已恢复和趋势，其他项放 incomparable。通过必须有该专项全部必需的观测证据。平台纳管、真实播放质量和性能极限不从本地结果推断。
- 手动报告显式保存。兼容性、压测结束自动留本地报告，默认保留 30 天。按容量先清理已过期未收藏记录，再按时间清理最旧的未收藏记录。收藏免自动清理，空间仍不足则告警并返回 PERSIST_FAILED，不能宣称已保存。
- 报告不含媒体原文。完整时序按需要单独保留。运行日志、报文、异常、计划差异、导出、报告和 CLI 不记录凭据、令牌、认证头、带密地址、可复用的登录态或输入文件正文。详情按允许字段投影，无法安全解析的内容只给类型、长度和关联号。


## rc.4 测试端与实验室

- [迁移规则](migration-rc4.md)列出写入、回读与旧版限制。两个本地设备角色仍由 DEVICE 表达，其他八种形态使用 PEER。动态身份可用于观察，收到有效注册后由对应上级提供临时引用，直到明确保存才进入持久列表。
- 共享来源须在同一场景解析到有效源设备和源通道。上级绑定按 peerId 保持稳定，调整数组顺序不换标识。授权编码依次使用 grant.gbId、sharedSources[].gbId、稳定分配的编码。每个上级独立校验唯一性和当前授权，撤权清理仅对应绑定及通道。
- 策略、凭据、授权、传输和地址的跨字段约束在预览及生效时都要重新核实。读取的配置状态不可直接当作写入体回传。按角色投影到 PeerUpdate，保留或清除口令不能用掩码表示。
