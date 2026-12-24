# Device Simulator `/sim/v2` 控制面与 `v2` CLI 分里程碑实施计划

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 在 `lunasaw/device-simulator` 单进程 Java 17 工程中实现 `DS2 2.0.0-rc.3` 契约定义的全部 138 个 `/sim/v2` 控制面操作、`v2` CLI 与本地隔离 Mock 契约验收套件，同时 100% 保持 `/sim/v1`、既有 CLI 与 204 项基线兼容。

**Architecture:** 在现有 `ControlServer`（JDK `HttpServer`）旁路挂载 `io.github.lunasaw.devicesimulator.v2.*` 控制面，使用独立 `stateDir/v2/` 原子文件存储、统一幂等/预览计划/乐观锁引擎以及可替换的 `v2.adapter` 协议/媒体网关复用既有 `gb/`、`onvif/`、`media/`、`peer/` 底座。138 个操作拆分为 8 个可独立测试、审查与合入的里程碑（M1–M8），每个里程碑均通过进程内真实控制面逻辑 + 隔离 Mock 替身完成 TDD 闭环。

**Tech Stack:** Java 17 (`--release 17`) · Maven 3.9+ · JDK `com.sun.net.httpserver` & `java.net.http` · Jackson `2.19.1` · `Sip-Proxy 1.8.12` · `Onvif-Proxy 0.1.4` · JUnit 5 `5.12.2` · AssertJ `3.25.3` · Mockito `5.11.0`

**Spec:** [2026-12-24-ds2-control-plane-design.md](../specs/2026-12-24-ds2-control-plane-design.md) · 锁定契约 [docs/contracts/product-v1/](../../contracts/product-v1/README.md)（`openapi.json` SHA-256 `18d5f7635fcad4dc33bfef1b77ddd3f96add1d4e613ae43cfd7d46c35e9b61db` · `mock.json` SHA-256 `4d5911f50277682dbc5bafce134045d72605e21c2f6002625c045dacb5718395`）

---

## Global Constraints

- Java 编译与运行目标严格锁定 JDK 17（`-Dmaven.compiler.release=17`），上游 SDK 锁定 `Sip-Proxy 1.8.12` 与 `Onvif-Proxy 0.1.4`，本计划不升级 SDK、不复制协议栈、不引入数据库或 Redis。
- 严格保留既有 `/sim/v1/*`、`/api/*`、`/manual/api/*`、`/api/native/*`、既有 `SimulatorCli` 命令、`SingleGbMain` 位置参数入口与 `scripts/mock-contracts.sh` 204 项基线，零破坏、零混用旧 `devices.json`。
- 控制面仅默认绑定回环 `127.0.0.1`，校验 `Host`、`Origin`、`Sec-Fetch-Site`、`X-DS-Token`（常量时间比较）与 `X-DS-Run`（除 `GET /sim/v2/instance` 外强制校验，报错时 `DS2Error.runId` 始终返回当前进程实际 `runId`）。
- HTTP UTF-8 JSON 拒绝重复键、未知字段、无效枚举、仅空白字符的名称、显式 `null` 与字符串充数字；控制请求默认上限 `1 MiB`，`stageFile`/`file` 上限解码后 `16 MiB` / JSON `24 MiB`。
- 幂等键作用域为 `(instanceId, Idempotency-Key)`；`PREVIEW` 不消耗键，复用已执行键发起 `PREVIEW` 返 `409 IDEMPOTENCY_CONFLICT`；发 `202` 前被 4xx 拒绝（非 `IDEMPOTENCY_CONFLICT`）不占用键；写操作 `applyDevice`/`applyPeer`/`applySettings` 强制 `If-Match` 与正文 `revision` 一致。
- 证据诚实：不可观测的接收端省略 `receiver`、`firstPackets`、`firstFrames` 与分母为 0 时的 `successRate`（严禁补 `0`）；`TIMEOUT` 仅在可观测窗口内实测零包时判定；无播放器证据时 `PRESENT` 保持 `UNCONFIRMED`；本地日志、错误、差异、报告、导出与 CLI 严禁泄露口令、令牌、认证头或带密地址。
- 默认验收严格采用进程内隔离 Mock 契约测试，不启动真实外部设备、真实平台联调、真实媒体压测或公网访问。

## Review Focus

以下五类由契约隐含但最容易在实现期遗漏的高风险失败模式，已逐项钉入对应里程碑任务测试：

1. **进程重启后旧幂等键与未决操作收敛**（M1 Task 3）：服务崩溃重启后 `idempotency.json` 中遗留的 `ACCEPTED`/`RUNNING` 操作必须转为 `UNCONFIRMED` + `INTERRUPTED`，绝不自动重发；同键带新 `X-DS-Run` 重放须返回原 `operationId` 与 `INTERRUPTED` 状态，带旧 `X-DS-Run` 须被 `403 INSTANCE_MISMATCH` 拒绝且 `DS2Error.runId` 为新进程代次。
2. **破坏性计划（`deleteScene`/`factoryReset`/`restore`）在预览后发生隐式状态变化**（M1 Task 4 / M2 Task 7 / M3 Task 11）：预览时无活动会话，确认前另一入口打开了新媒体会话或修改了目标版本，提交原 `planId` + `X-DS-Confirm: YES` 必须返回 `409 STALE_PLAN` 且零副作用。
3. **配置 `NOW`/`APPLY` 回滚后的并发覆盖竞争**（M3 Task 10）：`revision=7` 保存为 `8` 并立即应用失败，系统恢复原有效值并必须以新 `revision=9` 落盘；持有 `If-Match: "7"` 或 `"8"` 的旧客户端不得趁配置值与回滚前相同而覆盖当前配置，必须返回 `412 STALE_REVISION`。
4. **NVR `ONVIF_RTSP` 源失败与独占预览跨视图越权/过期**（M3 Task 12 & Task 13）：源 IPC 在 `SETUP` 阶段失败时 NVR 通道必须保留 `sourceStages` 失败定位，严禁静默回退 `DIRECT`/`BUILTIN`；另一 `viewId` 访问 `preview`/`previewContent` 必须返回 `403 TARGET_DENIED`，租期过期返回 `410 EXPIRED` 且不返回旧帧或静态图。
5. **压测清理遇并发外部修改与分母为零的统计口径**（M6 Task 21 & M7 Task 22）：已有设备在压测中途被另一入口改为 `MANUAL_OFF` 或新增外部会话时，`CLEANING` 阶段必须保留该外部会话并在 `cleanup.remaining` 报告冲突而非强行覆盖；全 `UNCONFIRMED` 的被动压测采样与报告必须省略 `successRate`、`firstPackets`、`firstFrames`。

---

## 里程碑总览与依赖拓扑

全部 **138 个 OpenAPI 操作** 1-to-1 无遗漏切分为 M1–M7，M8 完成全量 CLI/契约/回归收口：

```mermaid
flowchart LR
    M1["M1 底座与系统设置<br/>(17 ops + v2 CLI 壳)"] --> M2["M2 场景·模板·分组·资源池<br/>(22 ops)"]
    M2 --> M3["M3 设备·通道·物理态·预览<br/>(30 ops)"]
    M2 --> M4["M4 测试端·发现·关系图<br/>(11 ops)"]
    M3 --> M5["M5 协议实验室·会话·时间线·录制<br/>(29 ops)"]
    M4 --> M5
    M3 --> M6["M6 批量·规则·压测·兼容性<br/>(14 ops)"]
    M4 --> M6
    M5 --> M7["M7 实例报告·运行中心<br/>(15 ops)"]
    M6 --> M7
    M7 --> M8["M8 CLI 齐平·138/374 契约自验·204 回归"]

    FE["独立 Vben 前端<br/>(基于 Apifox main / mock.json 离线并行)"] -.->|独立验收后联调| M8
```

| 里程碑 | 覆盖操作数 | 可独立验证的交付物 | 可并行关系 |
|---|---:|---|---|
| **M1** | 17 | `/sim/v2` HTTP 管道、安全守卫、严格 JSON、幂等账本、计划引擎、`stateDir/v2/` 存储、系统设置/备份/文件/凭据/端点、`sim v2` CLI 壳 | 前置地基 |
| **M2** | 22 | 多场景 CRUD/复制/导入/启停/删除、快速体验、分组、三类全局模板、身份分配器、网络资源登记簿、`resolve`/`workspace` | 依赖 M1 |
| **M3** | 30 | 设备 CRUD/配置 `saved`/`active` 回滚/电源/协议/多上级绑定/校时/恢复出厂、NVR 混合通道、共享云台/报警/轨迹/故障、`segments`/`snapshot`/独占视听预览 | 依赖 M2，可与 M4 并行 |
| **M4** | 11 | 本地 `GB_UPPER`/`GB_LOWER`/`ONVIF_CLIENT` 与外部引用生命周期、`lowerRegistration`、`registrations`、`discover`、`relations` | 依赖 M2，可与 M3 并行 |
| **M5** | 29 | 多标签 `Lab`、外部视图同步、协议查询/控制、5 阶段媒体会话观测、本地回放、订阅通知、场景单调时间线、录制与只读 `extract`/导出 | 依赖 M3 + M4 |
| **M6** | 14 | 批量 `GENERATE`/`IMPORT`(CSV+XLSX)/`EDIT`/`DELETE`、规则（`FIXED`/`FRESH`）、5 角色单实例压测、兼容性验证、三列清理与 `retryItems` | 依赖 M3 + M4，可与 M5 后期并行 |
| **M7** | 15 | 实例级不可变报告/收藏/对比/导出/导入/选择性 `retest`/删除、全局运行中心（`runtime`/`ports`/`streams`/`logs`） | 依赖 M5 + M6 |
| **M8** | 138 齐平 | `v2` CLI 全量 138 操作 + `wait` + `agent/SKILL.md` 39 命令复核、OpenAPI Schema & 374 Mock 契约回归、87 AC + 9 EXT 验收报告、204 存量回归门禁 | 依赖 M7 |

