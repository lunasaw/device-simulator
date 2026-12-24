# 验收入口

本项目按 [Mock 契约](acceptance-standard.md)验收。

- DS2 v2 控制面与 `sim v2` CLI（138 个 OpenAPI 操作）的契约验收范围、审查回归与边界见 [DS2 v2 Mock 契约验收](ds2-v2-mock-contracts.md)。
- 接口契约见 [Apifox DS-029.3 归档](contracts/ds-029.3/README.md)，包含 51 个接口、434 条 Mock 规则和 65 个自动化场景的两轮逐步报告。
- 设备能力的执行结果、脚本和边界见 [204 条全量验收](full-204.md)。[此前 33 条复核](remaining-33.md)保留上游依赖与开关说明。

以下为历史与可选专项入口。

先从[矩阵](../capabilities/README.md)选能力及 TC 编号，再按[分层标准](acceptance-standard.md)选环境和最小用例。执行结果分别查[本轮接口报告](device-report.md)、[接口与测试步骤追溯](apifox-trace.md)及[历史基线](baseline.md)。

| 要验证的结果 | 操作手册 |
| --- | --- |
| 注册、设备查询、控制、媒体信令 | [GB28181 对端场景](gb28181-cases.md) |
| 服务发现、认证、PTZ、订阅及录像 | [ONVIF 客户端场景](onvif-cases.md) |
| 画面、声音和时间 | [媒体解码场景](media-cases.md) |
| 无界面脚本、人工接入其他平台、指标一致性 | [CLI 与 Web 验收](entrypoints.md) |
| 身份、配置恢复、批量 | [公共能力场景](core-cases.md) |
| 故障和撤销 | [恢复用例](fault-recovery.md) |
| 可选的 Voglander 平台消费 | [V01–V16](voglander-integration.md) |
| 性能与残留 | [分档计划](performance.md) |

设备端验收不依赖 Voglander 在线。单协议、双协议、平台消费、容量和原生 SDK 各自取证。每个 TC 按[实际归属](../capabilities/README.md)记录结果，平台业务观察不作为设备交付门槛。

[早期云机记录](cloud.md)仅用于复盘独立上级和长稳问题。当前材料没有正式镜像或大档验收结论。
