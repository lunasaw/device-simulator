# Voglander 业务操作与设备行为对照

本表只描述 Voglander 这个消费者，供平台和模拟器开发定位同一个动作。业务路由、页面、缓存、权限、媒体节点和云录像不进入设备开发计划。其他上级可直接使用[独立联调路径](../acceptance/entrypoints.md)。表内描述平台代码可走的路径和对设备的要求，主干是否已实现按[能力矩阵](README.md)判断。每行末尾的任务键索引同组能力，V 编号对应[平台集成用例](../acceptance/voglander-integration.md)。标为「接口」的路径未据此推断已有页面按钮。

## 调查基线与定位方式

| 工程 | 只读基线 | 定位入口 |
| --- | --- | --- |
| Voglander 后端 | `codex/phase5-governance`，`55bdcf6db35e5d90b6101fcafd0241744c198e7b`。工作树有治理文档等本地修改，以下 Java 与 POM 按该提交 | 根 `pom.xml` 固定 GB 及 gateway 1.8.10、ZLM 集成库 1.0.12，`voglander-web/pom.xml` 固定 ONVIF 0.1.2。媒体服务进程版本需另录 |
| Voglander 前端 | `dev`，`14e2b6cc1dc958f5b61f32d0cd357164b036feeb` | `apps/web-antd/tests/e2e/pages/registry.json` 中的 Page ID。下文前端文件均相对 `apps/web-antd/src/` |
| 本地验收 | `ci-local` 是工作区目录，无独立 Git HEAD | `APIFOX_REVIEW.md`、`APIFOX_CONTRACT.md` 与 `LOCAL_CODEX.md` 约束证据归属。脚本和页面登记只证明有入口 |

后端按模块的 `src/main/java/io/github/lunasaw/voglander/` 搜索类。HTTP 入口在 `voglander-web` 的 `web/api`，业务在 `voglander-service` 的 `service`，协议适配在 `voglander-integration` 的 `intergration/wrapper/gb28181`（保留实际拼写），状态回填在 `voglander-manager` 的 `manager`。同名订阅服务以 `service/subscription/DeviceSubscriptionService` 为准。可在对应仓库用 `git grep -n 'class ChannelArchiveCommand' 55bdcf6d -- '*src/main*'` 等命令定位。

除单列路径外，以下 HTTP 路径均以 `/api/v1` 为前缀，花括号表示实际变量或并列动词。HTTP 的 `AjaxResult` 先核业务码，再核结果内容。事件流入口为 `GET /stream/events`，按授权和 topics 投递。SSE 可促使界面刷新，最终结果按有时间、身份和业务内容的回读确认。平台主键 `id`、国标编码 `deviceId/channelId`、ONVIF 登记 ID、EPR、媒体 `streamId`、SIP `Call-ID` 各自独立。

## 2026-12-27 设备详情联调补充

以下为 S4 单通道模拟球机对外部国标上级的本地开发自验，覆盖 [PL-006 与 PL-024](peer-lab-matrix.md)。后文调查基线描述早期版本。两者的语音、订阅和通道寻址证据请分开使用。

- 设备地址的预置位、录像和报警操作只在单通道摄像机存在唯一共享映射时落到该通道。多通道、未授权、已撤销、歧义和错误来源仍拒绝。设备详情需选择真实目录中的通道才能云台控制和点播。
- `ConfigDownload` 按 BASIC、VIDEO、AUDIO 回应。控制回执带 SN 和结果。录像按时间窗返回模拟时段，报警复位保留原触发时间。无时区的检索按设备时区解析，带偏移的检索保留绝对时刻。
- 目录变化、位置周期上报和新报警使用同一注册连接的订阅对话。续订保留标记和事件标识。取消、过期和旧连接退出后停止推送。单次位置查询单独应答。远程重启先应答，再由设备执行注销和重新注册。
- 广播由模拟器收到 Broadcast 后反向 INVITE。平台可直接发起单向和双向 Talk。用实际接收包、PCMA 解码帧、音量和释放结果验证设备侧。外部上级接收视频仍需平台独立取流验证。未测实体扬声器或麦克风。
- 本仓本次选测 `LocalGbChannelRoutingTest` 76 项、`DeviceDetailPhysicalTest` 3 项、`InboundSessionAndUdpMediaTest` 4 项，共 83 项通过，0 跳过。浏览器和 FFmpeg 的联调证据由 Voglander 本机联调记录单列，不计入历史 204 项归档或独立 QA。

