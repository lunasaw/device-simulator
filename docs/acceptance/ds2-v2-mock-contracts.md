# DS2 v2 控制面与 CLI Mock 契约验收记录

本文记录 `device-simulator` `/sim/v2` 控制面及 `sim v2` CLI 基于冻结契约 **DS2 2.0.0-rc.3** 的端到端隔离 Mock 契约验收范围、结果、审查修复与边界说明。按[项目验收规范](acceptance-standard.md)，隔离 Mock 契约全部通过即完成本仓 Mock 契约验收。

## 1. 契约基线与输入摘要

- **契约版本**：`DS2 2.0.0-rc.3`（对应 `master` 基线提交 `314d520dd455c96b1482107560ab660c6372764f`）
- **OpenAPI 规模**：`138` 个操作（`operationId`）、`226` 个 Schema、`14` 个响应组件、`374` 条静态 Mock、`96` 条验收场景（`acceptance.tsv` 含表头 97 行）
- **关键输入 SHA-256**（与 `docs/contracts/product-v1/SHA256SUMS` 55/55 一致）：
  - `docs/contracts/product-v1/openapi.json`: `18d5f7635fcad4dc33bfef1b77ddd3f96add1d4e613ae43cfd7d46c35e9b61db`
  - `docs/contracts/product-v1/mock.json`: `4d5911f50277682dbc5bafce134045d72605e21c2f6002625c045dacb5718395`
  - `docs/contracts/product-v1/acceptance.tsv`: `d6729e852ad16d95049fa693ea52d44cd55ffa4ac3d55999c5a1d0fe4f99ab91`
- **Apifox 同步状态**：Voglander 项目 `6629203` / 模块 `9078889` 已由评审分支 `ai/20261223-from-main-deviceSimulatorV2`（ID `9004463`）合并至 `main`（ID `6336767`），API / Schema / 响应组件计数与仓内冻结快照一致。
- **构建与依赖基线**：Java 17（`-Dmaven.compiler.release=17`）、`Sip-Proxy 1.8.12`、`Onvif-Proxy 0.1.4`、`jackson-databind 2.19.1`、JDK 内置 `HttpServer`（无数据库、无 Redis、无 Spring Boot）。

## 2. 覆盖范围（138/138 操作与 M1–M8 里程碑）

| 里程碑 | 覆盖模块 | 操作数 | 关键测试套件 |
| --- | --- | ---: | --- |
| M1 | 实例/能力/操作/计划/设置/凭据/文件暂存与下载/备份恢复 + HTTP 管道 + `sim v2` CLI | 17 | `V2HttpFoundationTest`, `OperationAndPlanEngineTest`, `SettingsAndBackupTest`, `V2CliTest` |
| M2 | 场景生命周期/导入导出/复制/体验模式/工作区/解析 + 全局模板 + 设备分组 | 22 | `M2SceneTemplateGroupTest` |
| M3 | 设备配置与延迟生效回滚/多上级注册/通道与混合 NVR/云台/告警/轨迹/故障注入/本地预览 | 30 | `M3DevicePhysicalPreviewTest` |
| M4 | 测试端（本地/外部、GB/ONVIF）管理/注册关系/发现隔离/候选配对 | 11 | `M4PeerRelationTest` |
| M5 | 协议实验台/查询分页/远控/五阶段媒体会话/回放控制/订阅通知/抓包与只读提取/时间线长轮询 | 29 | `M5LabSessionTimelineCaptureTest` |
| M6 | 配方管理/批量生成与导入导出/CSV&XLSX 防护/压测（固定与新鲜身份、被动模式、并发清理冲突）/兼容性检查/任务与指标/停止与重试 | 14 | `M6TestCenterTest` |
| M7 | 实例级报告（场景删除后存活、收藏防淘汰、导入导出、条件对比、重测）/运行时中心（端口账本、对象、日志脱敏与清理） | 15 | `M7ReportAndRuntimeTest` |
| M8 | `V2Application` 挂载 `SimulatorCli.serve` & `ControlServer` + 全量 OpenAPI 路由与契约一致性 + 端到端业务流 + CLI 138/138 对等 + 审查回归 | 138 汇总 | `OpenApiContractConformanceTest`, `AcceptanceFlowsContractTest`, `V2CliFullParityTest`, `ReviewFindingsRegressionTest` |

## 3. 独立整枝代码审查与加固回归

在 M8 完成后执行了独立整枝代码审查，覆盖所有 Critical（C1–C6）与 Important（I1–I8）发现并补齐回归用例（`ReviewFindingsRegressionTest`）：

