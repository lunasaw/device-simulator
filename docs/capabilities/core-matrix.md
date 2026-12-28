# CORE 能力与验收索引

由 [capabilities.yaml](../capabilities/capabilities.yaml) 生成，修改源后重新生成。设备 Mock 契约使用 Sip-Proxy 1.8.12 和 Onvif-Proxy 0.1.4。

状态范围见[两轮全量 Mock 报告](../acceptance/full-204.md)、[默认版本历史报告](../acceptance/device-report.md)和[历史基线](../acceptance/baseline.md)。按行查看归属和[开发阶段](../roadmap/implementation-phases.md)，测试与外部行单列。用例按[前置与清理](../acceptance/core-cases.md)执行。

| 当前状态 | 条数 |
| --- | --- |
| 已实现且已验证 | 14 |
| 已实现但未验证 | 2 |
| 部分实现 | 1 |
| SDK已支持但未接入 | 0 |
| 实验分支已有 | 0 |
| 尚未实现 | 0 |
| 依赖上游扩展 | 0 |
| 不适用 | 0 |
| 待确认 | 0 |

## T-CORE-BASE · 独立回归基线

主阶段 1 · P0 · [设计](../acceptance/baseline.md) · [任务](../roadmap/development-backlog.md#t-core-base)

| 编号 / 操作 | 归属 · 阶段 | 使用场景 | 实现位置 | 状态 / 证据 | 缺口或适用边界 | 验收用例与断言 |
| --- | --- | --- | --- | --- | --- | --- |
| CORE-BASE-001 回归基线 · 独立取证 | 测试 · 1 | 开发自测 | ds-http.py、ds-onvif-http.py、ds-soap.py | 部分实现 · 两轮管理与 SOAP 正反例，含清理 | 未复验旧 UDP、直播、32 台冷启动 | TC-CORE-BASE-001 固化正反例且报告跳过数与实际观察 |

## T-CORE-DOMAIN · 设备、通道与本地配置

主阶段 1 · P0 · [设计](../architecture/04-device-domain-model.md) · [任务](../roadmap/development-backlog.md#t-core-domain)

| 编号 / 操作 | 归属 · 阶段 | 使用场景 | 实现位置 | 状态 / 证据 | 缺口或适用边界 | 验收用例与断言 |
| --- | --- | --- | --- | --- | --- | --- |
| CORE-DOMAIN-001 统一身份 · 设备与通道映射 | 设备 · 1 | NVR | Devices.normalize / DeviceManager / VirtualDevice | 已实现且已验证 · 两轮 Mock · CoreContracts · TC-CORE-DOMAIN-001 | 配置快照与启动代际使用内存存储 | TC-CORE-DOMAIN-001 Mock 契约核对重复设备号、通道国标号和序列号均拒绝，同名通道独立，重启保留身份。可选专项观察为重启后 ID 稳定，重复身份拒绝，同名通道不串 |
| CORE-DOMAIN-002 配置文件与恢复 · 校验与重载 | 设备 · 1 | 配置 | Devices、DeviceManager、ManagedSipBundle | 已实现且已验证 · 两轮 Mock · CoreContracts · TC-CORE-DOMAIN-002 | 配置快照与启动代际使用内存存储 | TC-CORE-DOMAIN-002 Mock 契约核对导入 properties，模拟持久化失败保留旧值，重新加载快照不继承媒体会话。可选专项观察为旧配置可导入，写失败保留旧值，重启不恢复旧会话 |
| CORE-DOMAIN-003 协议共用状态 · 同一状态有序修改 | 设备 · 3 | 双协议设备 | VirtualDevice.Boot、SharedControls、SharedCamera | 已实现且已验证 · 两轮 Mock · CoreContracts · TC-CORE-DOMAIN-003 | 用 Mock DevicePort 模拟代际切换 | TC-CORE-DOMAIN-003 Mock 契约核对双协议共享通道布防、注销互不影响，重启拒绝上一代回写。可选专项观察为同机协议交叉读写一致，旧动作不覆盖新动作，单协议退出不影响另一方 |

## T-CORE-API · CLI、Web 与共享指标

主阶段 1 · P0 · [设计](../platform/management-api.md) · [任务](../roadmap/development-backlog.md#t-core-api)

| 编号 / 操作 | 归属 · 阶段 | 使用场景 | 实现位置 | 状态 / 证据 | 缺口或适用边界 | 验收用例与断言 |
| --- | --- | --- | --- | --- | --- | --- |
| CORE-API-001 共用本地设备操作 · CLI 与 Web | 设备 · 1 | 联调控制 | SimulatorCli、ControlServer、device.js → DeviceManager | 已实现且已验证 · 两轮 Mock · CoreContracts · TC-CORE-API-001 | CLI 与管理页面通过内存 HTTP 处理链路或设备管理器验证 | TC-CORE-API-001 Mock 契约核对CLI 发起启动、页面读取并停机、CLI 再查，重复启动返回冲突。可选专项观察为CLI 启动后页面可读，页面停机后 CLI 可查，重复操作无重复设备或流 |
| CORE-API-002 外部场景与报告 · 脚本收集结果 | 测试 · 1 | 验收 | scripts/ds-http.py、ds-onvif-http.py | 已实现但未验证 · 接口报告和退出清理分列 | 未强制中断自动化脚本验证首错保留 | TC-CORE-API-002 脚本能分别记录原失败与退出清理结果，不要求设备导出报告 |
| CORE-API-003 无界面启动与退出 · check、run、shutdown | 设备 · 1 | 脚本管理进程 | SimulatorCli.serve、ControlServer、DeviceManager.shutdown | 已实现且已验证 · 两轮 Mock · CoreContracts · TC-CORE-API-003 | CLI 与管理页面通过内存 HTTP 处理链路或设备管理器验证 | TC-CORE-API-003 Mock 契约核对无界面预检不落状态，启动与关闭可达，旧 runId 不能关闭新实例。可选专项观察为无浏览器完成预检、启动和清理，旧实例标识不能关闭新实例 |
| CORE-API-004 脚本等待与机器输出 · status、wait、metrics | 设备 · 1 | 端到端联调 | SimulatorCli.remote、DeviceManager.snapshot | 已实现且已验证 · 两轮 Mock · CoreContracts · TC-CORE-API-004 | CLI 与管理页面通过内存 HTTP 处理链路或设备管理器验证 | TC-CORE-API-004 Mock 契约核对就绪、拒绝、超时、未确认、空选退出码分别为 0、4、5、6、2，标准输出单行可解析。可选专项观察为就绪、拒绝、超时和未确认可区分，输出与诊断分离，空集合不成功 |
| CORE-API-005 人工接入其他平台 · 目标配置与预检 | 设备 · 1 | 国标上级或 ONVIF 客户端 | device.html、device.js、Devices、V2 ConsoleServer、SecurityGuard、DevicesView | 已实现且已验证 · 两轮 Mock · CoreContracts · TC-CORE-API-005 | CLI 与管理页面通过内存 HTTP 处理链路或设备管理器验证 | TC-CORE-API-005 Mock 契约核对未知目标预检拒绝且无协议活动，CLI 和页面使用相同目标配置。可选专项观察为不用 Voglander 接口即可完成接入，校验失败无业务流量，CLI 能复用同一配置 |
| CORE-API-006 接入与异常指标 · 按协议展示和筛选 | 设备 · 1 | 运行首页 | Metrics.sum、GbBinding、OnvifBinding | 已实现且已验证 · 两轮 Mock · CoreContracts · TC-CORE-API-006 | CLI 与管理页面通过内存 HTTP 处理链路或设备管理器验证 | TC-CORE-API-006 Mock 契约核对在一次采样中区分注册、心跳过期、ONVIF 就绪和零请求，缺测值为 null。可选专项观察为同一采样下注册、心跳、服务就绪和外部访问分开，缺测与过期可辨 |
| CORE-API-007 出流与回收指标 · 按通道及会话观察 | 设备 · 2 | 媒体联调 | Metrics.sum、DeviceMedia、Stream | 已实现且已验证 · 两轮 Mock · CoreContracts · TC-CORE-API-007 | CLI 与管理页面通过内存 HTTP 处理链路或设备管理器验证 | TC-CORE-API-007 Mock 契约核对预留无包，发包窗口按会话核对字节、包数与速率，停止清零，接收端计数独立。可选专项观察为ACK 前无发送，发送后速率与计数相符，停后速率归零，设备发送和实收独立判定 |
| CORE-API-008 设备动作与指标 · 通道、素材、告警、位置与状态 | 设备 · 3 | 人工与脚本控制 | OnvifBinding.snapshot、ExtendedStartup、DeviceMedia | 已实现且已验证 · 两轮 Mock · CoreContracts · TC-CORE-API-008 | 双协议事件、云台、录制及音频方向使用内存适配器 | TC-CORE-API-008 Mock 契约核对跨协议读回云台，重复告警去重并分别通知，检查录制状态和音频方向。可选专项观察为一端操作另一端读回，订阅端核实事件，云台、录制和音频方向按实际状态展示 |
| CORE-API-009 批量进度与异常筛选 · 批量启停与逐台结果 | 设备 · 4 | 批量联调 | DeviceManager.bulk、Metrics.sum、device.js | 已实现且已验证 · 两轮 Mock · CoreContracts · TC-CORE-API-009 | CLI 与管理页面通过内存 HTTP 处理链路或设备管理器验证 | TC-CORE-API-009 Mock 契约核对暂停一个批次读取进度，按批次号取消，检查失败行、协议筛选、双协议去重、跨实例隔离与未确认数。可选专项观察为部分失败可定位，双协议设备总数去重，取消不影响其他实例，未确认单列 |

## T-CORE-FAULT · 设备故障开关

主阶段 4 · P1 · [设计](../platform/fault-simulation.md) · [任务](../roadmap/development-backlog.md#t-core-fault)

| 编号 / 操作 | 归属 · 阶段 | 使用场景 | 实现位置 | 状态 / 证据 | 缺口或适用边界 | 验收用例与断言 |
| --- | --- | --- | --- | --- | --- | --- |
| CORE-FAULT-001 设备局部异常与恢复 · 断开与恢复 | 设备 · 4 | 异常验证 | VirtualDevice、GbBinding、DeviceMedia.interrupt | 已实现且已验证 · 两轮 Mock · CoreContracts · TC-CORE-FAULT-001 | 故障范围限设备开关和受影响的会话 | TC-CORE-FAULT-001 Mock 契约核对F03 心跳、F04 掉电、F12 通道离线及 F14 单会话断流分别命中、恢复，旧流不复活。可选专项观察为F03、F04、F12、F14 分别验证命中、恢复和隔离，其他用例按实际归属另测 |

## T-CORE-LOAD · 批量启停与稳定性

主阶段 4 · P2 · [设计](../acceptance/performance.md) · [任务](../roadmap/development-backlog.md#t-core-load)

| 编号 / 操作 | 归属 · 阶段 | 使用场景 | 实现位置 | 状态 / 证据 | 缺口或适用边界 | 验收用例与断言 |
| --- | --- | --- | --- | --- | --- | --- |
| CORE-LOAD-001 批量信令 · GB UDP | 设备 · 4 | 批量验收 | Coordinator、DeviceManager.bulk、GbBinding、PressureRun、LowerPressureSession | 已实现且已验证 · 两轮 Mock · CoreContracts · TC-CORE-LOAD-001。DS2 另见 PressureExecutionTest 与 docs/acceptance/test-center-pressure-20261227.md | Mock 验证状态与隔离。本机 UDP 验证接入、心跳、重连与报警记录，Voglander 事件中心绑定需要直连 TCP | TC-CORE-LOAD-001 Mock 契约核对两次启动同一组六台逻辑设备，按四个国标身份核对在线集合，停机后绑定清零。可选专项观察为按窗比对真实身份，清理后复跑 |
| CORE-LOAD-002 原生 TCP · 小档与候选 | 测试 · 4 | SDK 基准 | loadtest/native-sip | 已实现但未验证 · 保留既有独立入口 | 本轮不发压，不计设备能力 | TC-CORE-LOAD-002 单列制品、档位、连接、心跳与零残留 |
| CORE-LOAD-003 混跑与媒体 · 按协议和流分开验证 | 设备 · 4 | 联合容量 | DeviceManager.bulk、DeviceMedia、Metrics、PressureRun、LoopbackRtspServer | 已实现且已验证 · 两轮 Mock · CoreContracts · TC-CORE-LOAD-003。DS2 另见 PressureExecutionTest 与 docs/acceptance/test-center-pressure-20261227.md | 回环混跑与平台验证分开计数。工作站实测国标 10 路点播和 ONVIF 3 路预览，未验证专机混合容量与长稳 | TC-CORE-LOAD-003 Mock 契约核对六台中各四个国标和 ONVIF 绑定，两路并存分别收取六帧，逐路回收。可选专项观察为选定档内各协议实际在线，独立接收端验证媒体并发窗口和回收 |
