# 204 条设备能力 Mock 契约验收

2026-12-19，使用 Maven Central 发布的 Sip-Proxy **1.8.11** 和 Onvif-Proxy **0.1.4**，默认打包后连续两轮各通过 **204/204**。每轮失败、跳过、漏项、重复均为 **0**。每轮运行使用独立结果目录，逐条比对全部设备编号和 TC。按项目约定，契约通过即完成设备能力验收。

| 范围 | 第一轮 | 第二轮 |
| --- | ---: | ---: |
| [核心管理](../capabilities/core-matrix.md) | 14/14 | 14/14 |
| [GB28181](../capabilities/gb28181-matrix.md) | 98/98 | 98/98 |
| [ONVIF](../capabilities/onvif-matrix.md) | 64/64 | 64/64 |
| [媒体](../capabilities/media-matrix.md) | 28/28 | 28/28 |
| 全部设备 | 204/204 | 204/204 |

[能力清单](../capabilities/device-list.md)按设备编号列出实现、来源及边界。[能力唯一源](../capabilities/capabilities.yaml)中另有 3 条测试工具和 4 条外部观察，保留原归属和状态，未纳入 204 条分母。每个设备 ID 对应一个 TC 和一个最终结果。每一轮的全部检查通过后，脚本才接受当轮清单。

## 候选和证据

| 轮次 | 时间 UTC | 运行摘要 | 编号、TC、入口及检查内容 |
| --- | --- | --- | --- |
| 1 | 10:18:38 – 10:18:50 | [full-1.txt](contracts/full-1.txt) | [full-1.tsv](contracts/full-1.tsv) |
| 2 | 10:18:50 – 10:19:02 | [full-2.txt](contracts/full-2.txt) | [full-2.tsv](contracts/full-2.tsv) |

