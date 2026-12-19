# ONVIF 接入和 HTTP 自测记录

> 本文保留历史版本的接口与差异记录。当前 SDK、构建和运行开关见[发布版说明](extended-build.md)。

扩展候选与锁定版本分开维护。最新 [逐项复核](../acceptance/remaining-33.md)、[构建与配置](extended-build.md)、[Onvif-Proxy 开发提示词](onvif-handoff.md)和 [Sip-Proxy 开发提示词](sip-handoff.md)已更新。下文保留此前记录。

基线为 `771a18f724f90403186984019ae6fd2735aa6fe1`。此页记录新增控制入口和 SDK 接线。具体编号、归属和状态由[维护源](../capabilities/capabilities.yaml)生成到[矩阵](../capabilities/onvif-matrix.md)。本轮未独立验收发现报文、RTSP、解码、平台或容量。

## 版本与核查

| 构建 | 使用路径与版本 | 核对结果 |
| --- | --- | --- |
| 默认 | [OnvifBinding](../../src/main/java/io/github/lunasaw/devicesimulator/onvif/OnvifBinding.java)、[OnvifOptions](../../src/main/java/io/github/lunasaw/devicesimulator/onvif/OnvifOptions.java) 和 0.1.2 实包 | 服务端 SHA-256 `df7ca14226c71e1f47d6b5e86a950cdf86228f053800d426cf125e1a3b47bad1`，客户端 `5be2f2739976f819bdcb735938c54dad01890088849b6ec375eab790ddaf7fa0` |
| 源码比对 | [0.1.2](https://github.com/lunasaw/Onvif-Proxy/tree/30d10fd30fdb8b3d0b3cb0577e1dececbb6dd2ec) 与 [0.1.3](https://github.com/lunasaw/Onvif-Proxy/tree/60ed21cdf3449266626c40930aebf33888da3172) | 两棵树差异为客户端 DeviceReplaySession。升级到 0.1.3 不会增加设备回调 |
| 可选配对 | [PairedStartup](../../src/main/java/io/github/lunasaw/devicesimulator/onvif/PairedStartup.java) 与 [b204db9](https://github.com/lunasaw/Onvif-Proxy/tree/b204db920407cbc37d19b6e90b53a1bb442e4821) | 本机只读提取并单独编译，服务端 SHA-256 `b57556bd20b95003672738117034d0b74c37da0d80803ec06dfeba741aee48dd`，客户端 `052940c0796b31132bf4f39c00ccdc6782590400d8127367edb4b49c270feb16`。只在独立构建中启用 Identity 和 Group |

按[历史提交表](historical-branch-review.md)固定读取 2841346 的无应答重试、c573163 的两路 URI 区分、9f8d16a 的有限区间与空洞验证、b15d7ee 的显式隔离链路约束。分别落实到绑定启动、主辅地址断言、单片查询和组播准入。历史媒体、组播、规模记录不计入本次结果。现有 OnvifEngine、PairedOnvifEngine 和批量基准继续走原入口。

## 从配置到证据

1. 同一个 VirtualDevice.Boot 将物理设备的设备号、型号、通道表、DeviceMedia 交给 OnvifBinding。启动前校验目标别名和 SDK 限制。默认回环，普通发现仅向 SDK 当前绑定的单播端口发送本机自检。首次 250 ms 内没有应答时再试一次。错误身份不重试。组播配置不主动对外探测。配置凭据后使用同一凭据读取受保护身份。
2. 设备就绪须同时持有监听且校验 SOAP 身份，单播还需匹配实际 XAddr 及 EPR。默认序列号来自 SDK 的随机 EPR 尾段，设备配置的 serial 保留在领域层。可选配对构建使用 namespace 与 deviceId 派生 UUID、显式注入 serial。状态以 wireSerial 和 stableIdentity 区分。配对共享组按 namespace 与 HTTP 端口分组，最后一台关闭后回收。单进程新增入口最多同时占用 32 个名额。
3. 同一设备选择一个已配置通道，动态向 DeviceMedia 取得实际回环主辅地址。已授权的外部发布者也可以显式提供两个同主机地址。发布入口只读绑定，不以地址成功推断可拉流。主辅均由 SDK 的 Media1 生成，无法让一台 SDK NVR 公告多对 Profile。CLI、Web 读取同一服务快照，关闭和重启不复用旧 SDK 会话。
4. 选定 clip 按通道检索封存记录，将该片的实际起止毫秒与只读回放路由交给 SDK。不存在即启动失败。固定外部归档和 SDK 受管录制作独立模式。后者只能合成录制一次，需要专属空目录、凭据和映射至该目录成片的外部发布者。文件锁防止多个实例抢用，已有成片禁止覆盖。任务读回 Idle 后须能检索到新片。不能将其和 DeviceMedia 手动或计划录像合计。
5. SDK 仅发送操作名、结果及状态码摘要。启动自检期间的流量排除在业务计数之外。requests、successes、failures、operations、lastSoapAt、lastStatus 和 lastProbeAt 代表设备端结果，无法确认对方收到响应。SDK 不暴露订阅 ID、自动过期、超时或监听连接计数，绑定运行中 subscriptions 和 timeouts 为 null。SDK 事件源标记 sdk-fixture。未将合成 motion 序列当作领域层告警。

## 自测与追溯

用已打包的默认 JAR 执行 [ds-onvif-http.py](../../scripts/ds-onvif-http.py)。脚本在本轮专属目录启动候选，只通过管理 HTTP 和 [ds-soap.py](../../scripts/ds-soap.py) 执行请求。目录内生成临时凭据，报告不写地址、令牌、凭据或原始报文。操作结束后读回删除结果和资源数，以 runId 关闭实例并移除本轮目录。失败时也尝试关闭本轮子进程。若使用配对版，按[配对说明](../onvif-paired-pr4.md)在独立输出目录构建，将指定 JAR 传给第二条命令。仅运行脚本不会构建或切换制品。

```sh
python3 scripts/ds-onvif-http.py --report target/onvif-http.json
python3 scripts/ds-onvif-http.py --jar "$PAIRED_JAR" --paired --report target/onvif-paired-http.json
```

| 本地脚本步骤 | 能力组与关联场景 | 核对范围 |
| --- | --- | --- |
| boot、peers、recovery | T-ONVIF-DISCOVERY、T-ONVIF-DEVICE，DS-003、007、022、026、027 | 先拒绝未知目标，D7 与 D8 启动互不串台，本机自检不计入外部请求。D7 释放后旧路径不可用，D8 保持可用。默认重绑改变身份，配对重绑定保持原身份 |
| controls、selected_channel | T-ONVIF-MEDIA、T-ONVIF-PTZ、T-ONVIF-EVENT，DS-004、009、013、014、016 | 先按目录发现，再读 Media 与 All。主辅 token、地址、PTZ 运动与越界不变、预置点更新删除、独立 PullPoint、过期唤醒及续退。NVR 配置明确选 C2，未声明多对 Profile |
| index、unindexed、missing、recording | T-ONVIF-REPLAY，DS-011、012、023、024 | 受保护请求 401 与授权成功、固定片范围、空洞、无索引目录、缺片回滚、受管录制、检索、过期及旧令牌。回放只验证 URI 和接口层信息 |
| gaps | 上游差异诊断 | 独立记录下节所列不符合项，不计入已验证功能 |

2026-12-19 子模块开发自验使用同工作树源码分别 javac --release 17 并打包，默认和配对类路径隔离。默认临时候选 JAR SHA-256 为 `80a079b9706b23a54ebcff62fbff83a8358d810dcf8c1b0cabf01d6009cea8c4`，配对为 `b31320a6544b513a1686c3d91b6d123e8f67b78c6b93f1ca65f906c8949fd478`。两者各执行 10 个过程步骤，其中含一次差异诊断，各有 81 次管理请求（含 12 个预期错误），32 个 SOAP 组共 536 次请求（含 116 个预期 Fault），另有 19 次诊断请求。脚本失败、跳过和未执行均为 0。录制状态轮询使请求数可能变化。脱敏本机过程报告在 `target/onvif-build/candidate/report.json` 和 `target/onvif-build/paired-candidate/report.json`，属于可再生构建输出。这两份均为模块 HTTP 自验，最终主候选与 Apifox 结果由主报告单列。

## 可复现的 SDK 缺口

最短的 HTTP 复现使用无认证、无回放、无其他读者的专属测试相机。取当前状态的 onvif.soap，运行下列命令。脚本校验 SOAP 1.2、服务目录、HTTP 状态和响应 QName。移动只作用于本轮合成相机，结束后恢复原位置，删除本次预置点并退订。仅作已知差异复现。

```sh
python3 scripts/ds-soap.py "$SOAP" --sdk-gaps
javap -classpath 'target/lib/*' io.github.lunasaw.onvif.server.OnvifServer 'io.github.lunasaw.onvif.server.OnvifServer$Config'
```

| 缺口与最小输入 | 期望与实际结果 | 上游最小兼容建议 |
| --- | --- | --- |
| ONVIF-DISCOVERY-003 至 006、008 至 010 | 相同配置停启默认 EPR 改变。对照 0.1.2 源码，非空 Scopes 静默，Resolve 无分派，未主动发送 Hello 和 Bye。bind 同时生成 XAddr，认证仅 WS-Security。组播和 HTTP Digest 未做线测 | 保留旧构造，合入可选 Identity、Group、发现元数据与认证策略。补异地址发布校验。新增 WS-Discovery 能力后用隔离独立客户端另验 |
| ONVIF-DEVICE-006 至 008 | 在设备服务发送 GetNetworkInterfaces 得 HTTP 400 Fault，期望为虚拟网卡列表。SetNetworkInterfaces 与 SystemReboot 不在服务端操作表，未发送写请求 | 新增 DeviceManagementProvider，仅接设备虚拟参数与当前代重启请求。旧服务无 provider 时继续拒绝 |
| ONVIF-MEDIA-004 至 011 | Media1 GetVideoEncoderConfigurations 与携 main 的 GetSnapshotUri 得 HTTP 400 Fault，预期为可读配置与授权地址。GetServices 不含 Media2、Imaging。配置 API 只收两个静态 URI | 按通道提供 Profile、Encoder、Snapshot 和 Imaging 端口。Media2 保持独立命名空间。设备已有的 JPEG 与 H.265 输出待 SDK 绑定 |
| ONVIF-PTZ-011、012 | 变倍 0.1 后发送仅水平速度 0.1，预期变倍轴保持，实际变倍 IDLE。此时 SetPreset 应拒绝，实际给出令牌。SDK 独立拥有姿态，无命令参数回调 | 缺轴保留速度，运动中禁止写入，新增可选外置姿态与预置点接口。避免异步复制两套位置 |
| ONVIF-EVENT-006 至 009 | 订阅后 MessageLimit=17 应允许返回较少消息，实收 400 Fault。同步固定 Initialized=false。操作者无法注入设备真实告警 | 新增 EventSource 和订阅生命周期观测器，逐订阅控制队列与分批。保留 SDK 原演示模式 |
| ONVIF-REPLAY-005、011、012 | 同一通道两个片段时选定 red，只会公告一条 lab-replay。Search 与回放对象不可动态注入。受管录制一次完成后再设 Active 得 400 Fault | 允许可选的多记录索引、任务状态和回放 URI provider，保留单片兼容。以同一封存版本核对国标及 SOAP，再按专项核对实际媒体 |