---

## Milestone 1: 控制面底座、幂等与计划引擎、持久存储、系统设置与 `v2` CLI 壳（17 ops）

**覆盖操作（17）**：`instance`、`capabilities`、`operation`、`byRequest`、`operations`、`allocations`、`settings`、`configureSettings`、`applySettings`、`backups`、`backup`、`restore`、`deleteBackup`、`stageFile`、`file`、`credentials`、`endpoints`

### Task 1: HTTP 路由框架、安全守卫、严格 JSON 解析与统一错误映射

**Files:**
- Create: `src/main/java/io/github/lunasaw/devicesimulator/v2/http/V2Exception.java`
- Create: `src/main/java/io/github/lunasaw/devicesimulator/v2/http/StrictJson.java`
- Create: `src/main/java/io/github/lunasaw/devicesimulator/v2/http/SecurityGuard.java`
- Create: `src/main/java/io/github/lunasaw/devicesimulator/v2/http/V2Router.java`
- Create: `src/main/java/io/github/lunasaw/devicesimulator/v2/http/V2HttpHandler.java`
- Create: `src/main/java/io/github/lunasaw/devicesimulator/v2/http/CursorCodec.java`
- Modify: `src/main/java/io/github/lunasaw/devicesimulator/web/ControlServer.java`
- Test: `src/test/java/io/github/lunasaw/devicesimulator/v2/http/V2HttpFoundationTest.java`

**Interfaces:**
- Consumes: `ControlServer` (`port()`, `token`, `pageToken`, `web`)
- Produces: `V2HttpHandler.handle(HttpExchange)`、`V2Router.register(String operationId, String method, String pathTemplate, V2EndpointHandler handler)`、`StrictJson.parseObject(byte[] body, int maxBytes)`、`V2Exception(int httpStatus, String code, String message, List<Issue> issues)`、`CursorCodec.encode/decode`

- [ ] **Step 1: Write the failing test** (`V2HttpFoundationTest`)
  - 断言 `GET /sim/v2/instance` 无需 `X-DS-Run` 返回 200；其他路径缺少或错误 `X-DS-Run` 返回 `403 INSTANCE_MISMATCH` 且 `DS2Error.runId` 等于当前进程实际 `runId`。
  - 断言非回环/错误 `Host`/跨站 `Origin`/`Sec-Fetch-Site: cross-site` 返回 `403 ORIGIN_DENIED`。
  - 断言重复 JSON 键、显式 `null`、字符串充数字、未知字段、超过 `1 MiB` 正文分别返回 `400 INVALID_INPUT`（带 JSON Pointer `field`）或 `413 TOO_LARGE`，错误 `Content-Type` 返 `415 UNSUPPORTED_MEDIA`，不支持方法返 `405 INVALID_METHOD`。
  - 断言只读 GET 报错返回服务端生成的 `requestId`，写请求报错回显 `Idempotency-Key`。
  - 断言既有 `/sim/v1/status` 在挂载 `/sim/v2/` 后行为与返回完全不变。
- [ ] **Step 2: Run test to verify it fails**
  - Run: `mvn -B -Dmaven.compiler.release=17 -Dtest=V2HttpFoundationTest test`
  - Expected: FAIL (classes not found)
- [ ] **Step 3: Implement `v2.http.*` and wire `/sim/v2/` dispatch in `ControlServer`**
  - 在 `ControlServer.handle` 中优先判断 `path.startsWith("/sim/v2/")` 并委派给可选注入的 `V2HttpHandler`，不改变 `/sim/v1/` 及静态页分支。
  - `StrictJson` 启用 `STRICT_DUPLICATE_DETECTION`、`ALLOW_COERCION_OF_SCALARS=false`，递归拒绝 `NullNode`。
- [ ] **Step 4: Run test to verify it passes**
  - Run: `mvn -B -Dmaven.compiler.release=17 -Dtest=V2HttpFoundationTest test`
  - Expected: PASS
- [ ] **Step 5: Commit**
  - `git commit -m "feat(v2): add /sim/v2 HTTP router, security guard and strict JSON pipeline"`

### Task 2: `stateDir/v2/` 原子文件存储、部署凭据/端点策略与临时文件暂存（`stageFile`, `file`, `credentials`, `endpoints`）

**Files:**
- Create: `src/main/java/io/github/lunasaw/devicesimulator/v2/store/AtomicJsonFile.java`
- Create: `src/main/java/io/github/lunasaw/devicesimulator/v2/store/V2FileStore.java`
- Create: `src/main/java/io/github/lunasaw/devicesimulator/v2/store/StagedFileStore.java`
- Create: `src/main/java/io/github/lunasaw/devicesimulator/v2/runtime/DeploymentPolicy.java`
- Test: `src/test/java/io/github/lunasaw/devicesimulator/v2/store/V2FileStoreTest.java`

**Interfaces:**
- Consumes: `StrictJson`, `V2Exception`, `Properties` deployment config
- Produces: `V2FileStore.read/writeAtomic(Path, ObjectNode)`、`StagedFileStore.stage(purpose, filename, mediaType, base64, sha256)`、`StagedFileStore.readExport(fileId)`、`DeploymentPolicy.listCredentials()`、`DeploymentPolicy.listEndpoints()`、`DeploymentPolicy.validateTarget(targetRefOrAddress)`

- [ ] **Step 1: Write the failing test** (`V2FileStoreTest`)
  - 断言原子写失败（模拟只读目录/IO 异常）不破坏原文件且返回 `500 PERSIST_FAILED`。
  - 断言 `stageFile` 校验 Base64、原始字节 SHA-256、0 字节拒绝（400）、解码超 `16 MiB` 拒绝（413）、15 分钟 TTL 到期返回 `410 EXPIRED`；输入文件不能被 `GET /files/{fileId}` 当作导出文件下载或续期。
  - 断言 `GET /credentials` 仅返回别名与就绪状态，响应正文绝不含口令明文；`GET /endpoints` 返回脱敏地址、`embedSupport` 与获准 `diagnosticViewUrl`；ONVIF 路径允许 `.`（如 `/onvif/device_service.cgi`）并拒绝 `..`。
- [ ] **Step 2: Run test to verify it fails**
  - Run: `mvn -B -Dmaven.compiler.release=17 -Dtest=V2FileStoreTest test`
- [ ] **Step 3: Implement `AtomicJsonFile`, `V2FileStore`, `StagedFileStore`, `DeploymentPolicy`**
- [ ] **Step 4: Run test to verify it passes**
  - Run: `mvn -B -Dmaven.compiler.release=17 -Dtest=V2FileStoreTest test`
- [ ] **Step 5: Commit**
  - `git commit -m "feat(v2): add atomic v2 file store, staged files and deployment policy"`

### Task 3: 幂等账本、异步操作引擎与崩溃收敛（`operation`, `byRequest`, `operations`）

**Files:**
- Create: `src/main/java/io/github/lunasaw/devicesimulator/v2/engine/IdempotencyLedger.java`
- Create: `src/main/java/io/github/lunasaw/devicesimulator/v2/engine/OperationEngine.java`
- Create: `src/main/java/io/github/lunasaw/devicesimulator/v2/engine/RevisionGuard.java`
- Test: `src/test/java/io/github/lunasaw/devicesimulator/v2/engine/OperationEngineTest.java`

**Interfaces:**
- Consumes: `V2FileStore`, `StrictJson`, `CursorCodec`
- Produces: `OperationEngine.submit(RequestContext, String action, List<DS2Target> targets, Function<OpHandle, OpOutcome> work)`、`OperationEngine.getOperation(opId)`、`OperationEngine.getByRequest(requestId)`、`OperationEngine.listOperations(filter, limit, cursor)`、`RevisionGuard.requireMatch(expectedIfMatch, actualRevision, diffSupplier)`

- [ ] **Step 1: Write the failing test** (`OperationEngineTest`)
  - 断言首次写入返回 `202 DS2Receipt(state=ACCEPTED)`；同键同内容（对象键乱序/空白差异）并发或顺序重放返回同一 `operationId` 与当前进度；同键异参返 `409 IDEMPOTENCY_CONFLICT`；已执行键再发 `PREVIEW` 返 `409 IDEMPOTENCY_CONFLICT`。
  - 断言发 202 前被 400/403/412/422/428 拒绝不占用该 `Idempotency-Key`（修正参数后可复用同键成功受理）。
  - **Review Focus #1**：写入未完成操作后重新实例化 `OperationEngine`（模拟进程崩溃重启），断言遗留 `ACCEPTED`/`RUNNING` 均被收敛为 `state=UNCONFIRMED` + `issue=INTERRUPTED`，不会重新触发任务体。
  - 断言 `RevisionGuard` 版本不符返 `412 STALE_REVISION` 并附当前版本号与脱敏字段差异。
