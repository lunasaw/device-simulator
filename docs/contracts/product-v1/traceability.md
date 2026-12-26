# 需求、操作与验收证据

按指定 PRD 的编号追溯。表中是待验条件，不能由静态校验推断业务通过。操作名可在[三端入口](operations.md)定位。EXT 是补充边界，不计入产品的 87 项。

## 功能决策

| 编号 | 决策 | 验收场景 |
|---|---|---|
| F01 | 双协议设备 | AC-03、AC-09、AC-27、AC-28、AC-31、AC-36、AC-39 |
| F02 | 设备模板 | AC-03、AC-27、AC-58、AC-69、AC-87 |
| F03 | NVR 混合通道 | AC-04、AC-28、AC-32、AC-67、AC-68、AC-71、AC-73、AC-75、AC-76 |
| F04 | 通道关联 | AC-04、AC-28、AC-32、AC-38、AC-67、AC-68、AC-76 |
| F05 | 多个上级 | AC-05、AC-25、AC-30、AC-35、AC-36、AC-39、AC-40、AC-59 |
| F06 | 分上级配置 | AC-05、AC-13、AC-37、AC-61 |
| F07 | 独立启停 | AC-05、AC-12、AC-26、AC-27、AC-29、AC-30、AC-34、AC-59、AC-60、AC-62 |
| F08 | 运行中变更 | AC-06、AC-22、AC-30、AC-33、AC-34、AC-81、AC-83、AC-87 |
| F09 | 单一默认素材 | AC-07、AC-44、AC-47、AC-53、AC-67、AC-68、AC-71、AC-72、AC-75、AC-79 |
| F10 | 模拟录像 | AC-08、AC-68 |
| F11 | 云台状态可视化 | AC-09、AC-31、AC-45、AC-76 |
| F12 | 事件与报警 | AC-10、AC-32、AC-33、AC-43、AC-76 |
| F13 | 位置与轨迹 | AC-10、AC-31、AC-69、AC-87 |
| F14 | 音频 | AC-11 |
| F15 | 故障模拟 | AC-12、AC-46、AC-55、AC-69、AC-76、AC-87 |
| F16 | 国标测试端 | AC-01、AC-13、AC-35、AC-36、AC-40、AC-44、AC-45、AC-48、AC-56、AC-77 |
| F17 | ONVIF 客户端 | AC-01、AC-14、AC-35、AC-36、AC-40、AC-44、AC-45、AC-48、AC-56 |
| F18 | 多标签实验室 | AC-15、AC-16、AC-26、AC-37、AC-38、AC-39、AC-40、AC-41、AC-42、AC-43、AC-46、AC-49、AC-51、AC-54、AC-72、AC-77、AC-78、AC-85 |
| F19 | 交互时间线 | AC-07、AC-15、AC-17、AC-36、AC-39、AC-42、AC-43、AC-44、AC-47、AC-48、AC-49、AC-50、AC-51、AC-52、AC-53、AC-72、AC-77、AC-78、AC-79、AC-84 |
| F20 | 自动化测试分工 | AC-17、AC-20、AC-50、AC-51、AC-52、AC-53、AC-54、AC-55、AC-57、AC-77、AC-78、AC-79 |
| F21 | 批量设备 | AC-18、AC-19、AC-58、AC-63、AC-68、AC-80、AC-84 |
| F22 | 专用压力测试 | AC-19、AC-56、AC-57、AC-58、AC-59、AC-60、AC-61、AC-62、AC-63、AC-68、AC-80、AC-84、AC-85 |
| F23 | 报告管理 | AC-20、AC-50、AC-54、AC-57、AC-58、AC-60、AC-62、AC-80 |
| F24 | 多场景并行 | AC-02、AC-21、AC-22、AC-24、AC-29、AC-37、AC-41、AC-59、AC-63、AC-64、AC-65、AC-66、AC-67、AC-69、AC-70、AC-73、AC-74、AC-77、AC-80、AC-86 |
| F25 | 无账号与权限体系 | AC-01、AC-15、AC-42、AC-46 |
| F26 | 运行中心与设置 | AC-06、AC-21、AC-57、AC-70、AC-81、AC-86 |
| F27 | 三种网络模式 | AC-18、AC-21、AC-23、AC-29、AC-65、AC-66、AC-70、AC-81 |
| F28 | 仅标准协议 | AC-14、AC-23、AC-45 |
| F29 | 身份与运行状态 | AC-03、AC-08、AC-22、AC-61、AC-62、AC-63、AC-65、AC-66、AC-86 |
| F30 | 工作台、模拟设备与协议实验室 | AC-01、AC-02、AC-16、AC-24、AC-25、AC-26、AC-27、AC-31、AC-32、AC-33、AC-34、AC-35、AC-37、AC-38、AC-64、AC-69、AC-70、AC-71、AC-72、AC-73、AC-74、AC-75、AC-76、AC-82 |
| F31 | Agent 覆盖全部业务功能 | AC-80、AC-81、AC-82、AC-83、AC-85 |
| F32 | 并发修改保护 | AC-83 |
| F33 | 请求幂等 | AC-84 |
| F34 | 断开后接续 | AC-85 |
| F35 | 删除、重置与覆盖恢复 | AC-86 |
| F36 | 已应用模板保持独立 | AC-87 |

