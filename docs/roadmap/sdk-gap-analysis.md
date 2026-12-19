# SDK 复用与责任判定

扩展候选与锁定版本分开维护。最新 [逐项复核](../acceptance/remaining-33.md)、[构建与配置](extended-build.md)、[Onvif-Proxy 开发提示词](onvif-handoff.md)和 [Sip-Proxy 开发提示词](sip-handoff.md)已更新。下文保留此前记录。

四阶段执行记录见[工作账本](device-progress.md)，协议适配与上游最小复现分别见[国标](gb-progress.md)、[ONVIF](onvif-progress.md)和[媒体](media-progress.md)。下文为原计划和准入条件。

核对[实际版本](../architecture/02-current-state.md)。优先保留当前 SDK，协议可表达但设备没有行为时由模拟器补状态。缺少目标字段、回调或会话身份时先最小复现，设计兼容重载，独立验证后再适配。此处仅为建议，不改变其他仓库。

| 判定 | 国标案例 | ONVIF 案例 | 先验什么 |
| --- | --- | --- | --- |
| 已接入 | GbEngine 复用请求构造、摘要认证、SDP 解析 | OnvifServer 承载发现和 SOAP，SDK 云台与事件可用 | 对照锁定制品与可达入口 |
| 可直接适配 | DeviceInfo 等模型及查询监听器 | 现有 Config 的用户与认证、固定归档 | 先验证实际 XML、SOAP 和配置构造，避免只凭类名 |
| 缺字段或回调 | 多身份、列表分批确认、对话内 INFO、订阅 | 外置姿态、动态事件、稳定身份和多录像 | 独立对端重现，新增可选接口后老调用者结果不变 |
| 待新增协议支持 | 目标版本的特定控制、音频回调 | Media2、Imaging、Snapshot 服务 | 以规范字段、错误响应和客户端互操作共同准入 |
| 模拟器拥有 | 目录、通道、状态、时间、素材、故障与租约 | 同一物理状态、Profile 映射、可读媒体源和会话释放 | 两协议交叉读写及跨设备隔离 |
| 外部依赖 | ZLM 收流、平台索引与引用 | 可复用的 RTSP 服务进程、平台代理与云录 | 消费端实测和归属清理，不能由模拟器代签 |

- [Sip-Proxy 调用点、七项候选扩展和测试](gb-sdk.md)
- [Onvif-Proxy 版本、配对、六类扩展和测试](onvif-sdk.md)
- [既有实验能复用什么](historical-branch-review.md)

上游交接最小集为 SDK 版本、固定合成输入、期望与实际线级字段、受影响旧 API、可选新 API、正反测试和兼容回退。未获授权不提交上游变更。
