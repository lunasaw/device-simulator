# 基线证据账本

本页保留原提交的历史结果。本轮工作树的制品摘要、两轮独立接口回归和未测专项见[候选报告](device-report.md)。

沿用 2026-12-19 同一台 macOS 主机、JDK 17、提交 `771a18f724f90403186984019ae6fd2735aa6fe1` 的前次隔离记录。本轮重新核对源码、POM 与记录摘要，未重新执行这些业务测试。下列观察属于该次样本，不覆盖当前全部平台版本。

| 证据 | 方法与结果 | 限制 |
| --- | --- | --- |
| B1 | git archive 后运行 `mvn -B -Dmaven.compiler.release=17 -P live-smoke verify`，Surefire 32、Failsafe 11，失败、错误、跳过均 0 | 实际执行数随版本变化。CoordinatorCheck 的三次两万为内存对象 |
| B2 | SingleGbLiveIT 记录一次 484 个 RTP 包、495656 字节 PS、233 个 H.264 帧，另两次各 36 包、18 帧，BYE 后端口释放 | 包含独立接收与解码，不含跨机和音频 |
| B3 | 对上述 JAR 用临时 UDP 上级应答 REGISTER，再按设备 ID 单发 Query。Catalog 和 DeviceStatus 为 200 且有对应响应体，DeviceInfo、RecordInfo、ConfigDownload、PresetQuery 为 501。通道 Playback 与 TCP/RTP/AVP Play 样例为 488，UDP Play 为 200 | 临时探针未纳入仓库。RecordInfo 为设备级样例，不外推平台通道请求一定回 501。源码核实 GbEngine.handleQuery 对父设备 URI 与 XML 通道 ID 的组合在第 659 行直接返回，不产生 501。该通道路径尚未实发确认 |
| B4 | OnvifEngineCheck 两相机单播、SOAP、URI、隔离、停启，重启后 EPR 变化。另用本引擎空认证端点运行 Onvif-Proxy v0.1.2 的 scripts/ControlCheck.java（临时将认证设为空），位置与停止、预置位、拉取运动开始恢复、续订退订均通过 | 线上的 SDK 模拟行为。未证明管理页可控、视频跟随或平台接收 |
| B5 | OnvifScaleCheck 两次在集成测试期间报 Start failed，第三次单跑 32 台启动 4.39 秒，960/960，最长一轮 139.20ms，379 个 Java 活线程，结束未留命名监听线程 | 无失败阶段明细，不能推定并发、超时或环境为根因。见[复验](performance.md) |
| B6 | 2026-12-18 工作区 shared-media 的 backend-94139f8052b7/report.md 记载模拟器 771a18f、平台 94139f8052b7、ZLM a962dde，两次各解 10 帧，回收耗时 48.206、57.436 秒 | 第二次在确认清空后开始，不能承诺停止接口同步释放。该报告不随仓库分发，和本次平台源码版本不同 |
| B7 | [原生结果](../../loadtest/native-sip/RESULTS.md) 对应 [专用制品](../../loadtest/native-sip/sdk-provenance.json) 与 Linux 回环，TCP 一万连接 600 秒，120 万心跳、1200 次点播信令 | 无视频，非默认制品。短冷却未证明内存完全回落 |

核对 B1/B2 见[测试入口](acceptance-standard.md)。B3、B4 应优先固化为自动化，保留输入构造、独立监听端和逐项判定。账本记录已观察行为，不提供未入库脚本的运行命令。