- [ ] **Step 2: Run test to verify it fails**
  - Run: `mvn -B -Dmaven.compiler.release=17 -Dtest=OperationEngineTest test`
- [ ] **Step 3: Implement `IdempotencyLedger`, `OperationEngine`, `RevisionGuard`**
- [ ] **Step 4: Run test to verify it passes**
  - Run: `mvn -B -Dmaven.compiler.release=17 -Dtest=OperationEngineTest test`
- [ ] **Step 5: Commit**
  - `git commit -m "feat(v2): implement idempotency ledger, async operation engine and revision guard"`

### Task 4: 预览计划引擎、实例信息、系统设置与备份恢复（`instance`, `capabilities`, `allocations`, `settings`, `configureSettings`, `applySettings`, `backups`, `backup`, `restore`, `deleteBackup`）

**Files:**
- Create: `src/main/java/io/github/lunasaw/devicesimulator/v2/engine/PlanEngine.java`
- Create: `src/main/java/io/github/lunasaw/devicesimulator/v2/runtime/InstanceRuntime.java`
- Create: `src/main/java/io/github/lunasaw/devicesimulator/v2/runtime/SettingsService.java`
- Create: `src/main/java/io/github/lunasaw/devicesimulator/v2/store/BackupManager.java`
- Create: `src/main/java/io/github/lunasaw/devicesimulator/v2/runtime/CapabilityCatalog.java`
- Test: `src/test/java/io/github/lunasaw/devicesimulator/v2/runtime/SettingsAndBackupTest.java`

**Interfaces:**
- Consumes: `OperationEngine`, `RevisionGuard`, `V2FileStore`, `DeploymentPolicy`
- Produces: `PlanEngine.preview/verifyAndConsume`、`PlanEngine.listAllocations(planId, limit, cursor)`、`InstanceRuntime`（`instanceId`/`runId`/`instanceRevision`/全局写栅栏）、`SettingsService`、`BackupManager`、`CapabilityCatalog`

- [ ] **Step 1: Write the failing test** (`SettingsAndBackupTest`)
  - 断言 `configureSettings` 支持 `PREVIEW` → `EXECUTE(LATER|NOW)`；`applySettings` 在 `If-Match` 与正文 `revision` 不一致时返 `400 INVALID_INPUT`；模拟应用失败时回滚至原 `active` 并提升新 `revision`（`effect=ROLLED_BACK`）。
  - **Review Focus #2**：`backup` 排除凭据与运行态；`restore` 预览不要求 `If-Match`（绑定当前 `instanceRevision` 与受影响对象清单），缺计划/确认返 `428 PLAN_REQUIRED`，预览后若修改设置导致 `instanceRevision` 变化再执行原 `planId` 返 `409 STALE_PLAN`；合法恢复原子替换目录并递增运行态校验，模拟解压/切换失败时切回原目录并返回 `RESTORE_FAILED`。
  - 断言 `GET /capabilities` 无目标返回全量动作目录，按协议版本/网络模式返回诚实分级（如 GB 2011 / ONVIF M 标 `UNVERIFIED`）。
- [ ] **Step 2: Run test to verify it fails**
  - Run: `mvn -B -Dmaven.compiler.release=17 -Dtest=SettingsAndBackupTest test`
- [ ] **Step 3: Implement `PlanEngine`, `InstanceRuntime`, `SettingsService`, `BackupManager`, `CapabilityCatalog` and register M1's 17 routes**
- [ ] **Step 4: Run test to verify it passes**
  - Run: `mvn -B -Dmaven.compiler.release=17 -Dtest=SettingsAndBackupTest test`
- [ ] **Step 5: Commit**
  - `git commit -m "feat(v2): add plan engine, instance runtime, settings and atomic backup/restore"`

### Task 5: `sim v2` CLI 壳与退出码框架

**Files:**
- Create: `src/main/java/io/github/lunasaw/devicesimulator/v2/cli/V2CliCatalog.java`
- Create: `src/main/java/io/github/lunasaw/devicesimulator/v2/cli/V2HttpClient.java`
- Create: `src/main/java/io/github/lunasaw/devicesimulator/v2/cli/V2Waiter.java`
- Create: `src/main/java/io/github/lunasaw/devicesimulator/v2/cli/V2Cli.java`
- Modify: `src/main/java/io/github/lunasaw/devicesimulator/gb/SingleGbMain.java`
- Modify: `src/main/java/io/github/lunasaw/devicesimulator/web/SimulatorCli.java`
- Test: `src/test/java/io/github/lunasaw/devicesimulator/v2/cli/V2CliFoundationTest.java`

**Interfaces:**
- Consumes: `ControlServer` instance file (`port`, `runId`, `token`), `/sim/v2/*` HTTP API
- Produces: `V2Cli.execute(String[] args)`（返回退出码 0/2/3/4/5/6/7）

- [ ] **Step 1: Write the failing test** (`V2CliFoundationTest`)
  - 断言 `sim v2 instance` 返回退出码 0 及合法 JSON；实例不可达返回退出码 3 与固定 JSON `{"exitCode":3,"message":"..."}`。
  - 断言布尔参数省略值拒绝（退出码 2），`--preview` 与 `--execute` 互斥（退出码 2），不可执行计划退出码 4，`--async` 受理退出码 7，超时退出码 5，带残留的停止/恢复操作退出码 6。
  - 断言 `sim v2 wait --operationId <id> --for terminal` 轮询至终态并返回最终 `DS2Operation`。
- [ ] **Step 2: Run test to verify it fails**
  - Run: `mvn -B -Dmaven.compiler.release=17 -Dtest=V2CliFoundationTest test`
- [ ] **Step 3: Implement `V2Cli*` and wire `"v2"` dispatch in `SingleGbMain`/`SimulatorCli`**
- [ ] **Step 4: Run M1 full test suite**
  - Run: `mvn -B -Dmaven.compiler.release=17 -Dtest="io.github.lunasaw.devicesimulator.v2.**" test`
  - Expected: PASS (M1 17 ops + CLI shell green)
- [ ] **Step 5: Commit**
  - `git commit -m "feat(v2): add sim v2 CLI foundation, waiter and exit code mapping"`

---

## Milestone 2: 场景管理、三类全局模板、设备分组、身份与端口资源池（22 ops）

**覆盖操作（22）**：`resolve`、`workspace`、`demo`、`resetDemo`、`scenes`、`scene`、`createScene`、`editScene`、`importScene`、`copyScene`、`runScene`、`deleteScene`、`groups`、`createGroup`、`editGroup`、`deleteGroup`、`templates`、`template`、`createTemplate`、`copyTemplate`、`editTemplate`、`deleteTemplate`

### Task 6: 实例级身份分配器与网络/端口资源登记簿

**Files:**
- Create: `src/main/java/io/github/lunasaw/devicesimulator/v2/runtime/IdentityAllocator.java`
- Create: `src/main/java/io/github/lunasaw/devicesimulator/v2/runtime/ResourceRegistry.java`
- Test: `src/test/java/io/github/lunasaw/devicesimulator/v2/runtime/IdentityAndResourceTest.java`

**Interfaces:**
- Consumes: `SettingsService`, `DeploymentPolicy`
- Produces: `IdentityAllocator.allocate/validateUnique/previewSequence`、`ResourceRegistry.reserve/release/checkConflicts/listPorts`（覆盖 `SHARED_IP`/`DEDICATED_IP`/`SHARED_LISTENER`）

- [ ] **Step 1: Write the failing test** (`IdentityAndResourceTest`)
  - 断言 20 位国标编码保留前导零、本地单播 MAC、ONVIF UUID、序列号跨场景全局唯一；手动冲突返回冲突归属（`owner`）。
  - 断言 `SHARED_IP` 自动端口优先复用上次有效端口，`DEDICATED_IP` 校验本机 IP 与通配冲突，`SHARED_LISTENER` 引用计数归零才释放公共监听。
- [ ] **Step 2: Run test to verify it fails**
  - Run: `mvn -B -Dmaven.compiler.release=17 -Dtest=IdentityAndResourceTest test`
- [ ] **Step 3: Implement `IdentityAllocator` and `ResourceRegistry`**
- [ ] **Step 4: Run test to verify it passes**
  - Run: `mvn -B -Dmaven.compiler.release=17 -Dtest=IdentityAndResourceTest test`
- [ ] **Step 5: Commit**
  - `git commit -m "feat(v2): add instance identity allocator and network resource registry"`

### Task 7: 场景生命周期、内置场景模板、体验隔离、复制与导入（12 ops）

