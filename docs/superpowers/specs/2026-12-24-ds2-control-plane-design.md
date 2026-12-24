# Device Simulator `/sim/v2` 控制面与 `v2` CLI 架构设计

**状态**：阶段 3 方案设计（待审阅）  
**契约基线**：`DS2 2.0.0-rc.3`（`master` 提交 `314d520dd455c96b1482107560ab660c6372764f`；Apifox 项目 `6629203` 模块 `9078889` 已合并至 `main`，138 个操作 / 226 个模型 / 14 个通用错误响应 / 374 条静态 Mock / 32 份协议原生样例）  
**产品基线**：[PRD v1.0](../../product/device-simulator-prd.md)（锁定提交 `4f0b78b4e90a1f06f36c7878b222872d7bf8890e`）  
**锁定依赖**：Java 17 · JDK `HttpServer` · Jackson `2.19.1` · `Sip-Proxy 1.8.12` · `Onvif-Proxy 0.1.4`

---

## 1. 目标、非目标与兼容边界

### 1.1 设计目标

在现有单进程 Java 17 Maven 工程 `lunasaw/device-simulator` 内，增量构建 `/sim/v2` HTTP 控制面与 `sim v2` CLI，完整承载 `2.0.0-rc.3` 契约定义的 138 个操作、36 项功能决策、87 个验收场景（AC-01..AC-87）与 9 项补充边界（EXT-01..EXT-09）：

1. **三端同源**：独立 Vben 前端、`sim v2` CLI 与自动化调用方共享同一实例的 `/sim/v2` 控制面、同一组对象 ID、版本修订号、操作账本、时间线与报告快照。
2. **契约严格对齐**：严格执行 `2.0.0-rc.3` OpenAPI 3.0.3 与 [`domain.md`](../../contracts/product-v1/domain.md)、[`protocols.md`](../../contracts/product-v1/protocols.md)、[`flows.md`](../../contracts/product-v1/flows.md) 的全部跨字段语义、错误码、幂等、预览、二次确认、并发版本保护与证据诚实原则。
3. **单进程零外部中间件**：配置与快照原子落盘到本地独立目录（`stateDir/v2/`），运行态驻留内存；不引入数据库、Redis 或 Spring Boot 容器。
4. **复用既有协议与媒体底座**：在 `core/`、`gb/`、`onvif/`、`media/`、`peer/` 上以清晰适配层演进，不复制 SIP/GB28181/ONVIF 协议栈，不在本阶段升级上游 SDK。

### 1.2 非目标与严守红线

- **不破坏存量入口**：既有 `/sim/v1/*`（`ControlServer`）、`/api/*`（`ConsoleServer`）、`/manual/api/*`、`SingleGbWeb`、`NativeRuns`、`SimulatorCli` 旧命令、默认 `pom.xml` 主类与 `scripts/mock-contracts.sh` 204 项 Mock 契约全部原样保留，禁止将旧 `/sim/v1/status` 与 `/sim/v2` 对象混用。
- **不越过产品边界**：无产品账号/角色/场景成员体系；不承载外部平台登录态、令牌或代理业务动作；不做通用回归用例编排器（编排归 Apifox）；不接受任意宿主机路径或越权目标地址；不伪造未观测的接收包、首帧、播放器呈现或远端清理确认。
- **不把未实现能力写成已支持**：对 `Sip-Proxy 1.8.12` / `Onvif-Proxy 0.1.4` 尚无验证或未提供接口的组合，在 `GET /sim/v2/capabilities` 与兼容性任务中诚实标注 `CONDITIONAL` / `UNVERIFIED` / `UNSUPPORTED`，不静默降级或补零。

---

## 2. 总体架构与包模块划分

### 2.1 进程与分层拓扑

保留 `SimulatorCli.run` 作为统一常驻控制入口：同一个 JDK `HttpServer` 实例（默认绑定 `127.0.0.1`）根据路径前缀分发至 `/sim/v1/*`（现有 `ControlServer` 处理逻辑）与 `/sim/v2/*`（新 `V2Router`），共享同一进程 `runId`、`X-DS-Token` 与 `owner.lock`，但**持久目录完全隔离**（`stateDir/devices.json` 归 v1，`stateDir/v2/` 归 v2，旧进程禁止解释新版目录）。

```mermaid
flowchart TD
    WEB["独立 Vben Web（同源引导取 Token）"] --> HTTP["ControlServer · JDK HttpServer (127.0.0.1)"]
    CLI["sim v2 CLI / Agent Skill"] --> HTTP
    API["外部自动化 / Apifox 调用方"] --> HTTP

    HTTP -->|"/sim/v1/*"| V1["既有 v1 DeviceManager（保持原样）"]
    HTTP -->|"/sim/v2/*"| SEC["v2.http: 安全守卫 + 严格 JSON + 错误映射"]
    SEC --> TX["v2.engine: 幂等账本 · 预览计划缓存 · 乐观锁"]
    TX --> ROUTER["v2.http: 138 操作声明式路由分发"]

    ROUTER --> SCENE["v2.domain: Scene / Group / Template / Settings"]
    ROUTER --> DEV["v2.domain: Device / Channel / Physical / Fault"]
    ROUTER --> PEER["v2.domain: Peer / Relation / Discovery"]
    ROUTER --> LAB["v2.lab: Lab / Query / Session / Preview / Capture / Timeline"]
    ROUTER --> TEST["v2.task: Batch / Recipe / Pressure / Compatibility / Report"]
    ROUTER --> RT["v2.runtime: ResourceRegistry / PortLedger / Logs / Backup"]

    SCENE --> STORE["v2.store: 原子文件存储 (stateDir/v2/)"]
    TEST --> STORE
    RT --> STORE

    DEV --> ADAPT["v2.adapter: 协议与媒体桥接层"]
    PEER --> ADAPT
    LAB --> ADAPT
    TEST --> ADAPT

    ADAPT --> GB["gb.* + Sip-Proxy 1.8.12"]
    ADAPT --> ONVIF["onvif.* + Onvif-Proxy 0.1.4"]
    ADAPT --> MEDIA["media.* (DeviceMedia / RtspServer / fMP4 & WAV Preview)"]
    ADAPT --> LABPEER["peer.* (内嵌本地 GB 上级/下级与 ONVIF 客户端引擎)"]
```