## 国标接入、管理与状态

`DeviceList` 的 `views/device/list.vue` 进入 `modules/device-operations.vue`，通道页为 `DeviceChannelList` 的 `views/device/channel/list.vue`。主要 HTTP 函数在 `api/device.ts`。国标表中 `cmd` 缩写表示 `POST /device-cmd`，由 `DeviceCmdController` 路由。一般经 `GbDeviceCommandService`、对应的 `VoglanderServer*Command` 与 Sip-Proxy 派发。响应由 `EventShard` 消费、`InboundEventDispatcher.dispatch` 按协议交给 `Gb28181ProtocolHandler.handle`（下称 GB 入站处理器）。命令投递成功与异步响应到达需要各记一次。

| 页面操作与 HTTP | 关键接点及出站动作 | 设备交付与平台回读 | 关联 |
| --- | --- | --- | --- |
| 设备上线后查 `POST /device/getPage`、`GET /device/get/{id}` | 设备先 REGISTER，处理挑战及租约。入站 `Lifecycle.Register` → `DeviceRegisterServiceImpl.login` 保存父设备，分开投递 DeviceInfo、Catalog，再按订阅意图恢复。近期同一端点、已有信息和通道时可跳过重复发现 | 核 SIP 认证结果、登记地址、registerTime 和实际设备行。Keepalive → `patchLivenessWithCoalesce`，持续核 keepaliveTime。离线事件还触发通道下线和对讲收尾。首次发现失败要单列，注册成功不保证设备信息已写入 | T-GB-REG，V01 |
| 资产编辑、通道维护。设备 `PUT /device/update`、`DELETE /device/delete/{id}`，通道 `PUT /deviceChannel/update`、`DELETE /deviceChannel/deleteOne` | `DeviceController` 调用 `DeviceManager` 的未注册设备更新、删除方法。通道走 `DeviceChannelController` 与 `DeviceChannelManager` | 平台管理记录，无设备写配置的协议承诺。按主键和业务 ID 回读，拒绝时查原值。再次拉目录验证设备实际值 | T-GB-CATALOG，V02 |
| 刷新目录 `cmd/query-catalog`，查 `POST /deviceChannel/getPage?page=1&size=200` | `queryCatalog` → `VoglanderServerDeviceCommand.queryDeviceCatalog`，MESSAGE Query/Catalog 到父设备 | 返回同 SN 的 Response/Catalog，列真实通道、父子关系及 ON/OFF。入站 `handleCatalog` → `batchUpsertWithStatus`、`device.catalog`、本地通道变更事件。按设备翻页对比通道集合、名称与状态，空目录不能假定清空存量 | T-GB-CATALOG，V02 |
| 信息、状态 `cmd/query-info`、`cmd/query-status` | `queryDeviceInfo/queryDeviceStatus` → MESSAGE Query/DeviceInfo 或 DeviceStatus | Response 携 SN、目标、厂商型号或 Online/Status。入站 `updateDeviceInfo` 或 `patchExtendInfo`，比对 `DeviceVO.extendInfo.deviceInfo/deviceStatus` 中的新快照和 `device.info/status` 事件。快照字段为字符串，须解析后断言 | T-GB-QUERY，V02 |
| 读取配置 `cmd/config/download`，写配置接口 `cmd/config/set`，设备重启 `cmd/reboot` | `VoglanderServerConfigCommand` 派发 ConfigDownload、DeviceConfig 基本参数、DeviceControl/TeleBoot。前端下载默认 BASIC，写入字段为 name、expiration、heartBeatInterval、heartBeatCount，后端请求类型为字符串 | `Response.Config`、`Response.ConfigDownload` 分别回填 config、configDownload。改后重查、对比实际心跳和重启后的配置。需核实 configType 到 SDK 的取值转换。前端定义了 setDeviceConfig，未在该命令面板确认写入口 | T-GB-CONFIG，V03 |
| 布撤防接口 `cmd/guard` | 设备级 `controlGuard`。带 channelId 时 `CascadeChannelGuard.send` 走已注册 UDP 对端，DeviceControl 体带通道和 SetGuard/ResetGuard | 通道分支由 `CascadeGuardResponseHandler` 收 Response/DeviceControl，按父设备、通道、SN 和来源 IP/端口匹配，4 秒内 OK 或 ERROR。无结果标未确认。另用同一告警源验证布撤防效果 | T-GB-CONFIG，V03 |
| 方向、变倍、停止 `POST /ptz/control`，另有 `POST /ptz/stop` | `components/PtzControl.vue` 发 command、speed、设备与通道。STOP 也可走 control。`PtzController` → `PtzWebAssembler` → `ptzControl` → `ChannelPresetSipAdapter`，父设备地址接收含通道 DeviceID 的 DeviceControl/PTZCmd | 设备按时间推进姿态，STOP 后读两次无漂移，另一通道不动。若收到 Response.PtzPosition，平台才回填 ptzPosition。此路未见每次移动后自动查询位置 | T-GB-PTZ，V04 |
| 查询 `cmd/query-preset`，写入接口 `POST /ptz/preset` | 查询传父设备 ID，PresetQuery → Response.PresetQuery。写入校验通道归属，SET/GOTO/DEL、presetId 1–255 编为 PTZCmd | 入站 `handlePreset` 写 presets，另核设备该通道点位和实际移动。设备级查询能否区分多个通道的同号点位须联调，不能靠名称推断 | T-GB-PTZ，V04 |