**Files:**
- Create: `src/main/java/io/github/lunasaw/devicesimulator/v2/domain/SceneService.java`
- Create: `src/main/java/io/github/lunasaw/devicesimulator/v2/domain/SceneTemplates.java`
- Create: `src/main/java/io/github/lunasaw/devicesimulator/v2/domain/SceneRemapper.java`
- Test: `src/test/java/io/github/lunasaw/devicesimulator/v2/domain/SceneServiceTest.java`

**Interfaces:**
- Consumes: `V2FileStore`, `OperationEngine`, `PlanEngine`, `SettingsService`, `IdentityAllocator`, `ResourceRegistry`, `StagedFileStore`
- Produces: `SceneService`（12 个操作：`scenes`/`scene`/`createScene`/`editScene`/`importScene`/`copyScene`/`runScene`/`deleteScene`/`demo`/`resetDemo`/`resolve`/`workspace`）

- [ ] **Step 1: Write the failing test** (`SceneServiceTest`)
  - 断言 11 类内置场景模板（`EMPTY`..`LOAD`）创建初始停止；`editScene` 的 `autoStart` 与 `settings.autoStartSceneIds` 双向同步并校验关联版本。
  - 断言 `copyScene` 与 `importScene` 均支持 `REALLOCATE`（默认，重分配身份与端口并重映射分组/上级/NVR/下级引用）与 `PRESERVE`（带冲突警告保存停止副本，启动 `runScene` 时强检拒绝 `RESOURCE_CONFLICT`）；缺失引用原子拒绝不建半个场景。
  - 断言 `demo` 创建隔离体验场景，`resetDemo` 仅清理体验场景、保留另存长期副本；`deleteScene` 删除默认场景时在预览中列明替代空默认场景，预览后新增受影响会话再执行返 `409 STALE_PLAN`（Review Focus #2）。
  - 断言 `workspace` 仅计已配置日常设备（NVR 计 1 台，排除临时压测设备）；`resolve` 同名返回全部候选及归属。
- [ ] **Step 2: Run test to verify it fails**
  - Run: `mvn -B -Dmaven.compiler.release=17 -Dtest=SceneServiceTest test`
- [ ] **Step 3: Implement `SceneService`, `SceneTemplates`, `SceneRemapper` and register 12 routes**
- [ ] **Step 4: Run test to verify it passes**
  - Run: `mvn -B -Dmaven.compiler.release=17 -Dtest=SceneServiceTest test`
- [ ] **Step 5: Commit**
  - `git commit -m "feat(v2): implement scene lifecycle, copy/import remapping, demo and workspace"`

### Task 8: 全局模板（设备/轨迹/故障）与场景设备分组（10 ops）

**Files:**
- Create: `src/main/java/io/github/lunasaw/devicesimulator/v2/domain/TemplateService.java`
- Create: `src/main/java/io/github/lunasaw/devicesimulator/v2/domain/BuiltInTemplates.java`
- Create: `src/main/java/io/github/lunasaw/devicesimulator/v2/domain/GroupService.java`
- Test: `src/test/java/io/github/lunasaw/devicesimulator/v2/domain/TemplateAndGroupTest.java`

**Interfaces:**
- Consumes: `V2FileStore`, `OperationEngine`, `PlanEngine`, `SceneService`
- Produces: `TemplateService`（6 ops：`templates`/`template`/`createTemplate`/`copyTemplate`/`editTemplate`/`deleteTemplate`）、`GroupService`（4 ops：`groups`/`createGroup`/`editGroup`/`deleteGroup`）

- [ ] **Step 1: Write the failing test** (`TemplateAndGroupTest`)
  - 断言 6 个内置设备模板（`fixed`/`ptz`/`mobile`/`nvr-4`/`nvr-8`/`nvr-16`）只读，`editTemplate`/`deleteTemplate` 操作内置模板返回拒绝，`copyTemplate` 可复制为自定义模板；`TemplateDefaults` 禁止包含凭据、固有身份、分组或场景绑定。
  - 断言 `createGroup`/`editGroup` 拒绝跨场景设备成员；同一设备可属于多个分组；`deleteGroup` 预览列出引用该分组的规则，删除仅移除成员关系不改设备状态。
- [ ] **Step 2: Run test to verify it fails**
  - Run: `mvn -B -Dmaven.compiler.release=17 -Dtest=TemplateAndGroupTest test`
- [ ] **Step 3: Implement `TemplateService`, `BuiltInTemplates`, `GroupService` and register 10 routes**
- [ ] **Step 4: Run M2 test suite**
  - Run: `mvn -B -Dmaven.compiler.release=17 -Dtest="io.github.lunasaw.devicesimulator.v2.**" test`
- [ ] **Step 5: Commit**
  - `git commit -m "feat(v2): add global templates and scene device groups"`

---

## Milestone 3: 模拟设备、多上级、NVR 混合通道、物理状态与独占预览（30 ops）

**覆盖操作（30）**：`devices`、`device`、`createDevice`、`copyDevice`、`configureDevice`、`applyDevice`、`power`、`protocolPower`、`registration`、`clock`、`factoryReset`、`deleteDevice`、`applyTemplate`、`channel`、`channelPower`、`ptz`、`position`、`track`、`importTrack`、`alarms`、`alarm`、`faults`、`injectFault`、`recoverFault`、`segments`、`snapshot`、`openPreview`、`preview`、`previewContent`、`previewLease`

### Task 9: 协议/媒体适配网关 SPI 与默认底座桥接

**Files:**
- Create: `src/main/java/io/github/lunasaw/devicesimulator/v2/adapter/DeviceProtocolGateway.java`
- Create: `src/main/java/io/github/lunasaw/devicesimulator/v2/adapter/PreviewStreamGateway.java`
- Create: `src/main/java/io/github/lunasaw/devicesimulator/v2/adapter/DefaultDeviceProtocolGateway.java`
- Create: `src/main/java/io/github/lunasaw/devicesimulator/v2/adapter/DefaultPreviewStreamGateway.java`
- Test: `src/test/java/io/github/lunasaw/devicesimulator/v2/adapter/AdapterContractTest.java`

**Interfaces:**
- Consumes: 既有 `GbBindings`, `OnvifBinding`, `DeviceMedia`, `RtspServer`
- Produces: 可在单元测试中整体替换的 `DeviceProtocolGateway`（启动/停止单协议、单绑定注册/注销/保活、代次隔离回调）与 `PreviewStreamGateway`（JPEG 快照、fMP4/WAV 流打开与释放）

- [ ] **Step 1: Write the failing test** (`AdapterContractTest`)
  - 断言网关按 `generation` 隔离旧代回调，停止单一协议不影响另一协议，单绑定注销进入 `MANUAL_OFF` 且不波及同设备其他绑定。
- [ ] **Step 2: Run test to verify it fails**
  - Run: `mvn -B -Dmaven.compiler.release=17 -Dtest=AdapterContractTest test`
- [ ] **Step 3: Implement SPI interfaces and default adapters wrapping existing `gb/`/`onvif/`/`media/`**
- [ ] **Step 4: Run test to verify it passes**
  - Run: `mvn -B -Dmaven.compiler.release=17 -Dtest=AdapterContractTest test`
- [ ] **Step 5: Commit**
  - `git commit -m "feat(v2): define device protocol and preview stream adapter SPI"`

### Task 10: 设备 CRUD、局部补丁、`saved`/`active` 回滚与模板应用（7 ops）

**Files:**
- Create: `src/main/java/io/github/lunasaw/devicesimulator/v2/domain/DeviceService.java`
- Create: `src/main/java/io/github/lunasaw/devicesimulator/v2/domain/DevicePatchMerger.java`
- Test: `src/test/java/io/github/lunasaw/devicesimulator/v2/domain/DeviceConfigLifecycleTest.java`

**Interfaces:**
- Consumes: `SceneService`, `TemplateService`, `IdentityAllocator`, `ResourceRegistry`, `OperationEngine`, `PlanEngine`, `DeviceProtocolGateway`
- Produces: `devices`/`device`/`createDevice`/`copyDevice`/`configureDevice`/`applyDevice`/`applyTemplate`

- [ ] **Step 1: Write the failing test** (`DeviceConfigLifecycleTest`)
  - 断言内置模板最小 `createDevice` 省略 `planId`（仍传 `EXECUTE`）直接生效；指定手动端口/外部目标/自定义模板缺 `planId` 返 `428 PLAN_REQUIRED`；保存成功但开机或单绑定注册失败保留 `deviceId` 并分段返回 `SAVE`/`START`/`REGISTER`。
  - 断言 `uppers[].peerId` 重复返 `400 INVALID_INPUT`；调换 `uppers` 顺序或改参数保持原 `bindingId` 稳定；`DevicePatch` 禁止改设备类型和固有身份；局部补丁（`DS2MediaPatch`/`DS2ArchivePatch`/`DS2ClockPatch`）保留未传子字段。
  - **Review Focus #3**：`configureDevice(NOW)` 或 `applyDevice` 失败时回滚至原 `active` 并以 **递增新 `revision`** 落盘，旧版本再次提交返回 `412 STALE_REVISION`；`applyDevice` 头与正文 `revision` 不一致返 `400 INVALID_INPUT`。
  - 断言 `applyTemplate` 按 `DS2PersistentFaultScope` 拒绝 `SESSION`（P0-3），对设备/轨迹模板传 `faultScope` 拒绝；更新/删除模板不影响已应用设备。
