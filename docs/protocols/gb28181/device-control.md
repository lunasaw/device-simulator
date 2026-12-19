# 设备控制与配置闭环

**新增配置入口**　Control 的 BasicParam 更新、TeleBoot、布撤防、复位和手动录像调用当前开机的 DevicePort 与 DeviceMedia。GbPlan 支持 2022 的主流周表，每周最多七天，每天八段，校验跨午夜重叠，持久化后安排下一段。自有视频每帧为 IDR，关键帧请求唤醒已确认的当前直播会话，在下一个完整访问单元核对参数集和 IDR，不中断上一帧。尚未验证封片或画面。[实现与未验范围](../../roadmap/gb-progress.md)

## 基线与设计依据

T-GB-CONFIG。现有 GbEngine 只解析 Query，不承接 Control。拟在同一接收端增加按根节点及 CmdType 的 SDK 类型适配器，共用[身份及去重规则](README.md)。Voglander 通过 POST /api/v1/device-cmd 以下操作发 MESSAGE。9.3.1 区分有无业务应答，但两者都要处理 SIP 事务。

| 平台动作 | 设备输入 | 拟执行与结果 |
| --- | --- | --- |
| config/set | Control、DeviceConfig、SN、DeviceID、BasicParam 中 Name、Expiration、HeartBeatInterval、HeartBeatCount | Validate 后原子更新目标配置和版本，答 Response/DeviceConfig 及 Result。名称下次查询可见，租期待下一次注册应用，新心跳策略在切换边界重排，不在旧计时器上叠加 |
| config/download | Query、ConfigDownload、ConfigType | 按 A.2.4.7 用斜杠分隔 BasicParam、VideoParamOpt 等，可按同 SN 多个类型响应。返回 DeviceConfigDownloadResponse。平台 handleConfigDownload 写设备扩展，验其能否保留多类型 |
| reboot | Control/DeviceControl，TeleBoot=Boot | 无额外业务应答。记录受理键后退场，仅重建目标虚拟设备，验证注册代际、身份、持久配置和旧流释放 |
| record/start、record/stop | RecordCmd=Record 或 StopRecord，可带 StreamNumber | 应回 DeviceControl 结果。复用录像引擎写许可，启动后查写入增长，停止后封段入索引并查询回放 |
| guard、alarm/control | GuardCmd=SetGuard 或 ResetGuard，AlarmCmd=ResetAlarm 加 Info 筛选 | 应回 DeviceControl 结果，回读布防或锁存状态，注入同类事件确认效果 |
| 独立设备计划 | DeviceConfig 携 VideoRecordPlan | 校验时区和重复时段，原子替换未来计划，保留当前正在读的段，跨夜检查两日命中 |
| 独立关键帧 | DeviceControl 的 IFrameCmd | 无额外业务应答。A.2.3.1.7 与 SDK 处理器 IFameCmd 拼写有差异。按版本适配并以接收端出现新随机访问点为证明 |

## 一致性及回退

请求按上级、目标、根、SN 及摘要定位，单设备串行提交。相同键内容冲突拒绝，重启命令在代际切换期间保留有界跨代去重记录。按[本地配置规则](../../architecture/07-persistence.md)校验整个集合，需要持久化时先保存小快照，再读回当前值和下次启动生效项。校验失败无部分写入，存储失败保留旧快照，应用失败暴露原因并回退，切换时排除旧调度任务。只回传允许读取的配置，密钥不进 XML、控制台或证据。无独立参数支持证据时不返回成功。

DeviceConfigControlMessageHandler 和 DeviceControlMessageHandler 可供分派参考。注意 ClientListenerAdapter 的 onConfigDownloadQuery 返回 DeviceConfigResponse，需单独核实 ConfigDownload 的 CmdType 及 payload。平台 handleConfig 和 handleConfigDownload 分别更新字段，持续回读必须比较命令前、结果后、重启后的值。写超时先查状态和实际有效版本，不直接重启重试。无业务应答的操作用实际效果裁决。固件升级、格式化等仅允许模拟状态变化，禁止向主机或实盘执行对应操作。
