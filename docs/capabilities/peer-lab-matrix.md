# 模拟端角色与协议实验室能力矩阵（Peer / Lab）

由 [capabilities.yaml](../capabilities/capabilities.yaml) 顶层 `peer_lab` 生成，修改源后请重新生成。本视图与原 204 条设备 Mock 归档、27 组设备矩阵相互独立，不代表协议联调或独立 QA 签收。

当前共登记 **31** 项分阶段能力，关联 **500** 个去重 JUnit 测试方法（共 **835** 次离线调用）。验收任务与离线 XML 核对见[Peer/Lab 验收用例索引](../acceptance/peer-lab-cases.md)。

| 当前状态 | 条数 |
| --- | --- |
| 已实现，待独立 QA | 31 |

| 阶段 | 条数 |
| --- | --- |
| Phase 1 | 21 |
| Phase 2A | 4 |
| Phase 2B | 2 |
| Phase 3 | 2 |
| ONVIF | 2 |

| 路径 | 覆盖能力数 |
| --- | --- |
| C1 | 25 |
| C2 | 19 |
| C3 | 24 |
| C4 | 24 |
| C5 | 18 |
| C6 | 24 |
| C7a | 16 |
| C7b | 15 |
| C8 | 13 |

## Phase 1 · 21 项

| 编号与能力 | 模块 | 路径 | rc.4 操作 | 主要实现位置 | 状态 | 验收用例 |
| --- | --- | --- | --- | --- | --- | --- |
| `PL-001` 配对方向与非法组合拦截 | PAIR | C1、C2、C3、C4、C5、C6、C7a、C7b、C8 | `openLab`、`quickPair`、`labView`、`closeLab`、`queryResult`、`subscribe` | `src/main/java/io/github/lunasaw/devicesimulator/v2/lab/LabPairPolicy.java` | 已实现，待独立 QA | [TC-PL-001](../acceptance/peer-lab-cases.md#tc-pl-001)（11 方法 / 31 次） |
| `PL-002` 通道前置条件、外部主控禁代发与撤权隔离 | PAIR | C1、C2、C3、C4、C5、C6、C7a、C7b、C8 | `remotePtz`、`play`、`query`、`remoteDevice`、`subscribe`、`noteManualStep`、`extract`、`openPreview`、`previewLease`、`playbackControl`、`stopSession` | `src/main/java/io/github/lunasaw/devicesimulator/v2/lab/LabService.java` | 已实现，待独立 QA | [TC-PL-002](../acceptance/peer-lab-cases.md#tc-pl-002)（11 方法 / 48 次） |
| `PL-003` 关系方向投影、多维过滤与显式配对冲突 | PAIR | C1、C2、C3、C4、C5、C6、C7a、C7b、C8 | `relations`、`labs`、`sessions`、`subscriptions`、`quickPair` | `src/main/java/io/github/lunasaw/devicesimulator/v2/peer/RelationIndex.java` | 已实现，待独立 QA | [TC-PL-003](../acceptance/peer-lab-cases.md#tc-pl-003)（6 方法 / 14 次） |
| `PL-004` 去除协议无应答与无路由伪造成功 | HONESTY | C1、C2、C3、C4、C5、C6、C7a、C7b | `query`、`queryResult`、`remotePtz`、`remoteDevice`、`play`、`stopSession`、`timeline`、`extract` | `src/main/java/io/github/lunasaw/devicesimulator/v2/adapter/LoopbackPeerProtocolGateway.java` | 已实现，待独立 QA | [TC-PL-004](../acceptance/peer-lab-cases.md#tc-pl-004)（12 方法 / 20 次） |
| `PL-005` 去除媒体与回放伪造计数并保留真实观测边界 | HONESTY | C1、C2、C3、C4、C6、C7a、C7b、C8 | `play`、`session`、`playbackControl`、`stopSession`、`localPlayback`、`exportHistory` | `src/main/java/io/github/lunasaw/devicesimulator/v2/adapter/LoopbackMediaSessionGateway.java` | 已实现，待独立 QA | [TC-PL-005](../acceptance/peer-lab-cases.md#tc-pl-005)（42 方法 / 66 次） |
| `PL-006` 本地国标通道授权路由与指令严格校验 | HONESTY | C1、C4 | `query`、`queryResult`、`remotePtz`、`remoteDevice`、`configureDevice` | `src/main/java/io/github/lunasaw/devicesimulator/v2/adapter/LoopbackDeviceProtocolGateway.java` | 已实现，待独立 QA | [TC-PL-006](../acceptance/peer-lab-cases.md#tc-pl-006)（30 方法 / 87 次） |
| `PL-007` 目标能力预检、版本/Profile 约束与无探测隔离 | CAP | C1、C2、C3、C4、C5、C6、C7a、C7b、C8 | `capabilities`、`openLab`、`quickPair`、`play`、`query`、`peerPower`、`discover` | `src/main/java/io/github/lunasaw/devicesimulator/v2/lab/TargetCapabilities.java` | 已实现，待独立 QA | [TC-PL-007](../acceptance/peer-lab-cases.md#tc-pl-007)（20 方法 / 36 次） |
| `PL-008` 本地 GB_UPPER 配置、监听端口分配与失败回滚 | UPPER | C1、C3、C4、C6 | `createPeer`、`configurePeer`、`applyPeer`、`deletePeer`、`peerPower`、`peer`、`peers`、`configureSettings`、`applySettings`、`runScene` | `src/main/java/io/github/lunasaw/devicesimulator/v2/peer/PeerService.java` | 已实现，待独立 QA | [TC-PL-008](../acceptance/peer-lab-cases.md#tc-pl-008)（42 方法 / 51 次） |
| `PL-009` 本地 GB_UPPER 鉴权模式、准入清单与应答策略 | UPPER | C1、C3、C4、C6 | `createPeer`、`configurePeer`、`applyPeer`、`peerPower`、`credentials` | `src/main/java/io/github/lunasaw/devicesimulator/v2/peer/PeerConfiguration.java` | 已实现，待独立 QA | [TC-PL-009](../acceptance/peer-lab-cases.md#tc-pl-009)（18 方法 / 28 次） |
| `PL-010` 本地 GB_UPPER 注册租约生命周期、重传去重与过期安全 | UPPER | C1、C3、C4、C6 | `registrations`、`peer`、`peerPower`、`timeline`、`query` | `src/main/java/io/github/lunasaw/devicesimulator/v2/adapter/UpperRegistrationTable.java` | 已实现，待独立 QA | [TC-PL-010](../acceptance/peer-lab-cases.md#tc-pl-010)（16 方法 / 25 次） |
| `PL-011` 本地 GB_UPPER 注册投影与入站 Case 隔离取证 | UPPER | C1、C3、C4、C6 | `registrations`、`timeline`、`evidence`、`peer`、`peers` | `src/main/java/io/github/lunasaw/devicesimulator/v2/peer/RegistrationIndex.java` | 已实现，待独立 QA | [TC-PL-011](../acceptance/peer-lab-cases.md#tc-pl-011)（31 方法 / 57 次） |
| `PL-012` 下级入站准入、指定 SIP 端口与设备传输约束 | UPPER | C1、C2、C4、C5 | `createPeer`、`configurePeer`、`lowerRegistration`、`registration`、`configureDevice`、`applyDevice` | `src/main/java/io/github/lunasaw/devicesimulator/v2/domain/DeviceService.java` | 已实现，待独立 QA | [TC-PL-012](../acceptance/peer-lab-cases.md#tc-pl-012)（11 方法 / 19 次） |
| `PL-013` 凭据只写生命周期、私钥文件与外部别名边界 | CRED | C1、C2、C3、C4、C5、C6、C7a、C7b | `createPeer`、`configurePeer`、`applyPeer`、`deletePeer`、`peer`、`peers`、`credentials`、`backup`、`restore` | `src/main/java/io/github/lunasaw/devicesimulator/v2/peer/PeerSecrets.java` | 已实现，待独立 QA | [TC-PL-013](../acceptance/peer-lab-cases.md#tc-pl-013)（27 方法 / 34 次） |
| `PL-014` 全链路输出脱敏与便携导入导出隔离 | CRED | C1、C2、C3、C4、C5、C6、C7a、C7b、C8 | `configurePeer`、`timeline`、`capture`、`evidence`、`exportHistory`、`exportInventory`、`exportReport`、`importReport`、`backup`、`restore`、`configureSettings`、`stageFile` | `src/main/java/io/github/lunasaw/devicesimulator/v2/http/Redaction.java` | 已实现，待独立 QA | [TC-PL-014](../acceptance/peer-lab-cases.md#tc-pl-014)（27 方法 / 65 次） |
| `PL-015` CLI 凭据安全输入、输出脱敏与实验室契约恢复 | CLI | C1、C2、C3、C4、C5、C6、C7a、C7b、C8 | `createPeer`、`configurePeer`、`peer`、`peers`、`openLab`、`quickPair`、`labView`、`capabilities`、`byRequest`、`operation`、`query`、`queryResult`、`timeline`、`evidence`、`previewContent`、`lowerRegistration` | `src/main/java/io/github/lunasaw/devicesimulator/v2/cli/V2Cli.java` | 已实现，待独立 QA | [TC-PL-015](../acceptance/peer-lab-cases.md#tc-pl-015)（42 方法 / 62 次） |
| `PL-016` rc.4 契约消费校验与外部 ONVIF 直连 address.ip 统一 | ONVIF | C1、C2、C3、C4、C5、C6、C7a、C7b、C8 | `createPeer`、`configurePeer`、`applyPeer`、`peer`、`openLab`、`capabilities`、`play`、`sessions` | `src/main/java/io/github/lunasaw/devicesimulator/v2/http/OpenApiSchemaValidator.java` | 已实现，待独立 QA | [TC-PL-016](../acceptance/peer-lab-cases.md#tc-pl-016)（26 方法 / 38 次） |
| `PL-017` Web1 测试端角色管理、上级配置抽屉与详情页签 | WEB1 | C1、C2、C3、C4、C5、C6、C7a、C7b、C8 | `createPeer`、`configurePeer`、`applyPeer`、`deletePeer`、`peer`、`peers`、`peerPower`、`registrations`、`timeline`、`configureDevice`、`configureSettings` | `web/src/views/peers/PeersView.vue` | 已实现，待独立 QA | [TC-PL-017](../acceptance/peer-lab-cases.md#tc-pl-017)（5 方法 / 12 次） |
| `PL-018` Web1 实验室显式配对入口与注册/控制权限边界 | WEB1 | C1、C2、C3、C4、C5、C6、C7a、C7b、C8 | `openLab`、`quickPair`、`labView`、`capabilities`、`relations`、`registration`、`previewLease`、`noteManualStep` | `web/src/views/lab/ProtocolLabView.vue` | 已实现，待独立 QA | [TC-PL-018](../acceptance/peer-lab-cases.md#tc-pl-018)（6 方法 / 11 次） |
| `PL-019` 预览租约归属、撤权清理、并发无死锁与恢复围栏 | PAIR | C1、C2、C3、C4、C5、C6、C7a、C7b、C8 | `openPreview`、`preview`、`previewContent`、`previewLease`、`closeLab`、`stopSession`、`subscribe`、`subscriptionControl`、`restore` | `src/main/java/io/github/lunasaw/devicesimulator/v2/lab/PreviewService.java` | 已实现，待独立 QA | [TC-PL-019](../acceptance/peer-lab-cases.md#tc-pl-019)（33 方法 / 35 次） |
| `PL-020` C1 本地国标报警授权映射、真实线缆证据与只读保护 | UPPER | C1 | `alarm`、`alarms`、`registrations`、`timeline` | `src/main/java/io/github/lunasaw/devicesimulator/v2/domain/PhysicalStateService.java` | 已实现，待独立 QA | [TC-PL-020](../acceptance/peer-lab-cases.md#tc-pl-020)（14 方法 / 27 次） |
| `PL-021` C7a 本地 ONVIF Profile 绑定、通道对应与代次隔离 | ONVIF | C7a | `query`、`queryResult`、`capabilities`、`remotePtz`、`play` | `src/main/java/io/github/lunasaw/devicesimulator/v2/adapter/LocalOnvifProfiles.java` | 已实现，待独立 QA | [TC-PL-021](../acceptance/peer-lab-cases.md#tc-pl-021)（21 方法 / 31 次） |

## Phase 2A · 4 项

| 编号与能力 | 模块 | 路径 | rc.4 操作 | 主要实现位置 | 状态 | 验收用例 |
| --- | --- | --- | --- | --- | --- | --- |
| `PL-022` 动态外部注册生命周期、三互斥国标直连与幂等保存 | LEASE | C2、C3、C5、C6 | `createPeer`、`configurePeer`、`deletePeer`、`registrations`、`openLab`、`registration` | `src/main/java/io/github/lunasaw/devicesimulator/v2/peer/PeerService.java` | 已实现，待独立 QA | [TC-PL-022](../acceptance/peer-lab-cases.md#tc-pl-022)（7 方法 / 7 次） |
| `PL-023` 多批 Catalog 汇集、租约目录缓存与 C3/C6 外部被管端控制 | LEASE | C3、C6 | `query`、`queryResult`、`remotePtz`、`remoteDevice`、`registrations` | `src/main/java/io/github/lunasaw/devicesimulator/v2/adapter/LoopbackPeerProtocolGateway.java` | 已实现，待独立 QA | [TC-PL-023](../acceptance/peer-lab-cases.md#tc-pl-023)（3 方法 / 3 次） |
| `PL-024` 外部入站操作/会话归属、授权本地 UDP 收发与 §8.3 双向断言 | IN | C1、C2、C3、C6 | `play`、`stopSession`、`session`、`sessions`、`operation`、`byRequest`、`timeline`、`extract` | `src/main/java/io/github/lunasaw/devicesimulator/v2/lab/LabService.java` | 已实现，待独立 QA | [TC-PL-024](../acceptance/peer-lab-cases.md#tc-pl-024)（11 方法 / 11 次） |
| `PL-025` Web2 双栏自适应实验室、外部国标直连与动态注册交互 | WEB2 | C1、C2、C3、C4、C5、C6、C7a、C7b、C8 | `createPeer`、`configurePeer`、`registrations`、`openLab`、`labView`、`session`、`sessions`、`previewLease`、`closeLab`、`stopSession` | `web/src/views/lab/ProtocolLabView.vue` | 已实现，待独立 QA | [TC-PL-025](../acceptance/peer-lab-cases.md#tc-pl-025)（3 方法 / 3 次） |

## Phase 2B · 2 项

| 编号与能力 | 模块 | 路径 | rc.4 操作 | 主要实现位置 | 状态 | 验收用例 |
| --- | --- | --- | --- | --- | --- | --- |
| `PL-026` 可选 ZLM 媒体引擎 UDP/TCP 被动/TCP 主动协商与资源归属 | ZLM | C1、C3、C4、C6 | `play`、`stopSession`、`session`、`sessions`、`capabilities` | `src/main/java/io/github/lunasaw/devicesimulator/v2/adapter/ZlmMediaBridge.java` | 已实现，待独立 QA | [TC-PL-026](../acceptance/peer-lab-cases.md#tc-pl-026)（12 方法 / 12 次） |
| `PL-027` 诚实五阶段媒体证据、DEMUX 附加观测与解码/呈现防冒充 | MEDIA | C1、C2、C3、C4、C5、C6 | `play`、`session`、`timeline`、`evidence` | `src/main/java/io/github/lunasaw/devicesimulator/v2/adapter/LoopbackMediaSessionGateway.java` | 已实现，待独立 QA | [TC-PL-027](../acceptance/peer-lab-cases.md#tc-pl-027)（2 方法 / 2 次） |

## Phase 3 · 2 项

| 编号与能力 | 模块 | 路径 | rc.4 操作 | 主要实现位置 | 状态 | 验收用例 |
| --- | --- | --- | --- | --- | --- | --- |
| `PL-028` 本地模拟下级多上级级联、per-upper 授权映射与撤权隔离 | LOWER | C4、C5 | `createPeer`、`configurePeer`、`applyPeer`、`peerPower`、`lowerRegistration`、`registrations`、`query`、`queryResult`、`remotePtz`、`subscribe`、`subscriptionControl`、`alarm`、`play`、`stopSession` | `src/main/java/io/github/lunasaw/devicesimulator/v2/adapter/LoopbackPeerProtocolGateway.java` | 已实现，待独立 QA | [TC-PL-028](../acceptance/peer-lab-cases.md#tc-pl-028)（7 方法 / 7 次） |
| `PL-029` RFC 3261 SIP-over-TCP 分帧、服务端/客户端隔离与媒体传输解耦 | TCP | C1、C2、C3、C4、C5、C6 | `configurePeer`、`peerPower`、`registration`、`registrations`、`query`、`play`、`stopSession` | `src/main/java/io/github/lunasaw/devicesimulator/v2/adapter/SipTcpTransport.java` | 已实现，待独立 QA | [TC-PL-029](../acceptance/peer-lab-cases.md#tc-pl-029)（11 方法 / 11 次） |

## ONVIF · 2 项

| 编号与能力 | 模块 | 路径 | rc.4 操作 | 主要实现位置 | 状态 | 验收用例 |
| --- | --- | --- | --- | --- | --- | --- |
| `PL-030` ONVIF 本地/外部设备客户端能力、逐跳地址授权与 RTSP_TCP/UDP 闭环 | ONVIF | C7a、C7b | `createPeer`、`configurePeer`、`peerPower`、`discover`、`openLab`、`query`、`queryResult`、`remotePtz`、`subscribe`、`subscriptionControl`、`play`、`stopSession`、`session` | `src/main/java/io/github/lunasaw/devicesimulator/v2/adapter/LoopbackPeerProtocolGateway.java` | 已实现，待独立 QA | [TC-PL-030](../acceptance/peer-lab-cases.md#tc-pl-030)（3 方法 / 3 次） |
| `PL-031` 本地 ONVIF 设备外部入站 SOAP/RTSP 观测、按读者独立释放与零代控守卫 | ONVIF | C8 | `openLab`、`labView`、`session`、`sessions`、`timeline`、`extract`、`play`、`query`、`remotePtz`、`subscribe` | `src/main/java/io/github/lunasaw/devicesimulator/v2/adapter/LoopbackRtspServer.java` | 已实现，待独立 QA | [TC-PL-031](../acceptance/peer-lab-cases.md#tc-pl-031)（2 方法 / 2 次） |
