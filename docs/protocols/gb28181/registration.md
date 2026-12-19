# 注册、心跳与离线

**新增配置入口**　GbBinding 按设备维护注册与退出。UDP 可区分注册端口和命令端口。TCP 连接复用同一双向端口，以 Content-Length 切帧且不做 UDP 重传。新配置默认租期 3600 秒、心跳 10 秒、连续失败阈值 3。注册状态、最近一次成功心跳与未确认退场分列。明确终拒后需要修正配置或显式注册。[实现与未验范围](../../roadmap/gb-progress.md)

## 基线与设计依据

对应 T-GB-REG。[SingleGbSession](../../../src/main/java/io/github/lunasaw/devicesimulator/gb/SingleGbSession.java) 的手动首次注册失败可能保持 unconfirmed。自动启动、已在线续期或处于重连时才进入自动恢复。上级采用 Voglander 时，由 Gb28181ProtocolHandler 接收登记事件和 Notify.Keepalive，心跳经 patchLivenessWithCoalesce 合并写入。查对端实际收包和缓存新鲜度，不能要求每秒都有数据库更新。

```mermaid
sequenceDiagram
    participant D as D7
    participant P as SIP上级
    participant V as 设备状态
    D->>P: REGISTER AOR Contact Expires
    P-->>D: 401 Digest
    D->>P: REGISTER 同Call-ID 新CSeq及branch 认证头
    alt 正租期
        P-->>D: 200 Contact及租期
        P->>V: 已注册
        D->>P: MESSAGE Notify Keepalive
        P-->>D: 200
        P->>V: 刷新最近心跳
    else 认证失败
        P-->>D: 403
        D->>D: 终止重试并释放旧会话
    end
```

## 新旧档位和状态

| 环节 | 当前源码 | 拟改造与证据 |
| --- | --- | --- |
| 注册、挑战 | GbEngine.registrationRequest 用 SipRequestBuilderFactory，To 设设备 AOR，Contact 写 expires。401 或 407 后按挑战类型再发一次，凭据拒绝停止 | 保留按设备取密钥，记录挑战轮次和结果码，响应只匹配注册端口。对端确认唯一有效 Contact，错口令、过期应答不得上线 |
| 租期 | 请求 240 秒。匹配 Contact 有 expires 时优先，否则看 Expires，均缺则沿用请求。按设备散列在约 45% 至 78% 续期 | 9.1.1 约定缺省 86400 秒、注册有效期不短于 3600 秒、失败重试一般不短于 60 秒。标准档独立配置，缺乏有效确认标未知。续期与心跳各计时、释放各自事务名额 |
| 保活 | 手动设备每次应答后约 10 秒再发 Keepalive，失败触发断连。短重试 1 至 30 秒 | 9.6 目标默认 60 秒、连续超时 3 次，可与上级同步配置。Notify 带 SN、DeviceID、Status。分别输出注册未过期、上级最后心跳、新鲜在线，超时阈值达成清媒体与订阅 |
| 注销、重启 | 取消维护任务，注册同一地址且 expires 为 0，有挑战仍需维持 0。未收到确认标未确认 | 先关准入并标记退场，取消在途任务，等 BYE 或到时回收。再发注销。独立读取平台离线、对端绑定消失。意外断电按租期或保活超时等待，旧代回调不可改新代状态 |

## 传输与故障

按 [RFC 3261 第 10 节](https://www.rfc-editor.org/rfc/rfc3261.html#section-10) 核对绑定及更新。区分同一事务重发、同一绑定高 CSeq 刷新、身份冲突。上级策略未明确时模拟器拒绝模板内同一上级重号。注册 3xx 只报待确认，9.1.2.3 的重定向能力需运维预先给出允许上级，拒绝由 Contact 任意改路由。独立注册口和命令口同 IP，命令来源不能写注册状态。

现有设备引擎仅 UDP。NativeRuns 的 TCP 对端任务可提供信令证据，不能直接替换业务设备。拟为每个需要持久连接的绑定保存 TCP 会话、读帧器、写队列、最近活动和断连代际，同通道承接保活、命令与响应。按 Content-Length 处理粘包和半包。断连停止旧写队列，退避后新注册，受控配额限制同时重拨数。用同端口两身份、短租丢应答、续期早于到期、手动注销压住自动重连、TCP 半包及断连重建验证。聚合证据按[通用关联规则](README.md)逐绑定核对。
