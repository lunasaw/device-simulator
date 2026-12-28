# Device Simulator 设备端方案

**产品规划**　[Device Simulator 产品需求文档 v1.0](product/device-simulator-prd.md) 定义独立模拟器、协议实验室、Agent 操作与首期验收范围。以下运行说明和验收记录描述各自对应的版本。

**首期契约评审**　[控制面 2.0.0-rc.3](contracts/product-v1/README.md) · [审核与修订](contracts/product-v1/audit.md) · [三端操作](contracts/product-v1/operations.md) · [协议与媒体](contracts/product-v1/protocols.md) · [逐项验收](contracts/product-v1/traceability.md)。新路径 `/sim/v2` 为待评审定义，现行接口与历史验收范围保持不变。

**演进方案（审核修订稿）**　[角色与协议实验室设计](superpowers/specs/2026-12-26-peer-role-and-lab-pairing-design.md)以 `b29160d` 为基线，区分 [5 个协议角色](superpowers/specs/2026-12-26-peer-role-and-lab-pairing-design.md#roles)、[8 类配对与 9 条路径](superpowers/specs/2026-12-26-peer-role-and-lab-pairing-design.md#pairs)和[两轮 Mock 通过的 204 项设备能力](superpowers/specs/2026-12-26-peer-role-and-lab-pairing-design.md#inventory)。D1–D5 保留，已纳入 [10 项审核意见](superpowers/specs/2026-12-26-peer-role-and-lab-pairing-design.md#review)。另见[服务层复测结果](superpowers/specs/2026-12-26-peer-role-and-lab-pairing-design.md#probe)和[后续验收安排](superpowers/specs/2026-12-26-peer-role-and-lab-pairing-design.md#acceptance)。

当前进度见 [Apifox DS-029.3 契约与两轮 Mock 报告](acceptance/contracts/ds-029.3/README.md)、[204 条设备能力全量 Mock 验收](acceptance/full-204.md)和[发布版 SDK 配置](roadmap/extended-build.md)。下方原始设计、默认构建和历史验收结果保留作对照。

[当前候选使用说明](../README.md) · [部署选项与运行模型](architecture/runtime.md) · [默认包历史接口报告](acceptance/device-report.md) · [Apifox 步骤追溯](acceptance/apifox-trace.md)。原有调查以 771a18f 为基线，以下设计与验收要求保留。

用一个 Java 17 程序模拟摄像机和多通道 NVR，向支持 GB28181 或 ONVIF 的上级提供设备响应、真实音视频和设备录像。Voglander 是联调对象之一。更换获准目标不应要求改代码或安装指定厂商的管理平台。

**两种用法共用同一批设备、同一套动作和同一份指标。** CLI 面向脚本，Web 面向操作人员。控制入口只改变设备自身条件。真实点播、回放、云台命令和订阅由对端发起。平台权限、代理、云录像、测试编排与报告由外部系统负责。

| 我现在想做什么 | 先读 | 结果怎么判断 |
| --- | --- | --- |
| 使用当前版本 | [运行说明](../README.md) · [设备能力 Skill](../.agents/skills/device-simulator/SKILL.md) | [源码现状](architecture/02-current-state.md) · [同版测试记录](acceptance/baseline.md) |
| 从测试中心压测 Voglander | [本机复跑步骤与结果](acceptance/test-center-pressure-20261227.md) | 交叉核对设备、通道、心跳、事件、解码与清理，分开记录平台和本机基线 |
| 用脚本跑端到端联调 | [CLI 设计与顺序](platform/cli.md) | 按条件等待和退出码判断每步，用[独立对端](acceptance/entrypoints.md)核对实际业务 |
| 人工联调其他平台 | [选择目标与指标页](platform/web-console.md) · [网络边界](architecture/08-network-and-deployment.md) | 对照[指标定义](platform/observability.md)检查注册、心跳、命令、出流、异常与清理 |
| 了解实现和排期 | [总体方案](architecture/01-overview.md) · [首批任务](roadmap/README.md) | [四阶段计划](roadmap/implementation-phases.md) · [逐项开发明细](roadmap/development-backlog.md) |
| 查某一条能力 | [维护源与生成规则](capabilities/README.md) · [SDK 分工](roadmap/sdk-gap-analysis.md) | [设备独立验收](acceptance/README.md) · [故障恢复](acceptance/fault-recovery.md) |

**现状与计划分开阅读。** 基线 `771a18f` 已有单机国标回环直播、批量信令、部分 ONVIF 服务和既有控制台。托管私网配置仅信令。新 CLI 子命令、共享指标页、多通道、双协议共享和设备录像等按任务逐项实施。下文属于设计，不能据此认定已上线、已开放网络或已达到容量目标。

## 设计与专项

- **架构** · [五个模块](architecture/03-target-architecture.md) · [设备与通道](architecture/04-device-domain-model.md) · [生命周期](architecture/05-lifecycle-and-state.md) · [并发和资源](architecture/06-concurrency-and-resources.md) · [文件与恢复](architecture/07-persistence.md) · [设计取舍](decisions/README.md)
- **设备操作** · [共用控制入口](platform/management-api.md) · [设备行为](platform/scenario-engine.md) · [局部故障](platform/fault-simulation.md) · [双入口验收](acceptance/entrypoints.md)
- **协议与能力** · [国标](protocols/gb28181/README.md)及[矩阵](capabilities/gb28181-matrix.md) · [ONVIF](protocols/onvif/README.md)及[矩阵](capabilities/onvif-matrix.md) · [媒体矩阵](capabilities/media-matrix.md) · [公共能力矩阵](capabilities/core-matrix.md)
- **媒体** · [出流与收音](media/media-engine.md) · [素材](media/media-source.md) · [会话](media/media-session.md) · [PS/RTP](media/ps-rtp.md) · [RTSP](media/rtsp.md) · [设备录像](media/recording-engine.md)
- **外部参考** · [Voglander 消费者映射](capabilities/voglander-mapping.md) · [V01–V16 隔离联调](acceptance/voglander-integration.md) · [专项容量计划](acceptance/performance.md) · [历史分支](roadmap/historical-branch-review.md)

## 保留的旧资料

| 资料 | 适用范围 |
| --- | --- |
| [根 README](../README.md) | 当前打包与既有控制台入口。早期大档描述须结合 SDK 限制阅读 |
| [早期构建候选](README-candidate.md) · [云机记录](acceptance/cloud.md) | 早期阶段与 20,000 信令试验，不作当前主干能力结论 |
| [ONVIF 早期引擎](onvif-engine.md) · [PR4 配对](onvif-paired-pr4.md) | 共享监听现随 0.1.4 提供。早期记录见基线 B4 补测 |
| [Voglander 接入前说明](voglander-single-device-acceptance.md) | #7 实施前，后续 #8 和 #11 已改变直播兼容行为 |
| [压力机原案](superpowers/specs/2026-12-08-sip-load-machine-design.md) · [复审](superpowers/specs/2026-12-08-sip-load-machine-review.md) | 2026-12-08 规模假设和交付目标，非验收报告 |
| [早期计划](superpowers/plans/2026-12-08-pressure-machine.md) · [原生控制台计划](superpowers/plans/2026-12-08-native-pressure-console.md) | 旧实现顺序、非默认档和未完成事项，只作变更历史 |