- [ ] **Step 2: Run test to verify it fails**
  - Run: `mvn -B -Dmaven.compiler.release=17 -Dtest=DeviceConfigLifecycleTest test`
- [ ] **Step 3: Implement `DeviceService` (CRUD/config/template) and `DevicePatchMerger`**
- [ ] **Step 4: Run test to verify it passes**
  - Run: `mvn -B -Dmaven.compiler.release=17 -Dtest=DeviceConfigLifecycleTest test`
- [ ] **Step 5: Commit**
  - `git commit -m "feat(v2): implement device CRUD, partial patches, rollback and template apply"`

### Task 11: 设备电源、单协议启停、多上级注册、校时、恢复出厂与删除（6 ops）

**Files:**
- Modify: `src/main/java/io/github/lunasaw/devicesimulator/v2/domain/DeviceService.java`
- Test: `src/test/java/io/github/lunasaw/devicesimulator/v2/domain/DevicePowerAndBindingTest.java`

**Interfaces:**
- Produces: `power`/`protocolPower`/`registration`/`clock`/`factoryReset`/`deleteDevice`

- [ ] **Step 1: Write the failing test** (`DevicePowerAndBindingTest`)
  - 断言 `registration(UNREGISTER)` 将指定 `bindingId` 置为 `MANUAL_OFF` 抑制自动重连，同设备另一上级与 ONVIF 不受影响；ONVIF-only 设备调 `registration` 拒绝；`power(START)` 在存在生效 `POWER_LOSS` 故障时返 `409 BUSY` 并指向 `faultId`。
  - 断言 `clock` 仅更新该设备时钟偏移，不影响轨迹计时与其他设备；`factoryReset` 保留对象 ID 与固有身份、撤销自定义绑定/规则/预置位并保持关机（预览后新增会话再执行返 `409 STALE_PLAN`）。
  - 断言删除仍被同场景 NVR 引用的 IPC 在预览标不可执行并拒绝执行。
- [ ] **Step 2: Run test to verify it fails**
  - Run: `mvn -B -Dmaven.compiler.release=17 -Dtest=DevicePowerAndBindingTest test`
- [ ] **Step 3: Implement power, protocolPower, registration, clock, factoryReset and deleteDevice**
- [ ] **Step 4: Run test to verify it passes**
  - Run: `mvn -B -Dmaven.compiler.release=17 -Dtest=DevicePowerAndBindingTest test`
- [ ] **Step 5: Commit**
  - `git commit -m "feat(v2): add device power, protocol/binding lifecycle, clock, reset and delete"`

### Task 12: 通道状态、NVR 混合源、共享云台、报警、轨迹与受控故障（11 ops）

**Files:**
- Create: `src/main/java/io/github/lunasaw/devicesimulator/v2/domain/ChannelService.java`
- Create: `src/main/java/io/github/lunasaw/devicesimulator/v2/domain/PhysicalStateService.java`
- Create: `src/main/java/io/github/lunasaw/devicesimulator/v2/domain/FaultService.java`
- Test: `src/test/java/io/github/lunasaw/devicesimulator/v2/domain/ChannelAndPhysicalStateTest.java`

**Interfaces:**
- Consumes: `DeviceService`, `StagedFileStore`, `CameraHead`（扩展巡航/扫描/超时停止）
- Produces: `channel`/`channelPower`/`ptz`/`position`/`track`/`importTrack`/`alarms`/`alarm`/`faults`/`injectFault`/`recoverFault`

- [ ] **Step 1: Write the failing test** (`ChannelAndPhysicalStateTest`)
  - **Review Focus #4 (NVR 部分)**：NVR `IPC` 通道 `access=DIRECT` 共享源 IPC 状态且源离线时禁强制在线；`access=ONVIF_RTSP` 在 `SETUP` 失败时 `ChannelState.sourceStages` 精确标明失败阶段与未执行后续阶段，不退回 `DIRECT`/`BUILTIN`。
  - 断言 `ptz` 串行队列处理 `MOVE`（带 `timeoutMs` 归零）、`GOTO`、`SAVE_PRESET`/`CALL_PRESET`/`CRUISE`/`SCAN`，无能力通道拒绝且姿态不变。
  - 断言 `importTrack` 接受 JSON 与 4 列 CSV（`longitude,latitude,altitudeM,dwellSeconds`），越界坐标拒绝不覆盖原值；`track` 推进 `pointIndex`（0 起）并遵守 `ONCE`/`LOOP`/`PING_PONG`。
  - 断言 `alarm` 按目标记录 `deliveries`（`SENT`/`CONFIRMED`/`UNCONFIRMED`），不含旧冗余字段 `notifications`；`injectFault` 拒绝 `SESSION` 落盘，并存多故障逐项独立 `recoverFault`。
- [ ] **Step 2: Run test to verify it fails**
  - Run: `mvn -B -Dmaven.compiler.release=17 -Dtest=ChannelAndPhysicalStateTest test`
- [ ] **Step 3: Implement `ChannelService`, `PhysicalStateService`, `FaultService` and register 11 routes**
- [ ] **Step 4: Run test to verify it passes**
  - Run: `mvn -B -Dmaven.compiler.release=17 -Dtest=ChannelAndPhysicalStateTest test`
- [ ] **Step 5: Commit**
  - `git commit -m "feat(v2): add NVR hybrid channels, shared PTZ, alarms, trajectory and faults"`

### Task 13: 模拟录像索引、瞬态快照与独占视听预览（6 ops）

**Files:**
- Create: `src/main/java/io/github/lunasaw/devicesimulator/v2/lab/PreviewService.java`
- Create: `src/main/java/io/github/lunasaw/devicesimulator/v2/domain/RecordingIndexService.java`
- Test: `src/test/java/io/github/lunasaw/devicesimulator/v2/lab/PreviewAndRecordingTest.java`

**Interfaces:**
- Consumes: `DeviceService`, `ChannelService`, `PreviewStreamGateway`
- Produces: `segments`/`snapshot`/`openPreview`/`preview`/`previewContent`/`previewLease`

- [ ] **Step 1: Write the failing test** (`PreviewAndRecordingTest`)
  - 断言 `segments` 将录像窗口合并减去 `gaps` 后与请求左闭右开区间求交，空交集返回 `[]`。
  - 断言 `snapshot` 返回瞬态 JPEG（不落盘、不发协议点播），离线通道拒绝。
  - **Review Focus #4 (Preview 部分)**：`openPreview` 绑定 `viewId` 与 30s 租约；`preview` 与 `previewContent` 强制传 `viewId`，跨视图访问返 `403 TARGET_DENIED`，过期返 `410 EXPIRED`；`previewContent` 返回 `video/mp4` + `X-DS-Media-Codec`（或 `audio/mp4`/`audio/wav`）；`RECEIVER` 模式无解码帧时返回 `UNAVAILABLE`/`OPENING`，不回退截图。
- [ ] **Step 2: Run test to verify it fails**
  - Run: `mvn -B -Dmaven.compiler.release=17 -Dtest=PreviewAndRecordingTest test`
- [ ] **Step 3: Implement `RecordingIndexService` and `PreviewService` and register 6 routes**
- [ ] **Step 4: Run M3 test suite**
  - Run: `mvn -B -Dmaven.compiler.release=17 -Dtest="io.github.lunasaw.devicesimulator.v2.**" test`
- [ ] **Step 5: Commit**
  - `git commit -m "feat(v2): implement recording segments, transient snapshot and exclusive fMP4/WAV preview"`

---

## Milestone 4: 测试端管理、本地上下级/客户端运行时、发现与关系图（11 ops）

**覆盖操作（11）**：`peers`、`peer`、`createPeer`、`configurePeer`、`applyPeer`、`peerPower`、`lowerRegistration`、`deletePeer`、`registrations`、`discover`、`relations`

### Task 14: Peer 协议运行时 SPI 与测试端配置/生命周期（8 ops）

**Files:**
- Create: `src/main/java/io/github/lunasaw/devicesimulator/v2/adapter/PeerProtocolGateway.java`
- Create: `src/main/java/io/github/lunasaw/devicesimulator/v2/adapter/DefaultPeerProtocolGateway.java`
- Create: `src/main/java/io/github/lunasaw/devicesimulator/v2/peer/PeerService.java`
- Test: `src/test/java/io/github/lunasaw/devicesimulator/v2/peer/PeerServiceTest.java`

**Interfaces:**
- Consumes: `SceneService`, `DeviceService`, `DeploymentPolicy`, `ResourceRegistry`, `OperationEngine`, `PlanEngine`, 既有 `SipLabPeer`/`OnvifClient`/`Discovery`
- Produces: `peers`/`peer`/`createPeer`/`configurePeer`/`applyPeer`/`peerPower`/`lowerRegistration`/`deletePeer`