### 2.2 Java 包结构规划

所有新增控制面代码统一置于 `io.github.lunasaw.devicesimulator.v2.*`，与既有代码清晰解耦，避免破坏既有包可见性与单测：

| 包路径 | 核心职责 | 关键类型（建议名） |
|---|---|---|
| `v2.http` | HTTP 路由、严格 JSON 编解码、安全校验、流式二进制下载、统一 `DS2Error` 映射 | `V2HttpHandler`, `V2Router`, `StrictJson`, `SecurityGuard`, `ErrorMapper`, `CursorCodec` |
| `v2.engine` | 幂等去重账本、异步 `DS2Operation` 调度、预览 `DS2Plan` 缓存与签名校验、乐观锁 `If-Match`、保存/应用回滚 | `OperationEngine`, `IdempotencyLedger`, `PlanEngine`, `RevisionGuard`, `ApplyTransaction` |
| `v2.store` | `stateDir/v2/` 原子落盘、文件暂存/导出（16 MiB/24 MiB 限制与 TTL）、CSV/无宏 XLSX/PDF 编解码、实例级备份与原子覆盖恢复 | `V2FileStore`, `AtomicJsonFile`, `StagedFileStore`, `TabularCodec`, `BackupManager` |
| `v2.runtime` | `instanceId`/`runId` 身份、系统设置（`saved`/`active`）、网络端口与监听登记簿、身份分配器、凭据别名与白名单端点解析、系统日志环形队列 | `InstanceRuntime`, `SettingsService`, `ResourceRegistry`, `IdentityAllocator`, `DeploymentPolicy`, `LogRingBuffer` |
| `v2.domain` | 场景、分组、三类全局模板、设备配置/生命周期/多上级绑定、NVR 混合通道、云台队列、报警与投递、轨迹、受控故障 | `SceneService`, `TemplateService`, `GroupService`, `DeviceService`, `ChannelService`, `PhysicalStateService`, `FaultService` |
| `v2.peer` | 本地 `GB_UPPER`/`GB_LOWER`/`ONVIF_CLIENT` 与外部引用生命周期、共享映射、WS-Discovery、配对关系图 | `PeerService`, `RelationService`, `LocalGbUpperRuntime`, `LocalGbLowerRuntime`, `LocalOnvifClientRuntime` |
| `v2.lab` | 多标签 `Lab`、外部视图粗粒度态同步、协议查询与分批结果、5 阶段媒体会话观测、独占视听预览租约（fMP4/WAV）、订阅与通知、单调时间线、录制与只读提取 | `LabService`, `SessionService`, `PreviewService`, `SubscriptionService`, `TimelineService`, `CaptureService`, `ExtractService` |
| `v2.task` | 批量 `GENERATE`/`IMPORT`/`EDIT`/`DELETE`、生成/压测规则（`FIXED`/`FRESH`）、单实例压测引擎、兼容性验证引擎、三列清理账本、实例级不可变报告/对比/复测 | `BatchService`, `RecipeService`, `PressureRunner`, `CompatibilityRunner`, `TaskService`, `ReportService` |
| `v2.adapter` | 面向 `gb/`、`onvif/`、`media/` 的可替换 SPI 接口，实现默认真实适配器与隔离 Mock 替身（支撑进程内契约测试） | `DeviceProtocolGateway`, `PeerProtocolGateway`, `MediaSessionGateway`, `PreviewStreamGateway`, `SystemMetricsProbe` |
| `v2.cli` | `sim v2 <operationId>` 与 `sim v2 wait` 客户端、选项解析、退出码 0/2/3/4/5/6/7、流式 `--output` 下载 | `V2Cli`, `V2CliCatalog`, `V2Waiter`, `V2HttpClient` |

---

## 3. 核心横切机制设计

### 3.1 安全边界与请求管道

每个 `/sim/v2/*` 请求按固定顺序通过拦截链，任何一步失败即刻返回对应 `DS2Error`（`runId` 始终为当前响应进程实际 `runId`；写请求 `requestId` 回显 `Idempotency-Key`，只读请求生成单次 `err-<uuid>` 且不入幂等账本）：

1. **网络与来源校验（403 `ORIGIN_DENIED`）**：仅接受回环来源地址；校验 `Host` 严格等于 `127.0.0.1:<port>`；校验 `Origin`（若存在必须为同源 `http://127.0.0.1:<port>`）及 `Sec-Fetch-Site`（拒绝 `cross-site`）。
2. **本机凭据校验（403 `INSTANCE_MISMATCH` / `ORIGIN_DENIED`）**：`X-DS-Token` 使用常量时间比较（`MessageDigest.isEqual`），支持实例文件 `token` 或 Web 同源引导 `pageToken`（仅限 `web=true` 且 `Sec-Fetch-Site: same-origin`）。响应头恒设 `Cache-Control: no-store`、`X-Content-Type-Options: nosniff`。
3. **进程代次校验（403 `INSTANCE_MISMATCH`）**：除 `GET /sim/v2/instance` 外，全部 137 个端点强制校验 `X-DS-Run` 等于当前进程 `runId`；不匹配拒绝且在 `DS2Error.runId` 返回当前实际 `runId`，绝不跨进程转发。
4. **方法与媒体类型校验（405 `INVALID_METHOD` / 415 `UNSUPPORTED_MEDIA` / 413 `TOO_LARGE`）**：非 GET 请求校验 `Content-Type: application/json`；默认请求体上限 `1 MiB`（`POST /sim/v2/files` 单独放宽至 `24 MiB` JSON 包装 / 解码后 `16 MiB` 原始字节）。
5. **严格 UTF-8 JSON 解析（400 `INVALID_INPUT`）**：自定义 Jackson 配置：
   - 启用 `DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY` 与 `StreamReadFeature.STRICT_DUPLICATE_DETECTION`，拒绝重复键；
   - 禁用数字/字符串隐式互转（`MapperFeature.ALLOW_COERCION_OF_SCALARS = false`），拒绝把字符串当数字或把数字当布尔；
   - 递归校验整个请求树：**拒绝任何显式 `null` 值**、未知字段（严格按 Schema 白名单）、无效枚举、仅空白字符的名称（`name.isBlank()`）与非法 20 位国标编码；
   - 错误定位使用 JSON Pointer（如 `/overrides/identity/gbId`）或 CSV/XLSX 行号写入 `DS2Error.issues[].field`。
