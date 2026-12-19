# 设备录像、检索与定时回放

新入口通过三种互斥配置启用 SDK 录像服务。选 clip 读取 DeviceMedia 同一索引的一个已封存片段。选 replay 则使用获准的外部流，只有同时给 from 和 to 才声明固定区间 Search。选 recordingDirectory 时还要给凭据、replay 和独占目录，由 SDK 受管录制并校验成片。如需媒体播放须另行把地址映射至成片。原目录已有 onvif-device-archive.mp4 时启动失败，换用新目录后才可再次受管录制。仅支持一条记录令牌。受管任务与领域层的写录、计划分开。本轮已在 SOAP 层核对服务声明、元数据、检索、任务状态和获得回放地址，未对 RTSP 做验证。见[本轮记录](../../roadmap/onvif-progress.md)。

## 基线及目标设计

服务于 `T-ONVIF-REPLAY`。核心验收是让操作员在 D7 选中 C1 的指定 UTC 时段，并通过解码证据确认首尾画面、空洞、快慢速与停止。当前默认与配对引擎均未把 replayRtsp、archiveStart、archiveEnd 或 recordingDirectory 交给 SDK，常规构建不会公告录像服务。Voglander `device-recording-panel.vue` 的设备录像和 `cloud-recording-panel.vue` 的平台录像独立，后者由平台及媒体节点承担。

## 现有设备侧接口与平台操作

下表 HTTP 路径相对 `/api/v1/onvif/devices/{id}/recordings`。`OnvifDeviceRecording` 按设备档案获取服务，不接收浏览器提交的设备回放地址。SDK 0.1.2 单机实现的可选能力如下。

| 平台路径 | SOAP 服务、字段和响应 | 依赖与失败判定 |
| --- | --- | --- |
| POST `/capabilities` | GetServices 对照 Recording、Search、Replay 三个 Namespace。独立客户端另查 GetRecordings、GetRecordingConfiguration、GetRecordingInformation | 仅配 replayRtsp 时声明 Recording、Replay。加固定起止时间或受管录制时再开 Search。缺失所需服务平台返回 422 |
| POST `/jobs`、`/jobs/state`，PUT `/jobs/mode` | Recording 侧 GetRecordingJobs → 按 JobToken 校验存在 → SetRecordingJobMode(Active 或 Idle) → GetRecordingJobState。另有 GetRecordingJobConfiguration | 需独立目录、认证和 replayRtsp，不能同时给固定区间。SDK 只支持一次完成的合成录制，JobToken 为 lab-record-job。任务状态可能为 Idle、Active、Error，启动应答后需轮询至有数据 |
| POST `/search` | 平台校验 from、to 递增且窗口不超过 31 天。SDK 发 FindRecordings(Scope, KeepAliveTime=PT10S)，取得 SearchToken，GetRecordingSearchResults 分页，最后 EndSearch | 0.1.2 每页请求 1 至 64 条，WaitTime=PT1S，最多 16 页。SearchState 为 Completed 才完成。无匹配返回空结果。客户端以记录边界交集过滤，FindRecordings 本身没有 from/to 字段 |
| POST `/playback` | 入参含 from、to、recordingToken。平台重查 token 是否命中，调用 GetReplayUri，传 StreamSetup 与 RecordingToken，取得 Uri。ZLM 经 `OnvifMedia.start` 拉流 | 窗口不含所选记录时平台返回 404。令牌合法也不能推断文件可读。调用点未把 UTC 窗口作为 RTSP Range 传给 ZLM |
| DELETE `/playback/{stream}` | `OnvifDeviceRecording.stopPlayback` 按 camera、stream、owner 释放代理。设备端另核对 RTSP TEARDOWN 或超时回收 | 检索与播放独立。EndSearch 释放查询上下文，不代表停止播放。平台停止 API 返回后仍需验证代理、读者和文件引用归零 |