- [ ] **Step 1: Write the failing test** (`PeerServiceTest`)
  - 断言 `createPeer` 本地角色默认停止；外部目标（`source=EXTERNAL`）拒绝本地自动应答/`autoStart`/宿主机网络参数，`peerPower` 拒绝外部目标；外部 ONVIF `address` 校验允许 `.` 且拒绝 `..` 及未获准网段。
  - 断言 `GB_LOWER` 支持 `sharedSources` 映射与多上级 `bindings`，`lowerRegistration` 按 `(peerId, bindingId)` 独立注册/注销/停心跳；`configurePeer` 不可更换角色或来源，共享收缩仅中断取消授权的会话；`applyPeer` 校验头与正文 `revision` 一致；仍被引用的测试端拒绝 `deletePeer`。
- [ ] **Step 2: Run test to verify it fails**
  - Run: `mvn -B -Dmaven.compiler.release=17 -Dtest=PeerServiceTest test`
- [ ] **Step 3: Implement `PeerProtocolGateway`, `DefaultPeerProtocolGateway` and `PeerService`**
- [ ] **Step 4: Run test to verify it passes**
  - Run: `mvn -B -Dmaven.compiler.release=17 -Dtest=PeerServiceTest test`
- [ ] **Step 5: Commit**
  - `git commit -m "feat(v2): implement local/external peers, GB lower bindings and gateway SPI"`

### Task 15: 注册证据查询、ONVIF 发现与配对关系图（3 ops）

**Files:**
- Create: `src/main/java/io/github/lunasaw/devicesimulator/v2/peer/RelationService.java`
- Test: `src/test/java/io/github/lunasaw/devicesimulator/v2/peer/RelationAndDiscoveryTest.java`

**Interfaces:**
- Consumes: `PeerService`, `DeviceService`, `DeploymentPolicy`, `PeerProtocolGateway`
- Produces: `registrations`/`discover`/`relations`

- [ ] **Step 1: Write the failing test** (`RelationAndDiscoveryTest`)
  - 断言 `registrations` 对 `GB_UPPER` 列出已知设备/下级注册与心跳证据，对 `GB_LOWER` 按上级列出绑定。
  - 断言 `discover` 仅允许就绪本地 `ONVIF_CLIENT` 对获准 `targetRef` 发起，返回发现端点且不自动扩展部署访问范围或隐式鉴权。
  - 断言 `relations` 按方向（GB: 设备/下级→上级；ONVIF: 客户端→设备）返回实有关系与 `includeCandidates=true` 候选，保留 `FAILED`/`EXPIRED`/`OFFLINE` 边，绝不发送任何协议命令。
- [ ] **Step 2: Run test to verify it fails**
  - Run: `mvn -B -Dmaven.compiler.release=17 -Dtest=RelationAndDiscoveryTest test`
- [ ] **Step 3: Implement `RelationService` and register 3 routes**
- [ ] **Step 4: Run M4 test suite**
  - Run: `mvn -B -Dmaven.compiler.release=17 -Dtest="io.github.lunasaw.devicesimulator.v2.**" test`
- [ ] **Step 5: Commit**
  - `git commit -m "feat(v2): add peer registrations, ONVIF discovery and pairing relations"`

---

## Milestone 5: 协议实验室、信令与媒体会话、订阅、时间线与录制提取（29 ops）

**覆盖操作（29）**：`labs`、`labView`、`openLab`、`quickPair`、`closeLab`、`labExternalView`、`query`、`queryResult`、`remotePtz`、`remoteDevice`、`play`、`localPlayback`、`sessions`、`session`、`playbackControl`、`stopSession`、`subscribe`、`subscriptions`、`subscriptionControl`、`notifications`、`timeline`、`evidence`、`startCapture`、`captures`、`capture`、`stopCapture`、`noteManualStep`、`extract`、`exportHistory`

### Task 16: 场景单调时间线、证据详情与多标签实验室（8 ops）

**Files:**
- Create: `src/main/java/io/github/lunasaw/devicesimulator/v2/lab/TimelineService.java`
- Create: `src/main/java/io/github/lunasaw/devicesimulator/v2/lab/LabService.java`
- Test: `src/test/java/io/github/lunasaw/devicesimulator/v2/lab/LabAndTimelineTest.java`

**Interfaces:**
- Consumes: `SceneService`, `DeviceService`, `PeerService`, `PreviewService`, `DeploymentPolicy`, `OperationEngine`
- Produces: `timeline`/`evidence`/`labs`/`labView`/`openLab`/`quickPair`/`closeLab`/`labExternalView` + 内部 `TimelineService.append(EventRecord)`

- [ ] **Step 1: Write the failing test** (`LabAndTimelineTest`)
  - 断言空场景 `timeline` 返回 `items=[]`, `earliestSeq=0`, `lastSeq=0`, `nextAfter=0` 且省略 `fromTime`/`toTime`；裁剪后返回 `history=PARTIAL|EXPIRED` 与可用边界；`waitMs` 在新事件到来时即时唤醒；跨 `runId` 游标无效。
  - 断言 `openLab` 按 `(viewId, sceneId, protocol, initiator, responder, channelId)` 复用标签，角色冲突拒绝；`quickPair` 显式准备本地对端不自动注册；`closeLab` 仅释放本视图 `previewIds` 不停后台会话/故障；`labExternalView` 仅允许外部对端所属视图同步粗粒度状态，本地对端拒绝（P0-1）。
- [ ] **Step 2: Run test to verify it fails**
  - Run: `mvn -B -Dmaven.compiler.release=17 -Dtest=LabAndTimelineTest test`
- [ ] **Step 3: Implement `TimelineService` and `LabService` and register 8 routes**
- [ ] **Step 4: Run test to verify it passes**
  - Run: `mvn -B -Dmaven.compiler.release=17 -Dtest=LabAndTimelineTest test`
- [ ] **Step 5: Commit**
  - `git commit -m "feat(v2): implement monotonic scene timeline, evidence and multi-tab protocol lab"`

### Task 17: 协议查询、远端云台/设备控制与订阅通知（8 ops）

**Files:**
- Create: `src/main/java/io/github/lunasaw/devicesimulator/v2/lab/LabSignalingService.java`
- Create: `src/main/java/io/github/lunasaw/devicesimulator/v2/lab/SubscriptionService.java`
- Test: `src/test/java/io/github/lunasaw/devicesimulator/v2/lab/LabSignalingAndSubscriptionTest.java`

**Interfaces:**
- Consumes: `LabService`, `TimelineService`, `PeerProtocolGateway`, `DeviceService`, `ChannelService`, `PlanEngine`
- Produces: `query`/`queryResult`/`remotePtz`/`remoteDevice`/`subscribe`/`subscriptions`/`subscriptionControl`/`notifications`

- [ ] **Step 1: Write the failing test** (`LabSignalingAndSubscriptionTest`)
  - 断言 `query(CATALOG)` 严格按当前上级授权过滤（未共享通道不可见），`query(RECORDINGS)` 必填时间窗；`queryResult` 按 `complete` 区分对端缺批与本地分页，拒绝非查询类 `operationId`。
  - 断言 `remotePtz` 未共享通道返 `403 NOT_SHARED`、枪机拒绝；`remoteDevice` 仅允许本地受控设备且需预览+确认（`PC`）。
  - 断言 `subscribe` 建立独立租约，退订或到期后不再产生该租约新通知但保留历史；`notifications` 校验 `after` 与 `cursor` 互斥（同传返 `400 INVALID_INPUT`）。
- [ ] **Step 2: Run test to verify it fails**
  - Run: `mvn -B -Dmaven.compiler.release=17 -Dtest=LabSignalingAndSubscriptionTest test`
- [ ] **Step 3: Implement `LabSignalingService` and `SubscriptionService` and register 8 routes**
- [ ] **Step 4: Run test to verify it passes**
  - Run: `mvn -B -Dmaven.compiler.release=17 -Dtest=LabSignalingAndSubscriptionTest test`
- [ ] **Step 5: Commit**
  - `git commit -m "feat(v2): add lab queries, remote PTZ/device control and subscriptions"`

### Task 18: 5 阶段媒体会话观测、本地回放与精确释放（6 ops）

**Files:**
- Create: `src/main/java/io/github/lunasaw/devicesimulator/v2/adapter/MediaSessionGateway.java`
- Create: `src/main/java/io/github/lunasaw/devicesimulator/v2/adapter/DefaultMediaSessionGateway.java`
- Create: `src/main/java/io/github/lunasaw/devicesimulator/v2/lab/SessionService.java`
- Test: `src/test/java/io/github/lunasaw/devicesimulator/v2/lab/MediaSessionServiceTest.java`

**Interfaces:**
- Consumes: `LabService`, `TimelineService`, `RecordingIndexService`, `StagedFileStore`, `PreviewService`, `MediaSessionGateway`
- Produces: `play`/`localPlayback`/`sessions`/`session`/`playbackControl`/`stopSession`

