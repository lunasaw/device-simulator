# 从第一台可联调的设备开始

当前使用 Maven 发布版 SDK。最新 [204 条全量验收](../acceptance/full-204.md)、[33 条开发复核](../acceptance/remaining-33.md)、[构建与配置](extended-build.md)、[Onvif-Proxy 开发提示词](onvif-handoff.md)和 [Sip-Proxy 开发提示词](sip-handoff.md)已更新。下文保留此前记录。

四阶段执行记录见[工作账本](device-progress.md)，协议适配与上游最小复现分别见[国标](gb-progress.md)、[ONVIF](onvif-progress.md)和[媒体](media-progress.md)。下文为原计划和准入条件。

首个可用版本让脚本和人共同操作一台设备。联调人员使用自己的获准上级或客户端，既能无界面启动，也能从页面判断卡在接入、命令还是出流环节。保留旧单机直播、批量和原生工具，先在现有入口上走通最小路径。

[四阶段计划](implementation-phases.md)安排顺序，[逐项开发明细](development-backlog.md)给出前置和验收，[能力源](../capabilities/capabilities.yaml)保存现状与差距。

## 首批可独立交付的工作

| 顺序 | 改哪里 | 交付和反例 |
| --- | --- | --- |
| A 保住已有行为 | CORE-BASE-001，SingleGbSession、GbEngine、OnvifEngine 和现有测试 | 固定已知查询结果、UDP 直播启停、SOAP 身份与主辅 URI 的最小回归。补失败步骤，保留 B3、B5 的限制 |
| B 建立共同设备对象 | CORE-DOMAIN-001、002，旧参数与托管文件 | 同一配置创建 D7、D8。明确设备号和通道表，拒绝冲突。相同配置重启不串号、不恢复旧会话 |
| C 先让脚本跑通 | CORE-API-001、003、004，复用原 JAR 入口和本地控制 | 在不打开页面的进程中完成检查、注册、等待、查询和退出。拒绝、超时、脚本中断和残留能区分，旧启动命令仍工作 |
| D 让人能看懂同一实例 | CORE-API-005、006，保留原首页和手动页 | 换独立测试目标，读回实际配置。页面看国标心跳、ONVIF 就绪及失败原因。CLI 与页面分别操作、相互读回，刷新不重启 |
| E 补齐国标设备和 NVR | GB-REG-001 至 011、GB-QUERY-001、002、GB-CONFIG-001、GB-CATALOG-001 至 003 | 独立上级检查注册、续期、注销、设备信息、基本参数和空、单、多批目录。父地址加通道请求按真实映射处理 |
| F 补齐 ONVIF 入口 | T-ONVIF-DISCOVERY、T-ONVIF-DEVICE 中的阶段 1 行 | 先单播与身份，再受控组播与认证。服务、时钟、端点和序列号可核对。默认制品不支持的能力明确留下差距 |

B 后 C、E、F 可以各自推进。D 使用 C 提供的相同动作和快照，按 E、F 的实际支持逐项展示。旧单路直播在 A 先回归，扩展媒体在阶段 2 接入。每次仅验相关编号。

## 两条交付路径

- **脚本联调**按[CLI 设计](../platform/cli.md)和[联调用例](../acceptance/entrypoints.md)操作。上级、播放器和业务断言由外部驱动。
- **人工联调**按[指标页](../platform/web-console.md)选择另一平台。先看[设备指标](../platform/observability.md)，再对照接收方。Voglander 的[映射与实际入口](../capabilities/voglander-mapping.md)只是一个实例。

协议差距查[SDK 分工](sdk-gap-analysis.md)与[历史实验](historical-branch-review.md)。不移植整条旧分支，不在模拟器里复制协议栈。以上保留开发安排。候选的代码、状态和证据见[本轮账本](device-progress.md)。
