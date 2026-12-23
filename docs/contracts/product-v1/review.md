# Apifox 评审交接

| 项目 | 评审基线 |
|---|---|
| 需求 | [Device Simulator PRD v1.0](https://github.com/lunasaw/device-simulator/blob/4f0b78b4e90a1f06f36c7878b222872d7bf8890e/docs/product/device-simulator-prd.md) · SHA-256 `139d763c2167133958da6cc21f12f5e1a93ad2bc8be9fd2ef106e174090dbe03` |
| 本仓工作基线 | lunasaw/device-simulator · work · `4f0b78b4e90a1f06f36c7878b222872d7bf8890e`，与读取时主线合并提交 `016acac010c5064f75c547306d728c5d2873ee22` 文件树一致 |
| 协作项目 | [Voglander 6629203](https://app.apifox.com/project/6629203) · Device Simulator 模块 9078889 |
| 评审分支 | `ai/20261223-from-main-deviceSimulatorV2` · ID 9004463，创建时指定 main 6336767。未合并、未发起合并请求。 |
| 定位样例 | [读取实例](https://app.apifox.com/web/project/6629203/apis/api-551430223-run) · [发起点播](https://app.apifox.com/web/project/6629203/apis/api-551430302-run) · [启动压测](https://app.apifox.com/web/project/6629203/apis/api-551430325-run)。链接由分支导出提供，若客户端仍停在 main，先选择上述 AI 分支。 |
| 候选控制面 | `2.0.0-rc.1`，OpenAPI 3.0.3。新增 13 个业务目录、120 条路径、134 个操作、207 个模型、14 个通用响应和本机鉴权组件 DS2Local。 |
| 输入 | [openapi.json](openapi.json) · [mock.json](mock.json) · [原生样例](wire/) · [SHA-256](SHA256SUMS) |
| 定位与摘要 | [接口 ID、Mock ID 及两种原始导出的 SHA-256](review-index.json)。用 operationId 查 endpoints，用场景选择值查 rules。 |

所有输入和响应使用合成标识。分支中的 Mock 以 `X-Voglander-Scenario` 的完整选择值区分，规则内容来自 [mock.json](mock.json)。本版只在新建 AI 分支设计控制接口和 Mock。示例未绑定真实平台凭据，未向外部目标运行用例。历史 [DS-029.3](../../acceptance/contracts/ds-029.3/README.md) 与 [204 项验收](../../acceptance/full-204.md) 归属原版本，不合并计数。

## 回读方式

1. Apifox CLI 2.2.12 用已确认的来源分支创建隔离 AI 分支。核实模块、已有路径和 DS2 模型。按模块 ID 导入生成的 OpenAPI，使用 ignore 避免覆盖既有资产。首次新增 134 个接口，错误、忽略、删除均为零。
2. 初次转换未把根级鉴权传播到端点。生成器改为每个操作显式声明 DS2Local，重新导入本次新建的接口，未新增重复路径。把导入默认的 released 状态改为 developing，避免误读为服务已交付。
3. 导入器处理含 value 字段的模板请求时只保留了内层值。按原输入和完整 requestBody 校正 createTemplate、editTemplate 示例，保持模型引用。后续同类导入需核对示例根对象。
4. 所有独立 Mock 先用 cli-schema validate 检查，再按本分支的接口 ID 创建。遇到响应丢失或网关错误先精确列出原接口规则，已有同名规则不重复创建。该 CLI 的 mock get 对本 AI 分支首条规则返回 Not found，因此以同分支 mock list 核 ID、Apifox 原生格式导出核条件和正文。
5. 将同一分支的原生导出与 OpenAPI 分开比对。导出会增加排序、示例标题、空头、空查询示例、鉴权配置等展示信息。忽略上述元数据，保留方法、路径、参数位置和必填、正文类型、模型、错误、状态、示例和实际授权要求。原生文件带项目级设置，不放入仓库或交付包。

## 核验结果

2026-12-23 UTC 16:06 与 16:08 完成两轮回读。两轮均从分支独立读取列表、OpenAPI 与 Apifox 原生文件。相同格式的两份导出原始字节摘要一致。所有结果只覆盖本轮新增资源。

| 检查范围 | 每轮符合 | 失败 | 跳过 | 依据 |
|---|---:|---:|---:|---|
| 控制操作 | 134 / 134 | 0 | 0 | 13 个目录、120 条路径。方法、参数、示例、响应、状态 developing 和实际启用的鉴权一致。 |
| 请求体 | 80 / 80 | 0 | 0 | 79 个写操作与 1 个只读提取动作，均有非空 Schema 和请求样例。 |
| 组件 | 207 模型、14 通用响应、1 鉴权 | 0 | 0 | 模型、响应与 DS2Local 逐个核对，134 项操作均显式绑定组件 2098462。 |
| 独立 Mock | 238 / 238 | 0 | 0 | 逐个核 ID、目标接口、精确匹配条件、状态码、响应头和 JSON。200 有 142 条，202 有 83 条，错误有 13 条。 |
| 离线匹配 | 238 次命中、714 次排除 | 0 | 0 | 对原生导出条件在本地重算。逐条检查原值、缺头、改值、跨接口。无匹配时不推断云端默认响应。 |
| 本地结构与样例 | 2,413 次样例及默认值检查、89 个非法输入 | 0 | 0 | 含重复引用的公共错误体。非法输入全部按预期拒绝。 |
| 调用说明与原生样例 | 30 条 CLI 示例、16 份报文或媒体前缀 | 0 | 0 | 离线解析文档命令、选项和请求体，核对合成消息的关联、长度与方向。 |

导入前已单独验证 238 份 Mock 创建参数，分支回读 ID 与本轮创建记录逐条相符。导出器采用项目级 OpenAPI 3.0.1 与 info.version 1.0.0，省略本机服务器和根级鉴权，保留了接口级鉴权。未修改共享项目设置。生成客户端以本目录的 OpenAPI 3.0.3 和 2.0.0-rc.1 为准。分支创建参数指定 forkFromBranchId=6336767，CLI 对该 AI 分支的详情返回该字段为 0，定位采用实际分支名、ID 和接口 ID。

36 项功能、18 项页面及 87 个验收场景均已映射，另列 9 项边界。此表只记录结构、样例及分支比对。产品验收场景实际执行 0 / 87，未运行云端 Mock 引擎、候选服务、真实 CLI、协议收发、设备、平台联调、性能测试或独立 QA。有效预览的 200 二进制响应仅定义格式，JSON Mock 只模拟预览租约失效。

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
