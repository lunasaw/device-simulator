# Apifox 评审交接 · 2.0.0-rc.2

| 核对项 | 评审基线 |
|---|---|
| 产品范围 | [Device Simulator PRD v1.0](https://github.com/lunasaw/device-simulator/blob/4f0b78b4e90a1f06f36c7878b222872d7bf8890e/docs/product/device-simulator-prd.md) · SHA-256 `139d763c2167133958da6cc21f12f5e1a93ad2bc8be9fd2ef106e174090dbe03` |
| GitHub | [PR #19](https://github.com/lunasaw/device-simulator/pull/19) · `codex/device-simulator-contracts-v2` → `master`。复核开始时目标提交 `016acac010c5064f75c547306d728c5d2873ee22`，交接前主线更新至 `5c55ed63a15690bbcbcfdf0114afe83323eb7d90`，仅增加协作入口。候选提交及 CI 见 PR。本次不合并。 |
| 上版 | [rc.1 交接记录](https://github.com/lunasaw/device-simulator/blob/cd86bc69f734cbc3c07d99f80a7969643ebd0e04/docs/contracts/product-v1/review.md) · `cd86bc69f734cbc3c07d99f80a7969643ebd0e04`。本次按[复核清单](audit.md)修订。 |
| 协作项目 | [Voglander 6629203](https://app.apifox.com/project/6629203) · Device Simulator 模块 `9078889` |
| 评审分支 | `ai/20261223-from-main-deviceSimulatorV2` · ID `9004463`。使用原有独立 AI 分支，未写主分支、未发起合并。 |
| 定位样例 | [读取实例](https://app.apifox.com/web/project/6629203/apis/api-551430223-run) · [检索录制](https://app.apifox.com/web/project/6629203/apis/api-551433451-run) · [标注人工步骤](https://app.apifox.com/web/project/6629203/apis/api-551433452-run) · [点播](https://app.apifox.com/web/project/6629203/apis/api-551430302-run) · [单次压测](https://app.apifox.com/web/project/6629203/apis/api-551430325-run) |
| 控制面 | [OpenAPI 3.0.3](openapi.json) · SHA-256 `a07b67e9a4c930261b368c9969b9aec782f6b96b250d7ed10b427f87b13af627` |
| 固定响应 | [JSON Mock](mock.json) · SHA-256 `a6acc28da4163d440b71622967be992c95edcea7a4e42d0ea033f026fbef4a43` |
| 交接索引 | [接口和规则 ID、两种导出摘要](review-index.json) · [协议样例](wire/) · [全部文件摘要](SHA256SUMS) |

Apifox 链接来自接口导出，打开后须核对分支名。按 operationId 在 `endpoints` 查接口 ID，按完整选择值在 `rules` 查 Mock ID。在该接口把 `X-Voglander-Scenario` 设为选定的 `ds.v2.*` 值。响应固定，不会建立状态、启动设备或代为执行后续动作。多步依赖见[回读样例链](flows.md)。

## 本轮同步

1. 用 Apifox CLI 2.2.12 核实 AI 分支、模块与原始输入。修改前按 rc.1 索引比对两种导出的原始字节及全部接口和规则，确认基线一致。
2. 仅在该模块更新 PR #19 的候选资源，保留全部原方法、路径、操作名和 134 个接口 ID。新增 `captures` 和 `noteManualStep`。最终相较原稿有 97 个原操作变化，未变的 37 个操作按同一版模型核对。保留原 207 个模型名称及 ID，新增 11 个模型。
3. 初次增量导入保留了部分旧说明、参数、请求和响应样例。9 个新增的 422、428、503 内联响应误用了通用 400 引用。核对完整端点后，按各自状态码更正引用并一同保存响应定义与示例。对模型说明及关联样例单独回读。原始导出仅作比对，不手改导出文件充当证据。
4. 保留 238 条原 Mock 的 ID 和接口归属。更新 64 条，新增 121 条。命令写入前按 CLI schema 校验参数。对中途网络错误先读分支再补写，最终按规则列表与原生导出逐条复核。该 CLI 在此分支对个别 `mock get` 返回未找到，核对以 `mock list` 的 ID、归属和原生导出的完整规则为准。
5. 下列结果来自同步完成后的两次独立回读。原始文件含项目设置，保存在私有目录。仓库仅保留本项目的合成示例、资源 ID 和摘要。后续重新导出若元数据导致字节差异，须保留实际摘要并另行核对业务差异。

## 复核结果

两轮使用同一版候选和相同范围。下表为每轮通过数，表内失败和跳过均为 0。结构检查、关联断言与选择器检查分别计数，不累加为业务场景数。

| 每轮检查 | 通过 | 复核范围 |
|---|---|---|
| 需求追溯 | 36 项功能、18 项页面、87 个 AC、9 项补充边界 | 锁定 PRD 字节，验证动作、读回入口和对应 Mock 选择值。 |
| HTTP 操作 | 136 / 136 | 13 个目录、121 条路径。核对方法、参数、示例、错误码、扩展、目录、状态 developing 和每个操作的显式本机鉴权。 |
| 控制请求 | 81 / 81 | 80 个写入动作与 1 个只读提取动作，均有具体请求体，另检验 46 组备选请求。 |
| 模型与响应 | 218 个模型、14 个通用响应 | 按 OpenAPI 逐项比对。原生导出另检验每个响应示例的所属定义和状态，防止错误绑定通用响应。 |
| 独立 Mock | 359 / 359 | 252 条 HTTP 200、84 条 202、23 条错误。核对条件、目标、响应头、状态码、JSON 正文和禁用脚本与模板。 |
| 选择器 | 359 次命中、1077 次排除 | 以导出的静态规则分别模拟正确值、缺头、改值、另一接口。未调用在线 Mock 服务。 |
| 本地校验 | 2624 次结构与实例校验、90 个拒绝反例 | 生成文件一致，OpenAPI 标准校验通过。每个非 GET 入口均拒绝未知字段。 |
| 重点回归 | [37 项修订断言](check_review.py)、[107 项关联检查](check_chains.py) | 校验输入约束、证据顺序、跨入口状态、任务计数、复制隔离、清理范围及报告。 |
| CLI 与协议 | 37 条命令、16 份合成协议样例 | 仅解析命令及参数、核对报文和关联字段。 |

导出器将根信息写成 OpenAPI 3.0.1、项目版本 1.0.0。服务端地址、契约版号、根级鉴权和 PRD 固定提交以仓内 OpenAPI 为准。每个操作都核对 `DS2Local` 与 `X-DS-Token`，原生导出再查激活的鉴权组件。接口范围的原生导出按引用收集模型，四个独立文件相关定义通过完整 OpenAPI 的 components.schemas 及模型列表核对。

本次核验只覆盖静态契约、固定 Mock 及其导出。未执行候选产品处理器、候选 CLI、真实设备收发、媒体解码、协议兼容性测试、平台联调、容量试验、产品界面验收或独立 QA。以上未执行项均不计通过。既有仓库 CI 的隔离检查单列在 PR 中。

## 独立复核入口

在本目录执行 [README 中的命令](README.md#复核)。有权限的维护者另用同版本 CLI 对同一分支只读导出，过滤模块 9078889 和索引内的接口 ID，只把原始文件保存在本地私有目录。不要把密钥、原始项目设置或带认证的 URL 放进交接记录。

```sh
python3 check_apifox.py
python3 check_apifox.py --exports "$PRIVATE_EXPORT_DIR"
python3 check_apifox.py --exports "$PRIVATE_EXPORT_DIR" --exact
```

`--exports` 目录包含 `branch.json`（branch get 按 AI 分支名和项目读取）、`endpoints.json`（endpoint list 按模块和 /sim/v2 过滤，一次取全）、`mocks.json`（mock list）、`export-openapi.json` 和 `export-native.json`（分别用 openapi 3.0、apifox 形式导出同一批接口）。接口、Mock 和导出命令显式指定 `--project 6629203 --branch ai/20261223-from-main-deviceSimulatorV2`。脚本默认只读，新增脱敏索引需指定尚不存在的 `--index-out` 目标。`--exact` 额外核对两份原始文件的字节摘要。后续工具元数据若变化，应保留双方原始摘要和差异说明。

## 责任与生效

| 参与方 | 本次交接物 | 后续签收依据 |
|---|---|---|
| Device Simulator 管理服务 | HTTP 结构、对象归属、幂等、并发、恢复和资源释放 | 运行真实候选逻辑，替换协议及存储依赖。验证状态读回和副作用。 |
| Device Simulator Vben 与 CLI | 同一版本、ID、失败语义和 Mock | 分别检查交互及非交互场景，含操作受理、重连、断开、互斥和清理。 |
| SIP 与 ONVIF 适配 | [协议矩阵](protocols.md)和原生样例 | 锁定制品并按方向核对实得，既有 SDK 不在此升级。 |
| 独立 QA | 同版文件摘要、验收矩阵、正反例和异常恢复 | 在独立干净候选分轮复验，分别记录执行、失败、跳过和未覆盖。未执行不可记通过。 |
| 其他消费者 | Voglander 只提供独立平台动作与诊断。Apifox 管理自动化回归。 | 不要求其他仓在本次变更中部署或改接口。 |

本稿仅定义契约。正式冻结须由提供方和消费方分别确认版本与样例摘要。当前不合入主线、不发布、不部署。回退时继续使用旧接口和原 Apifox 主线快照，不需要清理公共资源。
