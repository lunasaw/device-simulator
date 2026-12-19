# 204 条设备能力 Mock 契约验收

2026-12-19，扩展候选连续两轮各通过 **204/204**，每轮失败、跳过、漏项、重复均为 **0**。本次给此前未验证的 139 条补齐 Mock 契约，并重新执行另外 65 条。两轮均从空结果目录开始，未沿用历史成绩。按项目约定，契约通过即完成设备能力验收。

| 范围 | 本次补验 | 此前已有证据 | 第一轮 | 第二轮 |
| --- | ---: | ---: | ---: | ---: |
| [核心管理](../capabilities/core-matrix.md) | 10 | 4 | 14/14 | 14/14 |
| [GB28181](../capabilities/gb28181-matrix.md) | 97 | 1 | 98/98 | 98/98 |
| [ONVIF](../capabilities/onvif-matrix.md) | 5 | 59 | 64/64 | 64/64 |
| [媒体](../capabilities/media-matrix.md) | 27 | 1 | 28/28 | 28/28 |
| 全部设备 | 139 | 65 | 204/204 | 204/204 |

[能力清单](../capabilities/device-list.md)按设备编号列出实现、来源及边界。[能力唯一源](../capabilities/capabilities.yaml)中另有 3 条测试工具和 4 条外部观察，保留原归属和状态，未纳入 204 条分母。每个设备 ID 对应一个 TC 和一个最终结果。每一轮的全部检查通过后，脚本才接受当轮清单。

## 候选和证据

| 轮次 | 时间 UTC | 运行摘要 | 编号、TC、入口及检查内容 |
| --- | --- | --- | --- |
| 1 | 08:53:17 – 08:53:39 | [full-1.txt](contracts/full-1.txt) | [full-1.tsv](contracts/full-1.tsv) |
| 2 | 08:53:39 – 08:54:07 | [full-2.txt](contracts/full-2.txt) | [full-2.tsv](contracts/full-2.tsv) |