6. **对象归属与越界校验（404 `NOT_FOUND` / 403 `TARGET_DENIED`）**：所有嵌套路径（如 `/scenes/{sceneId}/devices/{deviceId}/channels/{channelId}`）强制校验父子归属关系，绝不跨场景检索或回退首条记录。

### 3.2 幂等账本、预览计划与并发控制

为完整满足 `README.md`「幂等与并发顺序」与 AC-83/84/86，写操作统一经 `OperationEngine` 编排：

```mermaid
sequenceDiagram
    participant C as Client (Web/CLI/API)
    participant H as V2HttpHandler
    participant L as IdempotencyLedger
    participant P as PlanEngine
    participant E as OperationEngine
    participant D as DomainService

    C->>H: POST/PUT/PATCH + X-DS-Run + Idempotency-Key [+ If-Match, X-DS-Mode, X-DS-Plan, X-DS-Confirm]
    H->>L: lookup(instanceId, key)
    alt 命中已受理 EXECUTE 键
        alt 请求指纹相同 (method + normPath + canonicalJson + If-Match + planId + intent)
            L-->>C: 202 DS2Receipt (原 operationId + 当前状态, 不校验旧计划是否过期)
        else 指纹不同 或 用该键发起 PREVIEW
            L-->>C: 409 IDEMPOTENCY_CONFLICT
        end
    else 未命中
        alt X-DS-Mode == PREVIEW
            H->>P: evaluate(target, body, If-Match) -> 仅读快照, 零副作用
            P-->>C: 200 DS2Plan (planId, expiresAt=now+5m, executable, impact, diffs)
        else EXECUTE (含无需 P 的写操作)
            H->>P: verifyPlan(planId, runId, fingerprint, confirmRequired, X-DS-Confirm)
            Note over P: 缺计划/确认 -> 428 PLAN_REQUIRED<br/>计划过期或受影响对象/会话/版本变化 -> 409 STALE_PLAN
            H->>E: atomicReserve(stableObjectOrder, revisionCheck)
            Note over E: 版本不符 -> 412 STALE_REVISION (含当前版本与脱敏字段 diff)<br/>4xx 拒绝(非 IDEMPOTENCY_CONFLICT)均不占用幂等键
            E->>L: persistAccepted(key, fingerprint, operationId)
            E-->>C: 202 DS2Receipt (state=ACCEPTED)
            E->>D: 异步执行 -> RUNNING -> SUCCEEDED/FAILED/PARTIAL/CANCELLED/UNCONFIRMED
        end
    end
```

**关键实现约束**：
- **请求指纹规范化**：`SHA-256(method + "\n" + normalizedPathAndSortedQuery + "\n" + canonicalJsonSortedKeysPreservingArrayOrder + "\n" + ifMatch + "\n" + planId + "\n" + mode + "\n" + confirm)`；忽略 `X-DS-Token`、空白字符与对象键顺序，保留数组元素顺序。
- **单锁序避免死锁**：跨多对象写入（如 `runScene`、`deleteScene`、`batch`、`restore`）按 `(kind, sceneId, id)` 字典序获取对象写锁/意向预留。
- **并发重复防穿透**：`IdempotencyLedger` 在内存持有 per-key `CompletableFuture` 门闩，同一 `Idempotency-Key` 并发到达时仅首个线程进入预检与登记，其余线程等待首个结果返回同一 `operationId` 或 `409`。
- **异常重启收敛**：进程启动加载 `idempotency-ledger.json` 时，所有上次运行遗留的 `ACCEPTED`/`RUNNING` 操作统一标为 `state=UNCONFIRMED` + `issue=INTERRUPTED`，绝不自动重发或复活旧会话；终态摘要按 `settings.requestRetentionSeconds`（默认 86400s / 24h）保留，运行中操作不受 TTL 清理。
- **确认与计划失活（AC-86）**：`DS2Plan` 绑定当前 `runId`、`expiresAt`（默认 5 分钟）、成员版本向量（`revisions`）与影响快照签名（受影响设备、关联、活动会话 ID 集合、活动任务 ID 集合）。提交 `EXECUTE` 时重新计算影响快照，任一变化立即返回 `409 STALE_PLAN` 且零副作用。
- **`applyDevice` / `applyPeer` / `applySettings` 双版本一致性**：严格校验请求头 `If-Match` 与请求体 `revision` 指向同一整数版本号，不等返回 `400 INVALID_INPUT`。

### 3.3 配置 `saved`/`active` 分离与回滚事务

对于 `Device`、`Peer` 与 `Settings` 三类支持「仅保存待应用（`LATER`）」与「立即生效（`NOW`）」的配置实体，统一采用 `VersionedConfig<T>` 模型：

| 字段 | 语义 |
|---|---|
| `saved` | 最近已落盘配置，对应当前 `revision` |
| `active` | 运行期实际采用配置，对应 `activeRevision` |
| `pending` | `savedRevision != activeRevision` 时为 `true` |

- **编辑保存**：先校验完整合并后的目标配置（局部补丁仅作用于 `DS2MediaPatch`/`DS2ArchivePatch`/`DS2ClockPatch`/`DS2IdentityOverrides`，列表整体替换，禁止悬挂引用），原子写入磁盘并令 `revision++`；写盘失败返回 `500 PERSIST_FAILED` 且 `revision` 不变。
- **`LATER`**：仅更新 `saved` 与 `revision`，运行中的 `active` 与协议/媒体会话完全不受影响。
- **`NOW` / `APPLY`**：按字段差异计算最小影响集（例如改设备名/报警规则不中断媒体；改上级乙凭据/授权只重连乙，不影响甲与 ONVIF）。若应用失败：
  1. 恢复最近有效 `active` 配置；
  2. 以 **新 `revision`**（递增）落盘回退快照，防止持有旧 `revision` 的并发客户端趁值相同静默覆盖；
  3. 操作返回 `effect=ROLLED_BACK`；若回退自身也失败，标为 `effect=PARTIAL` 或 `UNKNOWN` 并列出残留对象，绝不宣称原值仍有效。
