# 33 条设备能力复核与 Mock 验收（历史）

> 最新结果见 [204 条全量回归](full-204.md)。本页保留当时的状态与计数。

2026-12-19。按本项目当前验收约定，覆盖约定行为的 Mock 契约通过即验收通过。本轮 33 条全部通过两轮，零失败、零跳过。下表对应 33 个能力编号及其同名 TC。用例可以同时验证多条能力，各类检查的数量不能相加作为能力数量。

| 处理方式 | 数量 | 交付范围 |
| --- | ---: | --- |
| 模拟器可直接补齐 | 2 | 设备自检并发控制与回放窗口。RTSP 时间窗检查复用了多片录像的 Mock 输入 |
| 复用已有上游代码 | 2 | 稳定身份、共享组。将 [Onvif-Proxy #4](https://github.com/lunasaw/Onvif-Proxy/pull/4) 中 b204db9 的服务端变更带入 #8，原 PR 未改动。合入时需处理重叠 |
| 模拟器与 Onvif-Proxy 配套 | 28 | 共享状态、发现及认证、虚拟网卡、重启、Media1、Media2、成像、云台、事件和录像 |
| 模拟器与 Sip-Proxy 配套 | 1 | 双方显式启用的历史报警查询扩展。旧 Query Alarm、网关和平台业务保持原行为 |

设备矩阵共 204 条。原有 32 条已有接口验收记录，加上本轮 33 条，现有证据覆盖 65 条。其余 139 条已有实现，本轮未重新验收。测试工具 3 条和外部观察 4 条独立列示。上次的 [默认 SDK 接口报告](device-report.md) 保留为历史记录。

## 候选与运行记录

| 项目 | 基线与候选 | 证据 |
| --- | --- | --- |
| device-simulator | 本地工作树基线 `771a18f724f90403186984019ae6fd2735aa6fe1`，含未提交变更 | [源码和制品摘要](contracts/source-sha256.txt) |
| [Onvif-Proxy #8](https://github.com/lunasaw/Onvif-Proxy/pull/8) | dev `43520abedf5d00b52124468ab7dce5f80100a729` → `cc0804912356c72dcef64c0ae94303e2ed763395` | [开发提示词](../roadmap/onvif-handoff.md) |
| [Sip-Proxy #82](https://github.com/lunasaw/Sip-Proxy/pull/82) | dev `060bab1ee5a32613cc614449b9f19bb1010e9d40` → `f3e4d48faf0697040ffa494df6c54e1a10310131` | [开发提示词](../roadmap/sip-handoff.md) |

两份 PR 均为草稿，未合并、部署或发布。两轮使用同一份 `target/extended/device-simulator.jar`，SHA-256 为 `00d2cde250848f300510d69e2ff829deca4154d2ef2c1f5fed365c44692a75f6`。默认 Maven 工程仍锁定 Onvif-Proxy 0.1.2、Sip-Proxy 1.8.10。扩展包在原有模拟器类上加入开发版 ONVIF 模块、适配器和 SIP 的独立 history 包，未用开发分支全量替换已发布的 SIP 栈。

| 检查单元 | [第一轮](contracts/round-1.txt) | [第二轮](contracts/round-2.txt) |
| --- | ---: | ---: |
| 管理 JSON 接口及独立 Mock 规则 | 15 个接口，29 条通过 | 15 个接口，29 条通过 |
| SDK CameraContract，含模拟两次各 32 个身份冷启动 | 770 项通过 | 770 项通过 |
| SDK SharedControlsContract | 4 组通过 | 4 组通过 |
| SDK RecordingProviderCheck | 36 次分派通过 | 36 次分派通过 |
| 模拟器 CameraBridgeMock | 11 项通过 | 11 项通过 |
| 模拟器 SharedControlsMock | 4 组通过 | 4 组通过 |
| 模拟器 ReplayWindowMock | 37 项通过 | 37 项通过 |
| 模拟器 GbAlarmHistoryMock | 默认与扩展两种模式通过 | 默认与扩展两种模式通过 |
| Sip-Proxy 四个测试类 | 9 项通过 | 9 项通过 |
| 失败、错误、跳过 | 0、0、0 | 0、0、0 |

[Apifox 项目](https://app.apifox.com/project/6629203) 的 main 分支 6336767、模块 9078889、接口目录 102127880。使用 MCP 读回接口、示例及独立规则，按稳定 ID 导出 [同版 JSON](contracts/apifox-ds.json)，SHA-256 为 `7cfb1a43def1cfd647eb8dd9c6edcbe5026c397651f11e6dfb2563d5ba9b22fb`。检查发现未启用的 media、gb 和 onvif 会返回 null，已在 Apifox 修正相应响应 Schema，补入扩展状态字段，核对原样例与规则正文保持一致。导出仅保留匹配规则的响应和所需字段。每轮在内存按精确头值匹配，并核对缺失、错误值和跨接口不命中、状态、响应头、示例 ID、原文、Schema 及操作结果。没有调用在线 Mock 引擎或重跑历史 DS-028 真实服务套件。

本次共新增 3 个接口，更新 23 个既有接口（15 个管理接口响应 Schema 和 8 个 SOAP 说明）。原自动化目录 8084264 及 DS-028 套件 49691 的 27 个场景 ID 见[历史场景表](apifox-trace.md)，本轮未执行这 27 个真实服务场景。CLI、Web 和第三方接入方式见[启动指引](../../README.md)与[部署选项](../architecture/runtime.md)。

更新八个 SOAP 服务说明，新增 Media2 550026252、Imaging 550026253、一次性快照 550026254。SOAP、发现、SIP XML 和二进制替身由 SDK 或模拟器内存夹具处理。此前收紧范围前曾单独检查过临时 SDK 录像提供者的回环 SOAP，服务已关停，未计入本表。两轮契约均不启动候选监听，不依赖真实设备、平台、FFmpeg 收发、解码、性能或真实并发。仓库自带 [Onvif-Proxy CI](https://github.com/lunasaw/Onvif-Proxy/actions/runs/50465605245) 和 [Sip-Proxy CI](https://github.com/lunasaw/Sip-Proxy/actions/runs/50465601723) 独立运行并通过，不计入本轮 Mock 验收。

## 逐项复核

表中每行的契约在两轮均通过。实现范围以明确的开关、字段、限额和方言为准。原专项条件在文末单列。

| 编号与能力 | 上一状态 | 改动归属 | 实现 | Mock 证据与判定 | 范围 |
| --- | --- | --- | --- | --- | --- |
| CORE-DOMAIN-003 协议共用状态 | 部分实现 | 模拟器 + ONVIF | VirtualDevice.Boot、SharedControls、SharedCamera | SharedControlsMock / CameraBridgeMock · 双入口共享姿态和告警，旧代写入被拒 | 用 Mock DevicePort 模拟代际切换 |
| CORE-API-008 设备动作与指标 | 部分实现 | 模拟器 + ONVIF | OnvifBinding.snapshot、ExtendedStartup、DeviceMedia | SharedControlsContract / Apifox · 读回动作状态，订阅计数、溢出和取消相互隔离 | 管理接口用导出规则，音频方向沿用原实现 |
| ONVIF-DISCOVERY-003 稳定设备身份 | 部分实现 | 复用身份与共享组 | ExtendedStartup.identity、OnvifServer.Identity | CameraBridgeMock / CameraContract · D7 重绑 UUID、序列号一致，D8 和异命名空间不同 | 部署需固定 namespace 和 deviceId |
| ONVIF-DISCOVERY-004 发现范围过滤 | 依赖上游扩展 | 模拟器 + ONVIF | DiscoveryMetadata、ExtendedStartup.scopes | CameraContract · 作用域按路径段匹配，更新后旧范围失效、元数据版本递增 | 最多 16 个配置范围，名称过长不附加名称范围 |
| ONVIF-DISCOVERY-005 上线离线通告 | 依赖上游扩展 | 模拟器 + ONVIF | DiscoveryMetadata.notice、OnvifServer.announce | CameraContract · Hello 和 Bye 的动作与 EPR 一致 | 需隔离组播和显式 announce，异常终止无 Bye |
| ONVIF-DISCOVERY-006 按身份解析地址 | 依赖上游扩展 | 模拟器 + ONVIF | Discovery.unicast、DiscoveryMetadata.reply | CameraContract · 仅目标 EPR 有响应，RelatesTo 和 XAddr 对应，移除后无答 | 客户端仅向明确指定的单播地址请求 |
| ONVIF-DISCOVERY-008 HTTP 层认证 | 依赖上游扩展 | 模拟器 + ONVIF | DigestAccess、DigestHeader、OnvifClient | CameraContract · 匿名拒绝、挑战后读取、重复计数拒绝 | 显式 SHA-256、qop=auth，公开时钟保持原行为 |
| ONVIF-DISCOVERY-009 共享传输下设备隔离 | 部分实现 | 复用身份与共享组 | OnvifServerGroup、ExtendedStartup.release | CameraContract · 共享路径按身份隔离，一台退役后另一台可用，最后解除绑定 | 共享 HTTP 仅回环，UDP 独立，使用内存传输替身 |
| ONVIF-DISCOVERY-010 发布地址与监听地址分离 | 依赖上游扩展 | 模拟器 + ONVIF | OnvifServer.Extensions、localEndpoint | CameraContract · 本机自检与发布端口分离，拒绝跨网络边界发布 | 仅分离 HTTP origin，RTSP 另受设备源约束 |
| ONVIF-DEVICE-006 虚拟网卡读取 | 依赖上游扩展 | 模拟器 + ONVIF | DeviceManagement、SharedCamera.network | CameraContract / CameraBridgeMock · eth0、虚拟 MAC 和私有地址读回一致 | 单虚拟网卡，不读取宿主硬件地址 |
| ONVIF-DEVICE-007 虚拟网卡修改 | 依赖上游扩展 | 模拟器 + ONVIF | NetworkService、VirtualDevice.Boot.change | CameraContract / CameraBridgeMock · 静态 IPv4 原子生效，错误字段保持旧值，重绑读回 | RebootNeeded=false，不提供 DHCP 或宿主网络变更 |
| ONVIF-DEVICE-008 设备远程重启 | 依赖上游扩展 | 模拟器 + ONVIF | NetworkService、OnvifServer.handle、Boot.reboot | CameraContract / CameraBridgeMock · 先完成应答再重启，旧授权失效，其他设备不变 | 用内存状态模拟重绑和回调 |
| ONVIF-DEVICE-009 多设备冷启动稳定性 | 部分实现 | 模拟器 | OnvifBinding.BOOTSTRAP、proveDiscovery | CameraContract · 每轮模拟两批 32 个身份，各轮询三次并清空注册表 | 只核对冷启动契约，未测启动耗时或并发容量 |
| MEDIA-RTSP-003 按时回放 | 部分实现 | 模拟器 | ReplayRequest、Stream.replayWindow | ReplayWindowMock · 两个读者各自定位并命中请求窗口首帧标记 | 按模拟帧时间检查，正向连续区间 |
| ONVIF-MEDIA-004 多通道配置与独立选流 | 部分实现 | 模拟器 + ONVIF | SharedCamera.profiles、OnvifMedia | CameraContract / CameraBridgeMock · 两通道四路独立，停用一路不影响另一路，错误 token 拒绝 | 主选通道保留 main、sub，其他使用通道前缀 |
| ONVIF-MEDIA-005 编码参数读取 | 部分实现 | 模拟器 + ONVIF | OnvifMedia.encoder、options | CameraContract / CameraBridgeMock · 配置、分辨率、编码、码率和选项与模拟源一致 | 主辅分辨率和帧率固定 |
| ONVIF-MEDIA-006 编码参数写入 | 依赖上游扩展 | 模拟器 + ONVIF | SharedCamera.bitrate、DeviceMedia.settings、Video.Block | CameraContract / CameraBridgeMock · 写入、读回、重绑及忙碌冲突，越界值不生效 | 可写项为码率上限 64 至 2048 kbps |
| ONVIF-MEDIA-007 Media2 配置枚举 | 依赖上游扩展 | 模拟器 + ONVIF | OnvifMedia.profile、GetProfiles | CameraContract · Media2 按 Token 和 Type 过滤，Media1 只暴露 H.264 | 支持 All、VideoSource、VideoEncoder 和 PTZ |
| ONVIF-MEDIA-008 Media2 视频选流 | 依赖上游扩展 | 模拟器 + ONVIF | OnvifMedia.dispatch、SharedCamera.stream | CameraContract / CameraBridgeMock · 按 Protocol 和 ProfileToken 返回 H.265 对应 URI，非法协议拒绝 | 单播 RTSP 选流，未进行媒体解码 |
| ONVIF-MEDIA-009 设备快照 | 依赖上游扩展 | 模拟器 + ONVIF | OnvifMedia.snapshot、SharedCamera.jpeg | CameraContract · 授权首次返回 JPEG 字节及采集时间，复用、旧代、未知令牌拒绝 | 30 秒一次性授权，使用二进制替身 |
| ONVIF-MEDIA-010 成像选项与查询 | 依赖上游扩展 | 模拟器 + ONVIF | OnvifMedia.image、SharedCamera.image | CameraContract / CameraBridgeMock · 按源查询选项和当前值，未知来源拒绝 | 亮度、对比度、饱和度三个整数项 |
| ONVIF-MEDIA-011 成像参数调整 | 依赖上游扩展 | 模拟器 + ONVIF | SharedCamera.image、Video.Picture、Video.Block | CameraContract / CameraBridgeMock · 局部写入保留其他项，越界不生效，通道隔离 | 取值 0 至 100，FFmpeg 画面联动未作视觉检测 |
| ONVIF-REPLAY-005 结果分页与时间过滤 | 部分实现 | 模拟器 + ONVIF | OnvifRecordingSearch、SharedRecordings | RecordingProviderCheck / ReplayWindowMock · 分页快照、过滤、过期、空洞与半开区间一致 | 服务按源和录像过滤，UTC 相交由客户端计算 |
| ONVIF-REPLAY-009 指定 UTC 窗口回放与定位 | 部分实现 | 模拟器 + ONVIF | OnvifReplay、ReplayRequest、Stream | RecordingProviderCheck / ReplayWindowMock · 轨道、UTC 请求和响应对应，重新定位后不返回旧标记 | 支持正向连续片段，使用模拟帧时钟 |
| ONVIF-REPLAY-011 设备录像控制及回读 | 部分实现 | 模拟器 + ONVIF | OnvifRecordingJob、SharedRecordings、Archive | RecordingProviderCheck / ReplayWindowMock · 任务启动、停止、读回与错误传播，未封片不可检索 | 需鉴权，验证作业契约和索引，不写实片 |
| ONVIF-REPLAY-012 同一通道双协议共用录像库 | 部分实现 | 模拟器 + ONVIF | RecordingProvider、DeviceMedia.continuous、Archive | ReplayWindowMock · 两个协议读同一时间点的素材与帧标记，空洞一致且独立释放 | 启用 recordings，共用设备本地封片索引 |
| ONVIF-PTZ-011 缺轴、超时保护与运动中写入 | 部分实现 | 模拟器 + ONVIF | OnvifPtz、CameraHead | SharedControlsContract / SharedControlsMock · 省略轴继续、零速停止、超时停车，移动中预置写入被拒 | 独立计时，按模拟时钟验收 |
| ONVIF-PTZ-012 双协议共享姿态及预置点 | 依赖上游扩展 | 模拟器 + ONVIF | PtzPort、SharedControls、CameraHead | SharedControlsMock · 跨协议移动与停止共享姿态，预置编号与令牌映射可恢复 | GB 端使用已解析命令对象 |
| GB-EVENT-010 历史报警查询 | 待确认 | 模拟器 + SIP | AlarmHistoryXml、AlarmHistoryRequests、GbAlarmHistory | AlarmHistory*Test / GbAlarmHistoryMock · 显式扩展的时间、方式、空集、分页、乱序和拒绝路径通过 | 仅双方约定 sip-proxy-1，每绑定每代最近 256 条。旧 Query Alarm 和网关不切换 |
| ONVIF-EVENT-006 事件主题查询与过滤 | 部分实现 | 模拟器 + ONVIF | EventFilter、OnvifEvents | SharedControlsContract / SharedControlsMock · 按主题和来源过滤，未支持主题拒绝 | ConcreteSet 和来源相等过滤子集 |
| ONVIF-EVENT-007 订阅状态同步 | 部分实现 | 模拟器 + ONVIF | EventSource、SharedControls | SharedControlsContract / SharedControlsMock · 同步点返回当前活动和恢复状态，清除旧队列 | 以设备当前属性快照为准 |
| ONVIF-EVENT-008 动态告警和跨协议关联 | 依赖上游扩展 | 模拟器 + ONVIF | SharedControls、GbEvents、EventClient | SharedControlsContract / SharedControlsMock · 通知含来源、UTC 和事件标识，恢复可关联且设备隔离 | 检查模拟来源和 UTC，不接平台 |
| ONVIF-EVENT-009 拉取背压与订阅隔离 | 部分实现 | 模拟器 + ONVIF | OnvifEvents、ExtendedStartup.contribute | SharedControlsContract / SharedControlsMock · 请求 17 条分批返回，拥塞计数、退订及等待者隔离 | 每批上限 16，溢出后可请求重新同步 |

## 当时的复跑方法（历史）

当前版本直接运行 `scripts/mock-contracts.sh`，无需 SDK 工作树。下面保留旧候选命令，仅适用于对应历史提交。

需要 JDK 17、Maven、Python 3、jsonschema 和已缓存的构建依赖。使用上述提交的两个工作树。以下命令以模拟器根目录为起点，编译默认包和扩展包，再运行两轮，历史日志在 `target/ds-33/round-*`。本次 Maven 的中央仓库镜像通过单独的 settings 文件指定，未改用户全局设置。已有相同缓存的环境可省略最后两个参数。

```bash
onvif=../.worktrees/ds-upstream-33/Onvif-Proxy
sip=../.worktrees/ds-upstream-33/Sip-Proxy
scripts/mock-contracts.sh "$onvif" "$sip" -s "$PWD/$sip/target/gb-local-settings.xml"
python3 docs/capabilities/matrix.py
```

[配置与维护](../roadmap/extended-build.md) · [云台与事件](../roadmap/controls-progress.md) · [录像与定位](../roadmap/recordings-progress.md)

## 保留原专项观察项

下表原样保留上轮能力源的真实环境观察条件，供将来另行要求专项验证时参考。当前验收采用上面的 Mock 契约。

| 编号 | 原专项观察 |
| --- | --- |
| CORE-DOMAIN-003 | 同机协议交叉读写一致，旧动作不覆盖新动作，单协议退出不影响另一方 |
| CORE-API-008 | 一端操作另一端读回，订阅端核实事件，云台、录制和音频方向按实际状态展示 |
| ONVIF-DISCOVERY-003 | 同一 D7 重绑后 EPR 与序列号不变，D8 不同，跨命名空间无冲突 |
| ONVIF-DISCOVERY-004 | 匹配条件仅 D7 返回，非匹配无答，变更后 MetadataVersion 递增 |
| ONVIF-DISCOVERY-005 | 观察受控启停通告对应同一 EPR，异常终止另以超时判断 |
| ONVIF-DISCOVERY-006 | 目标 EPR 仅解析到当前地址，已移除 EPR 无有效匹配 |
| ONVIF-DISCOVERY-008 | 独立按声明方式完成授权读取，未授权不返回受保护信息 |
| ONVIF-DISCOVERY-009 | 共享端口两相机信息不串，移除一个路径后另一台可查，最后监听归零 |
| ONVIF-DISCOVERY-010 | 获准对端可按声明访问服务，回环模式不对外发布，越界配置被拒 |
| ONVIF-DEVICE-006 | 读取接口 token、启用状态、地址与模板一致，不泄露宿主网卡 |
| ONVIF-DEVICE-007 | 合法写后按 RebootNeeded 核对生效时间，拒绝项保持旧配置 |
| ONVIF-DEVICE-008 | 应答后旧代连接失效，新代身份与配置保留，D8 不受影响 |
| ONVIF-DEVICE-009 | 按相同参数重复冷启动 32 台，全量核身份和持续轮询，首次失败必须留痕并查因 |
| MEDIA-RTSP-003 | 两读者不同时间窗首帧均命中 |
| ONVIF-MEDIA-004 | 两通道各两流唯一，停 C1 不影响 C2，错误 token 不转默认流 |
| ONVIF-MEDIA-005 | 读取配置与 Profile 及实际帧匹配，选项未超出编码器能力 |
| ONVIF-MEDIA-006 | 写后回读、重启验证，再独立解码。无效输入不干扰已有流 |
| ONVIF-MEDIA-007 | 按 Type 和 Token 过滤，Media1 旧客户端继续可用 |
| ONVIF-MEDIA-008 | 用 Protocol 和 ProfileToken 取得 Uri，实解 H.265，错误协议拒绝 |
| ONVIF-MEDIA-009 | 取 JPEG 并解码确认通道和采集时间，错误 token 无图像 |
| ONVIF-MEDIA-010 | 按视频源读取当前值和有效范围，未知源拒绝 |
| ONVIF-MEDIA-011 | 写后读回，超界值不生效，启用画面联动时核对同素材亮度变化 |
| ONVIF-REPLAY-005 | 分页完成后对照半开区间交集，空洞与相邻边界无命中，无重项或遗漏 |
| ONVIF-REPLAY-009 | 独立核对 Range、响应与解码帧内 UTC，重新定位后旧帧不出现 |
| ONVIF-REPLAY-011 | Active 后确认有数据，Idle 后核对封存、可检索及可解码，失败不暴露半文件 |
| ONVIF-REPLAY-012 | 两协议取同一 UTC 秒对应相同画面标记，空洞一致，停止一路不删另一路在读文件 |
| ONVIF-PTZ-011 | 省略轴保留运动，显式零停止，移动中写预置失败，超时自动停 |
| ONVIF-PTZ-012 | 国标移动后 SOAP 读回同一位置，切换协议停住，重启后预置点仍存在 |
| GB-EVENT-010 | 取得契约后按时间及方式核对集合 |
| ONVIF-EVENT-006 | 公布主题能被订阅，只收匹配来源，未知主题不建立订阅 |
| ONVIF-EVENT-007 | 运动进行中同步返回 Initialized=true，结束后重同步为 false |
| ONVIF-EVENT-008 | 只触发 D7 并恢复，独立客户端按序拉取，两协议核对源和 UTC，D8 不串 |
| ONVIF-EVENT-009 | 请求大于可提供条数时按规范分批返回，取消一端不阻塞其他操作 |
