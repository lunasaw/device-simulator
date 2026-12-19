# 语音广播、双流程对讲与平台直连

**新增配置入口**　GbDialogs 与 DeviceMedia 只协商授权 UDP 的 PCMA/8000、PT 8。广播先验证 SourceID 等于部署允许的音频源编号，再预留本地端口，待业务应答得到确认后才反向邀请。Talk 的单向和双向分别应答 recvonly、sendrecv。开启 pairAudio 时按通道将两条音频 Play 配对，第二条应在 10 秒内到达。独立对讲和视频尚未跨会话对时。[实现与未验范围](../../roadmap/gb-progress.md)

## 基线与设计依据

T-GB-TALK。当前 [LabLiveNegotiation](../../../src/main/java/io/github/lunasaw/devicesimulator/gb/media/LabLiveNegotiation.java) 仅处理 video 与 Play。目标增加音频方向、编解码器、租约和独立验证。只使用合成测试音。标准路径与 Voglander 的 Talk 方言各自准入，禁止自动互换。

## 9.12 广播与对讲

1. POST /api/v1/device-cmd/broadcast 由上级触发 ServerCommandSender.deviceBroadcast，MESSAGE 中 Notify/Broadcast 带 SN、SourceID、TargetID。设备验证授权目标及通道集合后回 200，再按 A.2.6.11 发包含 Broadcast、SN、DeviceID、Result 的业务 Response，收到对端确认。重复通知共享原结果，拒绝或超时不再发起呼叫。
2. 若具备接收能力，**设备作为音频接收方发起 INVITE**，由 SIP 上级协调发送方。按 9.12.1 协商 Play、audio、接收方向和音频 PT，成功后设备 ACK，接收并解码。SDK BroadcastNotifyMessageHandler 可提供通知，反向邀请与实际收音仍需实现，平台能否在该入口接通反向会话须独立验证。
3. 9.12.2 双向语音由上述广播和中心发起的实时点播两条独立流程构成。分别保存对话、端口、包计数和截止。要求双向时任一失败释放另一方，标双向失败。只有显式单向场景才接受单腿。

## Voglander 直连互操作提案

```mermaid
sequenceDiagram
    participant V as 业务客户端
    participant P as GbTalkService
    participant D as C1音频端
    V->>P: POST live/talk
    P->>D: INVITE Talk PCMA
    D-->>P: 200 audio和方向
    P->>D: ACK
    V->>P: 发送合成PCM
    P->>D: RTP PCMA
    opt 双向租约
        D->>P: 独立SSRC的测试音
        V->>P: GET 音频
        P-->>V: PCM
    end
    V->>P: DELETE 租约
    P->>D: BYE
    D-->>P: 200
```

平台先查 GET /api/v1/live/talk/capability，按允许通道、发布 IP 和 SDK 能力准入。POST /api/v1/live/talk 返回租约，状态通过 GET /api/v1/live/talk/{id} 查询，音频用同路径 /audio 的 POST 和 GET。平台发送 s=Talk，m=audio、RTP/AVP 8、PCMA/8000，sendonly 时设备答 recvonly，双工 sendrecv 时设备答 sendrecv。GbTalkRtp 对设备地址和 PT 有严格校验。通话属于调用者，租约过期或 DELETE 释放，不能重用上一通话的状态。媒体直接与平台音频收发器交互，不默认经过 ZLM。

按 [RFC 3551](https://datatracker.ietf.org/doc/html/rfc3551) PCMA 为 8 位 A 律。平台每 20 ms 取单声道 8 kHz、16 位小端 PCM 320 字节，产生 160 样本、160 字节 PCMA，正常时间戳步长 160。每向独立 SSRC 和序号，按协商对端过滤，有限抖动缓冲按序播放，迟包丢弃计数，缺包按测试配置补静音。视频和音频取相同采集时间原点，复合 PS 用 PTS，独立流用 RTCP SR 关联墙钟。两端分别发送 440 Hz 和 880 Hz 测试音，检测方向、频率及静音区间，视频合成闪光配合音频脉冲测偏移和漂移，报告约定阈值与实测值。无 ACK、音源失效、BYE、掉线、超时和重复停止均取消收发、清队列并回收双向资源。