- **`DISCARD`**：把 `active` 写回 `saved` 并生成新的 `revision`。关机设备执行 `APPLY` 只把 `active` 切至 `saved`，不隐式开机。

### 3.4 分页游标与单调序列流

- **通用列表分页**：`limit` 默认 50（1..200），`cursor` 为服务端签发并缓存在当前 `runId` 内存快照中的不透明令牌（携带 `asOf`、过滤哈希、偏移与过期时间，TTL 默认 10 分钟）。过滤条件变更与旧游标不匹配返 `400 INVALID_INPUT`，游标过期返 `410 EXPIRED`，末页省略 `nextCursor`。
- **单调序列流（`timeline`、`logs`、`notifications`）**：
  - `timeline` 按场景维护单调 `AtomicLong seq`（新场景从 0 起，空场景返回 `earliestSeq=0, lastSeq=0, nextAfter=0`，省略 `fromTime`/`toTime`），内存有界环形缓冲（默认 10,000 条/场景，可配置）。早期记录被裁剪时返回 `history=PARTIAL` 或 `EXPIRED` 并附实际可用边界；
  - `logs`（实例级）与 `notifications`（按 `subscriptionId`）强制校验 `after` 与 `cursor` 互斥（同时传入返回 `400 INVALID_INPUT`）；带 `after` 时 `total` 统计满足当前过滤（含 `after`）的条数；
  - `timeline` 支持 `waitMs` 长轮询（上限 30,000 ms），基于 `Condition`/监听器即时唤醒，不忙等，断开后客户端凭 `nextAfter` 续查。

---

## 4. 本地持久存储与文件安全设计

### 4.1 目录布局（`stateDir/v2/`）

所有持久化文件采用「同目录临时文件 → UTF-8 写入 → `FileChannel.force(true)` → `Files.move(..., ATOMIC_MOVE, REPLACE_EXISTING)`」原子替换；进程启动时清扫残余 `.tmp`，若核心 JSON 损坏则拒绝启动或拒绝写入，不静默清空为 `{}`。

```text
<stateDir>/
├── owner.lock                       # 复用既有进程互斥锁 (rw-------)
├── devices.json                     # 既有 v1 配置（v2 绝不修改）
└── v2/
    ├── manifest.json                # schemaVersion=2, instanceId, createdAt, instanceRevision
    ├── settings.json                # active, saved, revision, activeRevision, autoStartSceneIds
    ├── templates/
    │   └── <templateId>.json        # 自定义设备/轨迹/故障模板（内置模板只读驻留代码）
    ├── scenes/
    │   └── <sceneId>/
    │       ├── scene.json           # 场景元数据、isDemo、autoStart、revision
    │       ├── groups.json          # 设备分组
    │       ├── devices/
    │       │   └── <deviceId>.json  # 设备 saved/active/revision/固有身份/通道/多上级/规则
    │       ├── peers/
    │       │   └── <peerId>.json    # 本地/外部测试端 saved/active/revision/共享映射
    │       └── recipes/
    │           └── <recipeId>.json  # GENERATION/PRESSURE 规则、seed、冻结模板快照、固定身份映射表
    ├── reports/
    │   ├── index.json               # 实例级报告索引（收藏、基准标记、retention、原 sceneId）
    │   └── <reportId>/
    │       ├── report.json          # DS2Report 不可变快照 + findings
    │       └── evidence.json        # 报告独占的脱敏交互证据快照
    ├── ledger/
    │   └── idempotency.json         # 脱敏幂等账本与终态操作摘要（不含原始正文/凭据）
    ├── backups/
    │   └── <backupId>/
    │       ├── meta.json            # backupId, createdAt, instanceRevision, sha256, objectCounts
    │       └── archive.tar.gz       # 仅打包 manifest/settings/templates/scenes/reports（排除凭据/会话/临时文件）
    └── files/
        ├── staging/                 # stageFile 暂存输入（15 分钟 TTL 自动清理）
        └── exports/                 # exportHistory/exportInventory/exportReport/localPlayback 输出（按 expiresAt 清理）
```

### 4.2 严格文件边界与脱敏

- **禁止宿主机任意路径**：所有导入/导出走 `POST /sim/v2/files`（`stageFile`）与 `GET /sim/v2/files/{fileId}`（`file`），使用标准 Base64 + 原始字节 SHA-256 校验，拒绝 0 字节文件、解码超 `16 MiB` 或 JSON 包装超 `24 MiB`。
- **CSV / XLSX 安全解析（无宏、无公式、无外链）**：
  - CSV 强制 UTF-8（去 BOM）、严格表头匹配（`TRACK`: `longitude,latitude,altitudeM,dwellSeconds`；`INVENTORY`: `rowId,name,templateId,groupId,startNow,overrides`），拒绝重复列与重复 `rowId`，所有 20 位编码按文本解析防科学计数法；
  - XLSX 使用 JDK `ZipInputStream` + 禁用 DTD/外部实体（XXE）的 DOM/StAX 解析器读取首表，显式拒绝 `vbaProject.bin`、外部关系 `TargetMode="External"`、公式单元格 `<f>` 与 Zip Bomb（解压比与总字节上限）；
  - 备份（`backupId`）不可经 `/sim/v2/files/{fileId}` 下载；`GET /snapshot` 仅返回瞬态内存 `fileId`（JPEG），不落盘。
- **覆盖恢复（`restore`）原子流程**：预览绑定当前 `instanceRevision` 与受影响场景/设备/活动会话/任务，列出「当前存在但备份中没有」的对象；执行前先获取全局写栅栏冻结新写入、停止活动场景与任务、校验备份 SHA-256 与格式版本、把当前 `v2/` 移至临时回滚点并原子切换解压目录；切换后重新加载内存态（仅恢复配置，不复活旧会话）；任一步失败切回原目录并返回 `RESTORE_FAILED` 或残留明细。

---

## 5. 核心领域引擎与协议/媒体适配设计

