# 实时点播、协商和回收

**新增配置入口**　GbOffer 与 GbDialogs 对同一授权通道允许独立媒体租约。每个会话只接受一个 PS 视频段，可选两种 TCP 角色或 UDP。UDP 和 TCP 视频可在授权区间内使用独立 a=rtcp 端口，TCP 反馈连接沿用媒体连接角色。显式 streamnumber 为 0 或 1，SDK 档还识别 streamprofile 和 streamMode。预留截止 4 秒，回答后等 ACK 3 秒。旧单机入口沿用下文 LabLive 限制。[实现与未验范围](../../roadmap/gb-progress.md)

## 基线与设计依据

T-GB-LIVE 保留单路兼容入口，新增多会话前先验证每路能闭环。[LabLiveDispatcher](../../../src/main/java/io/github/lunasaw/devicesimulator/gb/media/LabLiveDispatcher.java) 当前只有一个活动名额，包含预留，保留最多 32 个历史项。平台 ChannelLiveInviteCommand 从父设备缓存取地址，将 To 和目标改为通道，初始 To 无 tag。Session.InviteOk 由平台用 Call-ID 关联真实设备，不能拿回显的通道 ID 代替父设备 ID。

```mermaid
sequenceDiagram
    participant P as Voglander
    participant Z as ZLM
    participant D as D7
    participant R as 独立解码器
    P->>Z: 分配接收端口
    P->>D: INVITE C1 Play
    alt 目标越界或无兼容格式
        D-->>P: 488
        P->>Z: 释放接收端口
    else 获得点播名额
        D-->>P: 100 Trying
        D->>D: 预留源和发送端口
        D-->>P: 200 SDP
        P->>D: ACK 对话双方tag
        D->>Z: PS over RTP
        Z->>R: 分发媒体
        R->>R: 校验画面和时钟
        P->>D: BYE
        D-->>P: 200
        P->>Z: 对账流和监听
    end
```

## 协商顺序

1. [LabLiveNegotiation](../../../src/main/java/io/github/lunasaw/devicesimulator/gb/media/LabLiveNegotiation.java) 先验平台身份和 Via 端口，再解析 application/sdp。现有固定档要求环回、单 video、Play、t=0 0、RTP/AVP、recvonly、PT 96 PS/90000。兼容档允许限定端口范围、明确 PS 映射的多格式、指定通道 u 行、九位兼容 SSRC 和 streamprofile:0。缺 PS、冲突映射或不可信目的地均不能开流。
2. 拟按 9.2、附录 G/L 和 [RFC 3264](https://www.rfc-editor.org/rfc/rfc3264.html) 校验 Subject 中源和接收者、o、c、m、方向、PT 与实际策略的交集，recvonly 回 sendonly。y 为十位十进制，实时首位 0，历史首位 1，中间五位取监控域编码第 4 到 8 位，末四位同域不冲突。保存线值和 RTP 整数，对九位兼容值不能私改 RTP 数字。预留键含上级绑定、代际、对话、接收地址及 SSRC，冲突拒绝。
3. 2022 选择 a=streamnumber:0 或 1，目录公布 StreamNumberList。SDK InviteEntity 另有 streamprofile、streamMode 方言，按绑定显式允许。Voglander 当前 ChannelLiveInviteCommand 使用 getContent()，没有在该调用传入子码流参数。没有真实子源时拒绝显式请求。PS 和 ES 分开协商，PS 内 H.264/H.265 查节目映射和解码证据，仅有 H265/90000 候选不代表 PS 内编码已切换。
4. UDP 每会话独立 SSRC、序列、90 kHz 时基和 PS 时钟，同帧分包时间戳一致。目标按 [RFC 3550](https://www.rfc-editor.org/rfc/rfc3550.html) 汇总 RTCP SR/RR，报告丢包、抖动与墙钟映射。端口需单独在策略中获准，未协商复用时不能擅自共用 RTP 端口。回环预览不计接收成功。

## TCP 和会话异常

拟按附录 D 和 [RFC 4145](https://www.rfc-editor.org/rfc/rfc4145.html) 区分连接方向与视频方向。默认设备作客户端，上级给 setup:passive，设备答 active 并连接批准的媒体节点。上级为 active 时设备先租监听口再应答 passive，校验来端。使用 TCP/RTP/AVP 和 connection:new，按 [RFC 4571](https://www.rfc-editor.org/rfc/rfc4571.html) 用网络序 16 位长度切帧，处理零长、半包、多包和有界缓冲。初连失败建议重试 3 次，间隔 1、2、4 秒，独立于 SIP 握手预算。BYE、掉线、撤销立即结束。已开流连接断开时停止读源并告知上级重新协商，避免重连复活旧代。

当前满额回 503，协商失败 488，预留失败 480。等待 ACK 时从 500 ms 倍增重传上限 4 秒，实验室握手各阶段截止 3 秒，活动后每秒复查在线。标准档应使用 SDK 对话计时。拟将单锁缩到对话级，预留和释放在锁外执行，回调携带代际。重复 INVITE 重发同一结果，旧 ACK 不开新流。预留中 CANCEL 匹配时自身回 200 并给原 INVITE 487，最终成功后 CANCEL 不影响已建对话。BYE 按对话和 CSeq 终止一次并缓存应答。未知对话按 RFC 3261 处理。断源、注销、租期失效均释放端口、编码引用、计时和名额。

验收由对端分别记录 ACK 前静默、接收首包、解码首帧、跨循环时间、主辅两路同时活跃、停一路另一条仍前进、回收后立即重邀。UDP 无接收者时发送成功不代表可播放，主动注入 ZLM 停收并从平台流状态和解码进度判失败。
