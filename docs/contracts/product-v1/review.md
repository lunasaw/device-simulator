# Apifox 评审交接 · 2.0.0-rc.3

| 核对项 | 评审基线 |
|---|---|
| 产品范围 | [Device Simulator PRD v1.0](https://github.com/lunasaw/device-simulator/blob/4f0b78b4e90a1f06f36c7878b222872d7bf8890e/docs/product/device-simulator-prd.md) · SHA-256 `139d763c2167133958da6cc21f12f5e1a93ad2bc8be9fd2ef106e174090dbe03` |
| 上版基线 | `2.0.0-rc.2`（[PR #19](https://github.com/lunasaw/device-simulator/pull/19) 已合并至 `master`，合并提交 `9b61ab2dc57225c2c61df15ae5ba856874519d17`，内容提交 `50be10d6508e6bccb6c39f5d398c58d570288fd7`）。本轮基于 `master` 按[审核清单](audit.md)推进 `2.0.0-rc.3`。 |
| 协作项目 | [Voglander 6629203](https://app.apifox.com/project/6629203) · Device Simulator 模块 `9078889` |
| 评审分支 | `ai/20261223-from-main-deviceSimulatorV2` · ID `9004463`。沿用原有独立 AI 分支，未写主分支、未发起合并。 |
| 定位样例 | [读取实例](https://app.apifox.com/web/project/6629203/apis/api-551430223-run) · [列出凭据别名](https://app.apifox.com/web/project/6629203/apis/api-551768889-run) · [同步外部诊断视图状态](https://app.apifox.com/web/project/6629203/apis/api-551768890-run) · [读取单个报告](https://app.apifox.com/web/project/6629203/apis/api-551430334-run) · [读取独占视听流](https://app.apifox.com/web/project/6629203/apis/api-551430272-run) · [单次压测](https://app.apifox.com/web/project/6629203/apis/api-551430325-run) |
| 控制面 | [OpenAPI 3.0.3](openapi.json) · SHA-256 `18d5f7635fcad4dc33bfef1b77ddd3f96add1d4e613ae43cfd7d46c35e9b61db` |
| 固定响应 | [JSON Mock](mock.json) · SHA-256 `4d5911f50277682dbc5bafce134045d72605e21c2f6002625c045dacb5718395` |
| 交接索引 | [rc.3 接口和规则 ID、两种导出摘要](review-index.json) · [协议样例（32 份）](wire/) · [全部文件摘要](SHA256SUMS) |

Apifox 链接来自接口导出，打开后须核对分支名。按 operationId 在 `endpoints` 查接口 ID，按完整选择值在 `rules` 查 Mock ID。在该接口把 `X-Voglander-Scenario` 设为选定的 `ds.v2.*` 值。响应固定，不会建立状态、启动设备或代为执行后续动作。多步依赖见[回读样例链](flows.md)。

## 本轮同步

1. 用 Apifox CLI 2.2.12 核实 AI 分支 `ai/20261223-from-main-deviceSimulatorV2`（ID `9004463`）、模块 `9078889` 与输入基线。修改前按 `rc.2` 索引核对分支全部 136 个接口、359 条 Mock 以及 OpenAPI/原生两份导出的原始字节摘要，确认与 `rc.2` 锁定基线逐字节一致。
2. 先对 8 个升级为实例级路径的单报告接口（`report`、`findings`、`reportEvidence`、`markReport`、`exportReport`、`compareReports`、`retest`、`deleteReport`）原地更新路径与路径参数（由 `/sim/v2/scenes/{sceneId}/reports/{reportId}...` 迁至 `/sim/v2/reports/{reportId}...`），随后向模块 `9078889` 增量导入 `2.0.0-rc.3` OpenAPI。最终保留全部 136 个原有接口 ID，新增 2 个接口（`credentials` `551768889`、`labExternalView` `551768890`）；保留全部 218 个原有模型，新增 8 个模型（总计 226 个）；14 个通用错误响应与 1 个鉴权方案（`DS2Local` / `2098462`）保持原位更新。
3. 增量导入后逐项回读比对，发现 9 处导入器残留差异：`createTemplate` 与 `editTemplate` 的请求体示例因顶层含 `name`/`value` 键被导入器误拆包；7 个新增具名错误示例的内联响应（`createDevice` 500、`device` 404、`instance` 403、`power` 409、`previewContent` 410、`retest` 422、`startPressure` 429）被误绑定至通用 `DS2Error400` 引用。通过 `apifox endpoint get` 读取完整结构、经 `cli-schema validate` 校验并按原状态码修正后，重新导出确认 138 个接口在 OpenAPI 与原生结构上均零差异。同时在 [build.py](build.py) 为 `previewContent` 200 的可选响应头 `X-DS-Media-Codec` 显式声明 `required: false`，在不放宽 `check_apifox.py` 的前提下与 OpenAPI 3.0 导出结果严格对齐。
4. 保留全部 359 条原 Mock 的 ID 与接口归属：342 条未变规则保持原样，原地更新 17 条变更规则，新建 15 条规则，总计 374 条。每条写入前均按 `apifox cli-schema validate` 校验参数，最终通过 `mock list` 与原生导出逐条复核。
5. 同步完成后执行两次独立只读回读导出，两轮原始导出的字节摘要完全一致（`export-openapi.json` SHA-256 `70096db23cac26b15466ecf8ba2a3bc07b70a714464b423de695e52d08ad4b95`；`export-native.json` SHA-256 `7349eea1695861ddf6c53b0ccdb525b7f16df050c2ea333f2d6960b1df0ee316`）。原始导出含项目设置，仅保存在本地私有目录，不进入 Git 仓库；仓库仅保存脱敏后的 [review-index.json](review-index.json)。

## 复核结果（`2.0.0-rc.3`）

两轮独立回读使用同一版候选与相同范围，同时在离线隔离虚拟环境执行 `python3 build.py`、`verify.py --oas`（`jsonschema 4.23.0` + `openapi-spec-validator 0.7.2`）、`check_apifox.py --exports --exact` 与 `sha256sum -c SHA256SUMS`。下表为每轮通过数，表内失败和跳过均为 0；结构检查、关联断言与选择器检查分别计数，不累加为业务场景数：

| 每轮检查 | 通过 | 复核范围 |
|---|---|---|
| 需求追溯 | 36 项功能、18 项页面、87 个 AC、9 项补充边界 | 锁定 PRD 字节，验证动作、读回入口和对应 Mock 选择值。 |
| HTTP 操作 | 138 / 138 | 13 个目录、123 条路径。核对方法、参数、示例、错误码、扩展、目录、状态 `developing` 和每个操作的显式本机鉴权。 |
| 控制请求 | 82 / 82 | 81 个写入动作与 1 个只读提取动作，均有具体请求体，另检验 49 组备选请求。 |
| 模型与响应 | 226 个模型、14 个通用响应 | 按 OpenAPI 逐项比对；`x-ds-file-schemas` 显式列出 4 个文件内联模型；原生导出另检验每个响应示例的所属定义与状态码。 |
| 独立 Mock | 374 / 374 | 258 条 HTTP 200、85 条 202、31 条错误。核对条件、目标、响应头、状态码、JSON 正文和禁用脚本与模板。 |
| 选择器 | 374 次命中、1122 次排除 | 以导出的静态规则分别模拟正确值、缺头、改值、另一接口。未调用在线 Mock 服务。 |
| 本地与 OAS 校验 | 2656 次结构与实例校验、91 个拒绝反例 | `build.py` 零漂移，`verify.py --oas`（OpenAPI 3.0.3 标准校验）通过；每个非 GET 入口均拒绝未知字段。 |
| 重点回归 | [54 项修订断言](check_review.py)、[110 项关联检查](check_chains.py) | 覆盖 `rc.2` 全部 37 项及 `rc.3` 新增 17 项 P0/P1/P2 回归断言与跨样例关联。 |
| CLI 与协议 | 39 条命令、32 份合成协议样例 | 解析 `agent/SKILL.md` 全部 CLI 示例；离线核对 20 份 SIP、6 份 ONVIF XML、5 份 RTSP 与 1 份 PS/RTP 前缀。 |

导出器将根信息写成 OpenAPI 3.0.1、项目版本 1.0.0。服务端地址、契约版号、根级鉴权和 PRD 固定提交以仓内 OpenAPI 为准。每个操作均核对 `DS2Local` 与 `X-DS-Token`，原生导出再查激活的鉴权组件（`2098462`）。

### 本轮未执行项（不计通过）

- `docs/capabilities/matrix.py`（默认 Python 无 PyYAML；本轮未改动 `capabilities.yaml` 与 204 条历史基线）。
- 候选产品服务端、Vben 前端、候选 CLI、真实设备收发、媒体解码、协议互通、容量压测、平台联调、产品界面验收与独立 QA。
- Apifox 主分支合并与 GitHub PR #22 合并（待用户及各消费方确认授权）。

## 独立复核入口

在本目录执行 [README 中的命令](README.md#复核)。有权限的维护者另用同版本 CLI 对同一 AI 分支只读导出，过滤模块 `9078889` 和索引内的 138 个接口 ID，只把原始文件保存在本地私有目录，不要把密钥、原始项目设置或带认证的 URL 放进交接记录：

```sh
python3 build.py
python3 verify.py --oas
python3 check_apifox.py
python3 check_apifox.py --exports "$PRIVATE_EXPORT_DIR"
python3 check_apifox.py --exports "$PRIVATE_EXPORT_DIR" --exact
sha256sum -c SHA256SUMS
```

`--exports` 目录包含 `branch.json`（`branch get --type ai`）、`endpoints.json`（`endpoint list`）、`mocks.json`（`mock list`）、`export-openapi.json`（`--format openapi --oas-version 3.0 --module-id 9078889 --scope apis --api-ids ... --include-extension-properties`）和 `export-native.json`（`--format apifox --module-id 9078889 --scope apis --api-ids ... --no-include-api-cases`），均显式指定 `--project 6629203 --branch ai/20261223-from-main-deviceSimulatorV2`。脚本默认只读，新增脱敏索引需指定尚不存在的 `--index-out` 目标。`--exact` 额外核对两份原始导出的字节摘要；若后续工具元数据变化，应保留双方原始摘要和差异说明。

## 责任、交接与回退

| 参与方 | 本次交接物 | 后续签收依据 |
|---|---|---|
| Device Simulator 管理服务 | `2.0.0-rc.3` OpenAPI、域模型、路由、流式预览与错误语义 | 运行真实候选逻辑，替换协议及存储依赖，验证状态读回与副作用。 |
| Device Simulator Vben 与 CLI | 同版 OpenAPI、Mock、Apifox ID、`agent/SKILL.md` 与外部视图/预览约定 | 分别检查交互及非交互场景，含操作受理、MSE/Web Audio 预览、断开与清理。 |
| SIP 与 ONVIF 适配 | [协议矩阵](protocols.md)与 32 份原生样例 | 锁定制品（`Sip-Proxy 1.8.12` / `Onvif-Proxy 0.1.4`）并按方向核对实得，不在本轮升级 SDK。 |
| 独立 QA | 同版文件摘要、验收矩阵、正反例与异常恢复 | 在干净候选分轮复验，分别记录执行、失败、跳过和未覆盖。 |
| 其他消费者 | Voglander 仅提供独立平台动作与获准诊断页；Apifox 管理自动化回归 | 不要求其他仓在本轮改接口或部署。 |

### 跨仓交接摘要

```text
候选 SHA: 见本 PR 最新提交（基于 master 9b61ab2dc57225c2c61df15ae5ba856874519d17）
JSON SHA256: openapi.json=18d5f7635fcad4dc33bfef1b77ddd3f96add1d4e613ae43cfd7d46c35e9b61db | mock.json=4d5911f50277682dbc5bafce134045d72605e21c2f6002625c045dacb5718395
Apifox 评审分支: project=6629203 module=9078889 branch=ai/20261223-from-main-deviceSimulatorV2 (id=9004463) | export-openapi=70096db2... export-native=7349eea1...
需求与范围 | PRD v1.0（4f0b78b4 / SHA256 139d763c...）契约审核修订（rc.2 -> rc.3）并同步至 Apifox AI 分支；不改 /sim/v1、现行 CLI、SDK、Apifox main 与 204 条历史归档
仓库与角色 | device-simulator（控制面与协议契约提供方）；基线 master -> 目标 master；消费者为服务端、Vben、CLI 与 QA
契约与兼容 | 2.0.0-rc.3，138 操作 / 226 模型 / 374 Mock / 32 份原生协议样例；锁定 Sip-Proxy 1.8.12、Onvif-Proxy 0.1.4；保留全部 136 原接口 ID 与 359 原 Mock ID；/sim/v1 与旧 CLI 完全兼容
开发自验 | build.py 零漂移；verify.py --oas（jsonschema 4.23.0 + openapi-spec-validator 0.7.2）全通过（2656 校验、91 反例、54 修订断言、110 关联断言、39 CLI 示例、32 协议样例）；两轮独立导出 check_apifox.py --exports --exact 全通过（138 操作 / 374 规则 / 1122 排除，字节摘要一致）；SHA256SUMS 全通过
独立 QA | 待执行；实机/服务端/Vben/CLI/协议互通/压测/平台联调均未执行（不计通过）
交接与回退 | 各消费方核对 PR #22 与 Apifox AI 分支后确认冻结 2.0.0 并决定是否合并；回退可切回 master 9b61ab2（rc.2）或沿用旧 /sim/v1 与 Apifox 主线快照
```