- [ ] **Step 1: Write the failing test** (`MediaSessionServiceTest`)
  - 断言 5 阶段状态机 `SIGNAL → SEND → FIRST_PACKET → DECODE → PRESENT`：
    - 可观测接收端在 `observationMs` 内 0 包 → `FIRST_PACKET=TIMEOUT`、`DECODE=NOT_STARTED`、`PRESENT=UNCONFIRMED`；
    - 不可观测接收端 → `FIRST_PACKET=UNCONFIRMED` 且响应中**省略** `receiver` 计数；
    - `SIGNAL_ONLY` → 媒体阶段 `SKIPPED`；
    - `BROADCAST` 单向、`TALK` 双向分列收发字节与 dBFS；
    - `playbackControl` 定位落入缺口或越界拒绝且原游标不变；
    - `stopSession` 仅停止指定 `sessionId`，保留原始超时证据并独立记录 `cleanup(local, remote)`；未知 `sessionId` 返 404 不视为已释放；`localPlayback` 不发协议请求、下载完成后写入 `session.fileId`。
- [ ] **Step 2: Run test to verify it fails**
  - Run: `mvn -B -Dmaven.compiler.release=17 -Dtest=MediaSessionServiceTest test`
- [ ] **Step 3: Implement `MediaSessionGateway`, `DefaultMediaSessionGateway`, `SessionService` and register 6 routes**
- [ ] **Step 4: Run test to verify it passes**
  - Run: `mvn -B -Dmaven.compiler.release=17 -Dtest=MediaSessionServiceTest test`
- [ ] **Step 5: Commit**
  - `git commit -m "feat(v2): implement 5-stage media session observation, local playback and stop"`

### Task 19: 调试录制、外部人工步骤标注与只读用例提取/导出（7 ops）

**Files:**
- Create: `src/main/java/io/github/lunasaw/devicesimulator/v2/lab/CaptureService.java`
- Create: `src/main/java/io/github/lunasaw/devicesimulator/v2/lab/ExtractService.java`
- Test: `src/test/java/io/github/lunasaw/devicesimulator/v2/lab/CaptureAndExtractTest.java`

**Interfaces:**
- Consumes: `LabService`, `OperationEngine`, `TimelineService`, `StagedFileStore`
- Produces: `startCapture`/`captures`/`capture`/`stopCapture`/`noteManualStep`/`extract`/`exportHistory`

- [ ] **Step 1: Write the failing test** (`CaptureAndExtractTest`)
  - 断言 `startCapture`..`stopCapture` 仅收录对应 `labId`+`viewId` 主动操作，绝不混入心跳或其他标签操作；停止录制不中断活动媒体会话。
  - 断言 `noteManualStep` 保留 `owner=MANUAL`、`PRESENT=UNCONFIRMED`，拒绝正文含凭据或令牌字段。
  - 断言 `extract` 为纯只读操作（不发协议请求、不占幂等键），按 `seq` 顺序还原 `parameters`（带 `location`、JSON Pointer `key`、原始 `type`），历史超时留在 `observed`、预期放在 `suggestions`；缺历史返 `PARTIAL`/`MISSING` 不猜参数；`exportHistory` 生成脱敏 JSON `fileId`。
- [ ] **Step 2: Run test to verify it fails**
  - Run: `mvn -B -Dmaven.compiler.release=17 -Dtest=CaptureAndExtractTest test`
- [ ] **Step 3: Implement `CaptureService` and `ExtractService` and register 7 routes**
- [ ] **Step 4: Run M5 test suite**
  - Run: `mvn -B -Dmaven.compiler.release=17 -Dtest="io.github.lunasaw.devicesimulator.v2.**" test`
- [ ] **Step 5: Commit**
  - `git commit -m "feat(v2): add lab capture, manual step notes, read-only extract and history export"`

---

## Milestone 6: 测试中心——批量生成/导入、规则、单实例压测与兼容性验证（14 ops）

**覆盖操作（14）**：`batch`、`recipes`、`saveRecipe`、`editRecipe`、`deleteRecipe`、`exportInventory`、`startPressure`、`checkCompatibility`、`tasks`、`task`、`taskItems`、`metrics`、`stopTask`、`retryItems`

### Task 20: 表格安全编解码（CSV/无宏 XLSX）、规则管理与批量任务（6 ops）

**Files:**
- Create: `src/main/java/io/github/lunasaw/devicesimulator/v2/store/TabularCodec.java`
- Create: `src/main/java/io/github/lunasaw/devicesimulator/v2/task/RecipeService.java`
- Create: `src/main/java/io/github/lunasaw/devicesimulator/v2/task/BatchService.java`
- Test: `src/test/java/io/github/lunasaw/devicesimulator/v2/task/BatchAndRecipeTest.java`

**Interfaces:**
- Consumes: `StagedFileStore`, `SceneService`, `DeviceService`, `TemplateService`, `IdentityAllocator`, `PlanEngine`, `OperationEngine`
- Produces: `TabularCodec`（CSV + 禁宏/禁公式/防 XXE XLSX 读写）、`recipes`/`saveRecipe`/`editRecipe`/`deleteRecipe`/`batch`/`exportInventory`

- [ ] **Step 1: Write the failing test** (`BatchAndRecipeTest`)
  - 断言 `TabularCodec` 拒绝重复列、重复 `rowId`、XLSX 含 `vbaProject.bin` 或公式 `<f>`；20 位国标编码全按文本保留前导零。
  - 断言 `batch(GENERATE)` 支持内联或 `(recipeId, recipeRevision)` 互斥输入，按 `populations` 扁平化 `ordinal` 校验 `links(nvrOrdinal, ipcOrdinal, channelId)` 槽位唯一性与溢出；`batch(IMPORT)` 预览报错精确到 `row`/`rowId`；`batch(DELETE)` 需 `X-DS-Confirm: YES`。
  - 断言 `exportInventory` 导出可移植清单（不含凭据、登录态或场景包）。
- [ ] **Step 2: Run test to verify it fails**
  - Run: `mvn -B -Dmaven.compiler.release=17 -Dtest=BatchAndRecipeTest test`
- [ ] **Step 3: Implement `TabularCodec`, `RecipeService`, `BatchService` and register 6 routes**
- [ ] **Step 4: Run test to verify it passes**
  - Run: `mvn -B -Dmaven.compiler.release=17 -Dtest=BatchAndRecipeTest test`
- [ ] **Step 5: Commit**
  - `git commit -m "feat(v2): add safe CSV/XLSX codec, recipes, batch engine and inventory export"`

### Task 21: 单实例压测引擎、兼容性验证、任务监控与精确重试（8 ops）

**Files:**
- Create: `src/main/java/io/github/lunasaw/devicesimulator/v2/task/TaskService.java`
- Create: `src/main/java/io/github/lunasaw/devicesimulator/v2/task/PressureRunner.java`
- Create: `src/main/java/io/github/lunasaw/devicesimulator/v2/task/CompatibilityRunner.java`
- Test: `src/test/java/io/github/lunasaw/devicesimulator/v2/task/PressureAndCompatibilityTest.java`

**Interfaces:**
- Consumes: `RecipeService`, `BatchService`, `DeviceService`, `PeerService`, `SessionService`, `CapabilityCatalog`, `IdentityAllocator`, `ResourceRegistry`
- Produces: `startPressure`/`checkCompatibility`/`tasks`/`task`/`taskItems`/`metrics`/`stopTask`/`retryItems` + 自动生成报告回调钩子

- [ ] **Step 1: Write the failing test** (`PressureAndCompatibilityTest`)
  - 断言 5 类 `(pressure.role, target, load)` 方向校验（例如 `ONVIF_DEVICE` 仅允许 `PASSIVE`，对外部上级施压 `GB_UPPER` 拒绝）；`TEMPORARY` 的 `FIXED` 跨轮复用五类身份且重建全新会话，`FRESH` 遇占用直接阻止预览；`EXISTING` 拒绝身份策略。
  - **Review Focus #5**：
    - `stopTask(CANCEL|EMERGENCY)` 立即停止新增负载，`planned = executed + skipped + notStarted`；
    - 已有设备中途被外部修改状态时 `CLEANING` 在 `cleanup.remaining` 记录前后值与冲突原因，不强行覆盖，且 `retryItems(CLEANUP)` 仅重试该 `itemId`；
    - 被动压测全未确认（`passed + failed == 0`）时 `metrics` **省略** `successRate`、`firstPackets`、`firstFrames`。
  - 断言 `checkCompatibility` 未验证/不支持项记 `SKIPPED` 与原因，绝不计为通过；`retryItems(FAILED_ITEMS)` 仅接受原批次失败键。
- [ ] **Step 2: Run test to verify it fails**
  - Run: `mvn -B -Dmaven.compiler.release=17 -Dtest=PressureAndCompatibilityTest test`
- [ ] **Step 3: Implement `TaskService`, `PressureRunner`, `CompatibilityRunner` and register 8 routes**
- [ ] **Step 4: Run M6 test suite**
  - Run: `mvn -B -Dmaven.compiler.release=17 -Dtest="io.github.lunasaw.devicesimulator.v2.**" test`
- [ ] **Step 5: Commit**
  - `git commit -m "feat(v2): implement pressure runner, compatibility checker, tasks and retryItems"`

---

## Milestone 7: 实例级报告、对比/复测与全局运行中心（15 ops）

**覆盖操作（15）**：`reports`、`report`、`markReport`、`findings`、`reportEvidence`、`saveReport`、`importReport`、`exportReport`、`compareReports`、`retest`、`deleteReport`、`runtime`、`ports`、`streams`、`logs`

