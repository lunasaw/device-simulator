# CORE 能力与验收索引

由 [capabilities.yaml](../capabilities/capabilities.yaml) 生成，修改源后重新生成。

状态范围见[扩展候选 Mock 报告](../acceptance/remaining-33.md)、[默认版本历史报告](../acceptance/device-report.md)和[历史基线](../acceptance/baseline.md)。按行查看归属和[开发阶段](../roadmap/implementation-phases.md)，测试与外部行单列。用例按[前置与清理](../acceptance/core-cases.md)执行。

| 当前状态 | 条数 |
| --- | --- |
| 已实现且已验证 | 4 |
| 已实现但未验证 | 12 |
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
| CORE-DOMAIN-001 统一身份 · 设备与通道映射 | 设备 · 1 | NVR | Devices.normalize / DeviceManager / VirtualDevice | 已实现且已验证 · DS-001、003、004，HTTP identity-isolation、restore，SOAP peers | 仅设备配置身份，默认 SDK 的 EPR 另计 | TC-CORE-DOMAIN-001 重启后 ID 稳定，重复身份拒绝，同名通道不串 |
| CORE-DOMAIN-002 配置文件与恢复 · 校验与重载 | 设备 · 1 | 配置 | Devices、DeviceManager、ManagedSipBundle | 已实现且已验证 · HTTP managed-import、写失败读回、restore，DS-027 | 旧托管引用、原子快照和进程重启，未测断电损坏 | TC-CORE-DOMAIN-002 旧配置可导入，写失败保留旧值，重启不恢复旧会话 |
| CORE-DOMAIN-003 协议共用状态 · 同一状态有序修改 | 设备 · 3 | 双协议设备 | VirtualDevice.Boot、SharedControls、SharedCamera | 已实现且已验证 · 两轮 Mock · SharedControlsMock / CameraBridgeMock · 双入口共享姿态和告警，旧代写入被拒 | 用 Mock DevicePort 模拟代际切换 | TC-CORE-DOMAIN-003 Mock 契约核对双入口共享姿态和告警，旧代写入被拒。原专项观察项为同机协议交叉读写一致，旧动作不覆盖新动作，单协议退出不影响另一方 |

## T-CORE-API · CLI、Web 与共享指标

