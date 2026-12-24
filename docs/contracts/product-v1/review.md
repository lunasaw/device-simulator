# Apifox 评审交接 · 2.0.0-rc.3

| 核对项 | 评审基线 |
|---|---|
| 产品范围 | [Device Simulator PRD v1.0](https://github.com/lunasaw/device-simulator/blob/4f0b78b4e90a1f06f36c7878b222872d7bf8890e/docs/product/device-simulator-prd.md) · SHA-256 `139d763c2167133958da6cc21f12f5e1a93ad2bc8be9fd2ef106e174090dbe03` |
| 上版基线 | `2.0.0-rc.2`（[PR #19](https://github.com/lunasaw/device-simulator/pull/19) 已于 2026-12-24 合并至 `master`，合并提交 `9b61ab2dc57225c2c61df15ae5ba856874519d17`，内容提交 `50be10d6508e6bccb6c39f5d398c58d570288fd7`）。本轮基于 `master` 推进 `2.0.0-rc.3` 审核修订。 |
| 协作项目 | [Voglander 6629203](https://app.apifox.com/project/6629203) · Device Simulator 模块 `9078889` |
| Apifox 分支状态 | 评审分支 `ai/20261223-from-main-deviceSimulatorV2`（ID `9004463`）。**当前 `review-index.json` 仍锁定 `2.0.0-rc.2` 的实测导出快照（禁止手改）；`2.0.0-rc.3` 尚未同步至 Apifox 分支，未写主分支。** |
| 控制面 | [OpenAPI 3.0.3](openapi.json) · SHA-256 `0258f46d3b36123b47decaec42946e43525f38912b1b9a0d2c7a795d8ae3885a` |
| 固定响应 | [JSON Mock](mock.json) · SHA-256 `4d5911f50277682dbc5bafce134045d72605e21c2f6002625c045dacb5718395` |
| 交接索引 | [上次同步的 rc.2 接口和规则索引](review-index.json) · [协议样例（32 份）](wire/) · [全部文件摘要](SHA256SUMS) |

在 Apifox 同步 `rc.3` 后，按 operationId 在 `endpoints` 查接口 ID，按完整选择值在 `rules` 查 Mock ID，在该接口把 `X-Voglander-Scenario` 设为选定的 `ds.v2.*` 值。响应固定，不会建立状态、启动设备或代为执行后续动作。多步依赖见[回读样例链](flows.md)。

## 本轮修订与同步边界

1. 依据完整契约审核结论（见 [audit.md](audit.md)）完成 `2.0.0-rc.3` 全部 P0/P1/P2/P3 修订，通过 `python3 build.py --write` 确定性生成 [openapi.json](openapi.json)、[mock.json](mock.json)、[operations.md](operations.md) 与 [traceability.md](traceability.md)。
2. 本次运行环境未安装 `apifox-cli` 且无 Apifox 凭据，严格遵守跨仓规范：**不伪造接口/规则 ID，不手改 [review-index.json](review-index.json)**。该索引保留 `2.0.0-rc.2` 同步证据；维护者将 `rc.3` 同步到 AI 分支 `ai/20261223-from-main-deviceSimulatorV2` 后，应执行下方“独立复核入口”重新导出并生成 `rc.3` 索引。
3. 相对 `rc.2` 同步基线的增量变动：
   - 新增 2 个接口：`GET /sim/v2/credentials`（`credentials`）、`POST /sim/v2/scenes/{sceneId}/labs/{labId}/external-view`（`labExternalView`）。
   - 调整 8 个单报告接口路径至实例级 `/sim/v2/reports/{reportId}...`（`report`、`findings`、`reportEvidence`、`markReport`、`exportReport`、`compareReports`、`retest`、`deleteReport`）。
   - 调整 `preview` / `previewContent`（新增必填 `viewId`、`previewContent` 增补 `audio/mp4` 与 `X-DS-Media-Codec`）、`applyTemplate`（禁用 `SESSION` 故障域）、`importScene`（新增 `identity`）、`restore`（移除 `If-Match`）。
   - 新增 8 个模型（总计 226 个）与 15 条具名 Mock（总计 374 条），新增 16 份原生协议样例（总计 32 份）。

## 本轮离线复核结果（`2.0.0-rc.3`）

在当前候选提交上离线执行 `python3 build.py`、`verify.py`（`jsonschema 4.26.0`）与 `sha256sum -c SHA256SUMS`，失败与跳过均为 0：

| 检查项 | 通过 | 复核范围 |
|---|---|---|
| 需求追溯 | 36 项功能、18 项页面、87 个 AC、9 项补充边界 | 锁定 PRD 字节，验证动作、读回入口和对应 Mock 选择值。 |
| HTTP 操作 | 138 / 138 | 13 个目录、123 条路径。核对方法、参数、示例、错误码、扩展、目录、状态 developing 和显式本机鉴权。 |
| 控制请求 | 82 / 82 | 81 个写入动作与 1 个只读提取动作，均有具体请求体，另检验 49 组备选请求。 |
| 模型与响应 | 226 个模型、14 个通用响应 | 按 OpenAPI 逐项校验；`x-ds-file-schemas` 显式列出 4 个文件内联模型。 |
| 独立 Mock | 374 / 374 | 覆盖成功、空页、预览、幂等重放、冲突及高频前端拒绝场景。 |
| 本地校验 | 2656 次结构与实例校验、91 个拒绝反例 | 生成文件零漂移；每个非 GET 入口均拒绝未知字段。 |
| 重点回归 | [54 项修订断言](check_review.py)、[110 项关联检查](check_chains.py) | 覆盖 `rc.2` 全部 37 项及 `rc.3` 新增 17 项 P0/P1/P2 回归断言与跨样例关联。 |
| CLI 与协议 | 39 条命令、32 份合成协议样例 | 解析 `agent/SKILL.md` 全部 CLI 示例；离线核对 20 份 SIP、6 份 ONVIF XML、5 份 RTSP 与 1 份 PS/RTP 前缀。 |

### 本轮未执行项（不计通过）

- `verify.py --oas`（当前沙箱未安装 `openapi-spec-validator`）。
- `check_apifox.py --exports --exact` 与 Apifox AI 分支同步（当前沙箱无 `apifox-cli` 与 Apifox 凭据；`review-index.json` 仍为 `rc.2` 快照，因此在同步前本地直接运行 `check_apifox.py` 会按预期报版本差异）。
- `docs/capabilities/matrix.py`（默认 Python 无 PyYAML；本轮未改动 `capabilities.yaml` 与 204 条历史基线）。
- 候选产品服务端、Vben 前端、候选 CLI、真实设备收发、媒体解码、协议互通、容量压测、平台联调与独立 QA。

## 独立复核与 Apifox 同步入口

具备 Apifox 权限的维护者先在 `ai/20261223-from-main-deviceSimulatorV2` 分支同步本轮 `openapi.json` 与 `mock.json`，随后按 [README 中的命令](README.md#复核)及下列命令复核并刷新脱敏索引（只将原始导出保存在本地私有目录，禁止提交原始项目设置与凭据）：

```sh
python3 build.py
python3 verify.py --oas
python3 check_apifox.py --exports "$PRIVATE_EXPORT_DIR" --index-out review-index.rc3.json
python3 check_apifox.py --exports "$PRIVATE_EXPORT_DIR" --exact
sha256sum -c SHA256SUMS
```

`--exports` 目录包含 `branch.json`、`endpoints.json`、`mocks.json`、`export-openapi.json` 和 `export-native.json`（均显式指定 `--project 6629203 --branch ai/20261223-from-main-deviceSimulatorV2`）。

## 责任、交接与回退

| 参与方 | 本次交接物 | 后续签收依据 |
|---|---|---|
| Device Simulator 管理服务 | `2.0.0-rc.3` OpenAPI、域模型、路由、流式预览与错误语义 | 运行真实候选逻辑，替换协议及存储依赖，验证状态读回与副作用。 |
| Device Simulator Vben 与 CLI | 同版 OpenAPI、Mock、`agent/SKILL.md` 与外部视图/预览约定 | 分别检查交互及非交互场景，含操作受理、MSE/Web Audio 预览、断开与清理。 |
| SIP 与 ONVIF 适配 | [协议矩阵](protocols.md)与 32 份原生样例 | 锁定制品（`Sip-Proxy 1.8.12` / `Onvif-Proxy 0.1.4`）并按方向核对实得，不在本轮升级 SDK。 |
| 独立 QA | 同版文件摘要、验收矩阵、正反例与异常恢复 | 在干净候选分轮复验，分别记录执行、失败、跳过和未覆盖。 |
| 其他消费者 | Voglander 仅提供独立平台动作与获准诊断页；Apifox 管理自动化回归 | 不要求其他仓在本轮改接口或部署。 |

### 跨仓交接摘要

```text
候选 SHA: 见本 PR 最新提交（基于 master 9b61ab2dc57225c2c61df15ae5ba856874519d17）
JSON SHA256: openapi.json=0258f46d3b36123b47decaec42946e43525f38912b1b9a0d2c7a795d8ae3885a | mock.json=4d5911f50277682dbc5bafce134045d72605e21c2f6002625c045dacb5718395
需求与范围 | PRD v1.0（4f0b78b4 / SHA256 139d763c...）契约审核修订（rc.2 -> rc.3）；不改 /sim/v1、现行 CLI、SDK 与 204 条历史归档
仓库与角色 | device-simulator（控制面与协议契约提供方）；基线 master -> 目标 master；消费者为服务端、Vben、CLI 与 QA
契约与兼容 | 2.0.0-rc.3，138 操作 / 374 Mock / 32 份原生协议样例；锁定 Sip-Proxy 1.8.12、Onvif-Proxy 0.1.4；/sim/v1 与旧 CLI 完全兼容
开发自验 | build.py 零漂移；verify.py（jsonschema 4.26.0）全部通过（2656 校验、91 反例、54 修订断言、110 关联断言、39 CLI 示例、32 协议样例）；SHA256SUMS 全通过
独立 QA | 待执行；另待维护者执行 verify.py --oas 及 Apifox AI 分支同步与 check_apifox.py --exports --exact
交接与回退 | 先同步 Apifox AI 分支并刷新 review-index.json，再由各消费方确认冻结 2.0.0；回退可切回 master 9b61ab2（rc.2）或沿用旧 /sim/v1 与 Apifox 主线快照
```
