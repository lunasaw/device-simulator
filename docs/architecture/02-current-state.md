# 调查基线与实现边界

本轮新增入口的实现、配置和限制见[运行模型](runtime.md)及[候选报告](../acceptance/device-report.md)。以下保留原调查和目标设计。

2026-12-19 本地快照。分支按本机 Git 引用记录，未切换或拉取。文件定位相对各自仓库，跨仓核对请使用对应 SHA。结论分源码、已观察结果、历史实验、设计建议四层。验收数字只取[同版记录](../acceptance/baseline.md)。

| 只读对象 | 分支与提交或摘要 | 本次核查与限制 |
| --- | --- | --- |
| device-simulator | master `771a18f724f90403186984019ae6fd2735aa6fe1` | 基线无跟踪文件修改。两个已有 Finder 元数据文件不纳入。模块见下表 |
| voglander | codex/phase5-governance `55bdcf6db35e5d90b6101fcafd0241744c198e7b` | 工作树有规范及文档改动，业务 Java 与 POM 未列为改动。未以公共后端版本替代源码 |
| voglander-vben-frontend | dev `14e2b6cc1dc958f5b61f32d0cd357164b036feeb` | web-antd 页面、API、测试登记。与后端分别调查，不代表配对实测 |
| Sip-Proxy | master `553ac85f27f09732d4cf8783f1251d40b4634bf7` | 模拟器与平台均依赖 1.8.10。原生大档对 sip-common 制品另有摘要要求 |
| Onvif-Proxy | master、v0.1.3 `60ed21cdf3449266626c40930aebf33888da3172` | 模拟器与平台使用 0.1.2，对照 v0.1.2 `30d10fd30fdb8b3d0b3cb0577e1dececbb6dd2ec`，PR4 为独立候选 |
| ci-local | 无 Git 元数据。APIFOX_CONTRACT.md SHA-256 `9359fdcd08252ba4621e90cbed5af06d7ffd4d0cf8f18aba80862e7d5329f166` | APIFOX_REVIEW.md `b759918d1e2fa2d479306fc769bf7c7895e8eeac24dd66e4d4eeac96bc8775e2`，LOCAL_CODEX.md `5c69b8d18d089573b6d770ff7c4226a1195fba9bba31b3459681440fdc9cf7cc`，companions.sh `342e7844cbf881b1fbce636b5f6f776f66e2fe017a5260d6709762b136de8f04` |

## 入口与构建

- [POM](../../pom.xml) 的 0.1.0-SNAPSHOT 默认入口 SingleGbMain，运行时依赖复制至同级 lib。Java 17，JDK HttpServer、Jackson、SLF4J。默认 verify 走 Surefire，live-smoke 加 Failsafe，onvif-paired-pr4 加两棵源码树、替换版本，须清洁构建。无默认外置数据库。
- [Dockerfile](../../Dockerfile) 编译并执行 verify，JRE 加 FFmpeg。[基线 Compose](../../compose.yaml) 是 Linux host 网络，credentials 准备临时凭据，peer 的 UDP 15060、证据 18081 与模拟器 18090 分进程，内存限制分别 768/640 MiB。未给 ONVIF 两路 URI。可选 [JMeter 镜像](../../Dockerfile.jmeter) 只测 [状态请求](../../loadtest/status.jmx)。
- [统一镜像](../../Dockerfile.unified) 直接复制构建结果，JDK17、Python 3.11+、FFmpeg。入口 [unified-entrypoint.sh](../../scripts/unified-entrypoint.sh) 为原生 runner 配测试凭据。容器 HTTP 监听所有接口，[Compose](../../compose.unified.yaml) 仅发布宿主回环，持久卷 console-state，开启内置演示，与已接平台的外置设备相互独立。
- [首页](../../src/main/resources/index.html) 有数量/比例换算、状态轮询和原生任务，表单初值 20,000 不表明通过。旧 API 使用 query 参数。原生页面读取服务端配置，随包 SDK 仅 1、2 台。手动页与批量任务的状态、停止动作互相独立。
- [脚本目录](../../scripts) 中 browser-e2e 验基线双设备与对端，browser-native-ui 验原生界面，browser-unified 验演示与原生小档共存，browser-single-gb 拉临时对端，accept-sip-lab 另读 peer，resource-snapshot 采 JVM 资源。构建 PR4 与 paired-mixed 均为可选路径。[CI](../../.github/workflows/build.yml) 小档冷启动不覆盖 live-smoke 全部用例。

