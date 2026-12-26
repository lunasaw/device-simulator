# DS2 测试端与协议实验室 CLI

适用 [2.0.0-rc.4 控制面](../contracts/product-v1/README.md)。CLI 调用本机已选实例的 `/sim/v2` 接口。下文各段按需选用，命令中的对象、场景、请求键均为示例。先按实际返回值替换。只操作本轮获准对象。外部接入、动态租约及媒体能力取决于实例实现与部署授权。

## 选择实例和对象

`JAR` 指向匹配的本地制品，`INSTANCE` 指向权限为 `0600` 的实例描述文件。不要打印文件内容。下列函数只发控制请求。

```sh
ds_peer() { java -jar "$JAR" v2 "$@" --instance "$INSTANCE" --json; }
ds_peer instance
ds_peer peers --sceneId S1 --role GB_UPPER --source LOCAL
ds_peer peer --sceneId S1 --peerId P1
ds_peer relations --sceneId S1 --peerId P1 --protocol GB28181 --includeCandidates true
ds_peer capabilities --sceneId S1 --action query --protocol GB28181 --role GB_UPPER --peerId P1
```

核对 `contractVersion`、`runId` 和场景，选择明确的设备或测试端 ID。多个候选时不要默认使用首项。读 `saved`、`active` 和 `status` 区分已保存配置、生效配置及运行状态。列表有 `nextCursor` 时，保留筛选条件并加 `--cursor` 继续读。

## 创建和更新本地上级

`createPeer` 直接写入，不支持 `--preview`。有口令时先用受保护的工具准备完整 JSON，放在仅本人可读的普通文件中（`0400` 或 `0600`，不能是符号链接），或从安全管道送入 `--body -`。禁止把原文、认证头、带密 URL 放进命令行、命令替换、批注、日志或终端历史。关闭 shell 跟踪、HTTP 调试和输入回显。CLI 无法清除 shell 已记录的参数。

```sh
ds_peer createPeer --sceneId S1 --requestId new-upper-01 --body "@$PRIVATE_CREATE"
ds_peer peer --sceneId S1 --peerId P1
ds_peer peerPower --sceneId S1 --peerId P1 --requestId start-upper-01 --body '{"action":"START"}'
```

创建正文遵循 `DS2PeerCreate`。从 `results[0].target.id` 取实际 ID。无口令的结构示例如下，认证能否就绪要看部署策略和可用凭据。

```json
{"name":"本地上级","source":"LOCAL","role":"GB_UPPER","version":"2016","authMode":"DIGEST","registrationPolicy":"OPEN"}
```

编辑正文为完整的 `config` 和 `apply`。不改角色和来源，省略 `password` 保留，替换时只写新值，清除只传 `clearPassword=true`。不要复制读回的 `passwordConfigured` 和 `credentialReady` 到请求。下例从私有文件重定向标准输入，两次提交用同一版本、键和正文。先核实预览 `executable=true` 及影响范围，再用原 `planId` 执行。

```sh
ds_peer configurePeer --sceneId S1 --peerId P1 --revision 7 --requestId cfg-01 --preview --body - < "$PRIVATE_UPDATE"
ds_peer configurePeer --sceneId S1 --peerId P1 --revision 7 --requestId cfg-01 --execute --planId "$PLAN" --body - < "$PRIVATE_UPDATE"
ds_peer peer --sceneId S1 --peerId P1
```

`apply=LATER` 时回读 `revision` 和 `activeRevision`。应用或放弃用 `applyPeer`，单独预览和执行，正文如 `{"revision":8,"action":"APPLY"}`，`--revision` 须为同一值。删除用 `deletePeer`，先核关联及计划，执行时再加 `--confirm`。外部引用只维护本地档案，不能调用 `peerPower` 启停外部实体。

## 注册、租约与来源

从设备或下级的 `status.bindings` 按上级 ID 取 `bindingId`。两种注册入口不能互换，ONVIF 不执行国标注册。每个新动作使用新的请求键。

```sh
ds_peer device --sceneId S1 --deviceId D7
ds_peer registration --sceneId S1 --deviceId D7 --bindingId B1 --requestId reg-01 --body '{"action":"REGISTER"}'
ds_peer peer --sceneId S1 --peerId Lower
ds_peer lowerRegistration --sceneId S1 --peerId Lower --bindingId LB1 --requestId reg-02 --body '{"action":"REGISTER"}'
ds_peer registrations --sceneId S1 --peerId P1
ds_peer registrations --sceneId S1 --peerId P1 --bindingId B3 --gbId 34020000001320000007
```

按 `upperPeerId`、`deviceGbId`、`state.bindingId`、`state.generation` 核对，读 `state.state`、`state.heartbeat` 和 `authenticated`。免鉴权注册不表示已认证。暂停、恢复心跳和手动注销分别使用 `PAUSE_HEARTBEAT`、`RESUME_HEARTBEAT`、`UNREGISTER`，只操作所选绑定。

`origin` 可能是 `LOCAL_DEVICE`、`LOCAL_LOWER`、`EXTERNAL_PEER` 或 `DYNAMIC_EXTERNAL`。动态行必须保留原 `target`、`runId`、`upperGeneration`、`leaseId`。没有 `resolvedRole` 时，明确选择 `GB_DEVICE` 或 `GB_LOWER`。按需另用 `createPeer` 保存外部引用，正文带 `name`、`source=EXTERNAL`、选定的 `role`、`upperPeerId`、`gbId`，并将上述四个原字段放进 `registrationRef`。保存后核对同一租约，历史记录保留当时的来源。过期或重启后重新选择，不复用旧标签指向新租约。

