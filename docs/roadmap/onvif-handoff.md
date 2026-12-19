# Onvif-Proxy 开发提示词

[Onvif-Proxy #8](https://github.com/lunasaw/Onvif-Proxy/pull/8) 已合入 master。当前使用 0.1.4 的[默认 Maven 构建](extended-build.md)，下文保留原开发提示词。

> 在 ../Onvif-Proxy 核对父级工作区和仓库规范、工作树状态、dev 基线及开放 PR。使用单独的工作树。基线为 43520abedf5d00b52124468ab7dce5f80100a729，候选分支为 codex/device-simulator-capabilities。先比对该分支与 dev。候选已存在时直接复核和补缺，保留 PR #4 的设备身份与共享监听 API 兼容性，避免重复移植。不得覆盖他人工作、修改模拟器或 Sip-Proxy、切换默认发布版、合并、发布、部署或改 CI。在已有开发授权内更新本分支与指向 dev 的草稿 PR。
>
> 交付 Java 17 的设备端 SDK 与必要的客户端能力。老构造器、默认单摄像机、静态录像和既有 WS-Security 调用仍可用。核心控制状态归调用方的一个设备代际所有，协议层不再另存一份真实云台、录像和告警数据。使用 OnvifServer.Extensions 的 PtzPort、EventSource、RecordingProvider、MediaProvider 和 DeviceManagement。请核对 ONVIF 官方 Device Management、Media、Media2、Imaging、PTZ、Events、Recording、Search 和 Replay 服务定义，以及现有客户端和设备端报文，说明每项实际支持的子集。
>
> 先在内存 Mock 中复现旧 SDK 的缺口。旧设备重绑会改变身份，Scope 过滤不返回设备，不支持 Resolve、Hello 或 Bye。旧设备服务缺少虚拟网卡和重启操作，旧 Media1 仅 main/sub，缺独立的编码查询与配置、Media2、快照和成像。旧云台省略轴会意外停转，运动中可以写入预置位。旧事件仅合成运动，拉取 17 条被直接拒绝。旧录像只暴露一个静态时段。禁止为复现启动真实监听、发现扫描、设备、解码、压测或外部平台。
>
> 完成发现 003 至 006、008 至 010 和设备 006 至 009。显式传入稳定 UUID 和序列号，支持共享 HTTP 路径及独立 UDP 生命周期。按同一 EPR 关联发现、定向 Resolve 和受控通告。配置范围按路径或精确值匹配，范围变化递增 MetadataVersion。独立发布 HTTP origin 由部署配置提供，回环与私网不能跨界。只有显式配置且在隔离组播模式时发 Hello 和 Bye。客户端仅对明确目标使用 Digest SHA-256 qop=auth，服务端按设备分隔短时挑战并拒绝重复计数，保留原 WS-Security 模式。虚拟 eth0 只允许单个私网静态 IPv4，合法修改原子生效并返回 RebootNeeded=false。拒绝非法字段且旧值不变。SystemReboot 先完成应答再调用设备回调，退役实例不能继续写入。
>
> 完成媒体 004 至 011。每个视频源两路独立 token，主选通道兼容 main/sub。Media1 仅 H.264，Media2 按 Type、Token 和 Protocol 选流，支持 H.265。编码选项与读回一致，先支持码率上限 64 至 2048 kbps，其他参数仅接受与当前配置相同的值，忙碌冲突由设备端拒绝。快照发放 30 秒单次授权，跨设备、过期、跨代和重复访问均无图像。Imaging 以 VideoSourceToken 读写亮度、对比度和饱和度 0 至 100，拒绝未知源、越界及空写。
>
> 完成 PTZ 011、012 和事件 006 至 009。云台按轴保留省略值、显式零停止、独立超时，运动中拒绝写入预置位。事件源注入 UTC、来源、关联 ID 和当前属性。支持按主题、来源订阅、同步快照、分批拉取、独立有界队列、溢出通知、取消和过期唤醒。EventClient 新增保留 Source、Key、Data 和 UTC 的解码入口，兼容旧调用。
>
> 完成回放 005、009、011、012 对应 SDK 部分。接入每设备动态只读目录，按源及录像过滤，冻结查询快照，分页不重不漏，游标隔离、过期和结束均释放。时间窗口按半开交集，不向标准请求私加字段。验证 RecordingToken、TrackToken 及单播 RTSP 参数。录制作业只允许鉴权后写入，以提供者实际读回为准。错误不返回伪造 URI 或半成品。RTSP 窗口、帧标记、游标与真实编码由模拟器管理。
>
> 在上游项目根使用 JDK 17 执行 mvn -DskipTests package，并连续两次运行 scripts/mock-contracts.sh。仅以 Mock 契约判定验收。CameraContract 用内存 HttpExchange、两轮各 32 个身份的模拟冷启动及多次轮询，检查身份、发现、认证、虚拟网卡、重启隔离、媒体和成像。SharedControlsContract 覆盖移动、同步、背压和订阅租约。RecordingProviderCheck 覆盖多片分页、失效、空洞、任务及异常。不得删减负例或只看编译结果。报告每轮实际执行、失败与跳过数、候选 SHA、变动路径、配置开关、支持边界、已有 PR 的重叠及后续风险。不得把 Mock 结果表述为真实设备或平台测试。
