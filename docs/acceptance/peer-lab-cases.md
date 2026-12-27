# 模拟端角色与协议实验室验收用例索引（Peer / Lab）

由 [capabilities.yaml](../capabilities/capabilities.yaml) 顶层 `peer_lab` 生成，修改源后请重新生成。本视图与原 204 条设备 Mock 归档、27 组设备矩阵相互独立，不代表协议联调或独立 QA 签收。

离线校验命令（不修改 `capabilities.yaml` 状态，独立 QA 另行签收）：

```sh
python3 -B docs/capabilities/matrix.py
python3 -B docs/capabilities/matrix.py --surefire-dir target/surefire-reports --xml-suffix <offline-suffix>
```

| 汇总项 | 数值 |
| --- | --- |
| 登记能力项 | 31 |
| 去重 JUnit 方法数 | 478 |
| JUnit 总调用次数 | 801 |
| 当前状态分布 | 已实现，待独立 QA 31 |

## Phase 1

<a id="tc-pl-001"></a>

### TC-PL-001 · 配对方向与非法组合拦截

- **模块 / 阶段 / 状态**：`PAIR` · Phase 1 · 已实现，待独立 QA
- **适用路径**：C1、C2、C3、C4、C5、C6、C7a、C7b、C8
- **rc.4 操作**：`openLab`、`quickPair`、`labView`、`closeLab`、`queryResult`、`subscribe`
- **主要实现**：`src/main/java/io/github/lunasaw/devicesimulator/v2/lab/LabPairPolicy.java`
- **正向验收**：九条合法配对按统一 managedSide/controllerSide 方向打开观测视图、同视图复用并独立关闭，不自动启动媒体；openLab 与 quickPair 使用同一协议与角色预检
- **反向拒绝**：设备配下级、反向配对、双外部、混协议、双 DEVICE、未启用协议均返回 422 ROLE_MISMATCH 且无会话/测试端副作用；跨场景对象返回 403 TARGET_DENIED；无绑定上级与无关实验室无法借现有通道执行或读取查询结果
- **适用边界**：仅覆盖进程内服务层配对、绑定与视图隔离，不含 Phase 2A 动态外部注册实体与真实跨机信令
- **关联 JUnit 证据**：`io.github.lunasaw.devicesimulator.v2.lab.PeerLabRegressionTest#invalidPairIsRejectedBeforeOpening` ×5；`io.github.lunasaw.devicesimulator.v2.lab.PeerLabRegressionTest#invalidQuickPairNeverCreatesACounterpart` ×5；`io.github.lunasaw.devicesimulator.v2.lab.PeerLabRegressionTest#bothEntrypointsCheckTheEnabledProtocol` ×2；`io.github.lunasaw.devicesimulator.v2.lab.PeerLabRegressionTest#pairCannotClaimAnEndpointFromAnotherScene` ×2；`io.github.lunasaw.devicesimulator.v2.lab.PeerLabRegressionTest#legalObservationCanBeReusedAndClosedWithoutStartingMedia` ×9；`io.github.lunasaw.devicesimulator.v2.lab.PeerLabRegressionTest#channelExistenceDoesNotGrantAnUnboundGbUpperAccess` ×3；`io.github.lunasaw.devicesimulator.v2.lab.PeerLabRegressionTest#unboundUpperCannotEnumerateOrUseAChannel` ×1；`io.github.lunasaw.devicesimulator.v2.lab.PeerLabRegressionTest#queryResultCannotBeReadFromAnUnrelatedLab` ×1；`io.github.lunasaw.devicesimulator.v2.lab.ProtocolPermissionTest#quickDeviceObservationDoesNotSelectTheFirstChannel` ×1；`io.github.lunasaw.devicesimulator.v2.lab.ProtocolPermissionTest#localObservationDoesNotBypassAnUnregisteredBinding` ×1；`io.github.lunasaw.devicesimulator.v2.lab.ProtocolPermissionTest#rejectedAndClosedViewsCannotCreateMoreSubscriptions` ×1

<a id="tc-pl-002"></a>

### TC-PL-002 · 通道前置条件、外部主控禁代发与撤权隔离

- **模块 / 阶段 / 状态**：`PAIR` · Phase 1 · 已实现，待独立 QA
- **适用路径**：C1、C2、C3、C4、C5、C6、C7a、C7b、C8
- **rc.4 操作**：`remotePtz`、`play`、`query`、`remoteDevice`、`subscribe`、`noteManualStep`、`extract`、`openPreview`、`previewLease`、`playbackControl`、`stopSession`
- **主要实现**：`src/main/java/io/github/lunasaw/devicesimulator/v2/lab/LabService.java`
- **正向验收**：显式选择已获准通道或 Profile 时可执行点播并按被管通道提取步骤；外部主控路径仅允许手工标注且保留外部主体与 UNCONFIRMED；撤权与停机仅释放受影响绑定与对应视图预览租约
- **反向拒绝**：未选通道直接云台或点播在建会话前返回 422 PRECONDITION（外部主控返回 ROLE_MISMATCH），不默认回退 C1；外部主控 C2/C5/C8 发起 query/remotePtz/play/remoteDevice/subscribe 均返回 422 ROLE_MISMATCH 且无出站动作；撤权后旧回放控制与跨视图预览租约均被拒绝
- **适用边界**：仅覆盖隔离替身与内存会话/预览租约控制，真实外部入站 INVITE/ACK 会话归于 Phase 2A
- **关联 JUnit 证据**：`io.github.lunasaw.devicesimulator.v2.lab.PeerLabRegressionTest#ptzCannotDefaultToAChannel` ×9；`io.github.lunasaw.devicesimulator.v2.lab.PeerLabRegressionTest#playCannotDefaultToAChannel` ×9；`io.github.lunasaw.devicesimulator.v2.lab.PeerLabRegressionTest#externalControllerCannotBeImpersonatedEvenWithAnExplicitChannel` ×15；`io.github.lunasaw.devicesimulator.v2.lab.PeerLabRegressionTest#manualPlayNoteKeepsTheExternalControllerAndCannotConfirmPlayback` ×3；`io.github.lunasaw.devicesimulator.v2.lab.PeerLabRegressionTest#liveSessionAndExtractIdentifyTheManagedChannel` ×6；`io.github.lunasaw.devicesimulator.v2.lab.AccessRevocationTest#grantWithdrawalOnlyReleasesTheAffectedBinding` ×1；`io.github.lunasaw.devicesimulator.v2.lab.AccessRevocationTest#reRegistrationCannotResurrectOldReplayControl` ×1；`io.github.lunasaw.devicesimulator.v2.lab.AccessRevocationTest#receiverLeaseBelongsToTheExactViewAndLab` ×1；`io.github.lunasaw.devicesimulator.v2.lab.AccessRevocationTest#releasedSessionCannotOpenANewReceiverLease` ×1；`io.github.lunasaw.devicesimulator.v2.lab.AccessRevocationTest#unrelatedRegistrationRejectedBeforeMutationOrLabRecording` ×1；`io.github.lunasaw.devicesimulator.v2.lab.AccessRevocationTest#stoppingTheUpperRetiresOnlyItsDialogsAndRelations` ×1

<a id="tc-pl-003"></a>

### TC-PL-003 · 关系方向投影、多维过滤与显式配对冲突

- **模块 / 阶段 / 状态**：`PAIR` · Phase 1 · 已实现，待独立 QA
- **适用路径**：C1、C2、C3、C4、C5、C6、C7a、C7b、C8
- **rc.4 操作**：`relations`、`labs`、`sessions`、`subscriptions`、`quickPair`
- **主要实现**：`src/main/java/io/github/lunasaw/devicesimulator/v2/peer/RelationIndex.java`
- **正向验收**：九条合法形态均生成唯一方向关系且不暗填 channelId；relations、labs、sessions、subscriptions 先做参与者/授权/时间窗交集再分页
- **反向拒绝**：无绑定且存在多个候选对端时 quickPair 按契约冲突码要求显式选择，不默认挑第一条；不凭空伪造候选关系或把通道标识混同为参与端
- **适用边界**：基于当前注册快照与内存索引验证，动态临时租约的保存与多上级级联拓扑在 Phase 2A/3 扩展
- **关联 JUnit 证据**：`io.github.lunasaw.devicesimulator.v2.lab.RelationFilterTest#allValidShapesHaveOneDirectionalRelationWithoutImplicitChannel` ×9；`io.github.lunasaw.devicesimulator.v2.lab.RelationFilterTest#grantsAndBothEndsFilterRelationsWithoutInventingCandidates` ×1；`io.github.lunasaw.devicesimulator.v2.lab.RelationFilterTest#labFiltersIntersectBothParticipantsTimeRangeAndRelation` ×1；`io.github.lunasaw.devicesimulator.v2.lab.RelationFilterTest#sessionFiltersDistinguishParticipantsFromChannelsAndRejectFalseActivity` ×1；`io.github.lunasaw.devicesimulator.v2.lab.RelationFilterTest#unboundQuickPairRequiresExplicitChoiceAndUsesTheContractConflictCode` ×1；`io.github.lunasaw.devicesimulator.v2.lab.RelationFilterTest#subscriptionFiltersApplyBeforePaging` ×1

<a id="tc-pl-004"></a>

### TC-PL-004 · 去除协议无应答与无路由伪造成功

- **模块 / 阶段 / 状态**：`HONESTY` · Phase 1 · 已实现，待独立 QA
- **适用路径**：C1、C2、C3、C4、C5、C6、C7a、C7b
- **rc.4 操作**：`query`、`queryResult`、`remotePtz`、`remoteDevice`、`play`、`stopSession`、`timeline`、`extract`
- **主要实现**：`src/main/java/io/github/lunasaw/devicesimulator/v2/adapter/LoopbackPeerProtocolGateway.java`
- **正向验收**：C3/C4/C6 查询时间线与提取均归属真实上级并指向被管对端；重启等线缆命令核对实际回包发送方；网关发送成功后再发布 SIP 发送事件
- **反向拒绝**：缺少业务应答或网关静默时记 FAILED/TIMEOUT 与 complete=false，禁止回读本地设备冒充空目录或修改物理姿态；无路由、缺失上级、邀请/停播发送失败、借用本地地址或非本端租约以及 ACK 期间租约退役均显式失败且不复活对话
- **适用边界**：使用隔离 SIP 替身与内存网关验证，不覆盖真实网络超时与多批 Catalog 汇聚
- **关联 JUnit 证据**：`io.github.lunasaw.devicesimulator.v2.lab.PeerLabRegressionTest#absentBusinessReplyIsNotACompleteEmptyDirectory` ×5；`io.github.lunasaw.devicesimulator.v2.lab.PeerLabRegressionTest#gbQueryIsOwnedByTheUpperAndAddressedToTheManagedPeer` ×3；`io.github.lunasaw.devicesimulator.v2.lab.ProtocolPermissionTest#silentGatewayCannotConfirmQueriesOrMutateTheLocalDevice` ×1；`io.github.lunasaw.devicesimulator.v2.adapter.UpperCommandRoutingTest#noRouteOrUnsupportedOperationCannotProduceSuccess` ×3；`io.github.lunasaw.devicesimulator.v2.adapter.UpperCommandRoutingTest#inviteCannotUseLocalRegistryAddressInsteadOfAnActiveLease` ×1；`io.github.lunasaw.devicesimulator.v2.adapter.UpperCommandRoutingTest#restartUsesTheWireCommandAndChecksTheActualSenderOfTheReply` ×1；`io.github.lunasaw.devicesimulator.v2.adapter.UpperCommandRoutingTest#inviteTimeoutCannotInventAnInboundSipMessage` ×1；`io.github.lunasaw.devicesimulator.v2.adapter.UpperCommandRoutingTest#missingUpperReturnsAnExplicitFailure` ×1；`io.github.lunasaw.devicesimulator.v2.adapter.UpperCommandRoutingTest#localInviteCannotBorrowAnInboundLeaseFromADifferentEndpoint` ×1；`io.github.lunasaw.devicesimulator.v2.adapter.UpperCommandRoutingTest#failedInviteSendDoesNotReportSentOrLeakTheException` ×1；`io.github.lunasaw.devicesimulator.v2.adapter.UpperCommandRoutingTest#failedByeSendDoesNotReportSent` ×1；`io.github.lunasaw.devicesimulator.v2.adapter.UpperCommandRoutingTest#leaseRetiredDuringAckObservationCannotResurrectTheDialog` ×1

<a id="tc-pl-005"></a>

### TC-PL-005 · 去除媒体与回放伪造计数并保留真实观测边界