### 5.1 实例级身份分配器与网络资源登记簿

- **`IdentityAllocator`**：按实例保证五类唯一性：序列号、本地管理单播 MAC（`02:xx:xx:xx:xx:xx`）、20 位国标设备编码（`132`/`111`/`200` 等类型位合法）、20 位国标通道编码（`131`）、ONVIF `urn:uuid:<v4>`。
  - 新建支持局部 `overrides.identity` 覆盖并逐字段查重；单机复制总是重新分配；重启与恢复出厂保留固有身份；
  - `copyScene` / `importScene` 按 `identity=REALLOCATE`（默认，全量重分配并重映射内部引用）或 `PRESERVE`（保留原协议身份与端口，允许带冲突警告保存停止副本，启动前强检冲突）；
  - 压测临时生成 `FIXED` 将首轮完整分配表绑定 `(recipeId, seed, ruleVersion, populationsSnapshot)`；`FRESH` 每次预览基于指定起始号与分配代生成新段，遇占用直接阻止（不借换号绕过冲突）。
- **`ResourceRegistry`**：分别登记 SIP UDP、SIP TCP、SOAP HTTP、WS-Discovery UDP、RTSP TCP、RTP/RTCP 媒体端口。
  - 三种网络模式：
    - `SHARED_IP`：默认 `127.0.0.1`，省略端口自动分配（优先复用上次有效端口，再从 `settings.portRanges` 寻找空闲端口并披露变化），手动端口冲突返 `409 RESOURCE_CONFLICT`（含 owner、IP、transport、purpose）；
    - `DEDICATED_IP`：校验 `bindIp` 属于本机已有网卡且获部署白名单允许，核对 `0.0.0.0` 通配监听冲突，不创建宿主机网卡或路由；
    - `SHARED_LISTENER`：按 `(listenerId, bindIp, protocol, transport, port)` 登记引用计数，仅当协议具备可验证路由键（GB 按设备/通道 ID 与对端地址，ONVIF 按 `OnvifServerGroup` 路径/EPR）时允许共享；最后一个引用释放时关闭公共监听。
  - `GET /sim/v2/runtime/ports` 实时反查所有占用（含外部端口探测不可抢占提示）。

### 5.2 设备、多上级、NVR 混合通道与物理状态

1. **多上级独立绑定**：
   - `uppers[].peerId` 在单台设备或下级内强制唯一（重复返 `400 INVALID_INPUT`）；修改上级参数或数组顺序时保持原 `bindingId` 稳定，仅移除上级后释放对应绑定；
   - 每条绑定维护独立状态机 `IDLE → REGISTERING → REGISTERED / REJECTED / EXPIRED / RECONNECTING / MANUAL_OFF` 与独立心跳状态 `FRESH / STALE / PAUSED / NONE`；
   - 手动注销进入 `MANUAL_OFF` 并在当前运行代抑制自动重连（含压测清理），仅显式调用 `registration(REGISTER)` 解除抑制；
   - 每个 `upper` 按 `grants` 过滤目录、点播、云台、语音、历史与通知：省略 `grants` 共享全部正常配置通道，`[]` 共享 0 路，可按上级覆盖通道别名编码；未共享通道在控制面返 `403 NOT_SHARED`，在协议侧不泄露目录项。
2. **NVR 混合通道（`BUILTIN` / `IPC`）**：
   - `IPC` 来源引用同场景模拟 IPC：
     - `access=DIRECT`（默认）：直连共享源 IPC 通道的物理状态、姿态、告警与素材；
     - `access=ONVIF_RTSP`：由 NVR 内置拉流器通过真实本地 ONVIF/RTSP 协议访问源 IPC，逐段记录 `ChannelState.sourceStages`（`DISCOVERY`/`ADDRESS → AUTH → PROFILE → STREAM_URI → SETUP → FIRST_PACKET → DECODE`），任一阶段失败立即标红首个失败阶段并将后续标为 `NOT_STARTED`，**严禁静默退回 `DIRECT` 或 `BUILTIN`**；
   - 停止 NVR 不影响源 IPC 电源；删除源 IPC 时若仍被 NVR 引用，预览标为不可执行、执行拒绝（AC-04 / EXT-03）。
3. **共享物理状态与受控故障**：
   - **云台（`CameraHead` 扩展）**：两协议与本地控制共入同一按通道串行的写入队列；支持归一化速度 `MOVE`（带 `timeoutMs` 自动归零）、角度/倍率 `GOTO`、`SAVE_PRESET`/`CALL_PRESET`/`DELETE_PRESET`、`CRUISE`、`SCAN`；不裁切视频画面。
   - **报警与通知**：手动 `TRIGGER`/`CLEAR` 与规则触发（`MANUAL`/`AT`/`PERIODIC`/`RANDOM`/`SCENE_EVENT`，支持 `clearAfterSeconds` 自动恢复）；每条报警按目标记录 `deliveries`（`SENT`/`CONFIRMED`/`UNCONFIRMED`/`FAILED`），无独立应答不填 `CONFIRMED`。
   - **位置与轨迹**：WGS84 十进制度（经度在前），支持 `FIXED`/`MANUAL`/`RANDOM`/`ROUTE`（`ONCE`/`LOOP`/`PING_PONG` + 驻留秒数），状态读回 `pointIndex`（从 0 起）与进度；设备校时仅偏移该设备协议显示时钟，不改变单调计时与轨迹步进。
   - **受控故障**：作用域分 `DEVICE`（断电 `POWER_LOSS`、断网、存储 `FULL`/`ERROR`）、`PROTOCOL`（单协议断网）、`BINDING`（暂停心跳、拒绝鉴权）、`CHANNEL`（断流）、`SESSION`（仅单次注入，禁止落入持久规则与 `applyTemplate`）。存在生效 `POWER_LOSS` 时 `power START` 返 `409 BUSY` 并指向对应 `faultId`；多故障并存逐项独立恢复。

### 5.3 测试端（Peer）与协议实验室（Lab）

