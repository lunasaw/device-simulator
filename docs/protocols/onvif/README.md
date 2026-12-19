# ONVIF 设备端接入设计

## 当前候选的操作入口

新控制入口以 `device.<id>.onvifTarget` 选取配置。已有 OnvifEngine、配对控制台仍按各自入口运行。[接入与 HTTP 自测](../../roadmap/onvif-progress.md)列出启动判据、实际请求、配对版差异和 SDK 最小复现。下方旧基线与规划保留用于对照。

```properties
devices=D7,D8
device.D7.onvifTarget=camera
device.D8.kind=NVR
device.D8.channels=C1,C2
device.D8.onvifTarget=yard
device.D8.archive.C2.red=1796083200000,red,60000,time
onvif.camera.channel=C1
onvif.yard.channel=C2
onvif.yard.clip=red
```

在新实例配置中加入上面的内容，显式启动设备或另设 `autoStart=D7,D8`。取得状态中的 `onvif.soap` 后，客户端通过 GetServices 获取实际 XAddr。示例两台设备共四个 Media1 Profile。D8 只公开 C2 的一对 Profile。控制目标通过配置文件确定，页面不接收任意 URL、认证头或文件路径。

| onvif.&lt;目标别名&gt;. 后的字段 | 用途 |
| --- | --- |
| bind、httpPort、discoveryPort | 默认 127.0.0.1，端口 0 由系统分配。显式私网绑定需要本机接口、凭据和同主机主辅发布地址 |
| user、passwordFile | 成对配置。文件仅含本次测试使用的一行非空口令，建议使用专属目录和绝对路径。未配置时只可回环匿名 |
| multicast | 缺省 false。启用条件见[发现与认证](discovery-and-auth.md) |
| channel | 指定已有通道。仅一条通道可省略。多通道不可自动回退 |
| main、sub | 不填则使用 DeviceMedia 内置回环 RTSP。显式指定时为两条不同的同主机 RTSP 地址，含端口及路径，禁止凭据、片段、查询串 |
| clip | 按通道查已封存的片段 ID，使用媒体模块的回放路径和 UTC 范围 |
| replay、from、to | 外部回放地址和可选的一对 UTC 起止时刻，不能与 clip 混用 |
| recordingDirectory | 受管录制专属目录，需 replay 和凭据，不能给固定区间 |
| namespace、shared | 只在 PR4 配对构建中可选。namespace 启用固定身份，shared=true 时使用同命名空间与端口的共享 HTTP 组 |

## 基线及目标设计

以本仓 `771a18f` 默认构建为基线。目标是让普通 ONVIF 客户端发现并读取 D7，核对 C1 的主辅流、云台、事件与历史画面，再独立释放资源。各专题中的 Voglander 页面与接口只作消费者示例。已有能力按单项协议核验，扩展均为提案。每组编号与 [能力源](../../capabilities/capabilities.yaml) 同步，测试编号为 `TC-` 加能力编号。上游版本和独立验收要求见 [SDK 分析](../../roadmap/onvif-sdk.md)。

| 设备交接 | 消费者和关键确认 | 专项 |
| --- | --- | --- |
| 发现和认证 | UDP 响应关联请求，鉴权后的 SOAP 身份与 D7 一致 | [DISCOVERY](discovery-and-auth.md) |
| 设备与时间 | 独立客户端读取服务、序列号和时间，另看最近外部访问 | [DEVICE](device-service.md) |
| 发布和预览 | 按 Profile Token 取地址，客户端直连 RTSP 解码 | [MEDIA](media-service.md) |
| 控制 | 移动后从另一客户端读回，停止后不漂移 | [PTZ](ptz.md) |
| 订阅 | 按订阅地址拉取，验证开始、恢复、过期和回收 | [EVENT](events.md) |
| 录像 | UTC 窗口选片，回放端按内容验时，停止后回收 | [REPLAY](recording-and-replay.md) |

## Profile 适用范围