- **模块 / 阶段 / 状态**：`HONESTY` · Phase 1 · 已实现，待独立 QA
- **适用路径**：C1、C2、C3、C4、C6、C7a、C7b、C8
- **rc.4 操作**：`play`、`session`、`playbackControl`、`stopSession`、`localPlayback`、`exportHistory`
- **主要实现**：`src/main/java/io/github/lunasaw/devicesimulator/v2/adapter/LoopbackMediaSessionGateway.java`
- **正向验收**：C3/C6/C7b 本地接收端即使对端为外部发送端仍按实际观测标为 OBSERVED；区分 SEND、FIRST_PACKET、DEMUX、DECODE 与 SIGNAL_ONLY；本地回放按真实模拟采样导出，未释放完的会话与场景清理可幂等重试
- **反向拒绝**：删除外部不可观测的固定 16 包假计数；无测量样本、无路由、未知 Profile、早退读流、仅收包未解码均不得编造成功或收包超时；不支持的传输/方向/媒体引擎/回放倍速或控制指令拒绝于派发前且不静默降级；已释放会话不可恢复
- **适用边界**：隔离媒体桩与合成采样验证，不含真实 RTP/RTSP 实收与 Phase 2B 可选 ZLM 引擎
- **关联 JUnit 证据**：`io.github.lunasaw.devicesimulator.v2.lab.PeerLabRegressionTest#localReceiverIsObservableEvenWithAnExternalSender` ×3；`io.github.lunasaw.devicesimulator.v2.lab.ProtocolPermissionTest#requestedMediaTransportIsNeverSilentlyReplaced` ×1；`io.github.lunasaw.devicesimulator.v2.adapter.MediaSessionEvidenceTest#defaultAdapterCannotReportAnExchangeWithoutMeasurements` ×2；`io.github.lunasaw.devicesimulator.v2.adapter.MediaSessionEvidenceTest#defaultAdapterSkipsMediaButDoesNotConfirmUnobservedSignalling` ×1；`io.github.lunasaw.devicesimulator.v2.adapter.MediaSessionEvidenceTest#unobservableReceiverIsNotEvidenceOfASend` ×2；`io.github.lunasaw.devicesimulator.v2.adapter.MediaSessionEvidenceTest#missingRouteFailsSignallingWithoutMarkingTheReceiverObserved` ×2；`io.github.lunasaw.devicesimulator.v2.adapter.MediaSessionEvidenceTest#unsupportedCombinationsNeverFallBackToAnotherTransportOrDirection` ×8；`io.github.lunasaw.devicesimulator.v2.adapter.MediaSessionEvidenceTest#stoppingAnUnknownSessionDoesNotConfirmRemoteReleaseOrDeleteForeignState` ×1；`io.github.lunasaw.devicesimulator.v2.adapter.MediaSessionEvidenceTest#unobservedControlCannotSucceed` ×1；`io.github.lunasaw.devicesimulator.v2.adapter.MediaSessionEvidenceTest#failedOrUnsupportedPlaybackControlCannotFallThroughAsSuccess` ×1；`io.github.lunasaw.devicesimulator.v2.adapter.MediaSessionEvidenceTest#nonBuiltinEngineIsNeverSilentlyDowngraded` ×1；`io.github.lunasaw.devicesimulator.v2.adapter.MediaSessionEvidenceTest#explicitSenderOnlySampleDoesNotInventTimestampsOrStageDurations` ×1；`io.github.lunasaw.devicesimulator.v2.adapter.MediaSessionEvidenceTest#completeEmptyWindowTimesOutOnlyOnTheReceiver` ×1；`io.github.lunasaw.devicesimulator.v2.adapter.MediaSessionEvidenceTest#suppliedDecoderMeasurementsAreIndependentOfAnUnobservableSender` ×1；`io.github.lunasaw.devicesimulator.v2.adapter.MediaSessionEvidenceTest#signalOnlyInvitesTheGrantedChannelWithNoMediaLease` ×1；`io.github.lunasaw.devicesimulator.v2.adapter.MediaSessionEvidenceTest#expiredRegistrationCannotBeBypassedViaTheLocalDeviceRegistry` ×1；`io.github.lunasaw.devicesimulator.v2.adapter.MediaSessionEvidenceTest#missingChannelMappingNeverUsesTheDeviceCode` ×1；`io.github.lunasaw.devicesimulator.v2.adapter.MediaSessionEvidenceTest#failedInviteKeepsItsReasonAndNeverEchoesPeerText` ×5；`io.github.lunasaw.devicesimulator.v2.adapter.MediaSessionEvidenceTest#onvifReceivedPacketsAreNotSenderOrDecoderMeasurements` ×1；`io.github.lunasaw.devicesimulator.v2.adapter.MediaSessionEvidenceTest#earlyEndOfRtspReadIsNotAnObservedZeroPacketWindow` ×1；`io.github.lunasaw.devicesimulator.v2.adapter.MediaSessionEvidenceTest#unknownProfileCannotSelectTheFirstStreamInstead` ×1；`io.github.lunasaw.devicesimulator.v2.adapter.MediaSessionEvidenceTest#suppliedRatesUseTheActualSampleDurationOnEachSide` ×1；`io.github.lunasaw.devicesimulator.v2.adapter.MediaSessionEvidenceTest#onlyAnEncodedUnitCanAddADemuxCheckpoint` ×2；`io.github.lunasaw.devicesimulator.v2.adapter.MediaSessionEvidenceTest#interruptedRtspReadIsNotAnActiveSessionOrAConfirmedSend` ×1；`io.github.lunasaw.devicesimulator.v2.adapter.MediaSessionEvidenceTest#failedGbReaderReleasesItsResourcesWithoutClaimingATimeout` ×1；`io.github.lunasaw.devicesimulator.v2.adapter.MediaSessionEvidenceTest#replayControlReportsOnlyImplementedAndAcknowledgedActions` ×4；`io.github.lunasaw.devicesimulator.v2.adapter.MediaSessionEvidenceTest#invitationExceptionNeverLeaksOrLeavesAMediaLease` ×1；`io.github.lunasaw.devicesimulator.v2.adapter.MediaSessionEvidenceTest#closingAReaderMustNotRemoveAReplacementBuffer` ×1；`io.github.lunasaw.devicesimulator.v2.adapter.RtspObservationTest#interleavedReaderChecksNegotiatedTrackAndCountsReceiptOnly` ×2；`io.github.lunasaw.devicesimulator.v2.adapter.RtspObservationTest#udpReaderOnlyCountsTheNegotiatedSourcePort` ×2；`io.github.lunasaw.devicesimulator.v2.adapter.RtspObservationTest#nvrProbeDistinguishesUnobservedDecoderAndEarlyReaderExit` ×2；`io.github.lunasaw.devicesimulator.v2.adapter.RtspObservationTest#defaultDeviceProbeCannotMarkTheNvrOnlineWithoutMeasurements` ×1；`io.github.lunasaw.devicesimulator.v2.adapter.RtspObservationTest#nvrDoesNotReuseEarlierFramesOrReplaceProbeErrorsWithSetupFailure` ×1；`io.github.lunasaw.devicesimulator.v2.lab.SessionIntegrityTest#releaseIsRetryableUntilAllLocalResourcesAreFreed` ×1；`io.github.lunasaw.devicesimulator.v2.lab.SessionIntegrityTest#sceneCleanupCanBeRetriedAndDoesNotFabricateAnEndTime` ×1；`io.github.lunasaw.devicesimulator.v2.lab.SessionIntegrityTest#localStateDoesNotAdvanceWhenPlaybackControlFails` ×1；`io.github.lunasaw.devicesimulator.v2.lab.SessionIntegrityTest#withdrawalPreventsFurtherReplayControlButAllowsRelease` ×1；`io.github.lunasaw.devicesimulator.v2.lab.SessionIntegrityTest#unsupportedReplayCommandsAreRejectedBeforeDispatch` ×2；`io.github.lunasaw.devicesimulator.v2.lab.SessionIntegrityTest#aReleasedSessionCannotBeResumed` ×1；`io.github.lunasaw.devicesimulator.v2.lab.SessionIntegrityTest#controlOperationCarriesTheActualInitiatorAndEngine` ×1；`io.github.lunasaw.devicesimulator.v2.lab.LocalArchiveEvidenceTest#downloadUsesTheActionAndExportsActualSimulatedSamplesWithoutFakeDecodeEvidence` ×1；`io.github.lunasaw.devicesimulator.v2.lab.LocalArchiveEvidenceTest#replayOnlyChangesTheLocalClockAndCannotSeekAcrossAGap` ×1

<a id="tc-pl-006"></a>

### TC-PL-006 · 本地国标通道授权路由与指令严格校验

- **模块 / 阶段 / 状态**：`HONESTY` · Phase 1 · 已实现，待独立 QA
- **适用路径**：C1、C4
- **rc.4 操作**：`query`、`queryResult`、`remotePtz`、`remoteDevice`、`configureDevice`
- **主要实现**：`src/main/java/io/github/lunasaw/devicesimulator/v2/adapter/LoopbackDeviceProtocolGateway.java`
- **正向验收**：设备级查询在无通道时按绑定设备编码寻址；通道级录像/预置位查询、云台控制与重启仅通过当前有效绑定的共享别名触达对应物理通道，数字预置位指令保留动作与槽位
- **反向拒绝**：缺映射、重复编码、重复通道、未授权/已撤权、未注册绑定、变更别名、错误来源上级以及无法单指令编码的 GOTO/CRUISE/非法预置位均在派发前拒绝且不误发 STOP 或改写设备状态
- **适用边界**：仅验证隔离回环网关下的国标通道与指令校验，多上级级联媒体转发在 Phase 3 交付
- **关联 JUnit 证据**：`io.github.lunasaw.devicesimulator.v2.adapter.LocalGbChannelRoutingTest#onlyTheGrantedChannelCanSupplyQueryResults` ×2；`io.github.lunasaw.devicesimulator.v2.adapter.LocalGbChannelRoutingTest#deviceQueriesStillWorkWithoutAChannel` ×3；`io.github.lunasaw.devicesimulator.v2.adapter.LocalGbChannelRoutingTest#noQueryIsSentWithoutAUniqueCurrentChannel` ×5；`io.github.lunasaw.devicesimulator.v2.adapter.LocalGbChannelRoutingTest#deviceRefusesAnUnmappedOrAmbiguousQueryBeforeReadingState` ×7；`io.github.lunasaw.devicesimulator.v2.adapter.LocalGbChannelRoutingTest#invalidControlNeverReachesPhysicalState` ×14；`io.github.lunasaw.devicesimulator.v2.adapter.LocalGbChannelRoutingTest#validPtzUsesTheBindingAliasEvenWhenAnotherUpperUsesItForC1` ×1；`io.github.lunasaw.devicesimulator.v2.adapter.LocalGbChannelRoutingTest#validRebootIsAddressedToTheBoundDevice` ×1；`io.github.lunasaw.devicesimulator.v2.adapter.LocalGbChannelRoutingTest#aChangedAliasCannotRedirectTheAuthorizedQuery` ×1；`io.github.lunasaw.devicesimulator.v2.adapter.LocalGbChannelRoutingTest#queryCannotRelabelAnUnconfirmedChannelItem` ×3；`io.github.lunasaw.devicesimulator.v2.adapter.LocalGbChannelRoutingTest#unregisteredBindingCannotRebootTheDevice` ×1；`io.github.lunasaw.devicesimulator.v2.adapter.LocalGbChannelRoutingTest#rejectedPtzInstructionMustNotBecomeAStop` ×1；`io.github.lunasaw.devicesimulator.v2.adapter.LocalGbChannelRoutingTest#gotoCannotTurnIntoASuccessfulStopOnTheWire` ×1；`io.github.lunasaw.devicesimulator.v2.adapter.LocalGbChannelRoutingTest#codecRejectsCommandsThatCannotBeCarriedByOneInstruction` ×6；`io.github.lunasaw.devicesimulator.v2.adapter.LocalGbChannelRoutingTest#presetCannotBeSilentlyRedirectedToAnotherId` ×6；`io.github.lunasaw.devicesimulator.v2.adapter.LocalGbChannelRoutingTest#numericPresetCommandsKeepTheirActionAndSlot` ×3；`io.github.lunasaw.devicesimulator.v2.adapter.LocalGbChannelRoutingTest#invalidOrUnsupportedInstructionsAreNotStopOrMove` ×5；`io.github.lunasaw.devicesimulator.v2.adapter.LocalGbLabWireTest#saveAndQueryByAliasOnlyTouchTheSecondPhysicalChannel` ×1；`io.github.lunasaw.devicesimulator.v2.lab.LocalGbPtzPermissionTest#duplicateMappingIsRejectedEvenByTheIsolatedGateway` ×2；`io.github.lunasaw.devicesimulator.v2.lab.LocalGbPtzPermissionTest#unrepresentableCommandsAreRejectedBeforeDispatch` ×5

<a id="tc-pl-007"></a>

### TC-PL-007 · 目标能力预检、版本/Profile 约束与无探测隔离

- **模块 / 阶段 / 状态**：`CAP` · Phase 1 · 已实现，待独立 QA
- **适用路径**：C1、C2、C3、C4、C5、C6、C7a、C7b、C8
- **rc.4 操作**：`capabilities`、`openLab`、`quickPair`、`play`、`query`、`peerPower`、`discover`
- **主要实现**：`src/main/java/io/github/lunasaw/devicesimulator/v2/lab/TargetCapabilities.java`
- **正向验收**：无目标时保留 138 项能力目录；带 sceneId/deviceId/peerId/channelId/labId/protocol/role/profile/transport 时实时结合本侧控制权、绑定代次、共享授权与最近观测返回 available 与 reason；查询本身无探测或创建副作用
- **反向拒绝**：外部主控、未选通道、冲突过滤参数、无关控制端、未声明 Profile G/未验证 Profile M、不支持的音频或传输、非本地启停与非客户端发现均返回 available=false 并给出原因；不触发无关 NVR 探测或改写既有实验室
- **适用边界**：仅覆盖 Phase 1 能力目录与执行前一致预检，未实装协议特性按契约显式标为不可用或未验证
- **关联 JUnit 证据**：`io.github.lunasaw.devicesimulator.v2.lab.PeerLabRegressionTest#capabilitiesExplainWhyAnActionIsUnavailableForThisTarget` ×5；`io.github.lunasaw.devicesimulator.v2.lab.PeerLabRegressionTest#capabilitiesRequireAnExplicitChannelAndAllowABoundLocalPair` ×1；`io.github.lunasaw.devicesimulator.v2.lab.PeerLabRegressionTest#capabilitiesCheckTheSelectedDeviceAndPeerWithoutAnOpenLab` ×1；`io.github.lunasaw.devicesimulator.v2.lab.PeerLabRegressionTest#onvifProfileMIsUnverifiedEvenForALocalClient` ×1；`io.github.lunasaw.devicesimulator.v2.lab.TargetCapabilityTest#conflictingSelectionsCannotRedirectAnExistingLab` ×8；`io.github.lunasaw.devicesimulator.v2.lab.TargetCapabilityTest#unsupportedTransportIsUnavailableWithAnExplanation` ×3；`io.github.lunasaw.devicesimulator.v2.lab.TargetCapabilityTest#localDeviceCannotBeControlledFromAnUnrelatedController` ×1；`io.github.lunasaw.devicesimulator.v2.lab.TargetCapabilityTest#closingOneViewDoesNotDisableAnUnrelatedSession` ×1；`io.github.lunasaw.devicesimulator.v2.lab.TargetCapabilityTest#peerPowerIsLocalAndDiscoveryIsOnlyAClientAction` ×1；`io.github.lunasaw.devicesimulator.v2.lab.CapabilityPreflightTest#quickChannelTargetMustKeepGeneration` ×2；`io.github.lunasaw.devicesimulator.v2.lab.CapabilityPreflightTest#currentChannelGenerationRemainsOnTheManagedTarget` ×1；`io.github.lunasaw.devicesimulator.v2.lab.CapabilityPreflightTest#quickCapabilityChecksAmbiguityEvenWithAnExplicitPeerFilter` ×1；`io.github.lunasaw.devicesimulator.v2.lab.CapabilityPreflightTest#bareQuickPairDoesNotRequireAnExplicitController` ×2；`io.github.lunasaw.devicesimulator.v2.lab.CapabilityPreflightTest#unsupportedAudioRejectedBeforeCreatingSession` ×2；`io.github.lunasaw.devicesimulator.v2.lab.CapabilityPreflightTest#declaredSOnlyDeviceCannotClaimProfileG` ×1；`io.github.lunasaw.devicesimulator.v2.lab.CapabilityPreflightTest#requestedProfileMustAlsoBeEnabledOnTheClient` ×1；`io.github.lunasaw.devicesimulator.v2.lab.CapabilityIsolationTest#quickPairCanPrepareAMissingControllerButTheLookupCannot` ×1；`io.github.lunasaw.devicesimulator.v2.lab.CapabilityIsolationTest#unrelatedNvrMustNotBeProbedByCapabilityLookup` ×1；`io.github.lunasaw.devicesimulator.v2.lab.CapabilityIsolationTest#linkingAnIpcDoesNotCountAsAnObservationAndStoppedSourcesStayOffline` ×1；`io.github.lunasaw.devicesimulator.v2.lab.CapabilityIsolationTest#hybridChannelPreflightUsesTheLastObservationWithoutRefreshingIt` ×1

<a id="tc-pl-008"></a>

### TC-PL-008 · 本地 GB_UPPER 配置、监听端口分配与失败回滚