1. **四类测试端统一建模**：
   - **本地 `GB_UPPER`**：将既有 `peer/SipLabPeer.java` 封装为可多实例内嵌运行的 `LocalGbUpperRuntime`（复用 `Sip-Proxy` 服务端 `ServerRegisterRequestProcessor`、`ServerMessageRequestProcessor`、Digest 鉴权、独立会话表、上级主动发送 Query/INVITE/BYE/INFO/PTZ/SUBSCRIBE 与媒体 RTP 接收/解码观测器）；
   - **本地 `GB_LOWER`**：封装级联下级引擎，按 `sharedSources` 将下级通道映射到场景内源设备/通道，向一个或多个上级独立注册（`lowerRegistration`）并按绑定过滤目录、转发点播/云台/订阅；
   - **本地 `ONVIF_CLIENT`**：复用 `Onvif-Proxy` 的 `OnvifClient` 与 `Discovery`，支持获准单播/范围发现（`discover`）、Device/Media1/PTZ/Events/Recording/Search/Replay 查询控制与内置 RTSP 客户端收流解码；
   - **外部目标（`source=EXTERNAL`）**：仅保存部署允许的 `targetRef`（或获准 ONVIF `address`，允许 `.` 如 `/onvif/device_service.cgi`，禁 `..` 穿越）、可选 `transport`/`realm`、凭据别名（经 `GET /sim/v2/credentials` 发现，严禁返回口令）；禁止本地启停（`peerPower` 返拒绝）、禁止故障注入；若部署配置了获准 `diagnosticViewUrl` 与 `embedSupport`，透出至 `Endpoint` 与 `Lab.externalViewUrl`，仅允许所属视图通过 `labExternalView` 上报粗粒度可见状态。
2. **协议实验室、5 阶段媒体证据与独占预览**：
   - **多标签 `Lab`**：复用键 `(viewId, sceneId, protocol, initiator, responder, channelId)`；`closeLab` 仅释放该视图绑定的 `previewIds`，绝不停止后台媒体会话、订阅、任务或故障；
   - **5 阶段观测状态机**：每条协议媒体会话独立维护 `SIGNAL → SEND → FIRST_PACKET → DECODE → PRESENT`：
     - `SIGNAL`：SIP INVITE/200/ACK 或 RTSP DESCRIBE/SETUP/PLAY 事务与业务体完成；
     - `SEND`：发送侧针对本 `sessionId` 的实发包/字节数递增（仅分配或预览不计）；
     - `FIRST_PACKET`：本地接收端收到匹配协商端口/SSRC/轨道的首个 RTP 包记 `SUCCEEDED`；本地可观测且观测窗（`observationMs`）到期仍为 0 包记 `TIMEOUT`；外部接收端不可观测记 `UNCONFIRMED` 并**省略**接收计数（绝不补 0）；
     - `DECODE`：本地接收端实际解出匹配通道的首个完整视频/音频帧（通过轻量帧解析/受控 FFmpeg 解码探针）记 `SUCCEEDED`；若 `FIRST_PACKET` 超时则 `DECODE` 保持 `NOT_STARTED`；
     - `PRESENT`：无播放器回传证据时始终 `UNCONFIRMED`，不得由 `DECODE` 推断；
     - `SIGNAL_ONLY` 档位不分配媒体资源，媒体阶段标 `SKIPPED`；
     - `BROADCAST` 核对单向、`TALK` 双向独立统计收发字节与 dBFS 电平。
   - **独占预览（`openPreview` / `preview` / `previewContent` / `previewLease`）**：
     - `LOCAL` 只读设备本地素材源（绝不发协议邀请）；`RECEIVER` 只从指定 `sessionId` 已解码帧读取（无帧返 `UNAVAILABLE`/`OPENING`，不退回本地图或旧帧）；`AUDIO` 按 `direction`（`FORWARD`/`REVERSE`）输出实际音频；
     - 严格校验 `viewId` 归属（跨视图返回 `403 TARGET_DENIED`）与 30s 租期（到期返 `410 EXPIRED`）；
     - `previewContent` 走同源控制通道 + `X-DS-Token` + `X-DS-Run`：视频流输出分片 MP4（fMP4，`Content-Type: video/mp4`，附 `X-DS-Media-Codec` 供浏览器 `fetch` + MSE 播放），音频输出 `audio/mp4` 或 `audio/wav`；客户端断开只关闭该读者，不影响协议会话。
3. **时间线、录制与只读提取**：
   - 所有协议收发、媒体阶段迁移与手动批注写入场景单调事件流 `TimelineService`，按 `(operationId, labId, sessionId, bindingId, subscriptionId, taskId, correlation)` 建立可靠关联（无共同标识不按时间邻近拼接）；
   - `Capture` 仅捕获所属 `labId` + `viewId` 在 `[startedAt, stoppedAt]` 内发起的主动操作（不混入后台心跳）；
   - `POST /extract` 为纯只读操作：按原顺序还原每个动作的 `parameters`（带 `location=PATH|QUERY|BODY`、JSON Pointer `key`、原始 `type`），将历史实得保留在 `observed`，将测试意图预期写入 `suggestions`，对过期记录标 `PARTIAL`/`MISSING`，绝不重放协议请求或写入 Apifox。

### 5.4 测试中心：批量、压测、兼容性与实例级报告

1. **批量任务（`batch`）与规则（`recipes`）**：
   - 支持 `GENERATE`（内联或 `(recipeId, recipeRevision)`）、`IMPORT`（暂存 CSV/XLSX 解析 `DS2InventoryRow`，支持 `links` 同批扁平 `ordinal` 绑定 NVR→IPC）、`EDIT`（局部补丁）、`GROUP`、`LIFECYCLE`、`DELETE`（需确认 `C`）；
   - 预览阶段发现结构/重复/溢出/端口冲突整批阻止并定位至具体 `row` / `rowId` / `ordinal`；运行期部分失败保留成功项，支持 `retryItems(FAILED_ITEMS)` 精确重试失败行。