- **S** 聚焦基础视频传输和配置。按设备具备的功能核对 PTZ、音频输入、组播等条件项。保留 Media1 给现有客户端。官方已公布过渡安排，新增功能需对照 T 的适用要求。[Profile S](https://www.onvif.org/profiles/profile-s/)
- **T** 面向进阶视频，包括 H.264/H.265、图像设置、运动和遮挡事件。还涉及设备端的 OSD 和元数据流，双向音频依条件核对。规划按服务能力开放 Media2，不能据单次编码或移动成功声称符合 T。[Profile T](https://www.onvif.org/profiles/profile-t/)
- **G** 针对设备录像的配置、检索与控制。分开验证目录可查、录像可生成、回放有实际时间语义。Voglander 云录像由平台管理，不能替代设备录像验证。[Profile G](https://www.onvif.org/profiles/profile-g/)

上述是选型依据。本项目没有据此宣称任何 Profile 认证。`main`、`sub` 是本例选流 token，不表示认证 Profile。协议核对使用 [ONVIF 官方规范及 WSDL 目录](https://www.onvif.org/profiles/specifications/)，Core 和 Streaming 取 26.06 版，Media1 取 24.12 版。路径中的 ver10、ver20 指服务 XML 命名空间代际。实现时冻结所用 WSDL、XSD 及摘要，不能从 SDK 包号推断兼容性。

## 可选的 Voglander 联调示例

```mermaid
sequenceDiagram
    actor U as 操作员
    participant V as Voglander
    participant Z as ZLM
    participant D as D7 的 ONVIF 端点
    participant M as 同地址 RTSP 出口
    U->>V: 登记允许的设备地址或选择发现结果
    V->>D: GetDeviceInformation 与 GetServices
    D-->>V: SerialNumber 和各服务 XAddr
    alt 身份或服务地址不匹配
        V-->>U: 标记不可用并拒绝继续
    else 已通过核验
        V->>D: GetProfiles 后用 main 请求 GetStreamUri
        D-->>V: 对应 C1 主流的地址
        V->>Z: addStreamProxy
        Z->>M: RTSP 建连和取流
        M-->>Z: 含 C1 标记的媒体
        Z-->>U: 播放端解码
        U->>V: 关闭对应 stream
        V->>Z: delStreamProxy
        Z->>M: 释放本次读者
    end
```

图中代理和页面操作归平台。独立验收由测试客户端直接完成 SOAP 调用和 RTSP 拉取。默认引擎只能由嵌入调用者查 `endpoint(id)` 获取临时地址，Web 主程序按配置开启，普通控制台没有逐台导出 ONVIF 服务地址的验收接口。拟通过 CLI 和页面的同一份状态快照提供 EPR、可达 XAddr 和探测时间。平台保存自己的设备记录，模拟器不写平台表，不替平台判定在线。

## 统一协议与验收规则

- SOAP 1.2 走 HTTP POST，按服务 XAddr 而非猜测路径发送。Body 只有目标操作，按命名空间和局部名分派。解析响应时同时检查 HTTP、SOAP Fault、操作响应 QName 和必填业务字段。服务发现按 Namespace 配对 XAddr。命名空间 URI 不用作网络目的地。[Core 第 5 至 9 章](https://www.onvif.org/specs/core/ONVIF-Core-Specification.pdf)
- 提案以运行 R17、设备 D7、通道 C1、协议启动代际和请求跟踪号记录轨迹。协议没有的内部 ID 留在管理端映射表。身份持久，连接、订阅、检索、播放有独立期限。重启只恢复已提交配置和有效录像索引，先隔离旧代回调，重新取服务地址，禁止拿旧令牌复用新会话。
- 默认只读查询建议 2 秒预算，临时传输错误允许在剩余预算内重查一次。授权失败、字段错误、不可识别服务立即返回。写入超时先回读，未知则标记待核实。续期、PullMessages、搜索翻页及媒体读取采用各节的会话时限。响应只留操作、状态、耗时、脱敏设备标识与字段摘要，不保存原始鉴权头和可复用令牌。
- 验收分四栏记录本仓静态接线、独立客户端实发、平台消费、接收端解码。`OnvifEngineTest` 走真实回环网络。`771a18f` 曾额外将上游 v0.1.2 的 `scripts/ControlCheck.java` 指向默认引擎启动的相机，使用无认证配置，核对 PTZ、预置位、PullPoint 的部分正常及异常分支。此补充检查未纳入默认测试，无平台、图像联动或负载结论。