- **模块 / 阶段 / 状态**：`UPPER` · Phase 1 · 已实现，待独立 QA
- **适用路径**：C1、C3、C4、C6
- **rc.4 操作**：`createPeer`、`configurePeer`、`applyPeer`、`deletePeer`、`peerPower`、`peer`、`peers`、`configureSettings`、`applySettings`、`runScene`
- **主要实现**：`src/main/java/io/github/lunasaw/devicesimulator/v2/peer/PeerService.java`
- **正向验收**：列表与详情仅在运行态暴露有效监听；自动端口预留并在繁忙时安全重选，凭据轮换复用原监听；停机优先保留上次端口，系统设置重绑或回滚恢复对应监听；场景启停与删除区分已绑定设备和本地下级引用
- **反向拒绝**：手工固定端口冲突或重启失败保留原有效监听并脱敏错误；停机应用、重启或版本变动使旧配置/删除计划失效；被保存或生效下级引用的上级禁止删除；场景启动冲突或单端失败回滚本次新占资源而不破坏已有运行实例
- **适用边界**：使用隔离资源台账与内存网关验证，未执行真实跨机网卡绑定与长稳重启
- **关联 JUnit 证据**：`io.github.lunasaw.devicesimulator.v2.peer.PeerLifecycleTest#listContainsStatesAndDetailsExposeEffectiveListenerOnlyWhileRunning` ×1；`io.github.lunasaw.devicesimulator.v2.peer.PeerLifecycleTest#autoPortIsReservedBeforeLaunchAndReusedOnCredentialRotation` ×1；`io.github.lunasaw.devicesimulator.v2.peer.PeerLifecycleTest#manualConflictDuringPreviewAndAfterPreviewLeavesTheOriginalListener` ×1；`io.github.lunasaw.devicesimulator.v2.peer.PeerLifecycleTest#launchFailureDuringRebindProtectsRollbackReservationAndSanitizesTheFailure` ×1；`io.github.lunasaw.devicesimulator.v2.peer.PeerLifecycleTest#priorGenerationPlanCannotBeAppliedAfterRestart` ×1；`io.github.lunasaw.devicesimulator.v2.peer.PeerLifecycleTest#savedAndActiveLowerReferencesBothPreventDeletingAnUpper` ×1；`io.github.lunasaw.devicesimulator.v2.peer.PeerLifecycleTest#boundDevicesAndLocalLowersAppearAsDistinctAssociations` ×1；`io.github.lunasaw.devicesimulator.v2.peer.PeerLifecycleTest#stoppedLowerDoesNotRetainRegisteredStateOrMakeProtocolCalls` ×1；`io.github.lunasaw.devicesimulator.v2.peer.PeerListenerRecoveryTest#busyAutomaticSocketIsReassignedOnceAndOnlyTheSuccessfulListenerIsPublished` ×1；`io.github.lunasaw.devicesimulator.v2.peer.PeerListenerRecoveryTest#fixedSocketIsNeverSilentlyMovedAndAnUnrelatedBindFailureIsNotRetried` ×1；`io.github.lunasaw.devicesimulator.v2.peer.PeerListenerRecoveryTest#missingSecretDuringAutoStartLeavesOtherPeersAndControlPlaneUsable` ×1；`io.github.lunasaw.devicesimulator.v2.peer.PeerListenerRecoveryTest#legacyAliasWorksOnlyForExistingLoopbackSemanticsAndNeverForNewPolicies` ×1；`io.github.lunasaw.devicesimulator.v2.peer.PeerListenerRecoveryTest#lowerCannotUseLegacyCredentialsAfterClearingOrCopyingAnExplicitPassword` ×1；`io.github.lunasaw.devicesimulator.v2.peer.PeerListenerRecoveryTest#stoppedListenerPrefersItsLastPortAndSettingsRebindUsesTheNewRange` ×1；`io.github.lunasaw.devicesimulator.v2.peer.PeerListenerRecoveryTest#deploymentOverrideOfBuiltinCannotMasqueradeAsAnAvailableLegacyAlias` ×1；`io.github.lunasaw.devicesimulator.v2.peer.PeerPlanIntegrityTest#applyingWhileStoppedStillInvalidatesConfigurationAndDeletionPlansAtTheSameSavedRevision` ×1；`io.github.lunasaw.devicesimulator.v2.peer.PeerPlanIntegrityTest#failedStartupIsVisibleAndRetryClearsOnlyTheFailedGeneration` ×1；`io.github.lunasaw.devicesimulator.v2.peer.PeerPlanIntegrityTest#aSharedListenerCannotSilentlyBecomeAnUnsharedSocket` ×1；`io.github.lunasaw.devicesimulator.v2.peer.PeerPlanIntegrityTest#changingAnUnrelatedSettingDoesNotRebindOrReauthenticateAnExplicitListener` ×1；`io.github.lunasaw.devicesimulator.v2.peer.PeerActivationRegressionTest#keepingProjectedLegacyDigestOnRenameSurvivesRestart` ×4；`io.github.lunasaw.devicesimulator.v2.peer.PeerActivationRegressionTest#replacingAnUnavailableAliasWithAnExplicitPasswordCanRestart` ×1；`io.github.lunasaw.devicesimulator.v2.peer.PeerActivationRegressionTest#failedApplyRestoresTheSecretFromLaunchEvenAfterAliasRotation` ×1；`io.github.lunasaw.devicesimulator.v2.peer.PeerActivationRegressionTest#settingsRollbackRestoresEarlierPeersFromTheirLaunchesAndExactPorts` ×1；`io.github.lunasaw.devicesimulator.v2.peer.PeerActivationRegressionTest#failedActivationAndFailedRecoveryExposeTheUnrestoredListenerAndAllowRetry` ×3；`io.github.lunasaw.devicesimulator.v2.peer.PeerRecoveryTest#importAcceptsOnlyPortableAliasRecordsAndNoCredentialMutations` ×1；`io.github.lunasaw.devicesimulator.v2.peer.PeerRecoveryTest#externalAliasResolutionPrefersLocalValueAndDoesNotRequireAService` ×1；`io.github.lunasaw.devicesimulator.v2.peer.PeerRecoveryTest#aliasNeverWidensNetworkPermission` ×1；`io.github.lunasaw.devicesimulator.v2.peer.PeerRecoveryTest#onlyExplicitLocalAutoStartIsAppliedOnRestartAndRestoreDoesNotReviveAnOldGeneration` ×1；`io.github.lunasaw.devicesimulator.v2.peer.PeerRecoveryTest#sceneStartConflictUndoesOnlyThisAttempt` ×1；`io.github.lunasaw.devicesimulator.v2.peer.PeerRecoveryTest#upperDefaultsAreReadableAndPolicyChangesRestartOnlyTheSelectedRuntime` ×1；`io.github.lunasaw.devicesimulator.v2.peer.PeerRecoveryTest#staleDeploymentAliasBlocksActivationButCanBeDiscarded` ×1；`io.github.lunasaw.devicesimulator.v2.peer.SceneActivationRegressionTest#planRejectsPortCollisionsBetweenPeersAndDevicesWithoutActivation` ×1；`io.github.lunasaw.devicesimulator.v2.peer.SceneActivationRegressionTest#portClaimedAfterPreviewIsRejectedBeforeAnyListenerStarts` ×1；`io.github.lunasaw.devicesimulator.v2.peer.SceneActivationRegressionTest#failureDuringDeviceStartupReleasesNewListenersAndKeepsExistingOnes` ×1；`io.github.lunasaw.devicesimulator.v2.peer.SceneActivationRegressionTest#failedSceneStartReturnsNewlyClaimedIdentitiesToPreserveImports` ×1；`io.github.lunasaw.devicesimulator.v2.peer.SceneActivationRegressionTest#rollbackPreservesIndependentlyPoweredProtocolWhileRevertingDevicePower` ×1

<a id="tc-pl-009"></a>

### TC-PL-009 · 本地 GB_UPPER 鉴权模式、准入清单与应答策略

- **模块 / 阶段 / 状态**：`UPPER` · Phase 1 · 已实现，待独立 QA
- **适用路径**：C1、C3、C4、C6
- **rc.4 操作**：`createPeer`、`configurePeer`、`applyPeer`、`peerPower`、`credentials`
- **主要实现**：`src/main/java/io/github/lunasaw/devicesimulator/v2/peer/PeerConfiguration.java`
- **正向验收**：旧回环配置保持默认 Digest 与 OPEN 兼容，默认 realm 取 serverId 前 10 位；获部署授权的 NONE 建立未认证租约且不伪造心跳或角色；ALLOWLIST 与应答策略随选定别名下发到启动参数
- **反向拒绝**：新建 Digest 缺失有效口令或别名拒绝激活，禁止静默降级；显式 NONE 须独立部署授权且与口令/别名互斥；非回环 OPEN 需独立许可，显式禁止 OPEN 对回环同样生效；缺失或空 ALLOWLIST 不得回退 OPEN；REJECT_AUTH 返回 403、REJECT_BUSY 返回 486 且不建租约
- **适用边界**：仅覆盖隔离 SIP 协议机与部署策略校验，未连真实外部国标平台
- **关联 JUnit 证据**：`io.github.lunasaw.devicesimulator.v2.peer.PeerAdmissionTest#legacyLoopbackUsesDigestAndOpenWithoutACallerSuppliedSecret` ×1；`io.github.lunasaw.devicesimulator.v2.peer.PeerAdmissionTest#newDigestRequiresASecretAndExplicitlyInvalidAliasNeverFallsBack` ×1；`io.github.lunasaw.devicesimulator.v2.peer.PeerAdmissionTest#noneIsADistinctDeploymentPermission` ×1；`io.github.lunasaw.devicesimulator.v2.peer.PeerAdmissionTest#explicitlyAuthorizedNoneForbidsAPasswordAndAnAlias` ×1；`io.github.lunasaw.devicesimulator.v2.peer.PeerAdmissionTest#nonLoopbackNeedsSeparateOpenPermissionEvenWithPrivateNetworkAccess` ×1；`io.github.lunasaw.devicesimulator.v2.peer.PeerAdmissionTest#explicitOpenDenialAlsoAppliesOnLoopback` ×1；`io.github.lunasaw.devicesimulator.v2.peer.PeerAdmissionTest#missingOrInvalidAllowlistNeverBecomesOpen` ×5；`io.github.lunasaw.devicesimulator.v2.peer.PeerAdmissionTest#allowlistAndResponsePolicyReachLaunchWithTheSelectedAlias` ×1；`io.github.lunasaw.devicesimulator.v2.peer.PeerAdmissionTest#sourceAndRoleAreCheckedForBothCreationPaths` ×1；`io.github.lunasaw.devicesimulator.v2.peer.PeerAdmissionTest#unsupportedTransportsVersionsAndUnimplementedRoutesCannotBecomeActive` ×1；`io.github.lunasaw.devicesimulator.v2.adapter.UpperRegistrationPolicyTest#legacyDigestUsesTheEffectiveRealmAndTheLaunchSecret` ×1；`io.github.lunasaw.devicesimulator.v2.adapter.UpperRegistrationPolicyTest#defaultRealmFollowsTheServerId` ×1；`io.github.lunasaw.devicesimulator.v2.adapter.UpperRegistrationPolicyTest#noneCreatesAnUnauthenticatedLeaseWithoutInventingHeartbeatOrRole` ×1；`io.github.lunasaw.devicesimulator.v2.adapter.UpperRegistrationPolicyTest#responsePoliciesRejectBeforeLeasing` ×2；`io.github.lunasaw.devicesimulator.v2.adapter.UpperRegistrationPolicyTest#allowlistIsCheckedBeforeDigestAndDoesNotDisableAuthentication` ×1；`io.github.lunasaw.devicesimulator.v2.adapter.UpperRegistrationPolicyTest#sourceAndRecipientMustBeAllowedEvenUnderOpen` ×1；`io.github.lunasaw.devicesimulator.v2.adapter.UpperRegistrationPolicyTest#unsafeConfigurationCannotSilentlyDowngrade` ×6；`io.github.lunasaw.devicesimulator.v2.adapter.UpperRegistrationPolicyTest#legacyEntryCannotBypassPolicyChecks` ×1

<a id="tc-pl-010"></a>

### TC-PL-010 · 本地 GB_UPPER 注册租约生命周期、重传去重与过期安全

- **模块 / 阶段 / 状态**：`UPPER` · Phase 1 · 已实现，待独立 QA
- **适用路径**：C1、C3、C4、C6
- **rc.4 操作**：`registrations`、`peer`、`peerPower`、`timeline`、`query`
- **主要实现**：`src/main/java/io/github/lunasaw/devicesimulator/v2/adapter/UpperRegistrationTable.java`
- **正向验收**：隔离时钟下 REGISTER、心跳与注销归属同一租约，续期复用引用，重传返回原质询/成功且不重复记事件；租约到期无需页面轮询即精确记账一次；不同上级下同设备号与同 Call-ID 相互独立
- **反向拒绝**：心跳不延长租约；过期质询、过期后旧续期 Digest、跨端/跨事务盗用或注销活跃租约、不兼容 SIP 头、上级重启后旧代请求均拒绝；过期租约不能完成或发起新命令，发包失败不得误标成功或破坏原代监听
- **适用边界**：基于隔离时钟与内存 UDP 报文验证，动态外部引用持久化保存归于 Phase 2A
- **关联 JUnit 证据**：`io.github.lunasaw.devicesimulator.v2.adapter.UpperLeaseLifecycleTest#frozenUdpRegisterHeartbeatAndLogoutMatchOneLease` ×1；`io.github.lunasaw.devicesimulator.v2.adapter.UpperLeaseLifecycleTest#retransmissionsReturnTheOriginalChallengeAndSuccessWithoutReplayingEvents` ×1；`io.github.lunasaw.devicesimulator.v2.adapter.UpperLeaseLifecycleTest#challengeIsScopedToTheOriginalIdentityAndTransaction` ×7；`io.github.lunasaw.devicesimulator.v2.adapter.UpperLeaseLifecycleTest#activeLeaseCannotBeStolenOrCancelledFromAnotherEndpointOrRegistration` ×1；`io.github.lunasaw.devicesimulator.v2.adapter.UpperLeaseLifecycleTest#renewalPreservesReferencesAndNewRegistrationCannotReviveTheOldTarget` ×1；`io.github.lunasaw.devicesimulator.v2.adapter.UpperLeaseLifecycleTest#incompatibleSipHeadersCannotEstablishALease` ×4；`io.github.lunasaw.devicesimulator.v2.adapter.UpperLeaseLifecycleTest#oldRequestsDoNotBecomeValidAfterAnUpperRestart` ×1；`io.github.lunasaw.devicesimulator.v2.adapter.UpperLeaseLifecycleTest#equalDeviceIdAndCallIdAreIndependentUnderDifferentUppers` ×1；`io.github.lunasaw.devicesimulator.v2.adapter.UpperExpiryAndSafetyTest#heartbeatNeverExtendsLeaseAndExpiryIsRecordedExactlyOnce` ×1；`io.github.lunasaw.devicesimulator.v2.adapter.UpperExpiryAndSafetyTest#scheduledExpiryNeedsNoUiPolling` ×1；`io.github.lunasaw.devicesimulator.v2.adapter.UpperExpiryAndSafetyTest#anExpiredChallengeCannotStartARegistration` ×1；`io.github.lunasaw.devicesimulator.v2.adapter.UpperExpiryAndSafetyTest#staleDigestForARenewalCannotCreateANewLeaseAfterExpiry` ×1；`io.github.lunasaw.devicesimulator.v2.adapter.UpperExpiryAndSafetyTest#expiredLeaseCannotCompletePendingCommandOrIssueAnother` ×1；`io.github.lunasaw.devicesimulator.v2.adapter.UpperExpiryAndSafetyTest#failedReplyCannotUpdateLeaseOrLeaveARetransmissionThatClaimsSuccess` ×1；`io.github.lunasaw.devicesimulator.v2.adapter.UpperExpiryAndSafetyTest#failedCandidateClosesOnlyItsOwnSocketAndKeepsTheActiveGeneration` ×1；`io.github.lunasaw.devicesimulator.v2.adapter.UpperExpiryAndSafetyTest#deploymentRestrictionsCannotBeRelaxedByConfiguration` ×1

<a id="tc-pl-011"></a>

### TC-PL-011 · 本地 GB_UPPER 注册投影与入站 Case 隔离取证