**前端兼容检查。** 操作面板只先取 200 个通道，空目录或拉取失败时有 `deviceId + '01'` 回退。平台未必有这个通道，模拟器不得为通过界面操作而增造通道。验收先选真实目录项。若目标超过 200 个，用分页接口独立核实。另有 `api/device.ts#ptzStop` 仅传 deviceId，而后端 `PtzStopReq` 还要求 channelId。独立接口和面板 STOP 应分开留证。

## 实时视频、录像与音频

| 页面操作与 HTTP | 业务到设备的交接 | 实际成功终点 | 关联 |
| --- | --- | --- | --- |
| 通道页 `channel/modules/channel-stream.vue` 实时画面，`POST /live/start` | `LivePlayController` → `MediaPlayServiceImpl.establish` 检查通道和复用，预建会话 → `Gb28181MediaProtocolHandler.establish` 调 ZLM `openRtpServer` 动态端口 → `VoglanderServerMediaCommand.inviteRealTimePlayWithCallId` → `ChannelLiveInviteCommand.invite`。INVITE 按通道寻址，传输到注册父设备 | 响应 SDP，ACK 后发真实 PS/RTP。按 Call-ID 回填，不把 InviteOk 中的通道号当父设备。核 ZLM 挂流、接收解码和终端首帧 | T-GB-LIVE，V05 |
| 播放与释放 `POST /live/{streamId}/webrtc`、`/live/keepalive`、`/live/stop`，查 `GET /live/list`、`/live/{streamId}` | 浏览器与媒体节点协商 WebRTC，网页续的是观看租约。最后引用释放后直播进入延迟关闭，`LiveSessionGcService.gc` 默认每 60 秒巡检，待关标记 90 秒 TTL。按实际关闭事件判定完成 | 还有观看者时同源应继续。真正释放时 `terminate` 关 ZLM RTP 监听并发 BYE，设备停发。旧 Call-ID 不得影响重开。WebRTC 协商不属于设备的国标 SDP | T-GB-LIVE，V05 |
| 设备面板 `cmd/record/start`、`cmd/record/stop`、`cmd/record` | `VoglanderServerRecordCommand` 派发设备录像控制或 RecordInfo，设备级查询时间为毫秒值，面板按发送结果提示 | 对端录制状态和可查片段应变化。入站 `Response.RecordInfo` → 缓存及 `device.recordinfo` 提示，不把提示当完整列表 | T-GB-CONFIG、T-GB-PLAYBACK，V06 |
| 通道页录像查询 `POST /playback/records` | `PlaybackController.queryRecords` → `DeviceRecordingService.query` → `ChannelArchiveCommand.sendQuery`。SIP 目标为父设备，XML DeviceID 为通道。起止是设备本地 ISO 时间，`RecordRange` 限一次正区间 ≤24 小时 | SN 归并详见下文。核返回列表中通道、裁剪区间、去重和空洞。须区分空列表和设备未答 | T-GB-PLAYBACK，V06 |
| 播放此段、跳转 `POST /playback/session`（也映射 `/playback/start`），结束走 `/live/stop` 或 `/playback/stop` | `startPlayback` → `ChannelArchiveCommand.invite` 按通道、时间窗发 Playback INVITE。每次生成新 `gb_back_` 流。前端 `jumpToRecordingPoint` 先释放旧播放器，再对截短区间建新会话 | 核帧内时间、会话边界和旧流沉默。回放最后引用归零时 `releaseLocked` 主动关闭，无直播复用等待期 | T-GB-PLAYBACK，V06 |
| 同会话控制接口 `POST /playback/control` | `GbDeviceCommandService.controlPlayback` 查 playback 类型、Call-ID，`ArchiveInfoTransport` 对已确认对话发 INFO，体为 Application/MANSRTSP，等本事务最终应答 7 秒。SDK `PlayActionEnums` 中 PLAY_RESUME 实为暂停，PLAY_NOW 继续，PLAY_RANGE 为 0–86400 秒，PLAY_SPEED 为 0.25–8 倍 | 核同会话画面时钟停、走、跳、变化率。页面跳转成功无法证明 INFO。未在此 Controller 查到国标 Download 入口，下载先做独立协议验证 | T-GB-PLAYBACK，V07 |
| 命令面板广播 `cmd/broadcast` | `GbDeviceCommandService.broadcast` → `VoglanderServerMediaCommand.sendBroadcast` 派发 Broadcast 通知 | 需单独记录设备应答和设备反向呼叫、接收端音频。此处未确认平台自动完成反向呼叫的全部媒体流程。该布尔结果不能证明完成喊话 | T-GB-TALK，V08 |
| `modules/gb-talk-button.vue` 对讲，`GET /live/talk/capability`、`POST /live/talk`、`GET /live/talk/{id}`、同 ID 的 `POST/GET /audio`、`DELETE /live/talk/{id}` | `GbTalkController` 要求 Device:Cmd:Broadcast，`GbTalkService` 检查启用通道和端点后直接发 Talk INVITE。InviteOk 按 Call-ID 关联设备 SDP。PCM16LE 经 `GbTalkRtp` 转 UDP PT8 PCMA/8000，每包 160 采样，双工另收独立 SSRC | 对照 negotiating、ready、实际两端解码和 BYE。媒体 IP 须与注册端一致，双工应答不可只收。设备离线、占用、操作者改变需核租约和拒绝 | T-GB-TALK，V08 |

