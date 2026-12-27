# Device Simulator 首期业务契约

**控制面 2.0.0-rc.4 · 待评审**　对应 [PRD v1.0](../../product/device-simulator-prd.md) 的 [4f0b78b4e90a1f06f36c7878b222872d7bf8890e](https://github.com/lunasaw/device-simulator/blob/4f0b78b4e90a1f06f36c7878b222872d7bf8890e/docs/product/device-simulator-prd.md)。独立开发前，模拟器服务端、Vben、CLI 和 QA 要核对同一组文件与摘要。本文定义目标行为，未发布服务、SDK 或性能结论。

| 要做什么 | 交付物 |
|---|---|
| 接入 API 或生成客户端 | [OpenAPI 3.0.3](openapi.json) · [三端操作表](operations.md) · [CLI 与 Agent 操作手册](agent/SKILL.md) |
| 配置设备、导入与恢复、判定任务结果 | [对象、约束与数据文件](domain.md) |
| 判断协议角色、能力边界与证据 | [国标、ONVIF 和媒体](protocols.md) · [原生消息示例](wire/) |
| 联调分支和固定响应 | [Apifox 交接](review.md) · [接口与 Mock ID](review-index.json) · [JSON Mock](mock.json) · [回读样例链](flows.md) |
| 核对需求和验收范围 | [对照 PRD 的审核与修订说明](audit.md) · [36 项功能、18 项页面、87 个 AC 和补充边界](traceability.md) · [结构校验](verify.py) |

## 模拟端与配对变更

按[审核修订稿](../../superpowers/specs/2026-12-26-peer-role-and-lab-pairing-design.md)评审。保留 138 个方法及路径，新增五个模型，更新凭据、租约、会话与证据。具体见[迁移和回滚](migration-rc4.md)、[原生协议向量](rc4-wire/README.md)和[旧版完整归档](../product-v1-rc.3/README.md)。静态 Mock 可选择九种配对，不能替代执行、权限或释放检查。

## 一次点播怎样判定

1. 调用 `instance` 核对进程代次。用 `resolve` 按归属选择对象并用 `capabilities` 核对本地上级能否邀请此通道。
2. 用 `openLab` 打开观察组合。若已有本地媒体预览，不把该预览计入协议会话。
3. 调用 `POST /sim/v2/scenes/S1/labs/L1/sessions`，提交 `{"media":{"type":"LIVE","stream":"MAIN"},"observationMs":3000,"transport":"UDP"}`。这里 3000 ms 仅用于复现超时样例。
4. 收到 202 后按 `operationId` 查 `operation`。如果响应丢失，按 `GET /sim/v2/requests/{requestId}` 找回原操作。取得该次 `sessionId`，即使失败也先核对是否已有资源。
5. 查 `session` 的 `SIGNAL → SEND → FIRST_PACKET → DECODE → PRESENT`。设备发流后，上级可观测且窗口内零包，首包为 `TIMEOUT`。上级不可观测则为 `UNCONFIRMED`，省略接收计数。播放器未提供呈现证据时不得补写呈现成功。
6. 用 `stopSession` 结束指定会话，再查 `state=RELEASED` 和 `cleanup`。分开保留原始测试结论和清理结论。

## 本版边界与迁移

| 对象 | 旧约定 | 本版约定和兼容处理 |
|---|---|---|
| 管理 HTTP | [现行候选 /sim/v1](../../platform/management-api.md) 和独立 /api、/manual/api、/api/native | 新路径 `/sim/v2`，HTTP 操作名与 CLI 动作名相同。保留旧路由、头、返回、JPEG 格式和单机/批量语义，禁止将两个旧 status 混作同一对象。 |
| 启动和脚本 | [已有 CLI](../../platform/cli.md) 的 check、run、--instance、--json、退出码 | 启动与旧命令不变。新增 `v2` 命名空间和显式异步退出 7，旧脚本无须切换。 |
| 协议与平台 | [能力唯一源](../../capabilities/capabilities.yaml)、[归档](../../acceptance/full-204.md) | 不改现有制品、历史 JSON 或已验证清单。新角色和组合须单列证据。Voglander 独立登录、选记录和执行平台业务，模拟器无平台代理、自动标记、合并或删档接口。 |
| 业务数据 | 本地持久化配置和内存运行态 | 新版采用独立版本目录，先离线导入并校验，再显式切换客户端。回退时停止新代、核对释放、选原版本配置及旧入口，禁用新写入。旧进程禁止解释新版文件。 |

新增路径、字段、枚举、时限、分页、默认参数和文件版本是本次评审选择。PRD 确认的业务范围与非目标保持不变。结构以 OpenAPI 为准，跨字段规则和失败效果以本文及专项契约为准。若两者不一致，先修订并重新冻结再签收。新增可选响应字段允许旧客户端忽略。破坏类型、语义、范围与错误判定的改动需升主版本。

## 本地实例与请求

- 默认只绑定回环。启动器从受保护的实例描述获取控制地址与本机凭据。沿用 `X-DS-Token`，Web 通过同源本地引导取得，只驻留内存。校验 Host、浏览器 Origin、回环地址和实例归属。没有产品账号、角色或场景成员。管理权限不替代 SIP、SOAP 和外部平台鉴权。示例端口 19090 不固定。
- 每个操作都要求实例凭据。首次 `GET /sim/v2/instance` 无代次头，其余请求附 `X-DS-Run: <runId>`。不匹配时拒绝（`DS2Error.runId` 始终返回当前响应进程的实际 `runId`），不切换到其他进程。服务重启后先重新选择实例，再查此前的持久对象。
- HTTP JSON 使用 UTF-8。拒绝重复键、未知字段、无效枚举、空白名称（仅空白字符）、显式 null 和把字符串当数字。未提供的可选字段按 Schema 缺省或 [对象约束](domain.md) 处理。读回缺测字段省略并返回阶段或原因。未配置列表用 `[]`，不分页的已知计数零用 `0`。
- 标识均为区分大小写的字符串。20 位国标编号保留前导零。名称可重复。URL 中对象必须属于指定父对象，场景内关系不得越界；报告（`/sim/v2/reports/{reportId}`）为实例级只读快照，不依赖原场景仍存在。写入不接受名称或含糊集合，不回退到首条记录。删除后同名重建使用新标识。`instanceId` 标记持久实例，`runId` 标记进程，`generation` 标记设备或绑定启动代。
- 时间用 UTC RFC 3339 的 Z 表示。时间窗为左闭右开，开始严格早于结束。耗时按单调时钟算，单位和容量使用字段后缀。设备校时不影响日志、排序、租约与截止。JSON 控制请求默认上限 1 MiB，`stageFile` 与 `file` 下载上限均为解码后 16 MiB / JSON 24 MiB，文件规则见专项。
- 列表使用 `limit` 默认 50、范围 1 至 200，`cursor` 是服务器返回的短期不透明标识。无游标取第一页。筛选取交集，名称按包含搜索、ID 精确匹配。总数是本轮快照满足条件的条数。默认按稳定标识升序，带时间序列按时间、标识升序。固定过滤条件和 `asOf` 续读，末页省略 `nextCursor`。游标过期 410，变更范围 400。`logs` 与 `notifications` 中 `after` 与 `cursor` 互斥，同时传入返回 `400 INVALID_INPUT`；带 `after` 时 `total` 统计满足当前过滤（含 `after`）的条数。查询失败不得转换为空列表。

## 受理、执行与恢复

| 操作类型 | 前提与请求 | 观察点 |
|---|---|---|
| 查询 | GET 或只读 POST `extract` | 200 只说明读取成功。无动作副作用。失效对象 404，已知过期历史 410 或范围结果。`GET /snapshot` 仅返回瞬态 `fileId`，不落盘。 |
| 预览 P | 同一路径、方法、正文，`X-DS-Mode: PREVIEW`，适用时附版本 | 200 `DS2Plan`，返回 planId、有效期、目标、关联版本、受影响对象与会话、变更、冲突归属、重启及确认要求。只有 executable=true 可执行。预览不占端口、不改配置、不发信令。 |
| 修改 V | `If-Match: "7"` 使用已保存目标的 revision。多对象批次及 `restore` 在预览中绑定每个成员或当前实例版本 | 同目标先保存者胜出。冲突 412，返回当前版本和相对旧版本的脱敏字段差异。保留草稿，重读合并后换新键。`applyDevice`/`applyPeer`/`applySettings` 的 `If-Match` 与正文 `revision` 必须一致，否则 400 `INVALID_INPUT`。独立对象可同时写。 |
| 明确执行 | 所有写入含 `Idempotency-Key`。有 P 的动作必须带 `X-DS-Mode: EXECUTE` 和 `X-DS-Plan`，且请求内容与预览一致 | 仅 `createDevice` 选内置模板且不覆盖手动网络、唯一身份或外部目标时可省 planId，仍须传 EXECUTE。提交时重新核对真实占用、权限与代次。 |
| 破坏性 C | Web 二次确认，CLI/API 显式传 `X-DS-Confirm: YES` 和对应动作正文。批次 DELETE 同样适用 | 删除、重置、覆盖恢复以及远程设备控制绑定完整范围。确认仅对当前计划有效，取消不提交，新增会话、关联、版本或内容变化返回 409 STALE_PLAN。 |
| 已受理 | 202 `DS2Receipt`，首次 state=ACCEPTED，重复可返回后续状态 | 按 `operationId` 查状态。通过 `results[].target` 和具名 taskId、labId、sessionId、previewId、captureId、alarmId、faultId、subscriptionId、reportId、fileId、deviceId 等找到本轮资源。其他创建类动作的主资源放 results[0].target，其余为附属资源。 |
| 已结束 | `SUCCEEDED / FAILED / PARTIAL / CANCELLED / UNCONFIRMED` | 同时看 `effect`、各目标结果、最后证据与清理项。终态保留原事实，后续补证与恢复产生新关联记录，禁止改写原报告。 |

### 幂等与并发顺序

1. 先校验本机访问与实例。查键的作用域为持久实例加 `Idempotency-Key`，不按客户端划分。PREVIEW 也传键，但不消耗执行键；若复用已被 `EXECUTE` 占用的键发起 PREVIEW，返回 `409 IDEMPOTENCY_CONFLICT`。输入相等按方法、归一化路径及查询、JSON 内容、If-Match、planId 和执行意图判定，忽略空白和对象键顺序，保留数组顺序。访问认证头和跟踪头不参与。请求正文中的口令替换与清除参与预览及执行的输入比对，账本不得保存口令原文。
2. 命中同键同内容时，先返回原 operationId 和当前进度，再由调用者回读。此时不要求旧计划仍未过期。异参 409 IDEMPOTENCY_CONFLICT。并发重复只能一个进入受理。查不到原键且原实例仍在时，可同键同内容重发，禁止换键盲重试。
3. 新键先检查版本、计划、引用、所有权、能力、目标授权和资源，按稳定对象次序原子登记操作与资源意向后才发 202。首次请求在发 202 前被 4xx 拒绝（`409 IDEMPOTENCY_CONFLICT` 除外）时无业务变更且**不占用**该 `Idempotency-Key`。明确发起另一轮必须换键。计划绑定当前 runId，示例有效 5 分钟，以 expiresAt 为准。多次预览只影响计划缓存。
4. 运行中操作不可因 TTL 被清除。受理索引和脱敏终态摘要按 `requestRetentionSeconds` 保留，建议终态后至少 24 小时。最小本地去重账本不保存原始请求、凭据、信令或活动连接。进程异常退出将未决登记标为 INTERRUPTED / UNCONFIRMED，不自动重发或复活会话。重连后按原键核对。过期且无法确认时需重新检查对象，严禁将 404 当作执行失败证明。
5. 配置保存先校验，再用临时文件和原子替换提交完整版本。写失败不提升版本。NOW 只重配影响清单。LATER 只提升 saved 版本，active 保持旧值。APPLY/DISCARD 必须指定同一个当前 revision（`If-Match` 与正文一致）。应用失败回退最近有效配置并以新 revision 记录回退，旧请求无法趁值相同覆盖新配置。回退也失败时标明 PARTIAL 或 UNKNOWN，列明残留，不得报原值仍有效。
6. 操作状态由 ACCEPTED 进入 RUNNING 后结束，也允许受理后在启动前取消或失败。`effect` 的 NONE、SAVED、PENDING、APPLIED、ROLLED_BACK、PARTIAL、UNKNOWN 分别表示未改变、仅保存、待应用、运行生效、已回退、部分生效和效果不明。协议受理、设备效果和对端观测分别写入阶段。执行后失败保留成功部分和精确的重试入口。

### 错误与退出

错误体 `DS2Error` 中 `runId` 始终为当前响应进程的实际运行代；写入请求报错时 `requestId` 回显请求头 `Idempotency-Key`，只读请求（GET / `extract`）无 `Idempotency-Key` 时由服务端生成单次错误追踪号（不计入幂等账本）。

| HTTP | 代表性业务码 | 生效及继续方式 |
|---|---|---|
| 400 / 405 / 413 / 415 | INVALID_INPUT、INVALID_METHOD、TOO_LARGE、UNSUPPORTED_MEDIA | 请求未受理。按 field 的 JSON Pointer 或行号修正，保持其他输入。 |
| 403 / 404 | ORIGIN_DENIED、INSTANCE_MISMATCH、TARGET_DENIED、NOT_SHARED、NOT_FOUND | 无变更。核对实例、归属、viewId、部署允许范围和共享关系。 |
| 409 | BUSY、AMBIGUOUS、IDEMPOTENCY_CONFLICT、STALE_PLAN、RESOURCE_CONFLICT | 当前请求未执行。回读原操作、重新选择 ID、核对占用或重新预览。禁止自动抢占。 |
| 410 / 412 / 428 | EXPIRED、STALE_REVISION、PLAN_REQUIRED | 无变更。更新游标、配置、版本、计划或执行确认。 |
| 422 / 429 | ROLE_MISMATCH、UNSUPPORTED、MISSING_REFERENCE、PRECONDITION、LIMIT_REACHED | 无变更。检查可用动作、缺项和实际限额。资源紧张仍应保留停止与恢复通道。 |
| 500 / 503 | INTERNAL、PERSIST_FAILED、UNREACHABLE | 按 `effect` 和原请求回读。只有明确未生效或确认回滚后才能修正重试。 |
| 200 的操作查询 | AUTH_FAILED、PEER_REJECTED、TIMEOUT、OBSERVATION_MISSING、APPLY_FAILED、RELEASE_PENDING、RESTORE_FAILED、INTERRUPTED | 查到的动作可能失败。保留失败阶段、实际证据、可重试性和下一检查项。SOAP Fault、SIP 状态与控制面 HTTP 分开。 |

### 退出码

CLI 使用本地实例文件，标准输出一份 JSON，诊断仅写标准错误。默认等待写操作终态，`--async` 只查受理，不重发。读操作按读取结果退出，等待命令按被等待的目标退出。发生多个失败时保留首个业务退出码并独立报告清理结果。

| 码 | 判据 |
|---|---|
| 0 | 查询或预览返回有效结果，或所需动作与观测已完成。不可执行计划退出 4。 |
| 2 | 参数、配置、目标筛选、角色或所需能力不合法或不支持。 |
| 3 | 实例不可达、过期或不匹配，无法取得有效快照。 |
| 4 | 拒绝、版本/计划冲突、业务失败、部分失败或取消。 |
| 5 | 等待截止、阶段超时或结果未确认。保留最后观察和原键，不隐式取消。 |
| 6 | 专门的停止或恢复操作有本地残留、对端未确认或恢复失败。 |
| 7 | 新版异步调用处于 ACCEPTED/RUNNING。返回原键与 operationId。 |

## 复核

在本目录运行下列命令。生成器只从评审源生成本地候选，默认只读比对。`--write` 仅在修订评审源时显式使用，不改 Apifox 导出、旧版快照和主分支。Apifox 评审变更后需另取同版脱敏导出、锁摘要、比对差异并由各方确认。

```sh
python3 build.py
python3 verify.py --oas
python3 check_compat.py --self-test
python3 -B -m unittest test_review_guards
(cd rc4-wire && python3 -B -m unittest discover -v && sha256sum -c SHA256SUMS)
python3 check_apifox.py
sha256sum -c SHA256SUMS
```

校验依赖 Python 3.11+、jsonschema 4 与 openapi-spec-validator 0.7.2。`verify.py` 校验结构、实例、错误体、选择值、反例与样例之间的关联；`check_apifox.py` 核对 [review-index.json](review-index.json) 中锁定的 `2.0.0-rc.4` 接口、Mock 与导出摘要。没有运行产品处理器、设备、媒体、压测、平台联调或独立 QA。实跑记录与未覆盖项见[交接页](review.md)。