协议字段见 [Recording WSDL](https://www.onvif.org/ver10/recording.wsdl)、[Search WSDL](https://www.onvif.org/ver10/search.wsdl)、[Replay WSDL](https://www.onvif.org/ver10/replay.wsdl)。回放地址及错误语义见 [Replay Control 第 5.1 节](https://www.onvif.org/specs/srv/replay/ONVIF-ReplayControl-Service-Spec.pdf)。

## 录像源、索引与会话提案

- 先以固定归档验证元数据。默认 SDK 仅支持单个 lab-replay 令牌和一段时间，不能用多台相机拼成单台多段验证。受管录制内置 FFmpeg 生成 320×180、12 fps、最长 60 秒的 H.264 合成片段，封存时 FFprobe 检查时长并原子移动。仍需外部组件开放 RTSP 文件读取。上游新增可插拔索引和任务端口后才能对接同一 GB 录像库。
- 媒体模块持有按设备、通道、轨道与 UTC 索引的已封存片段、关键帧表和引用计数。适配层将稳定 RecordingToken 映射到记录对象及 TrackToken 列表，JobToken 只标识任务。不同设备和通道独立。预制片只读。启用实际录制时先写暂存文件和校验摘要，再提交可见索引。磁盘满标 Error，不发布半文件。回放持有快照直到读者释放，循环清理不得删掉被引用的文件。
- 对当前客户端，首版建议每个连续覆盖区间暴露独立 RecordingToken，按片段边界和内容版本稳定，便于用 `earliest < to 且 from < latest` 精确过滤空洞。长时录像若改为稀疏单记录，须扩展真实分段查询及平台消费，单凭最早和最晚时间会把空洞误报命中。跨段播放需按时间顺序显式编排，不跨越未授权时段。命中未知时间记录时单列不确定，避免退到直播。
- SearchToken 绑定设备和启动代际、条件、快照及游标。SDK 当前最多 32 个会话，KeepAliveTime 大于 0 且不超过 5 分钟，读结果会消耗待返回项。客户端每跳 HTTP 预算 10 秒。检索结果丢失时新建搜索、按快照及 token 核对去重，在 finally 结束搜索。已有会话无法确认结束时保留清理追踪至过期。JobMode 应答丢失先读任务和归档状态，禁止直接再启动。

## 回放的实际交接与验证

```mermaid
sequenceDiagram
    participant V as 平台或独立调用者
    participant S as Search 与 Replay
    participant R as 具备回放能力的 RTSP 客户端
    participant M as 设备 RTSP 出口
    V->>S: FindRecordings 和 GetRecordingSearchResults
    S-->>V: 记录令牌及覆盖区间
    V->>S: EndSearch
    alt 区间无匹配
        V-->>V: 空结果且不创建播放器
    else 存在交集
        V->>S: GetReplayUri
        S-->>V: 录像 URI
        V->>R: 已授权区间和 URI
        R->>M: DESCRIBE 与 SETUP
        R->>M: PLAY 携 UTC Range
        M-->>R: RTP 帧及时间信息
        R->>M: TEARDOWN
    end
```

后半段是拟补齐的定时回放路径。对接具备能力的 RTSP 出口和客户端，核验 SETUP、PLAY 的 `Require: onvif-replay`，主案例使用 `Range: clock=20261201T000100Z-20261201T000300Z`。按 CSeq、Session 和设备代际关联。已有播放时请求即时定位使用 `Immediate: yes` 并清空旧媒体队列。服务端控速时分别验证正向常速、2 倍和半速。`Rate-Control: no` 时由客户端控制速率，Scale 若出现只能为 1 或 -1，不套用前述倍速条件。反向能力未声明时拒绝反向。媒体证据分开记录原始 UTC 和传输时基。[Streaming 规范第 6 章](https://www.onvif.org/specs/stream/ONVIF-Streaming-Spec.pdf)

1. 先在单台 D7 生成 UTC 2026-12-01 00:00:00 至 00:04:00 的已封存素材，帧内可读 C1、UTC 和帧号。查询 [00:01:00, 00:03:00) 后独立验证 RTSP PLAY 实际头、服务端确认区间和画面。允许解码前置关键帧，展示首帧须落在起点到起点后一帧周期，末帧早于终点且相差不超过一个帧周期。重复定位后旧帧不得再展示。取稳定段 10 秒墙钟比较原始时间增量，拟容差两帧加已记录的调度误差。
2. 第二套素材在 00:02:00 至 00:02:15 留空。精确查空洞应无命中且无 RTSP 请求，跨洞返回两段。结束等于下一段起点时不重复。删除选中片段后重放应失败，不准补直播。停止时核对检索会话归零、代理消失、读者与文件引用释放。
3. 实验分支 `9f8d16a` 的红蓝两台固定归档各解码 18 帧，只证整文件选择及内容。0.1.3 的 `DeviceReplaySession` 仅为独立客户端验证候选。Voglander 当前代理调用未传入区间，若不能证明时段生效只报普通代理播放。平台端需另案接入支持时间范围的客户端或媒体节点，本轮不改外仓。
