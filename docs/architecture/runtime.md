# 独立设备实例与接入配置

[启动命令](../../README.md)使用[本地样例](../../examples/local.properties)。样例外的端点、口令和媒体目录需要在自己有权使用的环境准备。旧位置参数、单机、批量与原生基准仍保留。

## 读写路径

- [SimulatorCli](../../src/main/java/io/github/lunasaw/devicesimulator/web/SimulatorCli.java) 的 run 持有 JDK HttpServer。CLI 短命令和 [Web 页面](../../src/main/resources/device.js)请求同一 [ControlServer](../../src/main/java/io/github/lunasaw/devicesimulator/web/ControlServer.java)，共同进入 [DeviceManager](../../src/main/java/io/github/lunasaw/devicesimulator/core/DeviceManager.java)。仅开启页面时向本机浏览器提供同源凭据。启用页面意味着信任可访问本机回环的用户，不应放到不可信的共享宿主。
- [Devices](../../src/main/java/io/github/lunasaw/devicesimulator/core/Devices.java) 读取 UTF-8 properties。首次以 devices 和各 device 条目建库，随后以状态目录中的 devices.json 为准。设备名、目标别名、身份、通道、主辅源、基础参数、预置和录像计划按变更保存。写入同目录临时文件后原子替换，失败保留原值。进程持有 owner.lock。口令文件和网络授权留在部署一侧。
- 默认状态目录为实例文件名加 `.state`。显式 `stateDir` 建议用绝对私有路径。check 未指定 stateDir 时按配置文件名加 `.state` 预检初始配置，不会推断将来 run 的实例位置。若检查已有快照，显式指向该目录。check 不验证远端可达、真实端口占用和出流。异常断电后的实例文件需要先核对 PID、端口和归属，禁止擅自接管。保留目录以便对账。
- [VirtualDevice](../../src/main/java/io/github/lunasaw/devicesimulator/core/VirtualDevice.java) 按设备串行处理生命周期，以 Boot 校验回调所有权。GB 和 ONVIF 获取相同设备配置及媒体服务。通道名只在本设备内唯一。协议线号和序列号在本实例校验冲突。重启创建新代，清空会话和临时事件。单独注销 GB 不停止另一协议。NVR 可在线整表增删或改名，移除的编号本开机代禁复用，不允许撤销已绑定的 ONVIF 通道或带活动计划的通道。
- 媒体按设备和通道取源，会话分别持有游标、SSRC、地址与资源。默认每台 16 路，上限 64。见[媒体实现](../roadmap/media-progress.md)。普通模式使用 SDK 本机 PTZ、预置和合成事件。启用 extended 后，云台、报警、通道和录像可从同一设备读取。见[差异实测](../roadmap/onvif-progress.md)。

## 更换授权目标

1. 复制示例到本轮私有目录，按实际授权修改。首次启动前配置设备或在页面创建。已保存设备的身份、目标变更先停机，再按别名 configure。更换部署文件里的端点需重启实例。默认不主动开机，显式设置 `autoStart=D7,D8` 可在服务启动时开机。生产端点、公共环境和第三方业务接口均不作为缺省值。
2. GB 在样例中取消所需行的注释，给设备和通道分配不同的 20 位编号。设置 `gb.lab.host`、`port`、`serverId`，可选 `commandPort`。目标使用数字 IPv4，显式授权的私网另设 `gb.lab.allowPrivate=true`。TCP 下命令和注册使用同一端口。profile 可选 lab、sdk、2016、2022，后两者按 GB2312 和 GB18030 处理。zone 取站点时区，默认 UTC。密码通过 passwordFile 指向单行私有文件。旧托管属性可用 `gb.old.managedFile` 引用，绑定原设备号，不能同时使用 passwordFile。媒体只接受配置的 mediaHost 及 mediaMinPort 到 mediaMaxPort，范围最多 64 个非特权端口，不能覆盖信令端口。无范围时不向报文指定的任意端口发送。
3. 若同机需要两个上级，另建完整的 `gb.backup.*`，再给 lab 设置 `gb.lab.additionalTargets=backup`。列表含主上级最多四个，注册端点与上级号各自唯一，时区相同，禁止递归展开。设备只选 lab。每个上级独立维护注册、心跳、命令、订阅与退场，共用设备和录像计划。状态用 gb.bindings 逐个读回。
4. ONVIF 使用 `onvif.local.bind` 指定已获准的本机地址，httpPort 和 discoveryPort 默认动态。NVR 用 channel 明确选一个通道，clip 可选该通道的封存片。user 和 passwordFile 配对，非回环必须启用凭据，并通过 main 和 sub 显式给出两个不同的同主机受控 RTSP 地址。内置 RTSP 仅回环。组播只准获授权的隔离链路。普通模式重绑时 EPR 可能变化。需稳定身份时配置 namespace，需共享物理状态时启用 extended。详情见[发布版配置](../roadmap/extended-build.md)。
5. `source.gate` 可引用授权绝对文件路径或受控 RTSP，选择 `device.D7.C1.main=gate` 生效。源、录像和轨迹不能由协议报文扩权。详见[源约束](../media/media-source.md)及[录像参数](../media/recording-engine.md)。轨迹按相对秒、经度、纬度给点，点间用分号分隔。页面和短命令只选择已有引用。

先从本机读回状态，再由授权的平台按协议接入。GB 租约、服务自检、对方请求、实际收帧和平台展示分别取证。上述配置说明没有对真实平台做兼容保证。