**会话的三次确认。** SIP InviteOk、`VoglanderZlmHookServiceImpl.onStreamChanged` 发 StreamReadyEvent、独立消费端解码分别计时。`LiveStreamEventListener.onStreamReady` 将 streamId、serverId 和 app 交给 `completeFromHook`，成功才发布 `live.ready`。首次等待媒体的超时为 15 秒，超时进入失败清理。默认直播流名由设备和通道决定，`LiveStartReq` 只有 deviceId、channelId、protocol、streamMode、recover。TCP_ACTIVE、TCP_PASSIVE 和 UDP 是传输选择，不能充当主辅选择。若增加国标主辅同时播放，平台入参、流名、复用键与 SDK 参数须共同确认，未变更前由独立上级验证。

**录像关联。** `ChannelArchiveCommand.reserveQuerySn` 为通道查询生成六位流水，固定场景 SN 701 仅在可控对端使用。入站 `handleRecordInfo` 用事件的设备和关联序号写 `RecordInfoCacheManager`，键为 `device:record:result:{deviceId}:{sn}`，有效期 10 分钟。按同键合并去重。`DeviceRecordingService` 同时最多接纳 16 次查询，每 200 毫秒检视一次，最多等 12 秒。SumNum=0 可结束，否则要集齐。返回条目允许匹配父或通道 ID，结果按通道输出。需核对真实入站事件是否归到父设备，错误归属会表现为等满超时。