## 配对、查询与通道

| 协议 | pair.initiator | pair.responder | 发起查询的一侧 |
| --- | --- | --- | --- |
| GB28181 | 本地 DEVICE 或设备、下级 PEER | GB_UPPER | 本地上级 |
| ONVIF | ONVIF_CLIENT | 本地 DEVICE 或 ONVIF_DEVICE 引用 | 本地客户端 |

先选一组。动态注册用所属上级。下列第一条仅观察动态设备，第二条配对已建档下级和上级，第三条由 ONVIF 客户端选定设备的有效 Profile。未取得 Profile 前先省略通道和 Profile 查询 `PROFILES`。角色不合、跨协议和双外部均不可执行。只有显式准备本地对端时用 `quickPair`。

```sh
ds_peer openLab --sceneId S1 --requestId open-01 --body '{"viewId":"V1","pair":{"protocol":"GB28181","initiator":{"kind":"PEER","id":"temp3","sceneId":"S1","generation":3},"responder":{"kind":"PEER","id":"P1","sceneId":"S1"},"managedRole":"GB_DEVICE","leaseId":"lease3"}}'
ds_peer openLab --sceneId S1 --requestId open-02 --body '{"viewId":"V2","pair":{"protocol":"GB28181","initiator":{"kind":"PEER","id":"Lower","sceneId":"S1"},"responder":{"kind":"PEER","id":"P1","sceneId":"S1"}}}'
ds_peer openLab --sceneId S1 --requestId open-03 --body '{"viewId":"V3","pair":{"protocol":"ONVIF","initiator":{"kind":"PEER","id":"Client","sceneId":"S1"},"responder":{"kind":"PEER","id":"Camera","sceneId":"S1"},"channelId":"video","profileToken":"hall-main"}}'
```

从操作读回 `labId`。本地主控才可发查询。外部上级或客户端只能观察实际入站记录。查询前检查能力，执行时服务端会重查权限。

```sh
ds_peer labView --sceneId S1 --labId L1
ds_peer capabilities --sceneId S1 --labId L1 --action query --protocol GB28181 --role GB_UPPER --peerId P1 --managedPeerId temp3 --leaseId lease3
ds_peer query --sceneId S1 --labId L1 --requestId q-01 --body '{"type":"CATALOG"}'
ds_peer queryResult --sceneId S1 --labId L1 --operationId "$QUERY_OP" --limit 50
ds_peer capabilities --sceneId S1 --action play --protocol GB28181 --role GB_UPPER --source LOCAL --peerId P1 --managedPeerId temp3 --leaseId lease3 --channelId hall --version 2016 --sipTransport UDP --mediaTransport UDP --mediaEngine BUILTIN
ds_peer capabilities --sceneId S1 --action query --protocol ONVIF --role ONVIF_CLIENT --peerId Client --managedPeerId Camera --profile S --profileToken hall-main
```

`QUERY_OP` 取本次查询的 `operationId`。区分 `complete=false` 的缺批与 `complete=true,total=0` 的空结果，`nextCursor` 只表示本地分页。按 `entries[].target` 的所属对象与通道 ID 选择，`sharedCode` 为对外编码。明确通道后在原配对正文的 `pair` 加 `channelId`，换新请求键打开对应组合。不要回退到首个通道。查看 `support`、`available`、`reason`、`prerequisites`，未验证或不可用时停止。SIP 和媒体传输分别判断。

## Case、失败和恢复

```sh
ds_peer timeline --sceneId S1 --peerId P1 --after 0 --includeHeartbeat true
ds_peer timeline --sceneId S1 --peerId P1 --after "$NEXT_AFTER" --includeHeartbeat true
ds_peer evidence --sceneId S1 --evidenceId "$EVIDENCE_ID"
ds_peer byRequest --requestId q-01
ds_peer operation --operationId "$QUERY_OP"
ds_peer wait --operationId "$QUERY_OP" --for terminal --timeout 30s
ds_peer closeLab --sceneId S1 --labId L1 --requestId close-01 --body '{"viewId":"V1"}'
```

用 `nextAfter` 续读，核对 `history` 缺口。按 `runId + sceneId + seq` 去重，并按 `actor`、`recipient`、绑定、租约和代次确认归属。可按 `--bindingId`、`--operationId` 或 `--labId` 缩小范围。证据用同条记录的 `evidenceId` 读取。挑战和拒绝不计在线，入站操作核对 `initiatedBy=EXTERNAL_INBOUND`。关闭视图只回收该视图的预览。

- 正常读取退出 0，仍需看业务 `state`、`effect`、`issue` 和 `cleanup`。写操作默认等待 30 秒。加 `--async` 时，处于 ACCEPTED 或 RUNNING 才退出 7。若重放回执已有终态，按终态退出，详情再查 `operation`。
- 参数错误或 422 退出 2。遇到 `ROLE_MISMATCH` 核对协议方向和本侧控制权，`PRECONDITION` 核对绑定、租约及通道，`UNSUPPORTED` 检查版本和传输。403 `NOT_SHARED`、`TARGET_DENIED`、410 `EXPIRED`、计划冲突等退出 4，重读授权或计划，禁止代发或换目标重试。
- 实例不可达、运行代不匹配或无有效回执退出 3。等待超时或未确认退出 5。保留原键，先查 `byRequest` 找回操作，再读终态和实际结果。404 不足以证明未执行。只有确认同一实例、原意图且允许重试时，才使用原键、正文、计划与版本重试。专门清理操作退出 6 时核实剩余资源，按归属处理。