- 模拟器使用 JDK 17、Maven 3.10.2，在基线 1717e6c 的干净工作树中应用待提交的全部代码和测试，完成两轮后提交为 [2ea5324](https://github.com/lunasaw/device-simulator/commit/2ea5324e2053bf0ea1174e7887327f1d0bd9ac89)。已核对待测树与该提交的 Git 树一致，均为 `8754221fb8f3fea6dfecf22ac7e8ed9de2cec660`。两轮摘要均记录了 pom.xml、src 和 scripts 的内容摘要。
- [Sip-Proxy #82](https://github.com/lunasaw/Sip-Proxy/pull/82) 仅带入历史报警补丁，合并提交 d875f2c，发布流程回写版本到 91cc020。使用 [Maven Central 1.8.11](https://repo.maven.apache.org/maven2/io/github/lunasaw/gb28181-common/1.8.11/) 的 gb28181-common、gb28181-client、gb28181-server 和 sip-common。[Central 发布记录](https://github.com/lunasaw/Sip-Proxy/actions/runs/50473326886/job/155739128621)。
- [Onvif-Proxy #8](https://github.com/lunasaw/Onvif-Proxy/pull/8) 合并提交 cd6f5f7，发布标签 [v0.1.4](https://github.com/lunasaw/Onvif-Proxy/releases/tag/v0.1.4)。使用 [Maven Central 0.1.4](https://repo.maven.apache.org/maven2/io/github/lunasaw/onvif-server/0.1.4/) 的 onvif-client 和 onvif-server。[发布记录](https://github.com/lunasaw/Onvif-Proxy/actions/runs/50473124993)。
- [首轮发布版回归](https://github.com/lunasaw/device-simulator/blob/1717e6c6487bd9101653049bdf817140dba2f256/docs/acceptance/full-204.md)使用独立缓存，直接通过 Central 解析新制品。本次修复后使用默认 Maven 缓存离线复跑，六个 SDK 文件的 SHA-256 与从 Central 下载的文件分别一致。回归脚本核对运行时清单、测试类路径、六个 SDK JAR 的内置版本及内容摘要。模拟器 JAR 内没有打入 SDK 的协议实现。
- 两轮使用同一个默认 JAR，SHA-256 为 `e102159bd3e24250a57325863e8d64e47194c5daceab32f0be1a361f15827d4e`。两个 TSV 逐字节相同，SHA-256 均为 `2328fbcdc9df6a15181f0529704341f127222f4ef7464271a6bee090785b4ffd`。与[此前源码候选的 204 条结果](https://github.com/lunasaw/device-simulator/blob/1c120c4ce84db34fa07dd3422404d0379e5c9c6e/docs/acceptance/full-204.md)相比，覆盖范围和逐项断言均保留。

## 本轮实际检查

| 入口 | 每轮设备条数 | 检查范围 |
| --- | ---: | --- |
| [CoreContracts](../../scripts/contracts/CoreContracts.java) | 14 | 配置快照与故障回滚、启动代际、CLI 与页面共用处理链路、指标、故障命中与恢复、批次取消及双协议去重 |
| [GbRegistrationContracts](../../scripts/contracts/GbRegistrationContracts.java) | 10 | 注册、挑战、拒绝、续租、心跳、注销、重连、版本、编码及事务去重 |
| [GbDialogContracts](../../scripts/contracts/GbDialogContracts.java) | 38 | 租期到期清退媒体、16 条直播、13 条检索回放下载和 8 条广播对讲 |
| [GbControlContracts](../../scripts/contracts/GbControlContracts.java) | 49 | 查询、目录、配置、云台、事件和位置，核对非法输入、分页应答、时序及关联 |
| [GbAlarmHistoryMock](../../scripts/GbAlarmHistoryMock.java) | 1 | 历史报警默认关闭，显式启用后检查方言、过滤、分页、隔离及保留上限 |
| [OnvifContracts](../../scripts/contracts/OnvifContracts.java) | 64 | 发现与身份、凭据、设备服务、Media1/2、成像、PTZ、录像检索与回放、PullPoint 事件 |
| [MediaContracts](../../scripts/contracts/MediaContracts.java) | 28 | 内存编码单元、并发读者与回收、PS/RTP/RTCP、RTSP、录像发布与覆盖、双向 PCMA 及同步 |

每轮另有下列检查，结果均通过，避免把共享断言重复计为设备能力。

- [Apifox 项目 6629203](https://app.apifox.com/project/6629203) 的 main 分支 6336767、模块 9078889、接口目录 102127880。[导出文件](contracts/apifox-ds.json) SHA-256 为 `7cfb1a43def1cfd647eb8dd9c6edcbe5026c397651f11e6dfb2563d5ba9b22fb`。每轮校验 15 个管理接口和 29 条规则，检查精确匹配、错误头和跨接口不命中、响应示例、状态和 Schema。本轮沿用同版契约，未增改云端接口或套件。[历史场景编号与套件 49691](apifox-trace.md) 另列。
- Onvif-Proxy 的 CameraContract 每轮 770 项检查，含 64 次模拟冷启动。共享控制 4 组、录像分派 36 次。模拟器 CameraBridgeMock 16 项、SharedControlsMock 4 组、ReplayWindowMock 37 项。Sip-Proxy 每轮核对当次产生的 4 份 Surefire 报告，9 个测试通过，错误、失败、跳过均为零。

## 迁移和复跑

已移除本地 SDK 拼装脚本与私有 PR4 profile。ONVIF 适配器由默认源码集编译，报警历史直接使用发布版 SDK 类型。[消费者测试夹具](../../scripts/contracts/sdk/README.md)仅用于测试。新增检查覆盖普通模式、显式命名空间和共享设备开关。发布前 Maven 预检曾因制品尚未同步返回 404，未计入回归。正式制品可下载后两轮均一次通过。

合入 #13 后，[独立 CI 测试](https://github.com/lunasaw/device-simulator/actions/runs/50475025110/job/155744400132)中有一次直播 INVITE 未收到 100 响应。SDK 使用时间戳低 14 位作为初始 CSeq，可能取到 0。强制 SDK 返回 0 后复现相同失败。内置演示上级和测试夹具现在为每个新 Call-ID 设置初始 CSeq 为 1，接收端校验保持不变。修复后 LabLiveDispatcherTest 的 4 项检查和默认 Maven verify 的全部 43 项测试通过，跳过 0 项。上表记录修复后重新执行的两轮 Mock，独立 CI 与 Maven 测试不计入 204 条。

从模拟器仓库根目录运行，环境需 JDK 17、Maven、Python 3、PyYAML 和 jsonschema。首次运行允许 Maven 下载发布依赖，缓存齐全后可给脚本传入 -o。无需 SDK 工作树、私有 SDK 版本、额外 profile 或上游源码。协议功能按[部署配置](../roadmap/extended-build.md)选择。

```bash
scripts/mock-contracts.sh
python3 docs/capabilities/matrix.py
```

[回归入口](../../scripts/mock-contracts.sh)每轮生成独立目录，位于 target/ds-204/round-*。[汇总器](../../scripts/contract-report.py)从各测试进程的成功记录提取编号，与能力源的设备集合做全量比对，拒绝未执行、重复、错组、空断言或缺失，检查两轮 TSV 一致。每项证据可按 TC 编号从矩阵查到所属入口与断言。历史[33 条复核](remaining-33.md)和[默认包接口报告](device-report.md)单独保留。

Mock 使用内存 SIP、SOAP、HTTP 与媒体对端、模拟时钟和存储。CLI 测试使用临时实例描述文件和配置。没有为验收启动监听服务、真实设备、平台联调、浏览器、FFmpeg 或压测。结果覆盖协议与设备行为契约，不推断实机互通、真实解码质量或容量。仓库自动 CI 单独记录。运行命令、页面地址和第三方接入选项见[启动指引](../../README.md)、[CLI](../platform/cli.md)及[运行配置](../architecture/runtime.md)。