## 页面决策

| 编号 | 页面 | 相关验收场景 |
|---|---|---|
| P01 | 自适应首页 | AC-24、AC-73 |
| P02 | 模板快速创建 | AC-27、AC-28、AC-29、AC-30 |
| P03 | 设备操作台 | AC-31、AC-32、AC-33、AC-34 |
| P04 | 统一列表与连接关系图 | AC-35、AC-36、AC-37 |
| P05 | 快速配对与标签复用 | AC-38、AC-39、AC-40、AC-41、AC-42 |
| P06 | 自由调试与专项调试 | AC-43、AC-44、AC-45、AC-46 |
| P07 | 按操作展开时序 | AC-47、AC-48、AC-49 |
| P08 | 调试记录复用 | AC-50、AC-51、AC-52、AC-53、AC-54、AC-55 |
| P09 | 临时生成与已有设备 | AC-56、AC-57、AC-58、AC-59、AC-60 |
| P10 | 压测身份策略 | AC-61、AC-62、AC-63 |
| P11 | 取消场景导出 | AC-64 |
| P12 | 副本身份策略 | AC-65、AC-66、AC-67 |
| P13 | 一份内置素材 | AC-68 |
| P14 | 就地管理模板 | AC-69、AC-87 |
| P15 | 全局异常提示 | AC-70 |
| P16 | 按需预览 | AC-71、AC-72 |
| P17 | 自动布局与手动偏好 | AC-73、AC-74 |
| P18 | 通道分页与选中 | AC-75、AC-76 |

## 逐项核对

末列是可单独选用的静态样例。在对应动作上设置 `X-Voglander-Scenario`，值取表中完整标识。样例之间可能互斥，不代表已经执行场景。交互、协议实得和跨步骤副作用仍需按[复核说明](audit.md)独立验收。

