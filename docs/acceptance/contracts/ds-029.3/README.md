# DS-029.3 接口契约与两轮 Apifox Mock 验收

2026-12-19，两轮均通过全部 65 个场景。验收范围为 Apifox 本地 Mock 的请求、规则选择与响应断言，不涉及真实设备、平台联调或性能验证。

[契约快照](contract.json) · [接口与场景索引](guide.md) · [逐场景对照表](scenarios.tsv) · [SHA-256 清单](SHA256SUMS)

| 逐步报告 | 场景通过 | 请求通过 | 断言通过 | 命中独立规则 | 失败 | 待执行 | 跳过 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| [第一轮](round-1/verified.json) | 65/65 | 527/527 | 1,054/1,054 | 434/434 | 0 | 0 | 0 |
| [第二轮](round-2/verified.json) | 65/65 | 527/527 | 1,054/1,054 | 434/434 | 0 | 0 | 0 |

## 来源与执行方式

- [Apifox Voglander 项目](https://app.apifox.com/project/6629203) 的 `main` 分支（6336767），Device Simulator 模块 9078889，套件 49868，环境 51200487。
- 模拟器候选提交 [`52b45ae`](https://github.com/lunasaw/device-simulator/commit/52b45ae547e7dc4dc401ea1ae9f5bf54a8825af9)。快照含 51 个接口、303 个响应定义、410 条非空示例和 24 条空响应。后续契约变更先在 Apifox 维护，再导出新版本。
- 按套件顺序读取 65 个场景的运行配置，组成同一份本地集合，用 Apifox CLI 2.2.12 连续两轮请求桌面端 Mock 引擎。19 个同路径的 `GET /api/status` 请求用 `apifoxApiId` 区分单机与批量接口。前期诊断和路由试跑未计入两轮验收。
- 每步核对 HTTP 状态和响应内容，预期的错误响应也须通过两项断言。CLI 的 `stats.steps.total` 误报为 8。核验时逐条比对了场景顺序、步骤树、实际请求、日志和断言结果，两轮的 527 个步骤及结果一致。

## 核对归档

在本目录运行 `shasum -a 256 -c SHA256SUMS` 可校验快照、索引、对照表与两份报告。契约的 SHA-256 为 `c60e22f66604e408f7067a8e0926aa97914d333267dbd902e6f8c430a00149e1`，与两份报告的 `summary.contractSHA256` 一致。

两份脱敏报告的 `steps` 保留场景、步骤、用例、接口、Mock 规则、选择值、HTTP 状态和断言数。原始 CLI 报告、日志和运行集合仅保存在本地，各自的 SHA-256 见 `summary.reportSHA256`、`summary.logSHA256` 和 `summary.runFileSHA256`。

[204 条设备能力验收](../../full-204.md)继续使用[原契约快照](../apifox-ds.json)，与本次接口验收分开统计。