- 模拟器代码与测试提交为 [32cb3b5](https://github.com/lunasaw/device-simulator/commit/32cb3b56f1988bb663fd38b5046994d10bd193b7)。从该提交创建干净工作树，以 JDK 17 离线打包一次。验收后只更新文档、证据、能力表及其校验工具和技能说明。
- ONVIF 使用 [Onvif-Proxy #8](https://github.com/lunasaw/Onvif-Proxy/pull/8) 的 `cc0804912356c72dcef64c0ae94303e2ed763395`。历史报警使用 [Sip-Proxy #82](https://github.com/lunasaw/Sip-Proxy/pull/82) 的 `f3e4d48faf0697040ffa494df6c54e1a10310131` 和显式 sip-proxy-1 方言。默认 Maven 依赖保留 Onvif-Proxy 0.1.2 和 Sip-Proxy 1.8.10。全量能力依赖[扩展构建及相应配置](../roadmap/extended-build.md)。
- 两轮使用同一份扩展 JAR，SHA-256 为 `3cdbf4cc8c3d5d135e381df2f35f6c9e40cc05a43f0c17ce2dca6acc5812a1b1`。两个 TSV 逐字节相同，SHA-256 均为 `2328fbcdc9df6a15181f0529704341f127222f4ef7464271a6bee090785b4ffd`。

## 本轮实际检查

| 入口 | 每轮设备条数 | 检查范围 |
| --- | ---: | --- |
| [CoreContracts](../../scripts/contracts/CoreContracts.java) | 14 | 配置快照与故障回滚、启动代际、CLI 与页面共用处理链路、指标、故障命中与恢复、批次取消及双协议去重 |
| [GbRegistrationContracts](../../scripts/contracts/GbRegistrationContracts.java) | 10 | 注册、挑战、拒绝、续租、心跳、注销、重连、版本、编码及事务去重 |
| [GbDialogContracts](../../scripts/contracts/GbDialogContracts.java) | 38 | 租期到期清退媒体、16 条直播、13 条检索回放下载和 8 条广播对讲 |
| [GbControlContracts](../../scripts/contracts/GbControlContracts.java) | 49 | 查询、目录、配置、云台、事件和位置，核对非法输入、分页应答、时序及关联 |
| [GbAlarmHistoryMock](../../scripts/GbAlarmHistoryMock.java) | 1 | 历史报警过滤、分页、隔离及上限。同时检查默认包无扩展时显式拒绝 |
| [OnvifContracts](../../scripts/contracts/OnvifContracts.java) | 64 | 发现与身份、凭据、设备服务、Media1/2、成像、PTZ、录像检索与回放、PullPoint 事件 |
| [MediaContracts](../../scripts/contracts/MediaContracts.java) | 28 | 内存编码单元、并发读者与回收、PS/RTP/RTCP、RTSP、录像发布与覆盖、双向 PCMA 及同步 |

每轮另有下列检查，结果均通过，避免把共享断言重复计为设备能力。

- [Apifox 项目 6629203](https://app.apifox.com/project/6629203) 的 main 分支 6336767、模块 9078889、接口目录 102127880。[导出文件](contracts/apifox-ds.json) SHA-256 为 `7cfb1a43def1cfd647eb8dd9c6edcbe5026c397651f11e6dfb2563d5ba9b22fb`。每轮校验 15 个管理接口和 29 条规则，检查精确匹配、错误头和跨接口不命中、响应示例、状态和 Schema。本轮沿用同版契约，未增改云端接口或套件。[历史场景编号与套件 49691](apifox-trace.md) 另列。
- Onvif-Proxy 的 CameraContract 每轮 770 项检查，含 64 次模拟冷启动。共享控制 4 组、录像分派 36 次。模拟器 CameraBridgeMock 11 项、SharedControlsMock 4 组、ReplayWindowMock 37 项。Sip-Proxy 每轮核对当次产生的 4 份 Surefire 报告，9 个测试通过，错误、失败、跳过均为零。

## 调试和修复

- 国标目录订阅补齐视频丢失、存储故障和恢复通知。多页事件发生拒绝或终止时停止后续分发。轨迹检查覆盖方向变化。用例复核了通知类型、序号、时钟和通道隔离。
- 媒体预览在转封装前和返回前都检查当前租约，避免原会话失效后向旧读者交付预览。管理配置、媒体、传输和调度可注入内存替身，默认入口保留原适配器。
- 分组自测发现 PS 接收夹具依赖可选 RTP 标记位，改为按合成 PS 包长度重组并核对时钟、编码标记和收尾。并发租约用例补齐会话上限配置。CLI 夹具修正嵌套 Mock 初始化。
- 整合试跑因汇总器漏列国标 GPS 前缀中断，未记为通过。补齐类别后用空结果、漏项、重复、跳过和未知编号做反向检查，五种情况均被拒绝。随后从第一轮重跑，以上两轮完整通过。

## 复跑和适用边界

在干净的模拟器工作树中使用 JDK 17、Maven、Python 3、PyYAML、jsonschema 和已缓存的构建依赖。两个上游工作树分别检出以上提交。以下示例以相邻目录为准，按实际位置替换。若 Sip-Proxy 离线缓存配有专用 Maven settings，可在命令末尾追加 -s 和该文件的绝对路径。

```bash
scripts/mock-contracts.sh ../Onvif-Proxy ../Sip-Proxy
python3 docs/capabilities/matrix.py
```

[回归入口](../../scripts/mock-contracts.sh)每轮生成独立目录，位于 target/ds-204/round-*。[汇总器](../../scripts/contract-report.py)从各测试进程的成功记录提取编号，与能力源的设备集合做全量比对，拒绝未执行、重复、错组、空断言或缺失，检查两轮 TSV 一致。每项证据可按 TC 编号从矩阵查到所属入口与断言。历史[33 条复核](remaining-33.md)和[默认包接口报告](device-report.md)单独保留。

Mock 使用内存 SIP、SOAP、HTTP 与媒体对端、模拟时钟和存储。CLI 测试使用临时实例描述文件和配置。没有为验收启动监听服务、真实设备、平台联调、浏览器、FFmpeg 或压测。结果覆盖协议与设备行为契约，不推断实机互通、真实解码质量或容量。仓库自动 CI 单独记录。运行命令、页面地址和第三方接入选项见[启动指引](../../README.md)、[CLI](../platform/cli.md)及[运行配置](../architecture/runtime.md)。