**并发结束的兼容风险。** 当前后端 GB 入站处理器的 `handleMediaStatus` 传入设备标识和 notifyType。`MediaSessionManager.onMediaStatus` 直接调用 `onBye(deviceId)`，按 device_id 或 channel_id 将命中的未关闭记录标为 CLOSED，未用具体 Call-ID 或通知类型进一步区分。V06 应核对同通道直播在回放自然结束后的状态、实际取流和引用。此为源码风险，尚未复现。若其他会话被误关，保留设备合法结束通知与平台入站证据，交平台核对会话关联，不得用静默丢弃结束通知规避。

## 订阅、告警与定位

| 操作与 HTTP | 设备链路 | 平台状态和边界 | 关联 |
| --- | --- | --- | --- |
| 设备面板三个开关 `PUT /device/subscription/toggle`，deviceId、type、enabled | `DeviceSubscriptionController` → `DeviceSubscriptionService` → `VoglanderServerSubscribeCommand`。CATALOG、ALARM、MOBILE_POSITION 分派 SUBSCRIBE。续订沿用 Call-ID，失败可重订，注销意图发退订 | 总开关 `gateway.gb28181.subscription.enabled` 关闭或设备离线时，开启也可只保存 PENDING。前端 subscription 三字段是意图。须见对话建立、NOTIFY、续期、过期沉默。取消下发失败时仍可能保留 Call-ID | T-GB-EVENT，V09 |
| 目录变更后刷新通道页 | `Response.NotifyUpdate` → `handleCatalogNotifyUpdate`，ON、ADD、UPDATE 调 patchChannelStatus 在线，OFF 标离线，DEL 删除 | `device.catalog_notify` 计数不能证明新行和新名称已回填。核通道页实际记录，必要时单列完整 Catalog 补查 | T-GB-CATALOG，V09 |
| 面板 `cmd/alarm/query`、`cmd/alarm/control`，告警接口 `POST /alarm/getPage`、`GET /alarm/get/{id}`、`POST /alarm/ack` | 查询携时段、优先级、类型等，复位经 `VoglanderServerAlarmCommand` 派发 ResetAlarm。设备主动 Notify.Alarm → GB 入站处理器 `handleAlarm` → 入库、AlarmCreatedEvent → `LiveStreamEventListener` 发 alarm.new | `AlarmController` 确认平台记录，与复位设备分开。入站处理器使用接收时刻写 alarmTime，设备原始时刻单留证。未在同一分派器确认历史查询的独立落库分支，不能用旧告警行证明查询响应 | T-GB-CONFIG、T-GB-EVENT，V09 |
| 设备感知事件 V1（`motion.detected`）：`POST /events/page`、`GET /events/{eventId}`、`GET /events/types` 及 SSE `event.created`/`event.updated` | 设备侧 `GbEvents.alarm` 与 DS2 `LoopbackDeviceProtocolGateway.sendAlarmNotify` 发送 `Notify.Alarm`：`AlarmMethod=5` 且嵌套 `<Info><AlarmType>2</AlarmType></Info>`，`DeviceID` 携带通道 `gbId`。平台 `Gb28181ProtocolHandler` 旁路交由 `Gb28181MotionSignalNormalizer` → `DeviceEventManager` 独立落库并推送 SSE，不影响原有 `alarm.new` | 仅 `AlarmMethod=5` 且嵌套 `Info/AlarmType=2` 进入 V1（`video-loss`/`storage`/`tamper`/`INPUT` 保持各自码值不混入）。`GbEvents` 发出无偏移本地 `AlarmTime` 依赖平台设备冻结时区解析；NVR 子通道 `DeviceID` 走唯一归属消歧。ONVIF 感知事件 V1 在 `Onvif-Proxy` 无损有序对升级（PR-7）前在平台侧默认 fail-closed，与现行 `OnvifEventPanel` PullPoint 演示面分轨 | T-GB-EVENT、T-ONVIF-EVENT，V09、V13 |
| 面板 `cmd/query-mobile-position` 或位置订阅，`NationalDeviceMap` 的 `views/device/map/index.vue` 读 `GET /device-map` | `queryDeviceMobilePosition` 带 interval。Notify.MobilePosition → `DevicePositionManager.record`，存经纬度、时间、速度、方向和高度，当前 channelId 传空。更新通知时间，发布 device.mobileposition 及 LocalMobilePositionEvent | 启用地图后 `DeviceMapController` 返回 raw、坐标系、reportedAt 和 receivedAt。`GET /device-map/position-at` 接受已绑定 source 和 millis，按接收时间查询。地图转换、区域绑定由平台负责 | T-GB-GPS，V10 |

