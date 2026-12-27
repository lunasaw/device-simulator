# Apifox 评审交接 · 2.0.0-rc.4

[模拟端与协议实验室审核修订稿](../../superpowers/specs/2026-12-26-peer-role-and-lab-pairing-design.md)是本次变更依据。提供方与消费方使用同一份 [OpenAPI](openapi.json) 与 [Mock](mock.json)。原始导出中的项目配置、账户和连接信息仅在本机私有目录核对，仓库只交付核验结果和[脱敏索引](review-index.json)。

| 核对项 | 评审输入 |
|---|---|
| 项目和模块 | [Apifox 6629203](https://app.apifox.com/project/6629203) / Device Simulator 9078889 |
| 本次 AI 评审分支 | `ai/20261226-from-main-deviceSimulatorPeerLab` ，编号 9012421，来源 main。仅在此分支同步和导出，从未发起合并 |
| 旧版基线 | [rc.3 完整归档](../product-v1-rc.3/review.md)，归档索引仍指向旧分支 9004463。Git 树 eb6ed10c7ddbbe2fdbd17499243d3049fabe3968 与 b29160d 对应目录相同 |
| OpenAPI 3.0.3 | `12f882947b8269089319a9cedf057dbe00503d29e9b1824207a9e181e33793c6` |
| 固定响应 | `6908fa8c451759743ea693d5aa351d99cc51f16aba9f4c21ad46d2111feb9939` |
| 原生协议 | [rc.4 评审向量](rc4-wire/README.md)及[锁定清单](rc4-wire/SHA256SUMS)，清单 SHA-256 `380303dbcf3bfc72cd9a51cb9218053e401dcf361a5d76e83286bba8a321e1be` |
| Apifox OpenAPI 导出 | `6c9d7e19250995c0391fd4366d85192636e469151ed5f9dc706bd8c09a990aa5` |
| Apifox 原生导出，所选接口 | `0dc494145e59ea217898b3ecf2832210bb5d909652f90e738c3b34563d41b9b2` |
| Apifox 原生导出，完整模块 | `e8518965547b8f07332087e7d305078028325797548930f08e42a9d455788aac` |

## 同步与核对

1. 使用 Apifox CLI 2.2.12 从 main 逐项选择旧版 138 个接口、226 个模型、14 个响应组件和 DS2Local 鉴权方案 2098462。新 AI 分支的初次导出按旧版逐接口、逐样例和逐规则核对，匹配 138 个操作与全部 374 条规则。旧评审分支已归档。
2. 先在独立分支准备接口，再用评审源生成候选，按 Device Simulator 的固定模块映射增量导入。138 个接口原位更新，新增 5 个模型。未删除未匹配资源。新建 30 条静态规则，旧场景只有两个实例读回的契约版本随版本号更新。
3. 原始导入不能直接签收。对照导出发现 129 个操作的安全方案引用为名称，两个模板请求体示例被截断，四个操作的新错误样例残留公共响应引用，relations 的说明和追溯扩展未更新。取完整资源、核对标识与路径、校验修改结构后在 AI 分支修订。单条 Mock 查询可能仍显示来源记录，按同分支 Mock 列表和原生导出验证实际选择值、状态、头、响应体与静态开关。
4. 按接口导出的原生文件遗漏 412、428 两个公共响应组件，保留该文件并加取完整模块原生导出，逐字核对 138 项接口定义、响应、示例、规则及两个范围都包含的组件，在完整模块中另查 14 个公共响应和引用。完整模块包含其他历史接口，不纳入本次操作数。修复遗漏的四组响应示例后，两轮独立导出上述三份文件，各文件的 SHA-256 前后一致，两个目录都通过精确索引核对。 导出器自带的项目标题、版本和根字段不作为模拟器版本来源。对照本地 OpenAPI 的组件、方法、路径、参数、示例、错误引用和鉴权。每条 Mock 使用 X-Voglander-Scenario 的完整选择值，核对精确匹配、缺失、改值及错接口行为。消费端还须对比仓库原始字节，不能拿格式不同的 Apifox 导出替换运行时制品。

## 静态验收与业务边界

本阶段交付冻结输入和相同字节的运行时资源。旧处理器不具备只写凭据和注册授权保护。禁止把契约提交单独部署、接入已有实例或处理真实口令。须先完成消费端校验、Phase 1 凭据保管与回滚、权限及拒绝检查，再按后续各阶段实际支持状态开放操作。

- 123 条路径，138 个操作，231 个模型，67 个备选请求，404 条命名响应。核对 87 项旧验收场景、9 项原有补充场景及 EXT-10 至 EXT-15。原有 54 项修订检查、旧 110 项关联检查仍保留，新增 69 项示例一致性检查和 10 项校验器回归，包含双向对调、跨代、释放与运行时原始字节漂移。新旧字段语义见[迁移与回退](migration-rc4.md)。
- [旧版回放](check_compat.py)独立校验 55 个原文件摘要、738 个参数及其 478 个样例、82 个主请求、49 个备选请求、343 个成功响应、1,612 次按接口展开的错误响应、3 种二进制格式、374 条 Mock 和 14 个公共错误。另以 32 个内存变异核实校验器会拒绝漂移。以上有重叠覆盖，不累加为业务用例。
- 旧原生报文 32 份。新增原生向量 21 条，24 项原生校验。仅校验本仓隔离材料，不能用于宣称已收发媒体、完成 SDK 全部功能或通过平台兼容性验收。
- 本次交接只覆盖契约和离线回放。业务、部署、平台、设备、真实媒体和容量结论须另行取证。契约值的本地确认不授权合并分支、发布或部署。

## 独立复核入口

先按[本目录复核](README.md#复核)执行。经授权的维护者使用相同分支、模块和 CLI，依 review-index 中的 138 个 ID 分别导出两次。每轮保存在全新私有目录。

| 文件 | 输入要求 |
|---|---|
| branch.json | branch get，类型 ai，分支名与编号如表 |
| endpoints.json | endpoint list，模块 9078889，第一页 500 项 |
| mocks.json | mock list，以相同分支显式限定 |
| export-openapi.json | export --format openapi --oas-version 3.0 --module-id 9078889 --scope apis --api-ids 接口列表 --include-extension-properties |
| export-native.json | export --format apifox --module-id 9078889 --scope apis --api-ids 接口列表 --no-include-api-cases |
| export-native-all.json | export --format apifox --module-id 9078889 --scope all --no-include-api-cases |

资源命令显式提供 --project 6629203 和 --branch `ai/20261226-from-main-deviceSimulatorPeerLab`。运行下列命令时只传目录，不复制密钥或导出原文到仓库。离线默认命令只核本地索引。若原始摘要不同，保留差异并追查，禁止以格式化或重写锁消除差异。

~~~sh
python3 check_apifox.py --exports "$PRIVATE_EXPORT_DIR"
python3 check_apifox.py --exports "$PRIVATE_EXPORT_DIR" --exact
~~~