- **模块 / 阶段 / 状态**：`UPPER` · Phase 1 · 已实现，待独立 QA
- **适用路径**：C1、C3、C4、C6
- **rc.4 操作**：`registrations`、`timeline`、`evidence`、`peer`、`peers`
- **主要实现**：`src/main/java/io/github/lunasaw/devicesimulator/v2/peer/RegistrationIndex.java`
- **正向验收**：合并本地绑定与外部租约快照，按真实线缆来源、每上级身份与唯一外部档案匹配并先过滤后分页；无打开实验室时按实际观测时间、阶段与状态记录注册/质询/拒绝/心跳/报警/过期入站 Case，并关联质询与响应而不泄 Call-ID 或阻塞握手
- **反向拒绝**：忽略错误 runId/generation 与无关本地绑定；未注册或伪造报警、畸形/嵌套 Notify、畸形报文长度、不支持方法与迟到查询回复均不增计数或不回假 200；伪造传输或身份不可确认出站命令；停机仅保留脱敏终态且重启失效
- **适用边界**：仅覆盖 Phase 1 内存快照、入站 Case 过滤与隔离 SIP 报文验证，不含多视图入站媒体流归属
- **关联 JUnit 证据**：`io.github.lunasaw.devicesimulator.v2.lab.RegistrationProjectionTest#mergeTwoLocalBindingsAndTwoReportedExternalLeasesAndFilterBeforePagination` ×1；`io.github.lunasaw.devicesimulator.v2.lab.RegistrationProjectionTest#inboundCasesPreserveObservedTimePhaseAndStatusWithoutAnyOpenView` ×8；`io.github.lunasaw.devicesimulator.v2.lab.RegistrationProjectionTest#ignoreWrongRunOrGenerationAndCombinePeerBindingCorrelationAndHeartbeatFilters` ×1；`io.github.lunasaw.devicesimulator.v2.lab.RegistrationProjectionTest#registrationFilterNeverReturnsAnUnrelatedLocalBinding` ×1；`io.github.lunasaw.devicesimulator.v2.lab.RegistrationProjectionTest#profileIdentifiersSurviveRecordingWhileNoWireSendIsInferred` ×1；`io.github.lunasaw.devicesimulator.v2.adapter.RegistrationIdentityTest#deviceRejectsBusyUpperWithValidIssueAndNoLease` ×1；`io.github.lunasaw.devicesimulator.v2.adapter.RegistrationIdentityTest#localBindingMergesByWireSourceAndIdentityUsedForThisUpper` ×4；`io.github.lunasaw.devicesimulator.v2.adapter.RegistrationIdentityTest#knownExternalRequiresExactUniqueAddressAndProtocolIdentity` ×5；`io.github.lunasaw.devicesimulator.v2.adapter.UpperCaseMockTest#noneAcceptsWithoutClaimingAuthenticationAndCountsHeartbeatAlarmAndUnregister` ×1；`io.github.lunasaw.devicesimulator.v2.adapter.UpperCaseMockTest#challengeAndRejectionStayInTheTimelineWithoutCreatingARegistration` ×1；`io.github.lunasaw.devicesimulator.v2.adapter.UpperInboundMessageTest#unregisteredOrForgedAlarmNeverIncrementsTheUpperCounter` ×1；`io.github.lunasaw.devicesimulator.v2.adapter.UpperInboundMessageTest#alarmWithSharedChannelIsAttributedToTheSenderLeaseAndDeduplicated` ×1；`io.github.lunasaw.devicesimulator.v2.adapter.UpperInboundMessageTest#keepaliveRequiresRegisteredSourceAndMatchingXmlIdentity` ×1；`io.github.lunasaw.devicesimulator.v2.adapter.UpperInboundMessageTest#malformedNotifyMustNotGetAnOk` ×5；`io.github.lunasaw.devicesimulator.v2.adapter.UpperInboundMessageTest#unsupportedMethodDoesNotReceiveAFalseSuccess` ×1；`io.github.lunasaw.devicesimulator.v2.adapter.UpperInboundMessageTest#lateQueryResponseDoesNotReceiveAFalseSuccess` ×1；`io.github.lunasaw.devicesimulator.v2.adapter.UpperSipIntegrityTest#ambiguousOrNestedNotifyIdentityCannotAdvanceAnActiveHeartbeat` ×4；`io.github.lunasaw.devicesimulator.v2.adapter.UpperSipIntegrityTest#versionOnReceivedRegistrationIsPreservedThroughDigest` ×2；`io.github.lunasaw.devicesimulator.v2.adapter.UpperSipIntegrityTest#noVersionDoesNotInventAHeaderAndTheLegacyFixtureStillNeedsDigest` ×1；`io.github.lunasaw.devicesimulator.v2.adapter.UpperSipIntegrityTest#protectedTranscriptsOmitWholeAuthHeadersAndCredentialBearingUrls` ×1；`io.github.lunasaw.devicesimulator.v2.adapter.UpperSipIntegrityTest#missingOrReassignedLocalDeviceMustNotSendToAnUnrelatedLease` ×1；`io.github.lunasaw.devicesimulator.v2.adapter.UpperSipIntegrityTest#ptzMustUseTheCurrentGrantedCodeAndCannotFallBackToTheDeviceId` ×1；`io.github.lunasaw.devicesimulator.v2.adapter.UpperSipIntegrityTest#forgedResponseTransportCannotAcknowledgeAnOutboundCommand` ×1；`io.github.lunasaw.devicesimulator.v2.adapter.UpperSipIntegrityTest#gbXmlUsesTheDeclaredWireCharset` ×1；`io.github.lunasaw.devicesimulator.v2.adapter.UpperSipIntegrityTest#malformedDatagramLengthNeverCreatesALease` ×4；`io.github.lunasaw.devicesimulator.v2.adapter.UpperSipIntegrityTest#registrationCorrelationJoinsTheChallengeAndResponseWithoutPublishingCallId` ×1；`io.github.lunasaw.devicesimulator.v2.adapter.UpperSipIntegrityTest#spoofedResponseIdentityCannotAcknowledgeAnOutboundCommand` ×1；`io.github.lunasaw.devicesimulator.v2.adapter.UpperSipIntegrityTest#stoppingRetainsOnlySanitizedTerminalRowsAndStartingAgainInvalidatesThem` ×1；`io.github.lunasaw.devicesimulator.v2.adapter.UpperSipIntegrityTest#blockedCaseConsumerCannotStarveTheDigestHandshake` ×1；`io.github.lunasaw.devicesimulator.v2.adapter.UpperSipIntegrityTest#ptzCannotFollowAReplacementWhileResolvingChannelGrants` ×2；`io.github.lunasaw.devicesimulator.v2.adapter.UpperSipIntegrityTest#loopbackNameInAnExplicitLaunchDoesNotGrantOtherScenesAccess` ×1

<a id="tc-pl-012"></a>

### TC-PL-012 · 下级入站准入、指定 SIP 端口与设备传输约束

- **模块 / 阶段 / 状态**：`UPPER` · Phase 1 · 已实现，待独立 QA
- **适用路径**：C1、C2、C4、C5
- **rc.4 操作**：`createPeer`、`configurePeer`、`lowerRegistration`、`registration`、`configureDevice`、`applyDevice`
- **主要实现**：`src/main/java/io/github/lunasaw/devicesimulator/v2/domain/DeviceService.java`
- **正向验收**：本地下级遵循目标上级准入策略并按指定或临时回环 UDP 端口绑定、按匹配代次释放，停机主动撤回活跃绑定；设备侧保持已有 UDP 绑定注册与应用流程
- **反向拒绝**：本地下级不得借用上级自身口令，绑定失败关闭未发布套接字；设备或下级请求尚未实现的 GB SIP TCP 时拒绝激活、替换或手工复用旧 UDP 绑定，禁止静默降级为 UDP
- **适用边界**：Phase 1 仅保证下级准入/端口边界与 SIP TCP 显式拒绝，完整多上级级联代理与 SIP TCP 在 Phase 3 交付
- **关联 JUnit 证据**：`io.github.lunasaw.devicesimulator.v2.adapter.LowerAdmissionTest#lowerFollowsUpperAdmissionAndDoesNotBorrowItsSecret` ×7；`io.github.lunasaw.devicesimulator.v2.adapter.LowerSipPortTest#lowerUsesAssignedPortAndReleasesOnlyTheMatchingGeneration` ×1；`io.github.lunasaw.devicesimulator.v2.adapter.LowerSipPortTest#noPortMeansEphemeralLoopbackAndReportsTheActualAllocation` ×1；`io.github.lunasaw.devicesimulator.v2.adapter.LowerSipPortTest#bindFailureClosesTheUnpublishedSocket` ×1；`io.github.lunasaw.devicesimulator.v2.domain.DeviceSipTransportTest#gbTcpRequestedOnDeviceBindingCannotCreateARegisteredUdpDevice` ×1；`io.github.lunasaw.devicesimulator.v2.domain.DeviceSipTransportTest#deviceSipListenerCannotSilentlyDowngradeTcpToUdp` ×1；`io.github.lunasaw.devicesimulator.v2.domain.DeviceSipTransportTest#cannotReplaceUdpBindingWithUnsupportedTcp` ×2；`io.github.lunasaw.devicesimulator.v2.domain.DeviceSipTransportTest#previouslySavedTcpBindingCannotBeAppliedButCanBeDiscarded` ×1；`io.github.lunasaw.devicesimulator.v2.domain.DeviceSipTransportTest#staleRegisteredStateDoesNotMakeAnUnsupportedBindingPlayable` ×1；`io.github.lunasaw.devicesimulator.v2.domain.DeviceSipTransportTest#manualRegistrationCannotReuseAUdpBindingAfterATransportChange` ×2；`io.github.lunasaw.devicesimulator.v2.domain.DeviceSipTransportTest#existingTcpConfigurationCannotStartAUdpListener` ×1

<a id="tc-pl-013"></a>

### TC-PL-013 · 凭据只写生命周期、私钥文件与外部别名边界

- **模块 / 阶段 / 状态**：`CRED` · Phase 1 · 已实现，待独立 QA
- **适用路径**：C1、C2、C3、C4、C5、C6、C7a、C7b
- **rc.4 操作**：`createPeer`、`configurePeer`、`applyPeer`、`deletePeer`、`peer`、`peers`、`credentials`、`backup`、`restore`
- **主要实现**：`src/main/java/io/github/lunasaw/devicesimulator/v2/peer/PeerSecrets.java`
- **正向验收**：password 仅写入受保护本机侧车文件，读回仅暴露 passwordConfigured 与 credentialReady；编辑区分省略保留、替换与 clearPassword 显式清除，LATER 暂存不提前改运行态，应用失败回滚恢复旧密钥；单行 UTF-8 密钥保留显著空格，完整部署别名精确匹配
- **反向拒绝**：清除 Digest 无替代或 NONE 未先清密时拒绝；计划绑定含密码更新且旧差异不含密钥；私钥目录符号链接、缺失/不安全文件、点分别名短前缀、跨场景外部上级、过期凭据与不兼容外部别名均拒绝且不回退旧默认；删除/复制/备份/恢复不复活本地密码
- **适用边界**：本地文件系统权限与隔离部署属性验证，不覆盖外部密钥管理系统
- **关联 JUnit 证据**：`io.github.lunasaw.devicesimulator.v2.peer.PeerCredentialTest#secretIsPrivateAndDurableAndExcludedFromBackupsAndAllProjections` ×1；`io.github.lunasaw.devicesimulator.v2.peer.PeerCredentialTest#replacingOmittingAndClearingCannotChangeRuntimeUntilApplied` ×1；`io.github.lunasaw.devicesimulator.v2.peer.PeerCredentialTest#discardedPendingVersionAndDeleteReleaseOnlyTheirOwnFiles` ×1；`io.github.lunasaw.devicesimulator.v2.peer.PeerCredentialTest#clearingDigestNeedsAnAlternativeAndNoneRequiresDeliberateRemoval` ×1；`io.github.lunasaw.devicesimulator.v2.peer.PeerCredentialTest#passwordUpdateIsBoundToThePlanAndStaleDiffHasNoCredential` ×1；`io.github.lunasaw.devicesimulator.v2.peer.PeerCredentialTest#failedActivationAfterRotationRestoresThePriorSecretAndRuntime` ×1；`io.github.lunasaw.devicesimulator.v2.peer.PeerCredentialTest#privateDirectorySymlinkAndFailedConfigWriteLeaveNoCredentialsOrPeer` ×1；`io.github.lunasaw.devicesimulator.v2.peer.PeerCredentialTest#missingOrUnsafeProtectedFileNeverRevivesADefaultOrAlias` ×1；`io.github.lunasaw.devicesimulator.v2.peer.PeerCredentialTest#copyingAndRestoringAfterDeletionCannotResurrectTheLocalPassword` ×1；`io.github.lunasaw.devicesimulator.v2.runtime.PeerCredentialFileTest#readsExactlyOneUtf8LineWithoutTrimmingPasswordSpaces` ×1；`io.github.lunasaw.devicesimulator.v2.runtime.PeerCredentialFileTest#anExplicitCredentialForTheImplicitAliasMatchesReadinessAndResolution` ×1；`io.github.lunasaw.devicesimulator.v2.runtime.PeerCredentialFileTest#aDottedDeploymentIdCannotAuthorizeItsShortPrefix` ×1；`io.github.lunasaw.devicesimulator.v2.runtime.PeerCredentialFileTest#incompatibleCredentialIsNotReportedAsReadyForAnExternalGbTarget` ×1；`io.github.lunasaw.devicesimulator.v2.adapter.ExternalGbCredentialTest#writeOnlyPasswordReachesDigestInsteadOfBindingPeerOrEndpointAliases` ×1；`io.github.lunasaw.devicesimulator.v2.adapter.ExternalGbCredentialTest#missingOrInvalidCredentialNeverSendsRegister` ×6；`io.github.lunasaw.devicesimulator.v2.adapter.ExternalGbCredentialTest#externalUpperInAnotherSceneCannotBeContacted` ×1；`io.github.lunasaw.devicesimulator.v2.adapter.ExternalGbCredentialTest#endpointAliasUsesDeploymentPolicyWithoutTrimmingSignificantSpaces` ×1；`io.github.lunasaw.devicesimulator.v2.adapter.ExternalGbCredentialTest#localUpperCannotBypassSceneOrBindingCredentialChecks` ×3；`io.github.lunasaw.devicesimulator.v2.adapter.ExternalGbCredentialTest#renewalDoesNotAcquirePeerMonitorWhileHoldingDeviceMonitor` ×1；`io.github.lunasaw.devicesimulator.v2.adapter.ExternalGbCredentialTest#unregisterCannotReuseAnExpiredCredential` ×1；`io.github.lunasaw.devicesimulator.v2.adapter.ExternalGbCredentialTest#explicitBindingAliasOverridesPeerAliasOnlyWhenNoWriteOnlySecretExists` ×1；`io.github.lunasaw.devicesimulator.v2.adapter.ExternalGbCredentialTest#stagedReplacementKeepsActiveCredentialUntilAppliedAndClearFallsBackToAlias` ×1；`io.github.lunasaw.devicesimulator.v2.adapter.ExternalGbCredentialTest#externalServerIdentityComesFromPeerInsteadOfDeviceBinding` ×1；`io.github.lunasaw.devicesimulator.v2.adapter.ExternalGbCredentialTest#localUpperStillAuthenticatesWhenBindingHasNoOverride` ×1；`io.github.lunasaw.devicesimulator.v2.adapter.ExternalGbCredentialTest#foreignRoleCannotReceiveAnUpperRegistration` ×1；`io.github.lunasaw.devicesimulator.v2.adapter.PeerLaunchTest#secretCannotLeakViaLoggingOrJacksonAndAdmissionSetIsFrozen` ×1；`io.github.lunasaw.devicesimulator.v2.adapter.PeerLaunchTest#runtimeEndpointsDoNotExposePrivateMaterial` ×1

<a id="tc-pl-014"></a>

### TC-PL-014 · 全链路输出脱敏与便携导入导出隔离

- **模块 / 阶段 / 状态**：`CRED` · Phase 1 · 已实现，待独立 QA
- **适用路径**：C1、C2、C3、C4、C5、C6、C7a、C7b、C8
- **rc.4 操作**：`configurePeer`、`timeline`、`capture`、`evidence`、`exportHistory`、`exportInventory`、`exportReport`、`importReport`、`backup`、`restore`、`configureSettings`、`stageFile`
- **主要实现**：`src/main/java/io/github/lunasaw/devicesimulator/v2/http/Redaction.java`
- **正向验收**：HTTP 响应、差异预览、错误信封、时间线、录制、原始证据、日志环、JSON/HTML/XLSX/PDF 报告、CSV/XLSX 清单与备份元数据均完整脱敏且保留非敏感业务字段（如 profile/sessionId/指针）
- **反向拒绝**：日志截断前与编码前即剥离 Authorization/Cookie/WSSE/带密 URL/ZLM 密钥；便携场景导入拒绝直连地址、密码、动态租约、私钥侧车与错用暂存文件且无副作用；不安全诊断链接不进入目录或实验室
- **适用边界**：仅覆盖进程内序列化、脱敏器与便携归档路径，不包含外部反向代理访问日志
- **关联 JUnit 证据**：`io.github.lunasaw.devicesimulator.v2.http.PrivateOutputTest#httpResponseNeverMutatesInputOrRemovesBusinessTokens` ×1；`io.github.lunasaw.devicesimulator.v2.http.PrivateOutputTest#approvedMockResponsesSurviveTheActualJsonWriter` ×1；`io.github.lunasaw.devicesimulator.v2.http.PrivateOutputTest#replacementsAndWholeAddedArraysAreSafeBeforeDiffTruncation` ×1；`io.github.lunasaw.devicesimulator.v2.http.PrivateOutputTest#errorAndIssueHidePrivateDiffAndDiagnosticTextWhileKeepingPointers` ×1；`io.github.lunasaw.devicesimulator.v2.http.PrivateOutputTest#previewAndAllocationsAreSafeButPasswordStillBindsBothDigests` ×1；`io.github.lunasaw.devicesimulator.v2.http.PrivateOutputTest#noLeakBetweenAcceptanceAndCompletionOrOnReload` ×1；`io.github.lunasaw.devicesimulator.v2.http.PrivateOutputTest#unstructuredExceptionDoesNotExposeTheRejectedValue` ×1；`io.github.lunasaw.devicesimulator.v2.http.PrivateOutputTest#protocolTextIsSafeBeforeLogTruncation` ×9；`io.github.lunasaw.devicesimulator.v2.http.PrivateOutputTest#freeTextHandlesAlternateCredentialEncodings` ×8；`io.github.lunasaw.devicesimulator.v2.http.PrivateOutputTest#protectsHeaderAndQueryValuesButPreservesProfileAndSessionIdentity` ×1；`io.github.lunasaw.devicesimulator.v2.http.PrivateOutputTest#timelineAndCaptureDoNotTrustRawOrKeyValueFields` ×1；`io.github.lunasaw.devicesimulator.v2.http.RawEvidencePrivacyTest#rawCredentialsAndOpaqueUriSuffixAreRemovedBeforeRepeatedOutputFiltering` ×4；`io.github.lunasaw.devicesimulator.v2.runtime.PeerDeploymentPolicyTest#unsafeDiagnosticLinksDoNotReachCatalogOrLab` ×4；`io.github.lunasaw.devicesimulator.v2.runtime.PeerDeploymentPolicyTest#credentialAvailabilityTracksTheFileAndExplicitDenial` ×1；`io.github.lunasaw.devicesimulator.v2.store.PortablePrivacyTest#scenePreviewAndExecuteRejectUnsafePortableObjectsWithoutSideEffects` ×13；`io.github.lunasaw.devicesimulator.v2.store.PortablePrivacyTest#rechecksAliasPolicyBeforeAcceptingAnOtherwiseCurrentPlan` ×1；`io.github.lunasaw.devicesimulator.v2.store.PortablePrivacyTest#portableAliasReachesCreationHookAsAStoppedReference` ×1；`io.github.lunasaw.devicesimulator.v2.store.PortablePrivacyTest#jsonHistoryExportIsScrubbedBeforeHashingAndDownload` ×1；`io.github.lunasaw.devicesimulator.v2.store.PortablePrivacyTest#importedReportUsesASafeHistoricalSnapshotInMemoryAndOnDisk` ×1；`io.github.lunasaw.devicesimulator.v2.store.PortablePrivacyTest#everyReportFormatScrubsBeforeEncoding` ×4；`io.github.lunasaw.devicesimulator.v2.store.PortablePrivacyTest#inventoryDoesNotReExportCredentialsInDisplayNames` ×2；`io.github.lunasaw.devicesimulator.v2.store.PortablePrivacyTest#settingsRollbackDoesNotRepublishAnUnlabelledRuntimeSecret` ×2；`io.github.lunasaw.devicesimulator.v2.store.PortablePrivacyTest#stagingForAnotherPurposeCannotBeUsedAsInventory` ×1；`io.github.lunasaw.devicesimulator.v2.store.PortablePrivacyTest#inventoryTaskStorageDoesNotRetainSensitiveFieldsFromRows` ×1；`io.github.lunasaw.devicesimulator.v2.store.PortablePrivacyTest#restoreFailurePreservesRollbackEvidenceWithoutTheOriginalExceptionBody` ×1；`io.github.lunasaw.devicesimulator.v2.store.PortablePrivacyTest#privatePeerSidecarsAreNotPortableState` ×1；`io.github.lunasaw.devicesimulator.v2.store.PortablePrivacyTest#backupMetadataAndArchiveOmitCredentialsAndLiveRegistrationButKeepLocalConfig` ×1

