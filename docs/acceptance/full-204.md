# 204 条设备能力 Mock 契约验收

2026-12-19，使用 Maven Central 发布的 Sip-Proxy **1.8.12** 和 Onvif-Proxy **0.1.4**，默认打包后连续两轮各通过 **204/204**。每轮失败、跳过、漏项、重复均为 **0**。每轮运行使用独立结果目录，逐条比对全部设备编号和 TC。按项目约定，契约通过即完成设备能力验收。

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
| 1 | 14:34:46 – 14:35:03 | [full-1.txt](contracts/full-1.txt) | [full-1.tsv](contracts/full-1.tsv) |
| 2 | 14:35:03 – 14:35:16 | [full-2.txt](contracts/full-2.txt) | [full-2.tsv](contracts/full-2.tsv) |

- 在 [主干基线 0755edf](https://github.com/lunasaw/device-simulator/commit/0755edfe7dfa7dd51b29eddeca5f81dd68e880e7) 上升级依赖并修复实验上级的版本显示。两轮均在已提交的[候选 f098356](https://github.com/lunasaw/device-simulator/commit/f09835614113533bf3f6ed833c385200f074490b) 上执行。使用 JDK 17.0.21.1 和 Maven 3.10.2，构建输入 `pom.xml`、`src`、`scripts` 的合并 SHA-256 为 `f08b918dfbfc74f5930928cb169335cf998eeba0d02001385042186fcb59f524`。
- [Sip-Proxy 1.8.12](https://repo.maven.apache.org/maven2/io/github/lunasaw/gb28181-common/1.8.12/) 的 gb28181-common、gb28181-client、gb28181-server 和 sip-common 均来自同一版本。上游 [PR #83](https://github.com/lunasaw/Sip-Proxy/pull/83) 合入后完成 [Central 发布](https://github.com/lunasaw/Sip-Proxy/actions/runs/50477131297/job/155750940637)。[Onvif-Proxy 0.1.4](https://repo.maven.apache.org/maven2/io/github/lunasaw/onvif-server/0.1.4/) 的 onvif-client 和 onvif-server 保持原版。
- 六个运行时 SDK JAR 与从 Maven Central 独立下载的对应文件逐字节相同，摘要见两轮运行记录。脚本核对模拟器 JAR 的 Class-Path、测试类路径、SDK 内置版本及内容摘要，检查模拟器 JAR 未打入 SDK 协议实现。
- 两轮使用同一个默认 JAR，SHA-256 为 `e0240e36ec086b5db885c34fdc01641b69935c4d9b16fd7b372ca01e50d813b3`。两份 TSV 逐字节一致，SHA-256 均为 `2328fbcdc9df6a15181f0529704341f127222f4ef7464271a6bee090785b4ffd`。与 [1.8.11 验收归档](https://github.com/lunasaw/device-simulator/blob/0755edfe7dfa7dd51b29eddeca5f81dd68e880e7/docs/acceptance/full-204.md) 比对，204 条设备编号、TC、入口、断言和结果均保持一致。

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

## 版本误报修复与复跑

首次构建后，Python 环境缺少 PyYAML，脚本在进入轮次前退出，该次未计入结果。切换到已安装 PyYAML 和 jsonschema 的 Python 3.11 环境后，仅升级依赖的构建连续两轮各通过 204 条。

设备契约没有检查实验上级的版本显示。新增的 [LabSessionsTest](../../src/test/java/io/github/lunasaw/devicesimulator/peer/LabSessionsTest.java) 在内存中复现了误报，加载 1.8.12 时，`GET /api/evidence` 的 `stack` 仍固定为 `Sip-Proxy 1.8.10`。[LabSessions](../../src/main/java/io/github/lunasaw/devicesimulator/peer/LabSessions.java) 现从 sip-common 的 Maven 元数据读取并缓存版本，元数据不可用时返回 `Sip-Proxy unknown`。修复后该类的 2 项单测均通过，失败、错误和跳过均为 0。单测单独统计，上表仅归档修复后从第一轮重新执行的两轮契约。

从模拟器仓库根目录运行，环境需 JDK 17、Maven、Python 3、PyYAML 和 jsonschema。首次运行允许 Maven 下载发布依赖。本次缓存齐全后使用 `mvn -B -ntp -o -Dtest=LabSessionsTest test` 和 `scripts/mock-contracts.sh -o` 离线复跑。无需 SDK 工作树、私有 SDK 版本、额外 profile 或上游源码。协议功能按[部署配置](../roadmap/extended-build.md)选择。

```bash
mvn -Dtest=LabSessionsTest test
scripts/mock-contracts.sh
python3 docs/capabilities/matrix.py
```

[回归入口](../../scripts/mock-contracts.sh)每轮生成独立目录，位于 target/ds-204/round-*。[汇总器](../../scripts/contract-report.py)从各测试进程的成功记录提取编号，与能力源的设备集合做全量比对，拒绝未执行、重复、错组、空断言或缺失，检查两轮 TSV 一致。每项证据可按 TC 编号从矩阵查到所属入口与断言。历史[33 条复核](remaining-33.md)和[默认包接口报告](device-report.md)单独保留。

Mock 使用内存 SIP、SOAP、HTTP 与媒体对端、模拟时钟和存储。CLI 测试使用临时实例描述文件和配置。没有为验收启动监听服务、真实设备、平台联调、浏览器、FFmpeg 或压测。结果覆盖协议与设备行为契约，不推断实机互通、真实解码质量或容量。仓库自动 CI 单独记录。运行命令、页面地址和第三方接入选项见[启动指引](../../README.md)、[CLI](../platform/cli.md)及[运行配置](../architecture/runtime.md)。
