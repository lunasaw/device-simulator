# ONVIF 扩展云台与事件

此记录适用于配套开发版 SDK 和模拟器扩展构建。默认依赖 0.1.2 的差异仍见[原始复现](onvif-progress.md)。构建包含 `SharedControls` 后，以 `onvif.local.extended=true`、`onvif.local.channel=C1` 为例，C1 对应 main、sub，C2 对应 C2_main、C2_sub。通道标识同时用于视频源与事件来源。每次启动创建独立的控制端口、事件源和订阅表。

| 能力 | 实现与边界 | 内存 Mock 证据 |
| --- | --- | --- |
| ONVIF-PTZ-011 | SDK `OnvifPtz` 校验坐标和超时，`PtzPort` 以空值保留省略轴。水平俯仰与变倍分开计时。显式零速、选择性 Stop 和重复 Stop 均生效。移动中 SetPreset 返回 409 | motion、sharedMotion |
| ONVIF-PTZ-012 | `SharedControls` 经 `DevicePort` 读写同一 `CameraHead`。国标编号 1 至 255 与 ONVIF 令牌保存在同一预置点中。删除后即使重用编号也会换令牌。只在持久化回调成功后发布配置 | profiles、sharedMotion、mapping |
| ONVIF-EVENT-006 | `EventFilter` 支持运动、遮挡、信号丢失和存储故障的 ConcreteSet 并集，以及按 VideoSourceConfigurationToken 相等匹配的 ItemFilter 子集。未知主题、来源或不支持的条件均拒绝 | properties |
| ONVIF-EVENT-007 | `EventSource` 在接入与变更时提交属性快照。SetSynchronizationPoint 用当前匹配属性覆盖该订阅的旧队列，返回 Initialized | properties、alarms |
| ONVIF-EVENT-008 | 注入的告警由领域对象提供来源、UTC 和事件标识。一次激活及恢复共用标识，重复值不产生 Changed。SDK `EventClient.pullDetailed` 另保留 Source、Key 和 PropertyOperation。通道离线另投影为信号丢失 | properties、alarms |
| ONVIF-EVENT-009 | 单机 24 份订阅、4 个拉取槽，每份订阅至多一个待完成拉取。正数 MessageLimit 超过 16 时分批。队列容量按本代属性数峰值取 64 至 512，溢出丢弃最旧消息并计数。下一次拉取提示 409，可请求同步点。退订、到期或关闭唤醒等待者 | backpressure、leases |
| CORE-DOMAIN-003、CORE-API-008 | 设备代际校验保护读写。扩展绑定向状态快照提供 `subscriptions` 和 `droppedEvents`。PTZ 姿态、预置点和告警沿用设备状态 | profiles、sharedMotion、mapping、alarms |

## 复核范围

Java 17 隔离编译后，两份 Mock 各通过 4 组，均为 0 失败、0 跳过。上游使用内存 SOAP XML、模拟时间和属性源。模拟器使用内存 DevicePort、模拟保存和国标解码后的命令对象。覆盖存储拒绝和重新装载，未写实际设备文件。未启动设备或网络服务，未做跨协议实包、媒体、真实重启、平台或性能验收。

已编译相应模块时，可在 Onvif-Proxy 根目录执行以下 Mock 命令。

```sh
mkdir -p target/controls-mock
javac --release 17 -cp 'onvif-server/target/classes:onvif-client/target/classes' -d target/controls-mock scripts/SharedControlsContract.java
java -cp 'target/controls-mock:onvif-server/target/classes:onvif-client/target/classes' io.github.lunasaw.onvif.server.SharedControlsContract
```

在模拟器扩展构建已完成且依赖位于 target/extended/lib 时执行以下命令。

```sh
mkdir -p target/controls-mock
javac --release 17 -cp 'target/extended/device-simulator.jar:target/extended/lib/*' -d target/controls-mock scripts/SharedControlsMock.java
java -cp 'target/controls-mock:target/extended/device-simulator.jar:target/extended/lib/*' io.github.lunasaw.devicesimulator.core.SharedControlsMock
```