## 模块审查

代码根为 [main](../../src/main/java/io/github/lunasaw/devicesimulator)，测试根为 [test](../../src/test/java/io/github/lunasaw/devicesimulator)。右列为按设备端范围整理的演进建议，左侧保留调查事实。类名同文件名。

| 接点 | 已有机制和限制 | 兼容扩展位置 |
| --- | --- | --- |
| core/ProtocolEngine | start、tick、stop 返回异步 Boolean，close 释放。无法表达部分成功 | 原接口留桥，增加带原因、代际和证据的结果 |
| core/Coordinator | 单任务 flow 与 pulse，初始化按两个前缀造不同设备；窗口 128，每 5 秒维护，15 秒新鲜度；异常可停止整批 | 批次调用共同的设备启停方法，保留 fence、旧 snapshot 和未核验语义 |
| gb/GbEngine | 单 UDP socket、专用接收线程、事务超时 2300ms、总槽 1024 和续期槽 64。按设备维护事务与认证。handleQuery 仅目录与状态，ID 只比设备 | 分出命令路由和设备读模型，父设备路由再验通道，不能直接将通道加入注册表 |
| gb/SingleGbMain、ManagedSipBundle | CLI 自动注册，Web 等显式操作；托管 properties 校验 revision 但未作为运行版本保留 | 旧参数和配置文件复用同一配置解析器，给 CLI 增加无界面联调入口 |
| gb/SingleGbSession | 10 秒心跳，单线程维护定时器，失联断流和重试，私网配置无媒体 | 重用状态转换，定时任务改带 epoch；CLI 与手动控制调用同一设备 |
| gb/SingleGbWeb、SingleGbDemoPeer | 根或 /manual/，串行操作，同源检查，演示对端自动邀请、统计包 | 保留旧路由。明确内置上级与外部平台及独立证据的区别 |
| gb/SingleGbMonitor | 内存中 100 条事件、30 个心跳样本，重启清空 | 用脱敏事件投影生成设备视图，不以单一 monitor 汇集多设备 |
| gb/media/LabLiveDispatcher | RESERVING 到 AWAITING_ACK，单活会话、历史对话和超时。撤销及迟到释放 | 按对话分配 lease，保留旧对话隔离测试 |
| gb/media/LabLiveNegotiation、RtpReceiverPolicy | 只接受指定 IPv4 回环、单 video、Play、UDP、PS；兼容模式接受有界动态端口及多格式 | 先按对端选兼容策略，再预留传输。策略外拒绝 |
| gb/media/LocalPsFixtureProvider | FFmpeg 20 秒 H.264、160×90、10fps、静音，VOB pack 2048，载荷最多 1200，单租约，MP4 本地预览 | 保留基线实现，引入只读素材及独立时钟游标 |
| onvif/OnvifEngine | 两路显式回环 URI，默认 16，构造上限 32，四个并发探测，单播 500ms。每台 SDK Server 独立，重启身份变化 | 稳定标识与命令状态桥，按设备发布实际可用服务 |
| [PairedOnvifEngine](../../src/paired/java/io/github/lunasaw/devicesimulator/onvif/PairedOnvifEngine.java) | b204db9 专用 group、namespace 身份与 250ms 探测，仍限制 32 | 对照 [配对测试](../../src/paired-test/java/io/github/lunasaw/devicesimulator/onvif)，先完成上游兼容与制品验收 |
| web/Main、ConsoleServer | DS_GB_LAB_PORT 选择 UDP，无媒体；两个 DS_ONVIF_RTSP_* 同时存在才构造 ONVIF。配置文件优先于 DS_SINGLE_DEMO | 保留原挂载与互斥，两个入口调用同一设备操作，展示共用指标 |
| web/NativeRuns | 固定档、独立子进程与报告白名单，状态与普通任务互斥 | 共享预算和报告元数据，隔离 runner 与被测 JVM |
| peer/SipLabPeer、LabSessions | 独立注册、保活及清理观察者 | 验证结果不能由发压侧自己补齐 |

[平台行为](../capabilities/voglander-mapping.md)按实际实现优先。例：PlaybackController 旧注释与 GbDeviceCommandService.controlPlayback 有差异，后者已解析 PLAY_RANGE / PLAY_SPEED，设备确认及实际内容仍需验证。