2. **单实例压测引擎（`PressureRunner`）**：
   - 严格校验五类 `(pressure.role, target, load)` 方向矩阵（`GB_DEVICE`、`GB_LOWER`、`GB_UPPER`、`ONVIF_CLIENT`、`ONVIF_DEVICE`；`ONVIF_DEVICE` 仅允许 `PASSIVE`）；
   - 生命周期 `QUEUED → RUNNING → STOPPING → CLEANING → terminal`：
     - `QUEUED`：冻结名单、模板快照、已有设备原始状态（电源、协议、手动注销、已有会话）；
     - `RUNNING`：令牌桶控 `ratePerSecond`、信号量控 `concurrency`，定时采样 `metrics`（分开统计 `requestedConcurrency`、`requestConcurrency`、`concurrency`、`receiverObservation`；`successRate = passed / (passed + failed)`，分母为 0 时**省略**该字段）；
     - `STOPPING`：`CANCEL` 停新增并有界等待在途，`EMERGENCY` 立即中止可取消在途项（未执行记 `notStarted`）；
     - `CLEANING`：仅释放本轮新增订阅与会话；临时设备尽力注销并销毁释放端口；已有设备只恢复本轮变更（遇外部并发修改标冲突不强行覆盖）；输出三列清理账本（`local`、`remote`、`restored`）与 `remaining[].itemId`，支持 `retryItems(CLEANUP)` 仅重试未恢复项。
3. **兼容性验证与实例级报告（`ReportService`）**：
   - `checkCompatibility` 预览逐项校验能力矩阵，未支持/缺前置项标 `SKIPPED` 与原因，已执行项按必需观测证据判定；
   - 报告持久化在 `stateDir/v2/reports/<reportId>/`，路由为实例级 `/sim/v2/reports/{reportId}`，原场景删除后仍可检索、查看、收藏、对比、导出与删除；`retest` 强制重新核对原场景、目标与能力，原场景或目标缺失返 `422 MISSING_REFERENCE`；
   - 容量淘汰按「先过期未收藏 → 再最旧未收藏」，收藏报告免自动清理，空间仍不足返 `500 PERSIST_FAILED`；
   - `compareReports` 先比对协议、版本、角色、身份策略（`FIXED` vs `FRESH`）与网络条件差异，仅可比项计算新增失败/已恢复趋势，其余列 `incomparable`。

---

## 6. 上游 SDK 能力边界与诚实分级

本阶段锁定 `Sip-Proxy 1.8.12` 与 `Onvif-Proxy 0.1.4`，不升级 SDK、不在本仓复制协议栈。`GET /sim/v2/capabilities` 按目标、角色、标准版本与网络模式实事求是返回支持等级：

| 协议 / 标准档 | 本仓现有底座与 SDK 支持情况 | `/sim/v2/capabilities` 初始分级 | 备注 |
|---|---|---|---|
| GB/T 28181—2016 | `GbEngine`/`GbService`/`GbDialogs`/`GbEvents`/`GbAlarmHistory`/`SipLabPeer` 已有注册、心跳、查询、直播、回放、PTZ、报警历史与订阅适配 | `CONDITIONAL`（按具体动作与网络模式逐项判定） | 新增本地上级主动查询/点播/级联下级组合需按新增用例独立取证 |
| GB/T 28181—2022 | `GbSettings` 已支持 `2022` profile（GB18030）；双方版本头与全部 2022 扩展需按项核对 | `CONDITIONAL`（已适配动作） / `UNVERIFIED`（未覆盖扩展） | 单个版本头不代替中文、选流与控制验证 |
| GB/T 28181—2011 | 尚未做独立 2011 互操作验证 | `UNVERIFIED` | 无版本头记 `unknown`，不自动宣称兼容 |
| ONVIF Profile S | `OnvifServer`/`OnvifServerGroup`/`ExtendedStartup`/`OnvifClient`/`Discovery`/`RtspServer` 已覆盖基础发现、Device、Media1、PTZ、Events | `CONDITIONAL` | 依赖 `extended` 共享物理状态与获准 RTSP 地址 |
| ONVIF Profile T | Media2 / H.265 / 双向音频依赖 `Onvif-Proxy` 服务实现范围 | `CONDITIONAL`（已有主辅编码与事件） / `UNSUPPORTED`（未实现 Media2 动作） | 缺接口项在兼容性验证中标 `SKIPPED` |
| ONVIF Profile G | `SharedRecordings` + `RtspServer` 已有模拟录像查询与回放 | `CONDITIONAL` | 仅模拟索引与回放，不宣称真实录制 |
| ONVIF Profile M | `Onvif-Proxy 0.1.4` 未提供标准元数据流/分析服务 | `UNVERIFIED` / `UNSUPPORTED` | 禁止用本地报警替代标准元数据流 |

---

## 7. `v2` CLI 与进程入口集成设计

### 7.1 入口兼容与子命令路由

修改 `SingleGbMain.main` 与 `SimulatorCli.execute` 的分发逻辑：
- 当 `args.length > 0 && "v2".equals(args[0])` 时，路由至 `io.github.lunasaw.devicesimulator.v2.cli.V2Cli.execute(Arrays.copyOfRange(args, 1, args.length))`；
- 其余所有命令（`run`、`check`、`status`、`metrics`、`wait`、`start`、`stop`、`shutdown` 及位置参数单机模式）保持 100% 原样；
- `SimulatorCli.run` 启动的 `ControlServer` 自动挂载 `/sim/v2/*` 路由，并保持 `--instance` 文件格式向后兼容（新增可选 `instanceId`、`contractVersion=2.0.0-rc.3` 字段，不破坏既有 `port`/`runId`/`token`/`pid` 解析）。

### 7.2 `V2Cli` 契约映射

- **声明式命令表（`V2CliCatalog`）**：以代码表定义全部 138 个 `operationId` 的 HTTP 方法、路径模板、路径参数、查询参数（含布尔型参数必须显式 `true`/`false` 校验）、是否写操作（需 `--requestId`）、是否支持 `--revision` / `--preview` / `--execute --planId` / `--confirm`、是否二进制流（`previewContent` 强制 `--viewId` 与 `--output <file>`）。
- **请求体输入**：支持 `--body @file.json`、`--body -`（stdin）或内联 JSON 字符串，发送前经客户端严格 UTF-8 JSON 预检（但不绕过服务端校验）。
- **同步等待与 `wait` 子命令**：
  - 写操作默认等待至 `operation` 终态（默认 `30s`，`--timeout` 支持 `1ms..1h`）；`--async` 收到 202 即返回 `DS2Receipt` 并以退出码 **7** 退出；
  - `sim v2 wait` 支持 `--operationId <id> --for terminal`、`--sceneId <sId> --sessionId <mId> --for FIRST_PACKET|DECODE|PRESENT|RELEASE`、`--sceneId <sId> --taskId <tId> --for terminal`；到期输出最后一次观测并以退出码 **5** 退出，绝不隐式取消。
