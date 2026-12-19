# PTZ 控制、停止与预置位

新入口沿用 SDK 的一组物理头实现，main 与 sub 互读。已在 SOAP 层验证姿态、停止、自动到期、预置点更新删除、边界拒绝与旧令牌失效。缺轴与运动中保存的差异已[独立复现](../../roadmap/onvif-progress.md)。控制端明确标记 ptzProvider 为 sdk。SDK 未提供外置状态写入口，暂时不能与其他协议共享此状态，也不能声称云台真实带动画面。

## 基线及目标设计

服务于 `T-ONVIF-PTZ`。Voglander 页面 `onvif-ptz.vue` 向 `/api/v1/onvif/devices/{id}/ptz` 下的 POST 路径提交具体 profile 与授权信息。`OnvifPtz` 按设备查 PTZ 服务 XAddr，缓存 5 分钟，受保护端点异常时清缓存。0.1.2 的 `OnvifPtz` 位于 SDK 服务端，和平台同名类职责不同，使用 `/onvif/ptz_service`。默认启用。操作核对 [PTZ 规范第 5 章](https://www.onvif.org/specs/srv/ptz/ONVIF-PTZ-Service-Spec.pdf) 与 [PTZ WSDL](https://www.onvif.org/ver20/ptz/wsdl/ptz.wsdl)。

| 平台路径 | SOAP 字段与语义 | 状态转移与核验 |
| --- | --- | --- |
| 独立客户端配置探测 | GetConfigurations、GetConfiguration、GetConfigurationOptions、GetNodes、GetNode | 读取节点、配置令牌、空间及有效值域。默认 `ptz-head` 对应 `lab-ptz-node`，main/sub 指向同一机械头 |
| `/status` | GetStatus(ProfileToken) 返回 PTZStatus 中 Position、MoveStatus、UtcTime | 客户端在同一时基采样。位置变化与移动状态同时核对，跨相机只读对照 |
| `/move` | mode 映射 AbsoluteMove(Position)、RelativeMove(Translation)、ContinuousMove(Velocity, Timeout)。PanTilt.x/y 及 Zoom.x 使用协议空间定义的归一化值 | SDK 默认方向和速度范围为 -1 到 1，绝对变倍为 0 到 1。绝对和相对移动更新位置，边界截断，连续移动按单调时钟积分至停止、超时或到界。平台连续移动传 1 秒，SDK 允许 1 ms 至 30 秒 |
| `/stop` | Stop(ProfileToken, PanTilt, Zoom)，平台两布尔值均为 true | 服务端应先积算已经运动距离后清指定速度。独立测试两项均省略、分轴停止和归零，验证未停轴继续运行 |
| `/presets`、`/presets/set` | GetPresets、SetPreset(ProfileToken, PresetName?, PresetToken?) | 无 token 新建并返回令牌，带令牌更新。默认最多 32 个，保存在 SDK 实例内。刷新列表核对名称、位置和唯一性 |
| `/presets/goto`、`/presets/remove` | GotoPreset、RemovePreset，携带 ProfileToken 和 PresetToken | 移到另一位置后调用，读回原姿态，删除后刷新，旧 token 不可再调用 |

## 差异与扩展

规范规定持续移动省略某轴不应改写该轴运动，显式零速度才停止对应轴。默认 SDK `continuous` 将缺失轴填零。规范还要求移动中 SetPreset 失败，当前 `setPreset` 未见该拦截。平台 `OnvifPtz.move` 要求三轴值均有限且拒绝全零连续速度，因此平台正常操作无法覆盖这两项差异。上游新增线级测试，兼容选项切换前分别保存旧行为和目标证据。

拟将服务端状态委托给设备领域层，按 `D7/C1/PTZ 节点` 串行处理国标和 ONVIF 指令。统一保存姿态、速度、各轴到期时间、运动代际和预置点映射。连续移动的旧超时回调须携代际，晚到不可停掉更新命令。国标预置编号与 ONVIF 字符串令牌可映到同一预置点，无法映射时显式拒绝。持久化预置点和归位策略，重启清空速度。SDK 目前无共享读写回调，不能通过另建一套只供控制台读取的状态实现。

平台超时为 3500 ms。相对移动、创建预置位应答丢失时先读状态或列表，无法判断则标未知，禁止自动重复位移。绝对移动和停止也先校验代际，过时请求不重放。云台状态可接入可选大画幅裁切器，裁切区域和帧内标记随姿态变化。没有裁切器时仅声明状态模拟。

## 验收脚本设计

以默认空间从 main 绝对移动至 (0.2, 0.1, 0.3)，从 sub 相对移动 (0.1, -0.1, 0.1)，回读应接近 (0.3, 0, 0.4)。保存预置，回零，再调用恢复。继续沿正方向移动，中途停止，间隔 120 ms 重读无漂移。另跑不发 Stop 的到期场景和旧代超时冲突。D8 不应变化。清除测试预置并核对旧 token 失败。`771a18f` 的额外控制检查覆盖了基础移动、停止和预置生命周期，未覆盖持久化、跨协议或视频联动。