### Task 22: 实例级报告存储、对比、导出与选择性复测（11 ops）

**Files:**
- Create: `src/main/java/io/github/lunasaw/devicesimulator/v2/task/ReportService.java`
- Create: `src/main/java/io/github/lunasaw/devicesimulator/v2/store/ReportExporter.java`
- Test: `src/test/java/io/github/lunasaw/devicesimulator/v2/task/ReportServiceTest.java`

**Interfaces:**
- Consumes: `V2FileStore`, `StagedFileStore`, `TabularCodec`, `TaskService`, `TimelineService`, `SceneService`, `CompatibilityRunner`
- Produces: `reports`/`report`/`markReport`/`findings`/`reportEvidence`/`saveReport`/`importReport`/`exportReport`/`compareReports`/`retest`/`deleteReport`

- [ ] **Step 1: Write the failing test** (`ReportServiceTest`)
  - 断言所有单报告路由均为实例级 `/sim/v2/reports/{reportId}...`；原场景删除后原报告仍可 `report`/`findings`/`reportEvidence`/`markReport`/`exportReport`/`compareReports`/`deleteReport`，但调用 `retest` 返回 `422 MISSING_REFERENCE`（P0-4）。
  - 断言 `compareReports` 优先披露身份策略（`FIXED` vs `FRESH`）与条件差异，不可比项列 `incomparable`；`retest` 仅接受失败专项，建立新任务与新报告，原报告不可变。
  - 断言容量淘汰优先删过期未收藏、再删最旧未收藏，收藏免清理；空间仍不足返 `500 PERSIST_FAILED`；`exportReport` 支持脱敏 JSON（`DS2ReportDocument` v2）、HTML、XLSX、PDF 且不含凭据或原始音视频。
- [ ] **Step 2: Run test to verify it fails**
  - Run: `mvn -B -Dmaven.compiler.release=17 -Dtest=ReportServiceTest test`
- [ ] **Step 3: Implement `ReportService`, `ReportExporter` and wire auto-report hook from `PressureRunner`/`CompatibilityRunner`**
- [ ] **Step 4: Run test to verify it passes**
  - Run: `mvn -B -Dmaven.compiler.release=17 -Dtest=ReportServiceTest test`
- [ ] **Step 5: Commit**
  - `git commit -m "feat(v2): add instance-level reports, comparison, exports and selective retest"`

### Task 23: 全局运行中心（`runtime`, `ports`, `streams`, `logs`）（4 ops）

**Files:**
- Create: `src/main/java/io/github/lunasaw/devicesimulator/v2/runtime/LogRingBuffer.java`
- Create: `src/main/java/io/github/lunasaw/devicesimulator/v2/runtime/RuntimeCenterService.java`
- Create: `src/main/java/io/github/lunasaw/devicesimulator/v2/adapter/SystemMetricsProbe.java`
- Test: `src/test/java/io/github/lunasaw/devicesimulator/v2/runtime/RuntimeCenterTest.java`

**Interfaces:**
- Consumes: `InstanceRuntime`, `ResourceRegistry`, `SessionService`, `TaskService`, `SystemMetricsProbe`
- Produces: `runtime`/`ports`/`streams`/`logs`

- [ ] **Step 1: Write the failing test** (`RuntimeCenterTest`)
  - 断言 `runtime` 返回全实例自检、服务状态与宿主资源采样，不切换当前场景；`ports` 支持按 `ip`/`port`/`transport` 反查多归属共享监听。
  - 断言 `streams` 全局追溯跨场景活动与近期终态会话；`logs` 强制 `after` 与 `cursor` 互斥（同传返 `400 INVALID_INPUT`），实例级日志不伪造 `sceneId`，且日志脱敏不含 `X-DS-Token` 或口令。
- [ ] **Step 2: Run test to verify it fails**
  - Run: `mvn -B -Dmaven.compiler.release=17 -Dtest=RuntimeCenterTest test`
- [ ] **Step 3: Implement `LogRingBuffer`, `SystemMetricsProbe`, `RuntimeCenterService` and register 4 routes**
- [ ] **Step 4: Run M7 test suite**
  - Run: `mvn -B -Dmaven.compiler.release=17 -Dtest="io.github.lunasaw.devicesimulator.v2.**" test`
- [ ] **Step 5: Commit**
  - `git commit -m "feat(v2): add runtime center overview, port ledger, global streams and logs"`

---

## Milestone 8: 全量 `v2` CLI 齐平、OpenAPI 138/374 契约一致校验与存量回归门禁

### Task 24: `V2CliCatalog` 138 操作全覆盖与 `agent/SKILL.md` 39 命令验证

**Files:**
- Modify: `src/main/java/io/github/lunasaw/devicesimulator/v2/cli/V2CliCatalog.java`
- Modify: `src/main/java/io/github/lunasaw/devicesimulator/v2/cli/V2Cli.java`
- Test: `src/test/java/io/github/lunasaw/devicesimulator/v2/cli/V2CliFullParityTest.java`

**Interfaces:**
- Consumes: `docs/contracts/product-v1/openapi.json`、`docs/contracts/product-v1/agent/SKILL.md`
- Produces: 全量 138 操作 CLI 映射、`previewContent --viewId <id> --output <file>` 流式落盘摘要、`wait --for FIRST_PACKET|DECODE|PRESENT|RELEASE|terminal`

- [ ] **Step 1: Write the failing test** (`V2CliFullParityTest`)
  - 自动读取 `docs/contracts/product-v1/openapi.json`，断言 `V2CliCatalog` 1-to-1 覆盖全部 138 个 `operationId`、HTTP 方法、路径模板与全部路径/查询/头参数（零缺失、零多余）。
  - 解析并进程内执行 `agent/SKILL.md` 全部 39 条命令模式（连真实候选 `V2HttpHandler` + 隔离替身），核对退出码、JSON 格式与 `previewContent` 文件输出摘要。
- [ ] **Step 2: Run test to verify it fails**
  - Run: `mvn -B -Dmaven.compiler.release=17 -Dtest=V2CliFullParityTest test`
- [ ] **Step 3: Complete `V2CliCatalog` and streaming `--output` handling**
- [ ] **Step 4: Run test to verify it passes**
  - Run: `mvn -B -Dmaven.compiler.release=17 -Dtest=V2CliFullParityTest test`
- [ ] **Step 5: Commit**
  - `git commit -m "feat(v2): complete 138-operation v2 CLI catalog and SKILL.md parity tests"`

### Task 25: OpenAPI Schema 一致性、87 AC + 9 EXT 契约回归与 204 存量门禁

**Files:**
- Create: `src/test/java/io/github/lunasaw/devicesimulator/v2/contract/OpenApiContractConformanceTest.java`
- Create: `src/test/java/io/github/lunasaw/devicesimulator/v2/contract/AcceptanceFlowsContractTest.java`
- Create: `docs/acceptance/ds2-v2-mock-contracts.md`（验收说明与执行记录模板）

- [ ] **Step 1: Write contract conformance & end-to-end mock flow tests**
  - `OpenApiContractConformanceTest`：核对 `V2Router` 注册的全部路由与 `openapi.json` 的 138 个 `(method, path, operationId)` 完全一致；对每类端点的真实候选响应按 `openapi.json` Schema 执行字段/类型/枚举/非空断言。
  - `AcceptanceFlowsContractTest`：进程内运行 `flows.md` 全部回读链（断流与恢复、双上级授权、NVR 混合来源与复制、混合导入部分失败重试、已有设备恢复重试、压测被动观测、录制与只读提取、外部视图状态同步与人工步骤）及 87 AC + 9 EXT 核心判据。
- [ ] **Step 2: Run full Maven test suite and legacy 204 Mock contracts gate**
  - Run: `mvn -B -Dmaven.compiler.release=17 test`
  - Run: `scripts/mock-contracts.sh`
  - Run: `cd docs/contracts/product-v1 && python3 build.py && python3 verify.py --oas && python3 check_apifox.py && sha256sum -c SHA256SUMS`
  - Expected: 全部 0 失败、0 错误、0 跳过；存量 204 项基线双轮 SHA-256 一致。
- [ ] **Step 3: Commit**
  - `git commit -m "test(v2): add OpenAPI conformance suite and 87 AC + 9 EXT mock contract flows"`

---

## 跨仓与并行协作说明

- **独立 Vben 前端**：Apifox 项目 `6629203` 模块 `9078889` 的 `main` 分支已包含完整 `2.0.0-rc.3` 的 138 个接口、226 个模型、14 个通用错误响应与 374 条静态 Mock，Vben 前端可按 `PRD v1.0` 与 `apple-design`（锁定提交 `5feb47473c2b4f0b160c7878b222872d7bf8890e`）立即离线并行推进，无需等待 M1–M7 服务端全部合入。
- **独立 QA**：每个里程碑（M1–M8）合入前，开发自验与独立 QA 在同一完整提交 SHA、同版契约输入下分别复跑对应测试集并留证；功能回放不做视觉验收；真实验收（真实设备/平台联调/媒体解码/容量压测）需另行明确授权。