- **输出与退出码**：
  - stdout 仅输出单个 JSON 对象（诊断日志全部写 stderr）；连接失败或实例文件缺失输出固定错误体 `{"exitCode":3,"message":"..."}`；`previewContent` 成功输出 `{"previewId":"...","contentType":"...","bytesWritten":...}`（异常中断追加 `interruptedReason`）；
  - 严格映射退出码：`0`（成功/可执行预览）、`2`（参数/能力/不支持，含 400/405/413/415/422）、`3`（实例不可达/403 `INSTANCE_MISMATCH`/503）、`4`（业务拒绝/409/412/428/不可执行计划/操作终态 FAILED|PARTIAL|CANCELLED）、`5`（超时/UNCONFIRMED）、`6`（专门停止或恢复操作存在本地残留、远端未确认或恢复失败）、`7`（`--async` 受理中）。

---

## 8. 测试、隔离验收与回退策略

### 8.1 进程内 Mock 契约验收架构（默认验收方式）

遵守本仓「Mock 契约测试即验收依据」偏好，所有 `/sim/v2` 测试均在进程内通过真实 `V2HttpHandler`（直连环回临时端口或进程内交换对象）执行真实控制面逻辑，仅用 `v2.adapter` 测试替身隔离真实 SIP 套接字、ONVIF 监听、FFmpeg 进程、外部网络与时钟：

1. **OpenAPI 契约自检测试**：加载仓内锁定 [openapi.json](../../contracts/product-v1/openapi.json) 与 [mock.json](../../contracts/product-v1/mock.json)，对 138 个端点的真实候选响应逐项执行 JSON Schema 结构校验（确保候选服务端零漂移）。
2. **横切规则套件**：覆盖重复键、未知字段、显式 null、字符串充数字、空白名、Host/Origin/Token/`X-DS-Run` 拒绝、幂等同键重放/异参 409/4xx 不占键、并发写 412 + diff、`STALE_PLAN`、`apply*` 头体版本不一致、`after` 与 `cursor` 互斥、重启 `INTERRUPTED` 收敛。
3. **业务闭环与 87 AC + 9 EXT 回归矩阵**：按 `traceability.md` 与 `flows.md` 覆盖断流超时 vs 不可观测、多上级隔离、`MANUAL_OFF`、NVR `ONVIF_RTSP` 分段失败、配置回滚、独占预览越权/过期、录制提取、压测 5 角色与 3 列清理重试、实例级报告与删场景 `retest` 422、覆盖恢复回滚。
4. **CLI 契约测试**：进程内测试 `V2Cli` 对 `agent/SKILL.md` 全部 39 条命令模式、退出码 0/2/3/4/5/6/7、`--output` 落盘摘要与错误体格式。
5. **存量回归门禁**：每次里程碑合并前均运行 `mvn -B -Dmaven.compiler.release=17 test` 与 `scripts/mock-contracts.sh`，确保既有 204 项基线零退化。

### 8.2 回退策略

- 代码与数据天然隔离：`/sim/v2` 全量位于 `v2.*` 包与 `stateDir/v2/` 目录；回退只需切回 `master` 对应里程碑前提交或仅使用 `/sim/v1` 与旧 CLI 入口，停止新进程、确认本地端口与临时资源释放后即可按原配置启动旧版，旧版 `devices.json` 零改动。

---

## 9. 尚未冻结的设计假设与待确认项

以下 4 项属于实现级工程选择（不影响已锁定的 `2.0.0-rc.3` 外部契约），如无异议将按默认方案写入实施计划；若需调整请在进入 M1 开发前指出：

1. **XLSX 与离线报告 PDF 生成的零重依赖策略**：
   - 默认方案：XLSX 使用 JDK 标准 `java.util.zip` + 禁 XXE XML 流解析/写出（严格拒绝宏、公式、外链）；离线只读 PDF 报告使用内置轻量 UTF-8/Type0 PDF 生成器（或按需引入单个无传递依赖轻量库如 `openpdf`），避免引入体积庞大的 Apache POI。
   - 待确认：是否接受零新增重依赖策略，或倾向在 `pom.xml` 引入 Apache POI / OpenPDF？
2. **独占预览 fMP4 封装路径**：
   - 默认方案：在无 FFmpeg 的隔离单元测试环境通过 `PreviewStreamGateway` 注入合成 fMP4/WAV 字节流验证 HTTP 头、分块传输、`viewId` 校验与断开回收；运行期真实预览复用现有 `DeviceMedia` + FFmpeg `-movflags frag_keyframe+empty_moov+default_base_moof` 生成标准 fMP4（H.264 `avc1.42E01E`）及 PCM WAV。
3. **单实例压测的默认并发与规模档位**：
   - 默认方案：在 `Settings` 默认配置中给出保守安全默认限额（如单实例默认最大场景 16、日常设备 128、临时压测设备 512、并发媒体会话 64、单次请求 1 MiB、文件 16 MiB），均可通过部署参数与 `configureSettings` 显式调整并受宿主资源探测约束；超出已验证规模档位在预览中提示预警。
4. **仓内 `check_apifox.py` 与 `review-index.json` 指向**：
   - 本轮已将 Apifox AI 分支（`9004463`）完整合并至 Apifox `main`（`6336767`），且 138 个接口 ID 与 374 条 Mock 逐项核对零差异；仓内 `check_apifox.py` 目前仍锁定原 AI 分支 ID `9004463`。
   - 待确认：是否保持 `docs/contracts/product-v1/` 冻结快照不变（作为 `2.0.0-rc.3` 历史评审记录），还是单独提一个小文档 PR 将校验基线切换至 Apifox `main` 并把契约版本号正式冻结为 `2.0.0`？