- **C1 破坏性确认契约统一**：全部破坏性操作（场景/分组/模板/设备/测试端/配方/报告/备份删除，重置体验与恢复出厂，覆盖恢复）均严格校验 OpenAPI 字符串枚举（`"DELETE"` / `"RESET"` / `"RESTORE"`），并在 HTTP 路径验证通过。
- **C2 OpenAPI 校验与枚举严格性**：`OpenApiSchemaValidator` 对空或缺失 Schema 快速失败；修复 `DS2SettingsState.applyState="ACTIVE"`、`DS2Device.applyState="PENDING"`、`DS2Track.repeat`、`DS2Cleanup.restored="NOT_NEEDED"`、`DS2Operation` 禁止额外 `recipeId`（通过 `results[0].target` 返回）、`DS2Target(REPORT)` 补齐 `sceneId`。
- **C3 发现端点不扩大外联白名单**：`DeploymentPolicy` 分离 `discoveredEndpoints` 与已批准 `endpoints`，未经部署批准的发现端点无法被外部 `Peer` 直接引用（返回 `403 TARGET_DENIED`）。
- **C4 日志脱敏加固**：`LogRingBuffer.redact` 覆盖 `Authorization: Bearer/Basic/Digest`、JSON 键密文、`scheme://user:pass@host` URL 凭据与 `k=v` 密文。
- **C5 预览计划影响签名**：补齐 `batch`、`startPressure`、`checkCompatibility`、`retryItems`、`retest`、`deletePeer`、`injectFault` 等写操作的可变版本/会话/引用影响签名，状态漂移时严格返回 `409 STALE_PLAN`。
- **C6 压测并发基线保护**：`DeviceBaseline` 快照版本、绑定状态（含 `MANUAL_OFF`）及外部会话，并发修改或人工下线时拒绝静默覆盖并上报 `cleanup.restored="FAILED"` 及 `remaining[].itemId`。
- **I1–I8**：诚实执行语义（`SIGNAL_ONLY` / 外部对端 `UNCONFIRMED` / 离线与不支持动作判定）、`stageFile` 同步校验 Base64/大小/SHA-256、`TabularCodec` 严格 UTF-8 与拒绝 XLSX `TargetMode="External"`、报告满额全收藏先淘汰检查防止孤儿文件、场景复制重映射 `groupIds` 与 `GB_LOWER` 引用、恢复后清空易失计划/游标/端口/实验台缓存、`playbackControl(SEEK)` 拒绝录像缺口、`FRESH` 压测预览到执行身份一致。

## 4. 验收门禁与执行口径

每次最终交付均在最终提交上完整重跑以下三组门禁，且要求失败、错误、跳过均为 **0**：

1. **Java 17 全量单测与 DS2 v2 契约回归**：
   `mvn -B -Dmaven.compiler.release=17 test`（覆盖既有单测 + DS2 v2 全量单元测试、HTTP 契约一致性、CLI 对等及审查回归，共 71 条测试）。
2. **既有 204 条设备能力 Mock 契约双轮回归**：
   `bash scripts/mock-contracts.sh -Dmaven.compiler.release=17`（连续两轮 `CORE=14 GB=98 ONVIF=64 MEDIA=28` 共 204/204 + `CameraContract` 770 项检查 + `Sip-Proxy` Mock 9 项，两轮 TSV 摘要均为 `2328fbcdc9df6a15181f0529704341f127222f4ef7464271a6bee090785b4ffd`）。
3. **DS2 契约构建、OAS 校验与 SHA-256 完整性核对**：
   `cd docs/contracts/product-v1 && python3 build.py && python3 verify.py --oas && sha256sum -c SHA256SUMS`（`138` ops / `226` schemas / `374` mocks / `2656` examples / `55/55` SHA-256 校验通过）。

## 5. Mock 范围边界与未测项声明

- **Mock 边界**：`V2Application` 默认注入隔离本地/合成协议网关（`DeviceProtocolGateway.defaultLocalGateway()`、`PeerProtocolGateway.defaultLocalGateway()`、`PreviewStreamGateway.defaultSyntheticGateway()`、`MediaSessionGateway.defaultLocalGateway()`），用于在无外部网络、无真实设备、无第三方平台的环境中验证 `/sim/v2` 控制面协议契约、状态机、并发与安全隔离行为。
- **未测项（明确不在本轮 Mock 契约验收范围内）**：
  - 真实 SIP/GB28181、ONVIF、RTSP 网络报文直连与实机兼容性测试；
  - Voglander 后端与 `voglander-vben-frontend` 前端联调及浏览器视觉验收；
  - 真实媒体推拉流硬解与大规模容量/长稳性能压测；
  - `master` 分支合入、远端推送、PR 合并及制品发布（需用户另行明确授权）。