## ONVIF 摄像机

`MediaOnvif` 入口在 `views/media/onvif/index.vue` 与 `detail.vue`，请求在 `api/media/onvif.ts` 等。设备列表亦可依据平台已有 type 和资产引用打开详情。模拟器使用明确的双协议映射，不能从列表展示 ID 猜另一协议身份。下表 `O` 代表 `/api/v1/onvif`，`C` 代表 `/api/v1/onvif/devices/{id}`，`id` 从实际登记响应获取。

| 操作与 HTTP | 平台接点、线侧操作 | 设备需满足的条件和成功终点 | 关联 |
| --- | --- | --- | --- |
| 查看 `GET O/state`、`O/nodes`，发现 `POST O/discovery?node=…` | `OnvifController` → `OnvifMedia.discover` → 选定 ZLM 节点调用 `searchOnvifDevice`，timeout_ms=2500。发现使用组播，按 `onvif_url` 过滤、去重 | ProbeMatch 须通向准入网段内可达的设备 XAddr。主干本地单播只能验单播，不能替代这个入口。平台 `/business-settings/onvif-network` 管的是允许网段和发现开关，与设备网络参数写入无关 | T-ONVIF-DISCOVERY，V11 |
| 手动登记 `POST O/devices`、编辑 `PUT C`、移除 `DELETE C`，查询 `GET O/devices`、`GET C` | `OnvifEnrollment.save` 校验 name、node、address，`OnvifRegistry` 保存。自动发现入库另由 discoverAndEnroll 调度。手工保存不要求完成媒体读取 | 核保存的站点 ID 和地址，独立执行身份探测。删除平台登记不等于设备关闭 | T-ONVIF-DEVICE，V11 |
| `credential-discovery.vue` 确认候选、`onvif-presence.vue` 探测。只有近期已发现且在管理员授权范围的合成候选才能走 `POST O/credential-discovery/confirm`。已登记设备单独走 `POST C/presence/probe`、`GET C/presence` | `OnvifCredentialDiscovery` 负责候选确认和信任归属，`OnvifPresence.check` → `OnvifSoap.identity` → GetDeviceInformation。周期监测由配置决定，默认关闭 | 响应稳定 serial 和 manufacturer，已建立信任时比较身份。核 online、identity-changed、authentication-required、unreachable 或 unverified，记录 checkedAt 与 lastSeenAt。模拟器引擎自己的时钟轮询不代表平台在线 | T-ONVIF-DISCOVERY、T-ONVIF-DEVICE，V11 |
| 设备信息 `POST C/information`，选 Profile，`POST C/stream-uri` | `OnvifSoap.inspect` 读 GetDeviceInformation、GetCapabilities(Media)、GetProfiles。显式 token 用 `OnvifSoap.stream` 获取 GetStreamUri，空 token 可能经 ZLM `getStreamUrl` 或区域路由选首个 Profile | 核具体 token、编码、宽高和 fps，URI 展示可能去掉查询参数。主辅均需独立核源。当前 `OnvifNetwork` 要求 RTSP 与设备同主机、IPv4 在准入范围内，不能直接广告另一媒体主机 | T-ONVIF-MEDIA，V12 |
| 预览 `POST C/preview`、停止 `DELETE C/preview/{stream}` | `OnvifMedia.start` 经区域准入或指定节点，ZLM `addStreamProxy` 拉实际 RTSP，返回 stream、node、vhost、app、expiresAt，停止按 camera、owner 释放，`expire` 兜底 | 核源和代理输出都可解码。前端切换 profile 分离旧预览；停止后一方代理消失，另一路不受影响。常驻源由源所有者维护 | T-ONVIF-MEDIA，V12 |
| `onvif-ptz.vue` 调 `POST C/ptz/{status,move,stop}`、`C/ptz/presets` 和该路径下 set、goto、remove | `OnvifPtzController` → `OnvifPtz` 用 GetServices 定位 PTZ，按 profile 下发 AbsoluteMove、RelativeMove、ContinuousMove、Stop，预置位按返回 token 调用 | GetStatus 查目标、运动和停止，GetPresets 查设置及删除，验证主辅共用同一云台而其他设备隔离 | T-ONVIF-PTZ，V13 |
| `OnvifEventPanel.vue` 调 `POST C/events/{subscribe,pull,renew,unsubscribe}` 及 `GET C/events` | `OnvifEventService` 对操作者和设备建会话，校验服务地址，使用 PullPoint。申请租约 2 分钟，单次等待 2 秒、最多 15 条，界面状态最多留 30 条，新记录在前 | 订阅地址、到期时刻和设备事件源相符。核 topic、sourceUtc、receivedAt 和数据从触发到恢复，事件状态独立于 GB 告警表。新拉取结果需按 sequence 区分缓存 | T-ONVIF-EVENT，V13 |
| `device-recording-panel.vue` 调 `POST C/recordings/{capabilities,search,playback}`，`DELETE C/recordings/playback/{stream}` | `OnvifDeviceRecordingController` → `OnvifDeviceRecording` 读 GetServices，`RecordingClient.search` 返回覆盖区间。播放前再查 token 是否命中，GetReplayUri → `OnvifMedia.start` | 请求 from/to 为 Instant。该调用链把 recordingToken 传给回放服务，未见把用户窗口显式变成 RTSP Range 下发。先用不同内容的分段 token 证明选段。任意段内定位需另验 RTSP 客户端及代理链路 | T-ONVIF-REPLAY，V14 |
| 录像任务 `POST C/recordings/jobs`、`POST C/recordings/jobs/state`、`PUT C/recordings/jobs/mode` | 查询已有 RecordingJob 和状态，写前校验 token，SetRecordingJobMode 后重新 GetRecordingJobState | 分别验任务状态和新产生的可检索片段。默认模拟端未启用归档时应呈现能力缺失，不能返回云端片段冒充 | T-ONVIF-REPLAY，V14 |