<a id="tc-pl-015"></a>

### TC-PL-015 · CLI 凭据安全输入、输出脱敏与实验室契约恢复

- **模块 / 阶段 / 状态**：`CLI` · Phase 1 · 已实现，待独立 QA
- **适用路径**：C1、C2、C3、C4、C5、C6、C7a、C7b、C8
- **rc.4 操作**：`createPeer`、`configurePeer`、`peer`、`peers`、`openLab`、`quickPair`、`labView`、`capabilities`、`byRequest`、`operation`、`query`、`queryResult`、`timeline`、`evidence`、`previewContent`、`lowerRegistration`
- **主要实现**：`src/main/java/io/github/lunasaw/devicesimulator/v2/cli/V2Cli.java`
- **正向验收**：仅通过受保护常规文件或标准输入递送密码且无回显；按 byRequest 恢复原配对实验室且不重开视图；精确传递目标能力查询、双 PEER 方向、动态租约引用与 Case 游标，保留服务端原始状态与观测结论
- **反向拒绝**：拒绝命令行内联密码与含密笔记/URL；本地诊断与错误输出不回显未知参数、非法头、原始畸形正文或诊断 URL 凭据；不以不同动作/状态回执冒充写入成功，不因网关静默或权限撤销伪造目录，不将 JSON 错误当作媒体流写入
- **适用边界**：通过隔离内存 HTTP 传输验证 CLI 参数、脱敏与回执恢复，不含真实终端 TTY 交互测试
- **关联 JUnit 证据**：`io.github.lunasaw.devicesimulator.v2.cli.PeerCliTransportTest#requestAndPlanIdsUseReadPathsWithoutWriteHeaders` ×1；`io.github.lunasaw.devicesimulator.v2.cli.PeerCliTransportTest#inlinePasswordEvenWithEscapedKeyNeverReachesTheEndpoint` ×1；`io.github.lunasaw.devicesimulator.v2.cli.PeerCliTransportTest#onlyPrivateRegularFilesAndStdinDeliverPasswordWithoutEcho` ×1；`io.github.lunasaw.devicesimulator.v2.cli.PeerCliTransportTest#previewAndExecuteKeepWireBodyAndHeadersButRedactDiffAndEcho` ×1；`io.github.lunasaw.devicesimulator.v2.cli.PeerCliTransportTest#readbackOmitsWriteOnlySecretsButKeepsAliasesAndReadiness` ×1；`io.github.lunasaw.devicesimulator.v2.cli.PeerCliTransportTest#evidenceProtectsCredentialsAndRetainsNonSensitiveDirection` ×10；`io.github.lunasaw.devicesimulator.v2.cli.PeerCliTransportTest#localDiagnosticsNeverEchoUnknownArgumentsOrInvalidHeaderValues` ×1；`io.github.lunasaw.devicesimulator.v2.cli.PeerCliTransportTest#malformedDescriptorAndInvalidResponseFailClosed` ×1；`io.github.lunasaw.devicesimulator.v2.cli.PeerCliTransportTest#passwordDoesNotBreakUnrelatedOperationIdsOrReceiptFields` ×1；`io.github.lunasaw.devicesimulator.v2.cli.PeerCliTransportTest#evidenceAndRecordedParametersKeepProfileIdentityButProtectStructuredHeaders` ×1；`io.github.lunasaw.devicesimulator.v2.cli.PeerCliTransportTest#credentialBearingInputIsRejectedBeforeItCanReachNotesOrUrlHistory` ×1；`io.github.lunasaw.devicesimulator.v2.cli.PeerCliTransportTest#replayedTerminalReceiptDoesNotClaimStillPendingOrRepeatAWrittenAction` ×1；`io.github.lunasaw.devicesimulator.v2.cli.PeerCliTransportTest#writesCannotSucceedFromADifferentActionRequestOrStatus` ×4；`io.github.lunasaw.devicesimulator.v2.cli.PeerCliTransportTest#mismatchedReceiptsAndWaitTargetsNeverLeadToAFalseSuccessOrPollingAnUnrelatedOperation` ×1；`io.github.lunasaw.devicesimulator.v2.cli.PeerCliTransportTest#dynamicPeerSelectionPreservesLeaseAndGenerationWithoutGuessingRoleOrChannel` ×1；`io.github.lunasaw.devicesimulator.v2.cli.PeerCliTransportTest#twoPeerDirectionsAreNeverReorderedOrReplacedByDemoDevice` ×3；`io.github.lunasaw.devicesimulator.v2.cli.PeerCliTransportTest#exactCapabilityFiltersReachServerWithoutLocalAvailabilityInference` ×1；`io.github.lunasaw.devicesimulator.v2.cli.PeerCliTransportTest#partialCatalogIsDistinctFromConfirmedEmptyAndExternalControlRejection` ×1；`io.github.lunasaw.devicesimulator.v2.cli.PeerCliTransportTest#rejectedCommandsPreserveServerIssueAndDoNotRetry` ×4；`io.github.lunasaw.devicesimulator.v2.cli.PeerCliTransportTest#invalidReceiptCannotTurnIntoAnOperationUrl` ×1；`io.github.lunasaw.devicesimulator.v2.cli.PeerCliTransportTest#jsonFromPreviewContentIsNeverWrittenAsMedia` ×1；`io.github.lunasaw.devicesimulator.v2.cli.PeerCliTransportTest#caseFiltersAndCursorReachTimelineAndEvidenceByExactId` ×1；`io.github.lunasaw.devicesimulator.v2.cli.PeerCliTransportTest#timeoutAndUnconfirmedWaitPreserveObservationRatherThanClaimingSuccess` ×1；`io.github.lunasaw.devicesimulator.v2.cli.PeerCliTransportTest#passwordEqualToASchemaKeyCannotEraseReceiptState` ×1；`io.github.lunasaw.devicesimulator.v2.cli.PeerCliTransportTest#encodedUrlAndCaseInsensitiveHeaderValuesAreNotPrintedInReadErrors` ×1；`io.github.lunasaw.devicesimulator.v2.cli.PeerCliWorkflowTest#unsupportedPreviewNeverCreatesAPeerOrConsumesARequestKey` ×1；`io.github.lunasaw.devicesimulator.v2.cli.PeerCliWorkflowTest#registerThenQueryWithOppositeDirectionReadEvidenceAndResumeFromCursor` ×1；`io.github.lunasaw.devicesimulator.v2.cli.PeerCliWorkflowTest#silentGatewayFailsEvenWhenTheLocalDeviceIsRegistered` ×1；`io.github.lunasaw.devicesimulator.v2.cli.PeerCliWorkflowTest#unboundDeviceRejectsCatalogBeforeAcceptance` ×1；`io.github.lunasaw.devicesimulator.v2.cli.PeerCliWorkflowTest#anOpenViewLosesCatalogAccessWhenEitherSideLeaves` ×2；`io.github.lunasaw.devicesimulator.v2.cli.PeerCliWorkflowTest#revocationHidesPreviouslyVisibleChannelsAndRejectsTheOldSelection` ×1；`io.github.lunasaw.devicesimulator.v2.cli.PeerCliWorkflowTest#lowerBindingLifecycleUsesPeerIdAndRejectsUpperAsLowerBeforeAcceptance` ×1；`io.github.lunasaw.devicesimulator.v2.cli.PeerLabCliContractTest#unverifiedStandardsAreUnavailable` ×2；`io.github.lunasaw.devicesimulator.v2.cli.PeerLabCliContractTest#playbackAvailabilityIsScopedToTheRegisteredUpperAndChannel` ×1；`io.github.lunasaw.devicesimulator.v2.cli.PeerLabCliContractTest#manualUnregistrationInvalidatesAnAvailablePlaybackTarget` ×1；`io.github.lunasaw.devicesimulator.v2.cli.PeerLabCliContractTest#externalUpperCannotBeAdvertisedAsALocalPlaybackController` ×1；`io.github.lunasaw.devicesimulator.v2.cli.PeerLabCliContractTest#externalUpperCannotIssueQueriesFromTheCliEvenWhenTheDeviceIsBound` ×1；`io.github.lunasaw.devicesimulator.v2.cli.PeerLabCliContractTest#deviceToLowerPairFailsBeforeCreatingAViewOrPeer` ×2；`io.github.lunasaw.devicesimulator.v2.cli.PeerLabCliContractTest#byRequestRecoversTheOriginalLowerToUpperLabWithoutOpeningAnotherView` ×1；`io.github.lunasaw.devicesimulator.v2.cli.PeerLabCliContractTest#endpointListingDoesNotExposeDiagnosticUrlCredentials` ×1；`io.github.lunasaw.devicesimulator.v2.cli.PeerLabCliContractTest#labReadbackDoesNotExposeDiagnosticUrlCredentials` ×1；`io.github.lunasaw.devicesimulator.v2.cli.PeerLabCliContractTest#malformedInlineBodyIsNotCopiedIntoCliDiagnostics` ×1

<a id="tc-pl-016"></a>

### TC-PL-016 · rc.4 契约消费校验与外部 ONVIF 直连 address.ip 统一

- **模块 / 阶段 / 状态**：`ONVIF` · Phase 1 · 已实现，待独立 QA
- **适用路径**：C1、C2、C3、C4、C5、C6、C7a、C7b、C8
- **rc.4 操作**：`createPeer`、`configurePeer`、`applyPeer`、`peer`、`openLab`、`capabilities`、`play`、`sessions`
- **主要实现**：`src/main/java/io/github/lunasaw/devicesimulator/v2/http/OpenApiSchemaValidator.java`
- **正向验收**：运行时打包 OpenAPI 与核准 rc.4 字节一致，兼容全部 rc.3 路由与 404 条 Mock 规则；外部 ONVIF_DEVICE 创建、编辑与回读统一使用 address.ip 并支持从别名切换至获准直连地址；读写分离与定向 TCP 兼容模型通过 Schema 校验
- **反向拒绝**：非法 IPv4 字面量错误精确定位 /address/ip 且不解析域名；未获部署许可的 ONVIF IP 在创建前返回 403 TARGET_DENIED；枚举校验错误不回显不受信任输入；直连地址、别名与被动引用互斥分支违规均拒绝
- **适用边界**：Phase 1 仅统一 ONVIF address.ip 契约与 rc.4 消费校验；完整 C7b/C8 SOAP/RTSP 协议互通归于 ONVIF 专项
- **关联 JUnit 证据**：`io.github.lunasaw.devicesimulator.v2.http.Ds2Rc4ContractConsumerTest#classpathAndResourceMatchTheReviewedBytesAndVersion` ×1；`io.github.lunasaw.devicesimulator.v2.http.Ds2Rc4ContractConsumerTest#all404MockResponsesResolveByActionAndStatusAndCoverEveryOperation` ×1；`io.github.lunasaw.devicesimulator.v2.http.Ds2Rc4ContractConsumerTest#archivedRoutesParametersAndRequestsStillWorkInTheRunningCatalog` ×1；`io.github.lunasaw.devicesimulator.v2.http.Ds2Rc4ContractConsumerTest#everyRc4RequestAndParameterExampleWorksInTheRunningCatalog` ×1；`io.github.lunasaw.devicesimulator.v2.http.Ds2Rc4ContractConsumerTest#capabilityFiltersAreOptionalAndKeepSipSeparateFromMediaTransport` ×1；`io.github.lunasaw.devicesimulator.v2.http.Ds2Rc4PeerSchemaTest#creationAndEditingSeparateKeepReplaceAndExplicitClear` ×1；`io.github.lunasaw.devicesimulator.v2.http.Ds2Rc4PeerSchemaTest#readModelsAllowStatusButRejectBothWriteInstructions` ×4；`io.github.lunasaw.devicesimulator.v2.http.Ds2Rc4PeerSchemaTest#sceneImportsAllowAliasesButNeverDirectAddressesOrSecrets` ×1；`io.github.lunasaw.devicesimulator.v2.http.Ds2Rc4PeerSchemaTest#allowlistRequiresItsOwnReferenceAndOpenForbidsIt` ×1；`io.github.lunasaw.devicesimulator.v2.http.Ds2Rc4PeerSchemaTest#directAndAliasedGbTargetsAreExclusive` ×3；`io.github.lunasaw.devicesimulator.v2.http.Ds2Rc4PeerSchemaTest#onlyPassiveManagedRolesMaySaveACompleteRegistrationReference` ×1；`io.github.lunasaw.devicesimulator.v2.http.Ds2Rc4PeerSchemaTest#lowerChannelCodesAreTwentyDigitsAndAnEmptyGrantListIsValid` ×1；`io.github.lunasaw.devicesimulator.v2.http.Ds2Rc4PeerSchemaTest#openLabOnlyAcceptsManagedGbRolesOrProfileTokensInTheirDeclaredTypes` ×1；`io.github.lunasaw.devicesimulator.v2.http.Ds2Rc4PeerSchemaTest#directionalTcpRequestsKeepLegacyTcpOnReadback` ×2；`io.github.lunasaw.devicesimulator.v2.http.Ds2Rc4PeerSchemaTest#inboundSessionsMayOmitLabButRequireAnOperationAndKeepDemuxOutsidePhase` ×1；`io.github.lunasaw.devicesimulator.v2.http.Ds2Rc4ValidatorTest#directAddressMustBeAnIpv4LiteralWithoutResolvingNames` ×2；`io.github.lunasaw.devicesimulator.v2.http.Ds2Rc4ValidatorTest#errorEnvelopeMustNotEchoASecretPastedIntoAnEnumField` ×1；`io.github.lunasaw.devicesimulator.v2.http.Ds2Rc4ValidatorTest#passwordMaxLengthCountsUnicodeCodePoints` ×1；`io.github.lunasaw.devicesimulator.v2.http.OpenApiSchemaValidatorTest#invalidIpv4PointsToTheAddressInsideTheMatchingPeerBranch` ×6；`io.github.lunasaw.devicesimulator.v2.http.OpenApiSchemaValidatorTest#ipv4FormatChecksOctetsWithoutApplyingDeploymentPolicy` ×1；`io.github.lunasaw.devicesimulator.v2.http.OpenApiSchemaValidatorTest#invalidEnumIdentifiesTheFieldWithoutRepeatingUntrustedText` ×1；`io.github.lunasaw.devicesimulator.v2.http.OpenApiSchemaValidatorTest#peerNameLimitCountsSupplementaryCharactersOnce` ×1；`io.github.lunasaw.devicesimulator.v2.lab.PeerLabRegressionTest#onvifDirectAddressUsesTheSchemaIpAndRoundTrips` ×1；`io.github.lunasaw.devicesimulator.v2.lab.PeerLabRegressionTest#onvifEditCanReplaceAnAliasWithAnApprovedAddress` ×1；`io.github.lunasaw.devicesimulator.v2.lab.PeerLabRegressionTest#onvifIpOutsideDeploymentPolicyIsDeniedBeforeCreation` ×1；`io.github.lunasaw.devicesimulator.v2.lab.PeerLabRegressionTest#invalidOnvifIpPointsAtTheSchemaProperty` ×1