| 场景 | 功能决策 | 相关动作与读回 | 判据 | Mock 选择值 |
|---|---|---|---|---|
| AC-01 首次使用 | 16、17、25、30 | `demo` `scene` `labView` `registration` `query` `queryResult` `play` `session` `stopSession` `operation` | 两种体验分别拿到本地两端，首帧有接收证据，停止仅释放新会话。 | `ds.v2.demo.ok` `ds.v2.operation.demo` `ds.v2.scene.demo` `ds.v2.labView.demo` `ds.v2.labView.onvif` `ds.v2.queryResult.onvif` `ds.v2.session.ok` `ds.v2.session.released` |
| AC-02 体验隔离 | 24、30 | `copyScene` `resetDemo` `scenes` `sessions` `scene` `operation` | 重置前后对比长期会话和另存副本，二者标识及运行代次不变。 | `ds.v2.scene.demo` `ds.v2.copyScene.plan` `ds.v2.operation.copied` `ds.v2.scene.copy` `ds.v2.resetDemo.plan` `ds.v2.sessions.ok` |
| AC-03 创建与复制 | 01、02、29 | `createDevice` `device` `power` `copyDevice` `query` `queryResult` | 同一物理身份在两协议一致，重启保持，单机副本用新编码、序列号、MAC 和 UUID。 | `ds.v2.createDevice.ok` `ds.v2.device.ok` `ds.v2.queryResult.onvif` `ds.v2.copyDevice.plan` `ds.v2.device.copied` |
| AC-04 NVR 关联 | 03、04 | `configureDevice` `channel` `injectFault` `recoverFault` `power` `device` | 直连和 ONVIF_RTSP 分别断源，后者暴露失败阶段。停止 NVR 后源 IPC 仍在线。 | `ds.v2.device.nvr` `ds.v2.channel.sourceFailed` `ds.v2.device.ok` `ds.v2.power.ok` |
| AC-05 多上级 | 05、06、07 | `configureDevice` `device` `registration` `query` `queryResult` `play` `remotePtz` | 甲目录无 C2，邀请和控制均被拒绝。注销甲后乙继续，甲保持 MANUAL_OFF。 | `ds.v2.device.grants` `ds.v2.queryResult.upperA` `ds.v2.queryResult.upperB` `ds.v2.play.denied` `ds.v2.device.upperAOff` |
| AC-06 配置失败 | 08、26 | `configureDevice` `applyDevice` `operation` `device` | 保存后 active 与 saved 分离，失败返回 ROLLED_BACK，其他上级代次不动。 | `ds.v2.configureDevice.plan` `ds.v2.device.pending` `ds.v2.operation.rollback` `ds.v2.device.rollback` |
| AC-07 预览与出流 | 09、19 | `openPreview` `preview` `previewContent` `play` `session` | 主辅标记可辨。SIGNAL_ONLY 不能用预览媒体填充接收证据。 | `ds.v2.preview.ok` `ds.v2.session.signalOnly` `ds.v2.session.ok` |
| AC-08 模拟历史 | 10、29 | `segments` `localPlayback` `playbackControl` `file` `session` | 跨缺口只返回可用段，越界定位拒绝且游标不变，下载摘要可核对。 | `ds.v2.segments.gap` `ds.v2.session.replay` `ds.v2.playbackControl.gap` |
| AC-09 云台 | 01、11 | `remotePtz` `ptz` `query` `queryResult` `channel` | 国标保存、ONVIF 调用同一预置位，姿态一致，画面不随之移动。 | `ds.v2.remotePtz.ok` `ds.v2.channel.preset` |
| AC-10 事件与位置 | 12、13 | `stageFile` `importTrack` `track` `position` `device` `alarm` `alarms` `subscribe` `notifications` `subscriptionControl` `operation` `subscriptions` | 无地图可导入。退订前后按租约和通知序号核对，旧通知不作新事件。 | `ds.v2.operation.staged` `ds.v2.device.moving` `ds.v2.operation.alarm` `ds.v2.alarms.cleared` `ds.v2.notifications.ok` `ds.v2.subscriptions.cancelled` `ds.v2.notifications.empty` |
| AC-11 语音 | 14 | `play` `session` `openPreview` `previewContent` `stopSession` | 广播单向、对讲双向，电平按方向取证。结束无本轮读者和端口。 | `ds.v2.session.broadcast` `ds.v2.session.talk` `ds.v2.stopSession.ok` |
| AC-12 局部故障 | 07、15 | `injectFault` `faults` `closeLab` `recoverFault` `device` `instance` | 仅暂停上级甲心跳，乙不变。关视图仍能恢复，实例重启无旧故障。 | `ds.v2.faults.ok` `ds.v2.faults.recovered` `ds.v2.instance.restarted` |
| AC-13 上下级配对 | 06、16 | `createPeer` `peer` `peerPower` `lowerRegistration` `registrations` `query` `queryResult` `play` `session` `stopSession` `subscribe` `notifications` `subscriptionControl` `subscriptions` | 上下级完成注册目录和媒体。换外部下级单独核对授权及证据。 | `ds.v2.peer.lower` `ds.v2.registrations.ok` `ds.v2.queryResult.ok` `ds.v2.session.ok` `ds.v2.subscriptions.ok` |
| AC-14 真实设备 | 17、28 | `endpoints` `credentials` `discover` `createPeer` `peer` `query` `queryResult` `capabilities` `operation` | 不可达、鉴权失败、能力缺失分开返回，外部设备无故障入口。 | `ds.v2.credentials.ok` `ds.v2.operation.unreachable` `ds.v2.operation.auth` `ds.v2.operation.unsupported` |
| AC-15 同窗联调 | 18、19、25 | `endpoints` `labView` `labExternalView` `timeline` `recoverFault` `extract` `operation` | 平台登录过期仅影响平台侧，同步粗粒度视图状态不传凭据，恢复本地故障成功。 | `ds.v2.endpoints.platform` `ds.v2.labView.platformExpired` `ds.v2.labExternalView.ok` `ds.v2.operation.externalView` `ds.v2.extract.manual` |
| AC-16 多标签 | 18、30 | `openLab` `closeLab` `timeline` `labs` `labView` | 多视图独立游标和筛选，关闭一处后其他会话继续，迟到事件保持原归属。 | `ds.v2.labs.pairing` `ds.v2.labView.onvif` |
| AC-17 自动化调用 | 19、20 | `play` `operation` `session` `stopSession` | 每个通道使用新操作和会话标识，停止用当轮返回值，无 Apifox 依赖。 | `ds.v2.play.ok` `ds.v2.operation.ok` `ds.v2.session.ok` `ds.v2.stopSession.ok` `ds.v2.session.released` |
| AC-18 批量生成 | 21、27 | `stageFile` `batch` `task` `taskItems` `retryItems` `saveRecipe` `recipes` | 混合导入预览给出冲突行号。执行后仅重试失败项，成功行仍只有一个对象。 | `ds.v2.batch.duplicate` `ds.v2.task.batch` `ds.v2.taskItems.batch` `ds.v2.retryItems.failed` `ds.v2.recipes.saved` |
| AC-19 压力任务 | 21、22 | `batch` `startPressure` `task` `metrics` `stopTask` `taskItems` `report` | 紧急停止受理后新增负载为零，已执行、未执行及待清理可对账。 | `ds.v2.task.stopped` `ds.v2.taskItems.stopped` `ds.v2.stopTask.ok` |
| AC-20 报告复查 | 20、23 | `checkCompatibility` `reports` `report` `markReport` `compareReports` `findings` `reportEvidence` `retest` `exportReport` `file` | 重启仍可查原报告，先看条件差异，再重测新增失败项，原场景已删时拒绝复测。导出无秘密。 | `ds.v2.report.failure` `ds.v2.findings.failure` `ds.v2.reportEvidence.failure` `ds.v2.compareReports.regression` `ds.v2.retest.missingScene` |
| AC-21 多场景并行 | 24、26、27 | `runScene` `workspace` `ports` | 并行时占用可反查所属设备与场景。手动端口不被改写，切换不触发启停。 | `ds.v2.ports.conflict` `ds.v2.workspace.conflict` |
| AC-22 恢复配置 | 08、24、29 | `instance` `editScene` `clock` `factoryReset` `device` | 仅自启动项进入新运行代。校时限单机，重置保留固有身份。 | `ds.v2.instance.restarted` `ds.v2.factoryReset.plan` `ds.v2.device.off` |
| AC-23 标准与网络 | 27、28 | `capabilities` `checkCompatibility` `findings` | 按版本、角色和网络核对支持等级，未验证项无通过结论。 | `ds.v2.capabilities.unverified` `ds.v2.findings.skipped` |
| AC-24 工作台默认视图 | 24、30 | `workspace` `devices` | 0、1、2、8、9 台布局依次为引导、单机、卡片、卡片、列表，原场景继续。 | `ds.v2.workspace.size0` `ds.v2.workspace.ok` `ds.v2.workspace.size2` `ds.v2.workspace.size8` `ds.v2.workspace.size9` `ds.v2.workspace.unavailable` `ds.v2.devices.empty` |
| AC-25 工作台异常 | 05、30 | `workspace` `device` `registration` | 乙失败只重试乙，甲连接不变，手动列表不切换。 | `ds.v2.device.rejected` `ds.v2.device.registered` |
| AC-26 交互反馈 | 07、18、30 | `registration` `operation` | 纯交互需另验按下移出零次提交、键盘一次提交和焦点恢复。受理不可显示已注册。 | `ds.v2.registration.ok` `ds.v2.operation.attempt` |
| AC-27 快速创建 | 01、02、07、30 | `templates` `createDevice` `device` `operation` | 内置 ptz 模板不需外部参数，只新增一台，默认开机。 | `ds.v2.templates.ok` `ds.v2.createDevice.ok` `ds.v2.operation.created` |
| AC-28 按需配置 | 01、03、04 | `createDevice` `device` `channel` | 仅 ONVIF 时无上级、无 REGISTER，混合来源逐路可见。 | `ds.v2.createDevice.ok` `ds.v2.device.nvr` `ds.v2.channel.sourceFailed` |
| AC-29 仅保存 | 07、24、27 | `createDevice` `ports` `device` | 端口冲突指向字段且保留草稿。startNow=false 只保存不发协议请求。 | `ds.v2.createDevice.conflict` `ds.v2.device.off` |
| AC-30 注册失败 | 05、07、08 | `credentials` `device` `configureDevice` `registration` `timeline` `operation` | 单绑定拒绝不回滚创建或开机。按凭据别名修复乙不改变甲会话或设备身份。 | `ds.v2.credentials.ok` `ds.v2.operation.partialStart` `ds.v2.operation.peerRejected` `ds.v2.device.rejected` `ds.v2.device.registered` |
| AC-31 设备操作台 | 01、11、13、30 | `capabilities` `device` `channel` `openLab` | 枪机、球机、移动设备能力不同，实验室与详情读同一状态。 | `ds.v2.capabilities.ok` `ds.v2.channel.preset` |
| AC-32 多通道操作 | 03、04、12、30 | `channel` `alarm` `alarms` `timeline` `device` | 选中 C2 后只在 C2 触发，C1 迟到消息不得覆盖。 | `ds.v2.alarms.channel2` `ds.v2.device.nvr` |
| AC-33 配置返回 | 08、12、30 | `configureDevice` `preview` `device` | 非中断设置保存前后 previewId 不变。取消无写入，返回原焦点。 | `ds.v2.configureDevice.plan` `ds.v2.preview.ok` |
| AC-34 重启提示 | 07、08、30 | `configureDevice` `applyDevice` `preview` `operation` `device` `previewContent` | 预览列中断清单，稍后应用不断流，立即应用恢复后使用新代证据。 | `ds.v2.device.pending` `ds.v2.operation.rollback` `ds.v2.previewContent.expired` |
| AC-35 测试端来源 | 05、16、17、30 | `peers` `createPeer` `configurePeer` `peerPower` `peer` | 四类来源可筛选，本地角色可启停，外部仅改引用。 | `ds.v2.peers.ok` `ds.v2.peer.lower` `ds.v2.peerPower.external` |
| AC-36 多条关系 | 01、05、16、17、19 | `relations` `device` `peer` `registrations` `timeline` | 一个设备节点三条边分别注册成功、被拒与访问成功，记录依边定位。 | `ds.v2.relations.pairing` `ds.v2.device.rejected` |
| AC-37 关系图操作 | 06、18、24、30 | `relations` `openLab` | 平移缩放和选择不改关系、权限或其他场景，不发额外协议命令。 | `ds.v2.relations.pairing` |
| AC-38 唯一组合 | 04、18、30 | `relations` `openLab` `labView` | 唯一组合可直达，通道正确，不自动邀请。 | `ds.v2.labView.ok` `ds.v2.relations.ok` |
| AC-39 多个组合 | 01、05、18、19 | `relations` `timeline` `device` | 多组合保留离线或拒绝项，进入乙不重试、不切换到甲。 | `ds.v2.relations.pairing` `ds.v2.device.rejected` |
| AC-40 本地配对 | 05、16、17、18 | `quickPair` `peer` `labView` | 缺少本地端时显式创建，保留外部连接，不提前宣称鉴权成功。 | `ds.v2.quickPair.ok` `ds.v2.labView.ok` |
| AC-41 标签复用 | 18、24 | `labs` `openLab` `labView` | 同视图同组合复用，改任一端、场景或通道均独立定位。 | `ds.v2.labs.pairing` `ds.v2.labView.onvif` |
| AC-42 外部诊断 | 18、19、25 | `endpoints` `labView` `labExternalView` `evidence` | 外部平台未选记录不可推断业务成功，仅本端证据不足以验收同窗。 | `ds.v2.endpoints.platform` `ds.v2.labView.platformExpired` `ds.v2.labExternalView.localRejected` |
| AC-43 模式切换 | 12、18、19 | `subscribe` `play` `subscriptions` `sessions` | 切换专项和自由模式时原订阅、点播标识保持，信令无新增动作。 | `ds.v2.subscriptions.ok` `ds.v2.sessions.ok` |
| AC-44 双画面核对 | 09、16、17、19 | `openPreview` `preview` `play` `injectFault` `session` `timeline` | 源可用时断流，接收端无旧画面替代，缺证据明确标记。 | `ds.v2.session.unknown` `ds.v2.preview.missing` |
| AC-45 专项与能力 | 11、16、17、28 | `capabilities` `remotePtz` `channel` `query` `registration` | 球机动作须读回，枪机拒绝，ONVIF 不能调用国标注册。 | `ds.v2.remotePtz.unsupported` `ds.v2.registration.onvif` |
| AC-46 外部平台面板 | 15、18、25 | `labView` `faults` | 切专项不触发断网，外部诊断视图不受本端模式切换控制。 | `ds.v2.labView.platformExpired` `ds.v2.faults.ok` |
| AC-47 进度摘要 | 09、19 | `operation` `session` | 发送成功且窗口内实测零包记 TIMEOUT。缺观测记 UNCONFIRMED。 | `ds.v2.operation.timeout` `ds.v2.session.timeout` `ds.v2.operation.unknown` `ds.v2.session.unknown` |
| AC-48 展开时序 | 16、17、19 | `timeline` `evidence` `query` | 方向和协议字段匹配选中操作，失败可找到最后消息和截止。 | `ds.v2.timeline.timeout` `ds.v2.timeline.onvif` `ds.v2.evidence.onvif` |
| AC-49 连续调试 | 18、19 | `timeline` `registrations` | 隐藏心跳仅过滤显示。翻历史时游标保持，回到实时可续读。 | `ds.v2.timeline.ok` `ds.v2.timeline.expired` |
| AC-50 记录复用 | 19、20、23 | `extract` `exportHistory` `file` | 按标识选择与整段提取均不重放。检查范围、顺序和脱敏。 | `ds.v2.extract.recording` `ds.v2.exportHistory.ok` |
| AC-51 主动录制 | 18、19、20 | `startCapture` `captures` `capture` `stopCapture` `extract` | 只记录对应视图的主动操作。心跳不混入，停止录制不重置协议会话。 | `ds.v2.startCapture.ok` `ds.v2.capture.recording` `ds.v2.stopCapture.ok` `ds.v2.captures.complete` `ds.v2.capture.complete` `ds.v2.extract.recording` |
| AC-52 历史提取 | 19、20 | `operations` `timeline` `extract` | 无录制可按时间和会话还原有序动作，读取时无协议发送。 | `ds.v2.extract.recording` `ds.v2.extract.partial` `ds.v2.extract.missing` |
| AC-53 确认预期 | 09、19、20 | `extract` `session` | 失败事实留在 observed，首包预期留在 suggestions，二者不能互相替代。 | `ds.v2.extract.timeout` `ds.v2.extract.ok` |
| AC-54 外部人工步骤 | 18、20、23 | `noteManualStep` `extract` `exportHistory` `file` `operation` | 平台人工步骤标注归属，结果未核实不算成功，无登录凭证。 | `ds.v2.noteManualStep.ok` `ds.v2.operation.manual` `ds.v2.extract.manual` |
| AC-55 失败清理 | 15、20 | `stopSession` `recoverFault` `session` `faults` `operation` | 仅清理本次 sessionId 和 faultId。先前会话持续，释放结果可读。 | `ds.v2.operation.loss` `ds.v2.faults.lost` `ds.v2.session.released` |
| AC-56 点播方向 | 16、17、22 | `startPressure` `metrics` `task` | 本地上级区分请求、成功信令与收包。外部上级只计实际请求。 | `ds.v2.metrics.invite` `ds.v2.metrics.passive` `ds.v2.startPressure.wrongRole` |
| AC-57 独立压测 | 20、22、23、26 | `startPressure` `task` `metrics` `stopTask` `report` `operation` | 无外部编排可独立执行单次任务，资源与协议结果分列。 | `ds.v2.operation.pressure` `ds.v2.task.ok` `ds.v2.metrics.ok` `ds.v2.report.pressure` |
| AC-58 临时生成 | 02、21、22、23 | `startPressure` `taskItems` `devices` `saveRecipe` `reports` `ports` `task` `recipes` `report` | 临时设备仅任务中可查，日常列表为空，结束释放设备和端口，保留参数与报告。 | `ds.v2.taskItems.temporary` `ds.v2.devices.empty` `ds.v2.task.clean` `ds.v2.recipes.saved` `ds.v2.report.pressure` |
| AC-59 复用已有设备 | 05、07、22、24 | `startPressure` `taskItems` `device` `sessions` | 已有在线、关机及手动注销项逐项恢复，不停止其他会话。 | `ds.v2.startPressure.existing` `ds.v2.device.manualOff` `ds.v2.taskItems.restoreFailed` |
| AC-60 清理异常 | 07、22、23 | `task` `taskItems` `retryItems` `report` `findings` | 区分本地释放、对端未确认和已有设备恢复失败。只重试失败恢复项。 | `ds.v2.task.unconfirmed` `ds.v2.task.restoreFailed` `ds.v2.taskItems.restoreFailed` `ds.v2.retryItems.plan` `ds.v2.task.cleanupRetry` `ds.v2.taskItems.cleanupRetry` |
| AC-61 固定身份 | 06、22、29 | `saveRecipe` `recipes` `startPressure` `allocations` | 重启后固定规则逐序号比较五类身份一致，连接、订阅和会话全新。 | `ds.v2.recipes.saved` `ds.v2.allocations.fixed` |
| AC-62 全新身份 | 07、22、23、29 | `startPressure` `allocations` `taskItems` `report` `compareReports` | 同轮重连身份不变，下一轮 FRESH 重新分配，报告记录策略。 | `ds.v2.allocations.fixed` `ds.v2.allocations.fresh` `ds.v2.startPressure.fresh` `ds.v2.report.pressure` `ds.v2.report.fresh` `ds.v2.compareReports.identity` |
| AC-63 冲突预览 | 21、22、24、29 | `startPressure` `allocations` `ports` | 预览检查批内和跨场景冲突，已有设备输入排斥身份策略。预览不注册。 | `ds.v2.startPressure.collision` `ds.v2.ports.conflict` `ds.v2.startPressure.existing` |
| AC-64 场景管理范围 | 24、30 | `copyScene` `exportHistory` `exportReport` `backup` | 另存不下载。不提供场景包，报告、调试记录和系统备份分别处理。 | `ds.v2.copyScene.plan` `ds.v2.exportReport.ok` `ds.v2.exportHistory.ok` |
| AC-65 并行副本 | 24、27、29 | `copyScene` `runScene` `devices` `scene` | 默认副本初始停止且身份和端口已重分配，两场景可并行。 | `ds.v2.copyScene.plan` `ds.v2.scene.copy` `ds.v2.scene.nvrCopy` |
| AC-66 原值复现 | 24、27、29 | `copyScene` `runScene` `ports` | 保留原值可保存，冲突时拒启动。释放后原值启动，无抢占。 | `ds.v2.copyScene.preserve` `ds.v2.runScene.occupied` `ds.v2.ports.ok` |
| AC-67 关联隔离 | 03、04、09、24 | `copyScene` `configureDevice` `channel` `device` | 副本内部重映射 IPC，保持访问方式，改副本不影响源场景。 | `ds.v2.copyScene.plan` `ds.v2.device.nvr` `ds.v2.device.nvrCopy` |
| AC-68 默认素材 | 03、04、09、10、21、22 | `createDevice` `batch` `startPressure` `play` `segments` `session` | 内置素材含对象和时帧标记，关联 IPC 断开时不填默认画面。 | `ds.v2.session.ok` `ds.v2.segments.gap` |
| AC-69 模板入口 | 02、13、15、24、30 | `templates` `applyTemplate` `device` `template` | 八个一级入口，就地管理三种模板，跨场景应用互不污染。 | `ds.v2.templates.kinds` `ds.v2.template.updated` |
| AC-70 全局异常提示 | 24、26、27、30 | `workspace` `ports` `runtime` | 工作台只提示相关冲突。全局下钻不切场景、不停占用者，返回保留筛选。 | `ds.v2.ports.conflict` `ds.v2.workspace.conflict` |
| AC-71 预览启动 | 03、09、30 | `workspace` `snapshot` `openPreview` `preview` | 仅单机和详情自动预览可用通道。卡片静态、列表筛选不自动播放。 | `ds.v2.snapshot.ok` `ds.v2.preview.ok` |
| AC-72 点播结果 | 09、18、19、30 | `openLab` `play` `session` `recoverFault` `preview` | 本地预览不触发邀请。接收侧只展示实际会话解码画面。 | `ds.v2.session.timeout` `ds.v2.session.recovered` `ds.v2.preview.receiver` |
| AC-73 设备计数 | 03、24、30 | `workspace` `devices` `device` | 7 IPC 加 16 通道 NVR 共 8 台。筛选、掉线不改变配置数。 | `ds.v2.workspace.size8` `ds.v2.workspace.size9` `ds.v2.device.nvr` |
| AC-74 场景视图偏好 | 24、30 | `workspace` `scenes` | 按场景保留手动视图，恢复 AUTO 后立即按总数重算。 | `ds.v2.workspace.size8` `ds.v2.workspace.size9` `ds.v2.scenes.ok` |
| AC-75 分屏与还原 | 03、09、30 | `channel` `openPreview` `previewLease` `sessions` `device` `preview` | 16 路四分屏 4 页、九分屏 2 页，放大还原保留第 2 页和 C12，协议会话不变。 | `ds.v2.device.nvr` `ds.v2.preview.ok` `ds.v2.previewLease.ok` |
| AC-76 跨页选中 | 03、04、11、12、15、30 | `channel` `alarm` `openPreview` `device` `alarms` | 树选 C12 跳到四分屏第 3 页，切 C11 后报警仅属 C11，C12 离线独立。 | `ds.v2.device.nvr` `ds.v2.alarms.channel11` |
| AC-77 无界面联调 | 16、18、19、20、24 | `instance` `capabilities` `resolve` `play` `session` | 同名返回两项，按归属选 ID，CLI 和网页凭 sessionId 得到同一首包结论。 | `ds.v2.resolve.ambiguous` `ds.v2.capabilities.ok` `ds.v2.session.ok` |
| AC-78 接续调试 | 18、19、20 | `operations` `labs` `captures` `timeline` `extract` | Agent 接续网页会话，提取不发请求，复测引用新的 sessionId。 | `ds.v2.labs.pairing` `ds.v2.captures.complete` `ds.v2.timeline.timeout` `ds.v2.extract.recording` |
| AC-79 超时与清理 | 09、19、20 | `byRequest` `operation` `session` `stopSession` | 回读原受理和阶段。首包超时保持失败，清理不影响已有会话。 | `ds.v2.byRequest.timeout` `ds.v2.session.timeout` `ds.v2.session.released` |
| AC-80 跨入口核对 | 21、22、23、24、31 | `copyScene` `batch` `startPressure` `task` `stopTask` `operation` `taskItems` | CLI 创建、API 查询、Web 停止同一任务，清理账目一致。 | `ds.v2.operation.copied` `ds.v2.operation.batch` `ds.v2.operation.pressure` `ds.v2.task.stopped` `ds.v2.taskItems.stopped` |
| AC-81 配置与诊断 | 08、26、27、31 | `configureSettings` `ports` `applySettings` `settings` | 冲突显示归属，生效或回滚后各端读到同一版本。 | `ds.v2.configureSettings.blocked` `ds.v2.ports.conflict` `ds.v2.settings.pending` `ds.v2.settings.rollback` |
| AC-82 功能覆盖 | 30、31 | `capabilities` `instance` | 逐动作交叉核对入口表、退出码和只读视觉清单。版本不匹配不执行。 | `ds.v2.instance.ok` `ds.v2.capabilities.ok` |
| AC-83 并发修改 | 08、31、32 | `configureDevice` `device` | 同版本写入只允许一个成功，旧版得到 412 和差异。其他对象独立更新。 | `ds.v2.configureDevice.conflict` `ds.v2.device.pending` |
| AC-84 超时重试 | 19、21、22、33 | `createDevice` `play` `startPressure` `byRequest` `operation` `device` `session` `task` | 响应丢失后同键同参同 operationId。改参 409，新轮换键可执行。 | `ds.v2.createDevice.replay` `ds.v2.play.replay` `ds.v2.startPressure.replay` `ds.v2.byRequest.created` `ds.v2.byRequest.pressure` `ds.v2.createDevice.mismatch` `ds.v2.play.mismatch` `ds.v2.startPressure.mismatch` |
| AC-85 断开与接续 | 18、22、31、34 | `openPreview` `previewLease` `startPressure` `task` `stopTask` `previewContent` | 断开释放独占预览，其他视图读取拒绝，任务继续，重连用原 taskId 停止。 | `ds.v2.task.ok` `ds.v2.previewContent.expired` `ds.v2.previewContent.wrongView` `ds.v2.task.stopped` |
| AC-86 影响范围确认 | 24、26、29、35 | `deleteScene` `factoryReset` `restore` | 取消无变化。新增受影响会话后旧计划 409，重检确认后只改清单内对象。 | `ds.v2.deleteScene.unconfirmedPlan` `ds.v2.deleteScene.stale` `ds.v2.factoryReset.unconfirmedPlan` `ds.v2.factoryReset.stale` `ds.v2.restore.unconfirmedPlan` `ds.v2.restore.stale` |
| AC-87 模板变更隔离 | 02、08、13、15、36 | `createTemplate` `editTemplate` `applyTemplate` `deleteTemplate` `device` `templates` `template` | 三类模板均检查快照隔离、主动重用和删除后可用性。 | `ds.v2.templates.kinds` `ds.v2.template.custom` `ds.v2.template.updated` `ds.v2.deleteTemplate.builtIn` |
| EXT-01 补充检查 |  | `createGroup` `editGroup` `groups` `deleteGroup` | 跨场景成员拒绝。删除组后设备、协议身份和会话不变。 | `ds.v2.groups.ok` `ds.v2.deleteGroup.plan` |
| EXT-02 补充检查 |  | `createScene` `stageFile` `importScene` `scene` | 导入引用缺失不建半个场景。合法文件得独立停止场景，禁止外部自动注册。 | `ds.v2.importScene.plan` `ds.v2.scene.ok` |
| EXT-03 补充检查 |  | `protocolPower` `channelPower` `remoteDevice` `deleteDevice` | 停单协议或通道保持其余在线。远控核对新代，仍被 NVR 引用的删除拒绝。 | `ds.v2.protocolPower.ok` `ds.v2.channelPower.ok` `ds.v2.remoteDevice.plan` `ds.v2.deleteDevice.plan` |
| EXT-04 补充检查 |  | `configurePeer` `applyPeer` `deletePeer` | 变更只改变指定连接。已引用的目标拒绝删除，未引用外部目标只删本地配置。 | `ds.v2.configurePeer.plan` `ds.v2.applyPeer.plan` `ds.v2.deletePeer.plan` |
| EXT-05 补充检查 |  | `template` `copyTemplate` `editRecipe` `deleteRecipe` `recipes` | 复制后模板独立。保存的规则变更不影响已运行任务，删规则保留报告。 | `ds.v2.copyTemplate.ok` `ds.v2.recipes.saved` `ds.v2.deleteRecipe.plan` |
| EXT-06 补充检查 |  | `saveReport` `markReport` `reportEvidence` `importReport` `deleteReport` | 报告收藏不随自动清理，重启证据可查，导入产生新标识，删除只限选中快照。 | `ds.v2.markReport.ok` `ds.v2.reportEvidence.ok` `ds.v2.importReport.ok` `ds.v2.deleteReport.plan` |
| EXT-07 补充检查 |  | `exportInventory` `file` | 清单不含凭据和场景包，可按摘要核对格式。 | `ds.v2.exportInventory.ok` `ds.v2.file.ok` |
| EXT-08 补充检查 |  | `runtime` `tasks` `streams` `logs` | 全局按 ID 交叉查询，区分实例级与场景级记录，日志中不含认证头。 | `ds.v2.runtime.ok` `ds.v2.streams.ok` `ds.v2.logs.ok` |
| EXT-09 补充检查 |  | `backups` `backup` `deleteBackup` | 删除已确认的备份不影响当前生效配置与其他备份。 | `ds.v2.backups.ok` `ds.v2.deleteBackup.plan` |
| EXT-10 补充检查 |  | `createPeer` `configurePeer` `applyPeer` `peers` `peer` | OPEN 与鉴权独立。LATER 清除口令只在新版本生效，状态可见且无明文，部署外目标拒绝。 | `ds.v2.peer.pendingCredential` `ds.v2.peers.upper` `ds.v2.createPeer.addressDenied` |
| EXT-11 补充检查 |  | `registrations` `openLab` `labView` `createPeer` `relations` | 动态身份不猜角色，同租约建档，过期不能复用。 | `ds.v2.registrations.unresolved` `ds.v2.registrations.saved` `ds.v2.registrations.expiredLease` `ds.v2.openLab.staleLease` `ds.v2.labView.C3` |
| EXT-12 补充检查 |  | `openLab` `quickPair` `labView` `query` `play` `remotePtz` | 按协议方向建立九种组合，禁止外部代控、未选通道与越权。 | `ds.v2.labView.C1` `ds.v2.labView.C2` `ds.v2.labView.C3` `ds.v2.labView.C4` `ds.v2.labView.C5` `ds.v2.labView.C6` `ds.v2.labView.C7a` `ds.v2.labView.C7b` `ds.v2.labView.C8` `ds.v2.openLab.role` `ds.v2.query.externalControl` `ds.v2.play.noChannel` `ds.v2.remotePtz.noShare` |
| EXT-13 补充检查 |  | `query` `queryResult` | 缺批保留结果，明确空目录可完成，两次查询不拼接。 | `ds.v2.queryResult.missingBatch` `ds.v2.queryResult.confirmedEmpty` |
| EXT-14 补充检查 |  | `sessions` `session` `operation` `byRequest` `timeline` | 外部入站保留事务和操作标识，无标签可回查。外部接收未确认。 | `ds.v2.session.inbound` `ds.v2.operation.inbound` `ds.v2.byRequest.inbound` |
| EXT-15 补充检查 |  | `play` `session` `timeline` `preview` `previewLease` | 按接收端协商 TCP 主被动，接收、解复用和解码分别举证，关闭仅释放当前读者。 | `ds.v2.session.tcpActive` `ds.v2.session.tcpPassive` `ds.v2.play.ambiguousTcp` `ds.v2.timeline.decoder` `ds.v2.preview.releasedReader` |