## 平台、媒体服务器与外置模拟器的责任分界

| 业务入口 | 平台或媒体节点行为 | 设备承担的最小责任与验收 |
| --- | --- | --- |
| 国标通道 `cloud-recording-panel.vue` 的 `GET /cloud-recordings/timeline`、`/list`、`POST /cloud-recordings/grant`、`GET /cloud-recordings/file/{key}` | 启用 `voglander.cloud-recordings.enabled` 后，`MediaPlayServiceImpl.reconcileRecording` 按观看引用交给 `CloudRecordingService` 管 ZLM 录制。列表与时间轴按设备、通道及毫秒区间查询，文件按授权取用 | D7 只持续送可解码直播。平台负责 MP4、空洞、凭证和文件访问。V15，T-GB-LIVE |
| ONVIF 详情 `cloud-recording-panel.vue`，`GET C/cloud-recording`、其下 `POST start/stop/grant`、`GET clips/timeline` | `OnvifCloudRecordingController` 仅支持本地归档节点 `zlm-product`，按相机及 profile 调 `OnvifSoap.stream`、`CloudRecordingService.startOnvif/stopOnvif` 管理代理与录制 | 设备只提供目标 Profile 和直播 RTSP，可在不声明设备录像服务时独立验证。V15，T-ONVIF-MEDIA |
| `MediaNode`、`MediaStreamProxy`，`GET /mediaNode/listOnline`、`POST /proxy/createStreamProxy`、`GET/POST /proxy-playback/{id}` | `MediaNodeController`、`StreamProxyController`、`ProxyPlaybackService` 管节点和流，代理控制可调用 pauseStream、seekStream、setStreamSpeed。ZLM 回调用于更新代理状态 | 提供授权输入源，分别观察源、代理及终端。代理控制不能证明 GB INFO 或 ONVIF Replay 已成功。V12、V15 |
| `CascadePlatform`、`CascadeChannel`。级联平台 `POST /cascade/platform/{id}/enable`、`/disable`，通道 `POST /cascade/channel/batchBind`，`GET /cascade/subscribe/list` | `CascadePlatformController` 管上级注册调度。`CascadeQueryHandler` 从绑定生成上级目录，GB 录像经独立本地 SN 查询，`CascadeRecordService` 将响应重映射给上级。ONVIF 录像走适配源。上级配置下载可能只回 OK，预置位可为空列表 | 模拟下级只暴露本地身份与能力。独立上级按别名查授权集合，并核对两段 SN。平台合成应答不计入下级能力。V16，T-GB-CATALOG、T-GB-PLAYBACK、T-ONVIF-REPLAY |
| 上级发 INVITE、控制、订阅 | `CascadeMediaInviteListener` 和 `CascadeRtpRelay` 管转发。`CascadeControlHandler`、`CascadePtzControlObserver` 按映射和适用路径处理控制。`CascadeSubscribeHandler` 维护上级订阅，`CascadeEventBridge` 消费告警、通道和位置事件 | 设备仅处理平台实际发来的本地命令。按两侧对话、别名、实际画面、状态回读和订阅接收分别判定。V16，T-GB-PTZ、T-GB-EVENT、T-GB-GPS、T-ONVIF-PTZ |
| `ProtocolLabGb28181` 和 `ProtocolLabOnvif` | `LabClientController` 的 `POST /lab/client/register` 等调用平台内置实验端，`OnvifController` 下 `O/lab/server`、`O/lab/client` 同属平台实验入口 | 与外置模拟器使用不同的身份、台账和验收结论。不得用 Lab 主动推送或自动填入的示例历史给外置设备计分 |

**需双方确认的扩展。** 本轮未在上述业务控制器确认 GB 录像下载、可选主辅参数、巡航与扫描、ONVIF Media2 配置写入、Imaging、Snapshot 及设备端网络写入的完整对接入口。先按矩阵独立协议验收，待平台确认使用者、参数、权限、回读和兼容方案后再列入集成验收。未经确认不新增平台路由或接口样例。
