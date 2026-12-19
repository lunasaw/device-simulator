# Events 与 PullPoint 生命周期

新入口已在 HTTP 上验证两份订阅的独立初始消息、Filter 的支持与拒绝、空拉、续期、退订及等待中自然过期。SDK 操作摘要没有订阅地址及过期回调，运行中 subscriptions 保持未观测。管理端另有真实设备告警，尚不能注入 SDK 的 PullPoint。独立复现大 MessageLimit 及初始演示消息见[本轮记录](../../roadmap/onvif-progress.md)。

## 基线及目标设计

服务于 `T-ONVIF-EVENT`。目标是让 D7/C1 的事件在两套协议中可追溯至同一次状态变化。当前 ONVIF 的事件由 SDK 自己生成。Voglander 的 `OnvifEventPanel.vue` 通过平台 API 拉取后展示通知，未据此证明已进入平台其他告警业务。

## 当前交接

平台路径相对 `/api/v1/onvif/devices/{id}/events`。平台用 owner 和 camera 隔离会话，模拟设备用自己的订阅 URI 隔离读取队列。两者均有状态，任一端本地结束均不能单独确认对端已回收。规范依据见 [Events WSDL](https://www.onvif.org/ver10/events/wsdl/event.wsdl) 和 [Core 第 9 章](https://www.onvif.org/specs/core/ONVIF-Core-Specification.pdf)。

| 平台调用 | 服务地址与协议字段 | 标志及依据 |
| --- | --- | --- |
| POST `/subscribe` | `OnvifEventService` 经 GetServices 找到默认 `/onvif/events_service`。CreatePullPointSubscription 可携 Filter、InitialTerminationTime、SubscriptionPolicy。平台请求 2 分钟，SDK 服务端支持有限的 motion 主题，拒绝自定义订阅策略 | 返回 SubscriptionReference.Address、CurrentTime、TerminationTime。客户端 0.1.2 不支持含 ReferenceParameters 的订阅。平台查无服务标 UNSUPPORTED，同用户同设备重复活动订阅拒绝 |
| POST `/pull` | EventClient 对返回的订阅地址发送 PullMessages，平台 Timeout=PT2S，MessageLimit=15，客户端 HTTP 预算 5 秒。前端自动模式用 5 秒计时 | 核对响应中的时间和 NotificationMessage 列表。首次默认有两条 `RuleEngine/CellMotionDetector/Motion`，Data.IsMotion 依次 true、false，源为固定 video-main。之后空拉可以正常超时返回空列表 |
| POST `/renew` | WS-Notification Renew(TerminationTime) 发往订阅地址。服务端核对仍有效后更新到期时间 | 记录设备当前时间和新截止时间，比较正的剩余租期。客户端不依据本机墙钟直接认定远端已过期 |
| POST `/unsubscribe` | WS-Notification Unsubscribe，成功时 SDK 移除队列并唤醒等待者 | 再拉旧地址应得到无效订阅结果，SDK 用 404，平台标 CLOSED。GET 基路径返回平台留存快照，仍可能含历史通知 |
| 独立调用 | GetEventProperties 取可过滤主题，SetSynchronizationPoint 发至订阅端点 | 0.1.2 同步时清队并放一条 Initialized=false。目标改为当前属性快照，禁止将同步当一次新恢复 |

平台保留最近 30 条，最多 64 个会话。SDK 每台上限 24 个订阅，4 个并发拉取槽、最长等待 30 秒、最大生命周期 300 秒、单次上限 16 条。上限属实现配置。Core 对超出可处理量的 MessageLimit 要求允许返回更少消息。SDK 的 1 至 16 校验对更大请求直接报错，须作为上游差异用例。不要据此推算所有订阅可同时长轮询。

## 目标事件源和失效路径

拟将设备状态变化输出为内部事件，键为 `设备/通道/事件类型/状态代际/序号`。以 UTC 表示发生时间，单调时钟判租约。为每个订阅保存独立过滤器与有限队列，按源序号投递，重复状态不重新生成告警，恢复沿用同一故障关联键。模拟移动、遮挡、断流、存储异常时先确认 GetEventProperties 宣告主题及数据类型，未定义映射的保留内部事件。设备完全断网时预期是拉取失败，不能声称发出了离线通知。

- SDK 当前客户端 Notification 只保留 Topic、utc 和 Data，源字段与 PropertyOperation 未传给平台。拟增加独立的富事件读取接口，保留旧方法。跨协议关联依赖设备端事件流水和客户端线级证据，不能依赖平台界面推断来源。
- 同一订阅串行拉取。平台视图按新到排在最前，核对先后应按 sequence 升序。响应丢失时队列可能已消费，标记连续性未知，重新同步属性并核对事件历史，禁止推断恰好一次。队列满记丢弃数和首个缺口，下一批先报告不完整，避免静默吞掉恢复。释放时唤醒等待拉取，撤销订阅资源和定时器。
- 拟在实际剩余租期一半时续期。临时失败且未到期可限一次重试。创建结果丢失时保留待过期记录，不并发重建。过期、重启或地址改变时拒绝旧代访问，重建并核对初始快照。传输未确认和订阅已结束分列。
- 测试时分别订阅 D7、D8，消费并记录 SDK 各自初始消息，随后只触发 D7。按同一通知内容、UTC 和来源核对独立拉取和平台回读，D8 不得出现 D7 的新变化。再覆盖续期、自然过期、退订、订阅被销毁时仍在拉取和工作池繁忙。`771a18f` 仅实测过默认两条消息、空拉、续期及主动退订，动态注入和上述故障仍需实现与验证。