<a id="tc-pl-017"></a>

### TC-PL-017 · Web1 测试端角色管理、上级配置抽屉与详情页签

- **模块 / 阶段 / 状态**：`WEB1` · Phase 1 · 已实现，待独立 QA
- **适用路径**：C1、C2、C3、C4、C5、C6、C7a、C7b、C8
- **rc.4 操作**：`createPeer`、`configurePeer`、`applyPeer`、`deletePeer`、`peer`、`peers`、`peerPower`、`registrations`、`timeline`、`configureDevice`、`configureSettings`
- **主要实现**：`web/src/views/peers/PeersView.vue`
- **正向验收**：测试端页按本地 3 角色/外部 5 角色筛选创建，编辑抽屉支持只写口令保留/替换/清除、LATER 待生效预览确认、删除影响二次确认与 advertisedIp 统一编辑；上级详情提供注册客户端与入站 Case 双页签回读
- **反向拒绝**：禁止更换已建对象来源与角色、禁止提交掩码密码或通配通告地址、无效别名或引用冲突阻止保存与删除；失败保留编辑草稿并禁止重用旧计划
- **适用边界**：OfflineSurefire XML 仅核对关联后端契约与投影 JUnit；前端 Vitest 与双视口离线回放须在 web/ 单独验收且独立 QA 尚未签收
- **关联 JUnit 证据**：`io.github.lunasaw.devicesimulator.v2.peer.PeerLifecycleTest#listContainsStatesAndDetailsExposeEffectiveListenerOnlyWhileRunning` ×1；`io.github.lunasaw.devicesimulator.v2.peer.PeerCredentialTest#replacingOmittingAndClearingCannotChangeRuntimeUntilApplied` ×1；`io.github.lunasaw.devicesimulator.v2.peer.PeerAdmissionTest#sourceAndRoleAreCheckedForBothCreationPaths` ×1；`io.github.lunasaw.devicesimulator.v2.lab.RegistrationProjectionTest#mergeTwoLocalBindingsAndTwoReportedExternalLeasesAndFilterBeforePagination` ×1；`io.github.lunasaw.devicesimulator.v2.lab.RegistrationProjectionTest#inboundCasesPreserveObservedTimePhaseAndStatusWithoutAnyOpenView` ×8；前端单测（独立 Vitest）：`web/tests/unit/web1-peers.spec.ts`、`web/tests/unit/web1-device.spec.ts`、`web/tests/unit/mock-peer-phase1.spec.ts`、`web/tests/unit/settings-contract.spec.ts`

<a id="tc-pl-018"></a>

### TC-PL-018 · Web1 实验室显式配对入口与注册/控制权限边界

- **模块 / 阶段 / 状态**：`WEB1` · Phase 1 · 已实现，待独立 QA
- **适用路径**：C1、C2、C3、C4、C5、C6、C7a、C7b、C8
- **rc.4 操作**：`openLab`、`quickPair`、`labView`、`capabilities`、`relations`、`registration`、`previewLease`、`noteManualStep`
- **主要实现**：`web/src/views/lab/ProtocolLabView.vue`
- **正向验收**：从设备、下级、上级或客户端进入实验室时按实际角色预填双栏，唯一合法关联直接打开，多候选或无候选时显式弹窗选择；本地设备注册动作以本地设备为执行主体并区分外部只读观察
- **反向拒绝**：显式链接不存在、多本地控制端并存或缺少通道时不回退演示球机、不擅自选首台设备或 C1；仅存在于 pending 配置的协议、外部控制端主动动作或离开授权实验室后的故障计划均被拦截
- **适用边界**：OfflineSurefire XML 仅核对后端注册主体与配对预检 JUnit；前端 Vitest 与浏览器离线回放须单独验收且独立 QA 尚未签收
- **关联 JUnit 证据**：`io.github.lunasaw.devicesimulator.v2.lab.RegistrationActorTest#webRegistrationUsesTheLocalDeviceAsActorAndTheUpperAsPeer` ×2；`io.github.lunasaw.devicesimulator.v2.lab.RelationFilterTest#unboundQuickPairRequiresExplicitChoiceAndUsesTheContractConflictCode` ×1；`io.github.lunasaw.devicesimulator.v2.lab.PeerLabRegressionTest#capabilitiesRequireAnExplicitChannelAndAllowABoundLocalPair` ×1；`io.github.lunasaw.devicesimulator.v2.lab.PeerLabRegressionTest#invalidQuickPairNeverCreatesACounterpart` ×5；前端单测（独立 Vitest）：`web/tests/unit/lab-pairing-permissions.spec.ts`、`web/tests/unit/peer-lab-regression.spec.ts`、`web/tests/unit/peer-lab-offline.spec.ts`

<a id="tc-pl-019"></a>

### TC-PL-019 · 预览租约归属、撤权清理、并发无死锁与恢复围栏

- **模块 / 阶段 / 状态**：`PAIR` · Phase 1 · 已实现，待独立 QA
- **适用路径**：C1、C2、C3、C4、C5、C6、C7a、C7b、C8
- **rc.4 操作**：`openPreview`、`preview`、`previewContent`、`previewLease`、`closeLab`、`stopSession`、`subscribe`、`subscriptionControl`、`restore`
- **主要实现**：`src/main/java/io/github/lunasaw/devicesimulator/v2/lab/PreviewService.java`
- **正向验收**：省略 labId 的会话预览自动继承所属视图/实验室并随属主释放；租约按秒到期与显式释放先等网关确认且至多成功释放一次，释放失败转入可重试 RELEASE_PENDING；设备通道移除或停用时于设备锁外回收 LOCAL 预览；撤权、订阅到期、恢复围栏与并发开闭实验室无互锁
- **反向拒绝**：跨视图不得读取或释放他人预览；释放失败期间拒绝续租与读取内容；迟到读取在视图关闭后丢弃；过期或已撤权订阅不可续期复活，恢复操作不可覆盖未完成清理或重发旧属主结果
- **适用边界**：仅覆盖隔离预览网关与内存锁序回归，不含真实浏览器 MSE/fMP4 播放解码
- **关联 JUnit 证据**：`io.github.lunasaw.devicesimulator.v2.lab.LabCleanupRegressionTest#aReaderReleaseFailureMustBeRetriedBeforeReportingReleased` ×1；`io.github.lunasaw.devicesimulator.v2.lab.LabCleanupRegressionTest#authoritativeLocalExpiryMustRetireMediaSubscriptionsAndPreviews` ×1；`io.github.lunasaw.devicesimulator.v2.lab.LabCleanupRegressionTest#canonicalSubscriptionIsRevoked` ×1；`io.github.lunasaw.devicesimulator.v2.lab.LabCleanupRegressionTest#changedBindingGbIdMustRetireOldSessionAndBeVisible` ×1；`io.github.lunasaw.devicesimulator.v2.lab.LabCleanupRegressionTest#closeAndStopMustReleaseTheSameReaderOnlyOnce` ×1；`io.github.lunasaw.devicesimulator.v2.lab.LabCleanupRegressionTest#elapsedSubscriptionCannotRenewOrRemainActive` ×1；`io.github.lunasaw.devicesimulator.v2.lab.LabCleanupRegressionTest#exceptionAfterGatewayStartCannotLeaveAnOrphan` ×1；`io.github.lunasaw.devicesimulator.v2.lab.LabCleanupRegressionTest#expiredPreviewMustDisappearFromLabAndFreeItsReader` ×1；`io.github.lunasaw.devicesimulator.v2.lab.LabCleanupRegressionTest#failedRevocationCleanupCanBeRetriedWithoutRenewingTheLease` ×1；`io.github.lunasaw.devicesimulator.v2.lab.LabCleanupRegressionTest#labSessionPreviewWithoutOptionalLabIdMustStillCloseWithItsOwner` ×1；`io.github.lunasaw.devicesimulator.v2.lab.LabCleanupRegressionTest#localPreviewMustRetireWhenItsConfiguredChannelDisappears` ×1；`io.github.lunasaw.devicesimulator.v2.lab.LabCleanupRegressionTest#newLocalLeaseDoesNotAuthorizeReplayOnThePreviousLease` ×1；`io.github.lunasaw.devicesimulator.v2.lab.LabCleanupRegressionTest#pendingSceneCleanupCannotRemoveTheOnlyRetryPath` ×1；`io.github.lunasaw.devicesimulator.v2.lab.LabCleanupRegressionTest#pendingStopAfterConcurrentRevocationNeedsARecoverableReceipt` ×1；`io.github.lunasaw.devicesimulator.v2.lab.LabCleanupRegressionTest#renewalReplyCannotResurrectRevokedLease` ×1；`io.github.lunasaw.devicesimulator.v2.lab.LabCleanupRegressionTest#restoreCannotRepublishPlayResultFromClearedOwner` ×1；`io.github.lunasaw.devicesimulator.v2.lab.LabCleanupRegressionTest#restoreMustNotForgetPendingGatewayCleanup` ×1；`io.github.lunasaw.devicesimulator.v2.lab.LabCleanupRegressionTest#revocationDuringMediaStartDiscardsLateResult` ×1；`io.github.lunasaw.devicesimulator.v2.lab.LabCleanupRegressionTest#revokePlanMustShowAffectedSession` ×1；`io.github.lunasaw.devicesimulator.v2.lab.LabCleanupRegressionTest#subscriptionBySharedCodeIsRevokedWithCanonicalChannel` ×1；`io.github.lunasaw.devicesimulator.v2.lab.LabRegistrationConcurrencyTest#openLabAndUnregisterMustFinishWithoutMonitorCycle` ×1；`io.github.lunasaw.devicesimulator.v2.lab.PreviewLeaseRegressionTest#concurrentExpiryReapAndCloseReleaseTheReaderOnlyOnce` ×1；`io.github.lunasaw.devicesimulator.v2.lab.PreviewLeaseRegressionTest#contentReturningAfterViewClosureIsDiscarded` ×1；`io.github.lunasaw.devicesimulator.v2.lab.PreviewLeaseRegressionTest#detachedLocalPreviewRejectsAMissingChannelBeforeReadingOrRenewing` ×1；`io.github.lunasaw.devicesimulator.v2.lab.PreviewLeaseRegressionTest#disabledLocalChannelRetiresPreviewBeforeReadOrRenew` ×1；`io.github.lunasaw.devicesimulator.v2.lab.PreviewLeaseRegressionTest#expiryCannotReportReleasedUntilTheGatewayConfirms` ×1；`io.github.lunasaw.devicesimulator.v2.lab.PreviewLeaseRegressionTest#failedExplicitReleaseCanBeReplayedByGetPreviewAndOnlyReleasesOnce` ×1；`io.github.lunasaw.devicesimulator.v2.lab.PreviewLeaseRegressionTest#failedReleaseCannotBeRenewedOrConsumedAndCanBeRetried` ×1；`io.github.lunasaw.devicesimulator.v2.lab.PreviewLeaseRegressionTest#labReadAloneDropsDisconnectedPreviewAndSchedulesRelease` ×1；`io.github.lunasaw.devicesimulator.v2.lab.PreviewLeaseRegressionTest#releaseLocalIsIdempotentScopesByChannelAndRetriesAfterFailure` ×1；`io.github.lunasaw.devicesimulator.v2.lab.PreviewLeaseRegressionTest#renewMovesTheDeadlineAndExpiryIsFinalAtTheAdvertisedSecond` ×1；`io.github.lunasaw.devicesimulator.v2.lab.PreviewOwnershipTest#gbPreviewWithoutLabIdInheritsOwnerAndNeverReleasesOnCrossViewAttempt` ×2；`io.github.lunasaw.devicesimulator.v2.lab.PreviewOwnershipTest#onvifPreviewInheritsSessionOwnerAndRejectsOtherViews` ×2

<a id="tc-pl-020"></a>

### TC-PL-020 · C1 本地国标报警授权映射、真实线缆证据与只读保护

- **模块 / 阶段 / 状态**：`UPPER` · Phase 1 · 已实现，待独立 QA
- **适用路径**：C1
- **rc.4 操作**：`alarm`、`alarms`、`registrations`、`timeline`
- **主要实现**：`src/main/java/io/github/lunasaw/devicesimulator/v2/domain/PhysicalStateService.java`
- **正向验收**：仅向有效注册、同代且已授权该通道的本地上级投递报警，XML 使用授权共享编码与注册来源身份；按真实 UDP 响应区分 CONFIRMED、UNCONFIRMED 与 FAILED，重传去重并准确更新上级报警计数；传给网关的绑定快照与设备状态隔离
- **反向拒绝**：网关无投递证据时保持本地记录不伪造 SENT；显式空授权、未共享通道、注销/旧代绑定、上级重启、底层发包异常与 486 拒绝均不冒充成功或增加上级计数；冒用其他已注册设备或上级 serverId 的报警被拒
- **适用边界**：仅覆盖 Phase 1 本地 C1 内存 UDP 报警投递与授权保护，不含 Phase 3 下级报警代理
- **关联 JUnit 证据**：`io.github.lunasaw.devicesimulator.v2.adapter.LocalGbAlarmDeliveryTest#aRestartedUpperCannotInheritThePreviousSendSession` ×1；`io.github.lunasaw.devicesimulator.v2.adapter.LocalGbAlarmDeliveryTest#anAlarmAddressedToAnotherRegisteredDeviceIsRejectedByTheUpper` ×1；`io.github.lunasaw.devicesimulator.v2.adapter.LocalGbAlarmDeliveryTest#directGatewayCallsStillRequireTheCurrentBindingAndGrant` ×5；`io.github.lunasaw.devicesimulator.v2.adapter.LocalGbAlarmDeliveryTest#explicitBusyRejectionRecordsFailedDeliveryAndDoesNotIncrementUpperCount` ×1；`io.github.lunasaw.devicesimulator.v2.adapter.LocalGbAlarmDeliveryTest#explicitEmptyOrUnrelatedGrantDoesNotDiscloseC1` ×2；`io.github.lunasaw.devicesimulator.v2.adapter.LocalGbAlarmDeliveryTest#failedDatagramSendHasNoSendTimestampOrConfirmation` ×1；`io.github.lunasaw.devicesimulator.v2.adapter.LocalGbAlarmDeliveryTest#gatewayReceivesDetachedBindingSnapshots` ×1；`io.github.lunasaw.devicesimulator.v2.adapter.LocalGbAlarmDeliveryTest#missingGatewayEvidenceStaysLocalEvenWhenTheBindingIsRegistered` ×1；`io.github.lunasaw.devicesimulator.v2.adapter.LocalGbAlarmDeliveryTest#previousDeviceGenerationCannotSendThroughReusedBindingId` ×1；`io.github.lunasaw.devicesimulator.v2.adapter.LocalGbAlarmDeliveryTest#receiptAtTheUpperCannotReplaceTheMatchingFinalResponse` ×5；`io.github.lunasaw.devicesimulator.v2.adapter.LocalGbAlarmDeliveryTest#unregisteredBindingDoesNotSendThroughTriggerOrDirectCall` ×1；`io.github.lunasaw.devicesimulator.v2.adapter.LocalGbAlarmDeliveryTest#unrelatedOrIncompleteAdapterResultsCannotBecomeDeliveryEvidence` ×4；`io.github.lunasaw.devicesimulator.v2.adapter.LocalGbAlarmDeliveryTest#unsharedBindingsAreRemovedBeforeEitherGatewayRuns` ×1；`io.github.lunasaw.devicesimulator.v2.adapter.LocalGbAlarmDeliveryTest#usesTheSharedChannelCodeAndRegisteredFromAndCountsOnceOnRetry` ×2