主阶段 1 · P0 · [设计](../platform/management-api.md) · [任务](../roadmap/development-backlog.md#t-core-api)

| 编号 / 操作 | 归属 · 阶段 | 使用场景 | 实现位置 | 状态 / 证据 | 缺口或适用边界 | 验收用例与断言 |
| --- | --- | --- | --- | --- | --- | --- |
| CORE-API-001 共用本地设备操作 · CLI 与 Web | 设备 · 1 | 联调控制 | SimulatorCli、ControlServer、device.js → DeviceManager | 已实现但未验证 · DS-001、002、024 共同 HTTP 路径 | 未做 CLI 与浏览器交叉验收 | TC-CORE-API-001 CLI 启动后页面可读，页面停机后 CLI 可查，重复操作无重复设备或流 |
| CORE-API-002 外部场景与报告 · 脚本收集结果 | 测试 · 1 | 验收 | scripts/ds-http.py、ds-onvif-http.py | 已实现但未验证 · 接口报告和退出清理分列 | 未强制中断自动化脚本验证首错保留 | TC-CORE-API-002 脚本能分别记录原失败与退出清理结果，不要求设备导出报告 |
| CORE-API-003 无界面启动与退出 · check、run、shutdown | 设备 · 1 | 脚本管理进程 | SimulatorCli.serve、ControlServer、DeviceManager.shutdown | 已实现但未验证 · HTTP 独立进程、旧令牌与 DS-025、026 | 未做完整命令行预检与异常退出专项 | TC-CORE-API-003 无浏览器完成预检、启动和清理，旧实例标识不能关闭新实例 |
| CORE-API-004 脚本等待与机器输出 · status、wait、metrics | 设备 · 1 | 端到端联调 | SimulatorCli.remote、DeviceManager.snapshot | 已实现但未验证 · 编译，HTTP 非法选择器、空集合与错误回读 | 未逐码测试等待条件和诊断输出 | TC-CORE-API-004 就绪、拒绝、超时和未确认可区分，输出与诊断分离，空集合不成功 |
| CORE-API-005 人工接入其他平台 · 目标配置与预检 | 设备 · 1 | 国标上级或 ONVIF 客户端 | device.html、device.js、Devices | 已实现但未验证 · DS-005、007、023 仅隔离目标 | 地址和凭据由部署文件提供，页面选别名，未验真实平台 | TC-CORE-API-005 不用 Voglander 接口即可完成接入，校验失败无业务流量，CLI 能复用同一配置 |
| CORE-API-006 接入与异常指标 · 按协议展示和筛选 | 设备 · 1 | 运行首页 | Metrics.sum、GbBinding、OnvifBinding | 已实现但未验证 · DS-005、006、007、008、022，HTTP mixed totals | 已核缺测和单次汇总，未独立验证租期过期与页面展示 | TC-CORE-API-006 同一采样下注册、心跳、服务就绪和外部访问分开，缺测与过期可辨 |
| CORE-API-007 出流与回收指标 · 按通道及会话观察 | 设备 · 2 | 媒体联调 | Metrics.sum、DeviceMedia、Stream | 已实现但未验证 · DS-010、018、022、026 空闲与回收 | 未比对 ACK、发送统计、实收与静默 | TC-CORE-API-007 ACK 前无发送，发送后速率与计数相符，停后速率归零，设备发送和实收独立判定 |
| CORE-API-008 设备动作与指标 · 通道、素材、告警、位置与状态 | 设备 · 3 | 人工与脚本控制 | OnvifBinding.snapshot、ExtendedStartup、DeviceMedia | 已实现且已验证 · 两轮 Mock · SharedControlsContract / Apifox · 读回动作状态，订阅计数、溢出和取消相互隔离 | 管理接口用导出规则，音频方向沿用原实现 | TC-CORE-API-008 Mock 契约核对读回动作状态，订阅计数、溢出和取消相互隔离。原专项观察项为一端操作另一端读回，订阅端核实事件，云台、录制和音频方向按实际状态展示 |
| CORE-API-009 批量进度与异常筛选 · 批量启停与逐台结果 | 设备 · 4 | 批量联调 | DeviceManager.bulk、Metrics.sum、device.js | 已实现但未验证 · DS-019，HTTP 部分失败和批次取消 | 尚缺页面筛选、远端未知及跨实例并发取消验收 | TC-CORE-API-009 部分失败可定位，双协议设备总数去重，取消不影响其他实例，未确认单列 |

## T-CORE-FAULT · 设备故障开关

主阶段 4 · P1 · [设计](../platform/fault-simulation.md) · [任务](../roadmap/development-backlog.md#t-core-fault)

| 编号 / 操作 | 归属 · 阶段 | 使用场景 | 实现位置 | 状态 / 证据 | 缺口或适用边界 | 验收用例与断言 |
| --- | --- | --- | --- | --- | --- | --- |
| CORE-FAULT-001 设备局部异常与恢复 · 断开与恢复 | 设备 · 4 | 异常验证 | VirtualDevice、GbBinding、DeviceMedia.interrupt | 已实现但未验证 · DS-006、020、021，HTTP 恢复与定时器隔离 | 未在真实活动会话断流，未测对端超时和媒体重开 | TC-CORE-FAULT-001 F03、F04、F12、F14 分别验证命中、恢复和隔离，其他用例按实际归属另测 |

## T-CORE-LOAD · 批量启停与稳定性

主阶段 4 · P2 · [设计](../acceptance/performance.md) · [任务](../roadmap/development-backlog.md#t-core-load)

| 编号 / 操作 | 归属 · 阶段 | 使用场景 | 实现位置 | 状态 / 证据 | 缺口或适用边界 | 验收用例与断言 |
| --- | --- | --- | --- | --- | --- | --- |
| CORE-LOAD-001 批量信令 · GB UDP | 设备 · 4 | 批量验收 | Coordinator、DeviceManager.bulk、GbBinding | 已实现但未验证 · HTTP 小批量，DS-019 | 未做容量窗口验收，不沿用历史成绩 | TC-CORE-LOAD-001 按窗比对真实身份，清理后复跑 |
| CORE-LOAD-002 原生 TCP · 小档与候选 | 测试 · 4 | SDK 基准 | loadtest/native-sip | 已实现但未验证 · 保留既有独立入口 | 本轮不发压，不计设备能力 | TC-CORE-LOAD-002 单列制品、档位、连接、心跳与零残留 |
| CORE-LOAD-003 混跑与媒体 · 按协议和流分开验证 | 设备 · 4 | 联合容量 | DeviceManager.bulk、DeviceMedia、Metrics | 已实现但未验证 · HTTP 两台混合协议状态及资源读回 | 未做协议并发、收流及容量专项 | TC-CORE-LOAD-003 选定档内各协议实际在线，独立接收端验证媒体并发窗口和回收 |
