# 能力登记和追溯

本项目验收以 Mock 契约为准。[204 条设备能力全量回归](../acceptance/full-204.md)两轮全部通过，包含此前待验的 139 条。另列 3 条测试工具和 4 条外部观察。[33 条逐项复核](../acceptance/remaining-33.md)与[默认制品回归](../acceptance/device-report.md)保留为历史记录。

[capabilities.yaml](capabilities.yaml) 是唯一维护源。选择[国标](gb28181-matrix.md)、[ONVIF](onvif-matrix.md)、[媒体](media-matrix.md)或[公共能力](core-matrix.md)查看生成表。按平台反查从 [Voglander 业务映射](voglander-mapping.md) 的 V 编号和 T 键进入，跨协议同一业务不能把行数相加当覆盖率。

## 设备端范围与阶段

[四阶段开发计划](../roadmap/implementation-phases.md)按设备基础、媒体、设备行为、批量与稳定性推进。组内 `phase` 表示主阶段，行内可用 `phase` 指定更早或更晚的实际交付阶段。`requires` 表示需要先有的组能力，按相关行取用。双协议共享只约束具体的交叉验收行。

扩展候选的 `mock_contract` 记录本轮判定条件，`acceptance` 保留原来的专项观察内容。

行内 `track` 默认“设备”。“测试”用于独立夹具、脚本和 SDK 基准，“外部”仅记录平台或媒体节点观察，生成任务时另列。状态和证据与归属分别维护。平台的使用场景和历史观察不等于设备任务。CLI、Web 和指标从 [T-CORE-API](../roadmap/development-backlog.md#t-core-api) 进入，对应[双入口验收](../acceptance/entrypoints.md)。

## 读一条记录

例如 `GB-QUERY-001`。在源中按 id 查位置和差距，外层 group 给 protocol、category、task、phase、priority、design、requires、scope、done。行内 name、operation、version、business、status、sdk、implementation、evidence、gap、module、dependency、acceptance、case 记录具体事实和交付条件。无实现时 implementation 指现有阻断处或相关实验分支；version 对未实现项表示目标规范，SDK 栏只证明字段、构造、处理器或底层能力。精确依赖基线在文件头和[调查快照](../architecture/02-current-state.md)。

任务 `T-GB-QUERY` 的[提单明细](../roadmap/development-backlog.md#t-gb-query)含该行。用例 `TC-GB-QUERY-001` 由组级[执行流程](../acceptance/gb28181-cases.md)、行内操作和验收断言组成。每次实际报告以 runId、候选 SHA、能力 ID 和用例 ID 关联。V 用例用于集成层，不替代 TC。当前通过仅覆盖 evidence 所写范围，更广的目标见 gap 和 acceptance。

| 状态 | 归类依据 |
| --- | --- |
| 已实现且已验证 | 约定的 Mock 契约已通过，或有此前的独立接口证据。适用制品与范围以该行证据为准 |
| 已实现但未验证 | 已找到可达实现，缺有效执行记录 |
| 部分实现 | 主干已覆盖部分行为，仍有限制或结果不稳定 |
| SDK已支持但未接入 | 上游已有必要实体、解析或执行入口，尚需模拟器接线和状态实现 |
| 实验分支已有 | 非默认分支或配对夹具存在，未在当前入口闭环 |
| 尚未实现 | 需要新增设备逻辑或传输，未定位主干实现 |
| 依赖上游扩展 | 当前库缺接口、字段或状态接缝，需优先验证上游 |
| 不适用 | 归平台或外部服务，模拟器只参与前置或旁路观察 |
| 待确认 | 语义、版本或平台调用证据不足，先核对再排实现 |

遇到多种情况，优先标实际可达路径及其限制，实验和 SDK 事实在对应列补充。编号仅追加，不因优先级变化重排。废弃保留原号并写明原因。新增类别同时更新阶段、用例流程与专项设计。修改源后在仓库根运行以下命令，使用 Python 3 和 PyYAML。

```sh
python3 docs/capabilities/matrix.py --write
python3 docs/capabilities/matrix.py
```

生成[设备状态清单](device-list.md)、四份矩阵和一份任务明细，默认只检查。脚本校验默认 POM 版本、协议分类、编号、任务依赖顺序、四阶段及行级归属、CLI 与 Web 用例覆盖、专项用例与国标和 ONVIF 平台映射中的任务键。若升级 SDK，保留旧版证据的适用范围，复核实现和状态后再更新基线。脚本同时比对两轮归档 TSV 的摘要、编号、TC、入口与验收断言。实际执行须使用验收报告的回归命令。禁止通过手改派生表提升状态。新证据应附环境、执行数和适用范围，历史基线另存。

## Peer / Lab 分阶段登记

`capabilities.yaml` 顶层独立维护 `peer_lab`，用于按阶段（`Phase 1`、`Phase 2A`、`Phase 2B`、`Phase 3`、`ONVIF`）登记模拟端角色与协议实验室新增能力，与上述 204 条设备能力归档互不混算。`matrix.py` 同步校验 `peer_lab` 的连续编号、合法路径（`C1`–`C8`）、`src/main/resources/v2/openapi.json` 的 `operationId`、仓内相对路径 `source`、诚实状态及 JUnit 测试源码声明，并生成[Peer/Lab 能力矩阵](peer-lab-matrix.md)与[Peer/Lab 验收用例索引](../acceptance/peer-lab-cases.md)。

在通过 `scripts/OfflineSurefire.java` 产出指定后缀的离线 Surefire XML 后，可执行以下只读核对（不会自动修改 `capabilities.yaml` 状态）：

```sh
python3 -B docs/capabilities/matrix.py --surefire-dir target/surefire-reports --xml-suffix <offline-suffix>
```