<a id="tc-pl-021"></a>

### TC-PL-021 · C7a 本地 ONVIF Profile 绑定、通道对应与代次隔离

- **模块 / 阶段 / 状态**：`ONVIF` · Phase 1 · 已实现，待独立 QA
- **适用路径**：C7a
- **rc.4 操作**：`query`、`queryResult`、`capabilities`、`remotePtz`、`play`
- **主要实现**：`src/main/java/io/github/lunasaw/devicesimulator/v2/adapter/LocalOnvifProfiles.java`
- **正向验收**：本地 ONVIF 客户端查询 Profiles 后按场景、客户端、设备、双方代次及明确通道绑定唯一 Profile token，云台、录像查询、流地址与点播均沿所选通道与子码流执行，不受显示名称变更干扰
- **反向拒绝**：未授权服务、非法/未发布/重复 token、跨通道错配、停机客户端省略 token、迟到回复与设备注销后复用端点均被拒绝且不保留旧授权或泄露凭据
- **适用边界**：仅覆盖本地 C7a Profile 解析与隔离控制，外部 C7b/C8 SOAP/RTSP 归于 ONVIF 专项
- **关联 JUnit 证据**：`io.github.lunasaw.devicesimulator.v2.adapter.LocalOnvifProfileTest#bareTokensUseThePublishedPrimaryChannelWithoutAssumingC1OrQueryOrder` ×1；`io.github.lunasaw.devicesimulator.v2.adapter.LocalOnvifProfileTest#capabilityAndDispatchUseTheLabSelectionWithoutChangingTheRequest` ×1；`io.github.lunasaw.devicesimulator.v2.adapter.LocalOnvifProfileTest#channelAndProfileMustMatchBeforeControlOrReadingAStream` ×3；`io.github.lunasaw.devicesimulator.v2.adapter.LocalOnvifProfileTest#deniedRestartCannotDisplaceLocalClient` ×1；`io.github.lunasaw.devicesimulator.v2.adapter.LocalOnvifProfileTest#deniedSceneOrNetworkNeverStartsProfileDiscovery` ×1；`io.github.lunasaw.devicesimulator.v2.adapter.LocalOnvifProfileTest#displayNameChangesDoNotChangeTheSelectedStream` ×1；`io.github.lunasaw.devicesimulator.v2.adapter.LocalOnvifProfileTest#duplicateTokensAreNotDistinctAuthorizedProfiles` ×1；`io.github.lunasaw.devicesimulator.v2.adapter.LocalOnvifProfileTest#failedSoapRefreshCannotLeakCredentialsOrReuseAnEarlierGrant` ×1；`io.github.lunasaw.devicesimulator.v2.adapter.LocalOnvifProfileTest#invalidOrUnpublishedTokensCannotLeaveAnEarlierGrantInPlace` ×6；`io.github.lunasaw.devicesimulator.v2.adapter.LocalOnvifProfileTest#lateProfileReplyCannotAuthorizeAReplacementDevice` ×1；`io.github.lunasaw.devicesimulator.v2.adapter.LocalOnvifProfileTest#lateStatusCannotReadPresetsFromANewDevice` ×1；`io.github.lunasaw.devicesimulator.v2.adapter.LocalOnvifProfileTest#localProfileIsAvailableAfterSuccessfulProfilesQuery` ×1；`io.github.lunasaw.devicesimulator.v2.adapter.LocalOnvifProfileTest#profileQueryUsesActualChannelsEvenWhenALabChannelAndDisplayNamesDisagree` ×1；`io.github.lunasaw.devicesimulator.v2.adapter.LocalOnvifProfileTest#ptzStreamAndMediaUseTheSameExplicitSecondaryChannelSubstream` ×1；`io.github.lunasaw.devicesimulator.v2.adapter.LocalOnvifProfileTest#recordingQueryAndReplayOnlyUseTheSelectedProfilesChannel` ×3；`io.github.lunasaw.devicesimulator.v2.adapter.LocalOnvifProfileTest#scopeIncludesSceneClientDeviceAndBothRuntimeGenerations` ×1；`io.github.lunasaw.devicesimulator.v2.adapter.LocalOnvifProfileTest#staleSetupReleasesOnlyItsReaderBeforePublishingMedia` ×1；`io.github.lunasaw.devicesimulator.v2.adapter.LocalOnvifProfileTest#stoppedClientCannotPlayByDroppingItsProfileToken` ×1；`io.github.lunasaw.devicesimulator.v2.adapter.LocalOnvifProfileTest#unauthorizedMediaServiceIsNeverAskedForProfiles` ×2；`io.github.lunasaw.devicesimulator.v2.adapter.LocalOnvifProfileTest#unregisteringADeviceDiscardsProfilesEvenWhenTheEndpointIsReused` ×1；`io.github.lunasaw.devicesimulator.v2.adapter.LocalOnvifProfileTest#wrongStreamAddressCannotBeReturnedOrPlayed` ×1

## Phase 2A

<a id="tc-pl-022"></a>

### TC-PL-022 · 动态外部注册生命周期、三互斥国标直连与幂等保存

- **模块 / 阶段 / 状态**：`LEASE` · Phase 2A · 已实现，待独立 QA
- **适用路径**：C2、C3、C5、C6
- **rc.4 操作**：`createPeer`、`configurePeer`、`deletePeer`、`registrations`、`openLab`、`registration`
- **主要实现**：`src/main/java/io/github/lunasaw/devicesimulator/v2/peer/PeerService.java`
- **正向验收**：外部 GB_* 支持 targetRef、获准 address(ip, port) 与被动 (gbId, upperPeerId) 三互斥配置，设备可向直连外部上级注册；动态注册临时目标 (dyn-*) 可带明确 managedRole 进入对应上级实验室且不自动持久化；createPeer 携带 registrationRef 幂等保存为外部引用并在注册表转为 EXTERNAL_PEER，同号跨上级隔离且过期重注册发新租约
- **反向拒绝**：禁止靠编码前缀/IP 猜测角色、跨上级复用动态租约、通配或未授权直连 IP、三分支混用及删除仍被被动引用的本地上级；角色冲突、多候选或过期租约保存被拒；复制、导入、备份恢复绝不复活旧租约
- **适用边界**：仅覆盖隔离内存 UDP 与部署策略验证，不含跨公网/外网真实设备联调
- **关联 JUnit 证据**：`io.github.lunasaw.devicesimulator.v2.lab.DynamicLeaseAndExternalGbTest#allowPrivatePermitsPrivateDirectIpWhileStillForbiddingWildcardAndPublicAndDirectExternalDeviceMatchesSource` ×1；`io.github.lunasaw.devicesimulator.v2.lab.DynamicLeaseAndExternalGbTest#backupRestoreNeverResurrectsLiveLeaseAndPassiveUpperCannotBeDeletedWhileReferenced` ×1；`io.github.lunasaw.devicesimulator.v2.lab.DynamicLeaseAndExternalGbTest#dynamicTargetRequiresExplicitRoleCannotSwitchUpperAndBrowsingDoesNotPersist` ×1；`io.github.lunasaw.devicesimulator.v2.lab.DynamicLeaseAndExternalGbTest#expiredLeaseReRegistrationIssuesNewLeaseAndOldLabCannotSilentlyRedirect` ×1；`io.github.lunasaw.devicesimulator.v2.lab.DynamicLeaseAndExternalGbTest#externalGbDirectAddressValidationEditMutualExclusivityAndDeviceRegistration` ×1；`io.github.lunasaw.devicesimulator.v2.lab.DynamicLeaseAndExternalGbTest#idempotentSaveOfDynamicRegistrationConflictExpiryHistoryAndCopyRestoreIsolation` ×1；`io.github.lunasaw.devicesimulator.v2.lab.DynamicLeaseAndExternalGbTest#sameDeviceGbIdIsolatedAcrossTwoLocalUppersAndIndependentExpiryAndSave` ×1

<a id="tc-pl-023"></a>

### TC-PL-023 · 多批 Catalog 汇集、租约目录缓存与 C3/C6 外部被管端控制

- **模块 / 阶段 / 状态**：`LEASE` · Phase 2A · 已实现，待独立 QA
- **适用路径**：C3、C6
- **rc.4 操作**：`query`、`queryResult`、`remotePtz`、`remoteDevice`、`registrations`
- **主要实现**：`src/main/java/io/github/lunasaw/devicesimulator/v2/adapter/LoopbackPeerProtocolGateway.java`
- **正向验收**：本地上级按 (upperPeerId, leaseId, generation, deviceGbId, SN) 依据 SumNum 汇集多批 Catalog 并去重，明确 SumNum=0 记 complete=true，写入当前租约目录缓存；C3/C6 外部已注册设备/下级可按有效 leaseId 接收查询与 PTZ 并提供按租约点播入口
- **反向拒绝**：缺批或超时保留已收项并记 complete=false；迟到批次或旧查询超时不可覆盖新目录；注销/过期/停机清空目录缓存；未公布通道控制与对外部目标 remoteDevice 一律拒绝
- **适用边界**：隔离内存 UDP 替身验证，真实外部设备兼容性需专项联调
- **关联 JUnit 证据**：`io.github.lunasaw.devicesimulator.v2.lab.DynamicLeaseAndExternalGbTest#c3AndC6ExternalManagedQueriesPtzChannelGuardRemoteDeviceDeniedAndInviteForLease` ×1；`io.github.lunasaw.devicesimulator.v2.lab.DynamicLeaseAndExternalGbTest#concurrentOlderCatalogTimeoutCannotOverwriteNewerCompletedCatalog` ×1；`io.github.lunasaw.devicesimulator.v2.lab.DynamicLeaseAndExternalGbTest#multiBatchCatalogAggregationEmptyMissingBatchLateBatchAndClearOnUnregister` ×1

<a id="tc-pl-024"></a>

### TC-PL-024 · 外部入站操作/会话归属、授权本地 UDP 收发与 §8.3 双向断言

- **模块 / 阶段 / 状态**：`IN` · Phase 2A · 已实现，待独立 QA
- **适用路径**：C1、C2、C3、C6
- **rc.4 操作**：`play`、`stopSession`、`session`、`sessions`、`operation`、`byRequest`、`timeline`、`extract`
- **主要实现**：`src/main/java/io/github/lunasaw/devicesimulator/v2/lab/LabService.java`
- **正向验收**：外部入站 INVITE 创建 EXTERNAL_INBOUND 系统操作与会话，零/多视图共享同一事实且省略任意 labId 绑定；重传幂等去重、ACK 前静默、ACK 后 ACTIVE 实报发送统计并标记外部接收 receiverObservation=UNAVAILABLE 与 extract(PLATFORM/EXTERNAL)；C3/C6 本地接收端按上级获准 bindIp 实收 PS/RTP 与 DEMUX 且不伪造解码
- **反向拒绝**：外部上级视图主动 play 返回 422 ROLE_MISMATCH；早期 CANCEL 与 ACK 超时释放预留，已成立对话忽略迟到 CANCEL；未获准 SDP 目标、错源/未注册/未授权/旧代请求一律拒绝；BYE、撤权与停机幂等释放
- **适用边界**：内置 UDP 隔离回环与内存统计验证，不含 ZLM 引擎或真实浏览器解码呈现
- **关联 JUnit 证据**：`io.github.lunasaw.devicesimulator.v2.adapter.V2LoopbackProtocolClosedLoopTest#externalUpperRoleMismatchAndRealInboundInviteAckBye` ×1；`io.github.lunasaw.devicesimulator.v2.lab.InboundSessionAndUdpMediaTest#ackTimeoutEndsNegotiatingReservationAndReleasesSocket` ×1；`io.github.lunasaw.devicesimulator.v2.lab.InboundSessionAndUdpMediaTest#c3ExternalRegisteredDeviceMediaUsesUpperBindIpAndRecordsRealFirstPacketAndDemuxWithoutFakeDecode` ×1；`io.github.lunasaw.devicesimulator.v2.lab.InboundSessionAndUdpMediaTest#earlyCancelReleasesReservationWhileLateCancelAfterAckNeverStopsActiveSession` ×1；`io.github.lunasaw.devicesimulator.v2.lab.InboundSessionAndUdpMediaTest#inviteRetransmissionIsIdempotentAndNeverCreatesDuplicateOperationOrSession` ×1；`io.github.lunasaw.devicesimulator.v2.lab.InboundSessionAndUdpMediaTest#section83ExternalUpperPlayRejectedAndRealInboundInviteAckByePlusMessagesAndExtract` ×1；`io.github.lunasaw.devicesimulator.v2.lab.InboundSessionAndUdpMediaTest#unauthorizedSdpDestinationRejectedWithNoSessionAndNoMediaSent` ×1；`io.github.lunasaw.devicesimulator.v2.lab.InboundSessionAndUdpMediaTest#wrongSourceUnregisteredStaleGenRejectedAndByeRevokeDeviceStopReleaseIdempotently` ×1；`io.github.lunasaw.devicesimulator.v2.lab.InboundSessionAndUdpMediaTest#zeroLabAndMultiLabExternalInboundInviteShareSingleFactWithoutArbitraryLabBinding` ×1

<a id="tc-pl-025"></a>

### TC-PL-025 · Web2 双栏自适应实验室、外部国标直连与动态注册交互

- **模块 / 阶段 / 状态**：`WEB2` · Phase 2A · 已实现，待独立 QA
- **适用路径**：C1、C2、C3、C4、C5、C6、C7a、C7b、C8
- **rc.4 操作**：`createPeer`、`configurePeer`、`registrations`、`openLab`、`labView`、`session`、`sessions`、`previewLease`、`closeLab`、`stopSession`
- **主要实现**：`web/src/views/lab/ProtocolLabView.vue`
- **正向验收**：前端开放外部 GB 三互斥表单与上级详情动态注册选角色入实验/幂等保存引用；新建配对弹窗按 4 组左栏分组过滤 9 条合法路径；双栏按角色与来源自适应渲染可操作与仅观察面板，外部主控隐藏代发并展示 EXTERNAL_INBOUND 会话；媒体页按精确 sessionId 回读并用 AbortController/请求代次取消旧请求
- **反向拒绝**：未选角色禁止动态项入实验或保存；动态项锁定所属上级防跨上级复用；非法地址与互斥字段混填拦截；切标签/切通道迟到响应不覆盖当前视图
- **适用边界**：OfflineSurefire XML 核对后端动态租约与入站会话 JUnit，前端 410 单测与 10 项双视口离线回放在 web/ 单独核验
- **关联 JUnit 证据**：`io.github.lunasaw.devicesimulator.v2.lab.DynamicLeaseAndExternalGbTest#dynamicTargetRequiresExplicitRoleCannotSwitchUpperAndBrowsingDoesNotPersist` ×1；`io.github.lunasaw.devicesimulator.v2.lab.DynamicLeaseAndExternalGbTest#idempotentSaveOfDynamicRegistrationConflictExpiryHistoryAndCopyRestoreIsolation` ×1；`io.github.lunasaw.devicesimulator.v2.lab.InboundSessionAndUdpMediaTest#zeroLabAndMultiLabExternalInboundInviteShareSingleFactWithoutArbitraryLabBinding` ×1；前端单测（独立 Vitest）：`web/tests/unit/web2-lab-adaptive.spec.ts`、`web/tests/unit/peer-lab-regression.spec.ts`、`web/tests/unit/lab-pairing-permissions.spec.ts`

## Phase 2B

<a id="tc-pl-026"></a>

### TC-PL-026 · 可选 ZLM 媒体引擎 UDP/TCP 被动/TCP 主动协商与资源归属

- **模块 / 阶段 / 状态**：`ZLM` · Phase 2B · 已实现，待独立 QA
- **适用路径**：C1、C3、C4、C6
- **rc.4 操作**：`play`、`stopSession`、`session`、`sessions`、`capabilities`
- **主要实现**：`src/main/java/io/github/lunasaw/devicesimulator/v2/adapter/ZlmMediaBridge.java`
- **正向验收**：默认保持内置 UDP 引擎，显式配置 v2.media.engine=zlm 及获准 apiUrl/secret/mediaIp 后支持 UDP(tcp_mode=0)、TCP 被动(tcp_mode=1) 与 TCP 主动(tcp_mode=2) 收流协商；TCP 主动严格从应答 SDP 解析 c=/m= 并二次校验 DeploymentPolicy 后调用 connectRtpServer；按唯一 stream_id 元组关闭并验证释放，SIGNAL_ONLY 不分配端口
- **反向拒绝**：配置缺失、未授权 mediaIp/apiUrl 或 ZLM 不可达拒绝且不静默回退 builtin；重复键 -300 不误关他人流；同向 SDP 冲突或越界应答目标拒绝且不调 connectRtpServer；旧代迟到 Hook 不关闭新会话；closeRtpServer 失败记 cleanup.remaining 并可幂等重试而不重发 BYE；v2.zlm.secret 全链路不泄漏
- **适用边界**：使用进程内隔离 HTTP 桩与回环 SIP 替身验证，未启动真实 ZLM 容器或跨机外网流量
- **关联 JUnit 证据**：`io.github.lunasaw.devicesimulator.v2.adapter.ZlmMediaEngineTest#closeFailureRecordsRemainingAndRetryStopOnlyRetriesCloseWithoutResendingBye` ×1；`io.github.lunasaw.devicesimulator.v2.adapter.ZlmMediaEngineTest#conflictSetupAndUnauthorizedAnswerTargetRejectBeforeConnectAndCleanUpDialog` ×1；`io.github.lunasaw.devicesimulator.v2.adapter.ZlmMediaEngineTest#engineSwitchOnlyAffectsSubsequentSessionsAndExternalReceiverNeverUsesLocalZlm` ×1；`io.github.lunasaw.devicesimulator.v2.adapter.ZlmMediaEngineTest#matchingPassiveRtpServerTimeoutHookWakesWaitAndReleasesOnlyThatStream` ×1；`io.github.lunasaw.devicesimulator.v2.adapter.ZlmMediaEngineTest#openDuplicateNeverClosesForeignStreamAndConnectFailuresOrOfflineNeverClaimSuccess` ×1；`io.github.lunasaw.devicesimulator.v2.adapter.ZlmMediaEngineTest#staleGenerationLateHooksNeverCloseOrMutateCurrentGenerationSession` ×1；`io.github.lunasaw.devicesimulator.v2.adapter.ZlmMediaEngineTest#zlmBridgeClassifiesAllHttpAndZlmErrorCodesAndEnforcesConnectAndListGuards` ×1；`io.github.lunasaw.devicesimulator.v2.adapter.ZlmMediaEngineTest#zlmConfigMissingOrUnauthorizedIsRejectedWithoutFallingBackToBuiltin` ×1；`io.github.lunasaw.devicesimulator.v2.adapter.ZlmMediaEngineTest#zlmSecretNeverAppearsInUrlsTimelineSessionsErrorsExtractOrLogs` ×1；`io.github.lunasaw.devicesimulator.v2.adapter.ZlmMediaEngineTest#zlmTcpActiveConnectsToReauthorizedAnswerSdpNotSipSourceOrOfferPort` ×1；`io.github.lunasaw.devicesimulator.v2.adapter.ZlmMediaEngineTest#zlmTcpPassiveNormalAndNoConnectTimeoutNeverCallsConnectRtpServer` ×1；`io.github.lunasaw.devicesimulator.v2.adapter.ZlmMediaEngineTest#zlmUdpNegotiationAndSignalOnlyNeverCallConnectOrLeakLease` ×1

<a id="tc-pl-027"></a>

### TC-PL-027 · 诚实五阶段媒体证据、DEMUX 附加观测与解码/呈现防冒充

- **模块 / 阶段 / 状态**：`MEDIA` · Phase 2B · 已实现，待独立 QA
- **适用路径**：C1、C2、C3、C4、C5、C6
- **rc.4 操作**：`play`、`session`、`timeline`、`evidence`
- **主要实现**：`src/main/java/io/github/lunasaw/devicesimulator/v2/adapter/LoopbackMediaSessionGateway.java`
- **正向验收**：沿用 SIGNAL/SEND/FIRST_PACKET/DECODE/PRESENT 五阶段枚举，以 Evidence.checkpoint=DEMUX 附加记录完整编码单元与轨道解析；仅真实解码观测器输出完整帧记 DECODE=SUCCEEDED，仅播放器匹配呈现记 PRESENT=SUCCEEDED，损坏帧解码报错记 DECODE=FAILED
- **反向拒绝**：禁止以固定计数、连接存在、仅 getMediaInfo tracks 统计或非 IDR 切片冒充 DECODE/PRESENT 成功；仅有轨道统计时 DECODE/PRESENT 保持 UNCONFIRMED 且省略 decodedFrames；完整窗口确为零包记 FIRST_PACKET=TIMEOUT 且后续 NOT_STARTED
- **适用边界**：隔离观测器与合成媒体单元验证，不含真实硬件解码或浏览器播放器实测
- **关联 JUnit 证据**：`io.github.lunasaw.devicesimulator.v2.adapter.ZlmMediaEngineTest#tracksOnlyKeepsDecodeAndPresentUnconfirmedAndObserversDriveHonestDecodeAndPresent` ×1；`io.github.lunasaw.devicesimulator.v2.adapter.MediaSessionEvidenceTest#completeEmptyWindowTimesOutOnlyOnTheReceiver` ×1

## Phase 3

<a id="tc-pl-028"></a>

### TC-PL-028 · 本地模拟下级多上级级联、per-upper 授权映射与撤权隔离

- **模块 / 阶段 / 状态**：`LOWER` · Phase 3 · 已实现，待独立 QA
- **适用路径**：C4、C5
- **rc.4 操作**：`createPeer`、`configurePeer`、`applyPeer`、`peerPower`、`lowerRegistration`、`registrations`、`query`、`queryResult`、`remotePtz`、`subscribe`、`subscriptionControl`、`alarm`、`play`、`stopSession`
- **主要实现**：`src/main/java/io/github/lunasaw/devicesimulator/v2/adapter/LoopbackPeerProtocolGateway.java`
- **正向验收**：支持本地 GB_LOWER 绑定多个本地/外部 GB_UPPER，按稳定 bindingId 与 per-upper grants 独立维护对外共享编码、认证身份、注册、心跳、Catalog、DeviceInfo/Status、PTZ、录像列表、SUBSCRIBE/NOTIFY、源通道报警映射转发与并行媒体会话；缺省 grants 继承全部共享通道而显式空数组零授权；对外部上级 C5 保持诚实 lastAck 与 EXTERNAL_INBOUND 证据
- **反向拒绝**：禁止重复 sharedSources/grants/同上级共享码冲突与悬空源通道引用；跨上级共享码与授权互不干扰；未授权、空授权、未注册、错源/错上级编码及旧代请求全部拒绝且不泄漏报警；撤销/注销/取消单个上级仅回收该上级对话、订阅与会话而不影响其他上级
- **适用边界**：隔离回环 UDP 上级与外部上级替身验证，真实第三方国标平台联调未执行
- **关联 JUnit 证据**：`io.github.lunasaw.devicesimulator.v2.lab.LowerCascadeMultiUpperTest#c5ExternalUpperHonestLastAckInboundCatalogPtzInviteAckByeAndIsolatedRevocation` ×1；`io.github.lunasaw.devicesimulator.v2.lab.LowerCascadeMultiUpperTest#c5TargetRefExternalUpperRegistrationWithDigestAndUnregisterIsolation` ×1；`io.github.lunasaw.devicesimulator.v2.lab.LowerCascadeMultiUpperTest#configValidationRejectsDuplicatesDanglingSourcesAndSameBindingCodeCollisionsWhileIsolatingAcrossUppers` ×1；`io.github.lunasaw.devicesimulator.v2.lab.LowerCascadeMultiUpperTest#dualUpperAcceptanceScenarioCatalogPtzRecordingsParallelMediaSubscriptionsAndIsolatedRevocation` ×1；`io.github.lunasaw.devicesimulator.v2.lab.LowerCascadeMultiUpperTest#inboundWrongSourceWrongServerIdUnregisteredAndStaleGenerationRejected` ×1；`io.github.lunasaw.devicesimulator.v2.lab.LowerCascadeMultiUpperTest#omittedGrantsInheritsAllVsExplicitEmptyGrantsZeroChannelsAndStableBindingIdOnReorder` ×1；`io.github.lunasaw.devicesimulator.v2.lab.LowerCascadeMultiUpperTest#sourceAlarmForwardsPerUpperSharedCodeWithoutLeakingToUngrantedEmptyOrUnregisteredUppers` ×1

<a id="tc-pl-029"></a>

### TC-PL-029 · RFC 3261 SIP-over-TCP 分帧、服务端/客户端隔离与媒体传输解耦

- **模块 / 阶段 / 状态**：`TCP` · Phase 3 · 已实现，待独立 QA
- **适用路径**：C1、C2、C3、C4、C5、C6
- **rc.4 操作**：`configurePeer`、`peerPower`、`registration`、`registrations`、`query`、`play`、`stopSession`
- **主要实现**：`src/main/java/io/github/lunasaw/devicesimulator/v2/adapter/SipTcpTransport.java`
- **正向验收**：按 RFC 3261 Content-Length 严格按字节切分粘包/半包/UTF-8 包体与 CRLF 保活；本地 TCP 上级与设备完整闭环注册、目录、PTZ、点播与停播且同连接回包，支持与独立 UDP 媒体共存及同端口 UDP/TCP 并存；支持断线检测、显式重连分配新 connectionId 及外部 TCP 上级直连
- **反向拒绝**：拒绝缺失/负数/重复/超长/畸形 Content-Length 并关闭异常连接；TCP 客户端出站强制校验 DeploymentPolicy；UDP 与 TCP 传输混配在控制面与协议层均拒绝且禁止静默降级；上级重启或客户端重连后旧代与旧连接回调严格丢弃
- **适用边界**：进程内回环 TCP 套接字与隔离外部 TCP 上级替身验证，不含真实广域网 NAT/防火墙长连接实测
- **关联 JUnit 证据**：`io.github.lunasaw.devicesimulator.v2.adapter.SipTcpTransportAndSignalingTest#c4LocalGbLowerSipTcpClosedLoopWithSamePortUdpCoexistenceAndNoGhostRows` ×1；`io.github.lunasaw.devicesimulator.v2.adapter.SipTcpTransportAndSignalingTest#framerHandlesByteByByteSplitHeadersSplitBodiesAndUtf8ByteLength` ×1；`io.github.lunasaw.devicesimulator.v2.adapter.SipTcpTransportAndSignalingTest#framerHandlesCoalescedStickyFramesCrlfKeepalivesAndCompactContentLength` ×1；`io.github.lunasaw.devicesimulator.v2.adapter.SipTcpTransportAndSignalingTest#framerRejectsMissingNegativeDuplicateMalformedAndOversizedContentLength` ×1；`io.github.lunasaw.devicesimulator.v2.adapter.SipTcpTransportAndSignalingTest#fullSipTcpSignalingClosedLoopWithIndependentUdpMediaAndPortCoexistence` ×1；`io.github.lunasaw.devicesimulator.v2.adapter.SipTcpTransportAndSignalingTest#sipTcpClientReconnectIsolatesOldConnectionCallbacksAndSupportsExternalTcpUpper` ×1；`io.github.lunasaw.devicesimulator.v2.adapter.SipTcpTransportAndSignalingTest#tcpDisconnectDetectedAndExplicitReconnectRestoresSignalingWithNewConnectionId` ×1；`io.github.lunasaw.devicesimulator.v2.adapter.SipTcpTransportAndSignalingTest#tcpServerRepliesOnSameConnectionClosesMalformedPeerAndClientEnforcesDeploymentPolicy` ×1；`io.github.lunasaw.devicesimulator.v2.adapter.SipTcpTransportAndSignalingTest#udpAndTcpMismatchRejectedAtControlPlaneAndWireLevelWithoutSilentDowngrade` ×1；`io.github.lunasaw.devicesimulator.v2.adapter.SipTcpTransportAndSignalingTest#upperRestartGenerationIsolationDropsOldEventsAndPreventsStaleConnectionPollution` ×1

## ONVIF

<a id="tc-pl-030"></a>

### TC-PL-030 · ONVIF 本地/外部设备客户端能力、逐跳地址授权与 RTSP_TCP/UDP 闭环

- **模块 / 阶段 / 状态**：`ONVIF` · ONVIF · 已实现，待独立 QA
- **适用路径**：C7a、C7b
- **rc.4 操作**：`createPeer`、`configurePeer`、`peerPower`、`discover`、`openLab`、`query`、`queryResult`、`remotePtz`、`subscribe`、`subscriptionControl`、`play`、`stopSession`、`session`
- **主要实现**：`src/main/java/io/github/lunasaw/devicesimulator/v2/adapter/LoopbackPeerProtocolGateway.java`
- **正向验收**：支持本地 ONVIF_CLIENT 面向本地 ONVIF_DEVICE(C7a) 与外部 ONVIF_DEVICE(C7b, targetRef 或 address.ip+port+scheme) 完成发现、SOAP GetCapabilities/Services/Profiles/StreamUri、PTZ、PullPoint 订阅/续订/拉取/退订及 RTSP_TCP/RTSP_UDP 实收拉流与释放；C7a 保持与本地物理状态共享及多订阅/读者独立释放；逐跳二次校验 GetCapabilities/GetServices XAddr、GetStreamUri 与 PullPoint SubscriptionReference 的部署授权
- **反向拒绝**：禁止 address.host 误用(仅接受 address.ip 与 /address/ip)；SNAPSHOT_URI 诚实返回 UNSUPPORTED 不伪造快照地址；拒绝未授权外网跳转地址、鉴权失败、SOAP Fault 映射、跨设备 Profile token 越权、对外部设备调用本地物理控制或代控，且配置变更即时撤销旧外部会话且不泄漏 ONVIF 凭据
- **适用边界**：隔离回环进程内 ONVIF 设备替身与本地 RTSP 服务端验证，不含真实硬件 IPC 联调与硬件解码
- **关联 JUnit 证据**：`io.github.lunasaw.devicesimulator.v2.lab.OnvifExternalAndInboundTest#c7aLocalOnvifFullRegressionSharedPhysicalStateAndIndependentRelease` ×1；`io.github.lunasaw.devicesimulator.v2.lab.OnvifExternalAndInboundTest#c7bAddressRulesPerHopAuthorizationFaultAuthCrossDeviceAndRoleGuards` ×1；`io.github.lunasaw.devicesimulator.v2.lab.OnvifExternalAndInboundTest#c7bExternalOnvifDeviceFullLifecycleViaTargetRefAndDirectAddress` ×1

<a id="tc-pl-031"></a>

### TC-PL-031 · 本地 ONVIF 设备外部入站 SOAP/RTSP 观测、按读者独立释放与零代控守卫

- **模块 / 阶段 / 状态**：`ONVIF` · ONVIF · 已实现，待独立 QA
- **适用路径**：C8
- **rc.4 操作**：`openLab`、`labView`、`session`、`sessions`、`timeline`、`extract`、`play`、`query`、`remotePtz`、`subscribe`
- **主要实现**：`src/main/java/io/github/lunasaw/devicesimulator/v2/adapter/LoopbackRtspServer.java`
- **正向验收**：C8 外部 ONVIF_CLIENT 访问本地 ONVIF_DEVICE 时，实时记录外部入站 SOAP 与 RTSP 会话事实(EXTERNAL_INBOUND, receiverObservation=UNAVAILABLE, extract 归属 PLATFORM/EXTERNAL)，保持未归属客户端标识而不按来源 IP 猜测档案；多并发 RTSP 读者各自独立建立、观测与按读者 TEARDOWN 或租约超时独立释放，互不影响其他读者
- **反向拒绝**：外部 ONVIF_CLIENT 视图禁止代发 play/query/remotePtz/subscribe(返回 422 ROLE_MISMATCH)且零副作用；单个读者断连、TEARDOWN 或租约过期仅释放该读者会话与套接字，不影响并行活跃读者；保留主干传统 ONVIF 9 源 5 测未改
- **适用边界**：隔离回环 RTSP 客户端替身与进程内本地 ONVIF 设备验证，未启动外部 NVR/VMS 或真实播放器
- **关联 JUnit 证据**：`io.github.lunasaw.devicesimulator.v2.lab.OnvifExternalAndInboundTest#c8ExternalOnvifClientInboundObservationConcurrentReaderIsolationAndRoleGuards` ×1；`io.github.lunasaw.devicesimulator.v2.lab.OnvifExternalAndInboundTest#c8RtspReaderLeaseExpiryReleasesOnlyExpiredReader` ×1
