---
name: device-simulator-v2
description: 使用同一实例的 Web、CLI 和 API 接续模拟设备调试、提取证据、执行获准的单次专项任务及整理 Apifox 用例。只适用于 2.0.0-rc.4 的候选 CLI。
---

# Agent 接续调试

本文件是随契约交付的候选 Skill。现行 JAR 仍按[旧命令](../../../platform/cli.md)运行。执行前核对产品版本与 `instance` 实际返回值。遇到旧版不要执行下列新命令，也不要解析网页、绕过鉴权或模拟平台登录。

## 选择实验室对象

先用 `capabilities` 确认具体目标的 `available`。按注册项的 `target` 传入国标发起方，所属上级作响应方。待确认时在 `pair.managedRole` 提交明确选择，保留 `pair.leaseId`。外部平台或客户端作为主控时，使用 `sessions`、`timeline` 与 `byRequest` 查询入站事实。登记平台行为与人工备注时分别核实执行方。不得替外部发起控制。

配置输入使用受保护文件或标准输入，禁止在命令行、终端历史或聊天中粘贴明文口令。保留旧值时省略口令字段，替换时只提交新值，清除时使用 `clearPassword=true`。回读只检查状态。详见[迁移规则](../migration-rc4.md)。

## 统一调用约定

- `sim` 代表 `java -jar "$JAR"`。`sim v2 <operationId> --instance "$INSTANCE" --json` 连接现有本地实例，不另起设备进程。`--instance` 是受保护描述文件。CLI 自动加载实例凭据、检查 X-DS-Run，禁止将令牌放命令行或输出。
- [操作表](../operations.md)第一列给出 Web 入口，第二列是命令名，第三列是路径。路径和查询按同名长选项传入，例如 `--sceneId S1 --deviceId D7`。布尔类查询参数必须显式传 `true` 或 `false`（例如 `--includeCandidates true`），不要作为无值开关使用。请求体由 `--body @file.json`、`--body -` 读取标准输入或直接给一段 JSON。禁止用字符串插值拼接未验证输入。对有界列表用 `--limit` 和 `--cursor`（`logs` 与 `notifications` 中 `--after` 与 `--cursor` 互斥）。
- 写入必须显式传 `--requestId` 映射 Idempotency-Key。V 用 `--revision 7` 转成带双引号的 If-Match（`applyDevice`/`applyPeer`/`applySettings` 中 `--revision` 须与正文 `revision` 一致）。P 用 `--preview`，执行用 `--execute --planId <id>`。只有[快速创建](../README.md#受理执行与恢复)可按条件省略 planId。C 仅在执行时追加 `--confirm`，转换为 X-DS-Confirm=YES。两种模式互斥。批量删除同样明确确认。取消时不提交执行请求。每次重试保留原键、正文、版本、计划和确认范围。
- 缺省等待终态 30 秒，`--timeout` 取 1 ms 至 1 h 内的 ms、s、m，`--async` 受理即返回。`sim v2 wait --operationId <id> --for terminal`、`--sceneId S1 --sessionId <id> --for FIRST_PACKET`、`--sceneId S1 --taskId <id> --for terminal` 分别轮询 operation、session、task，也可等待 DECODE、PRESENT、RELEASE。只检查指定运行代和对象。到期输出最后一次观测，不取消业务。
- stdout 为对应 HTTP 的 JSON 对象，等待写入后是 DS2Operation。协议错误作为 DS2Issue 保留，CLI 本地连接失败使用固定本地错误体 `{"exitCode":3,"message":"实例不可达"}`（字段为 `exitCode` 整数与 `message` 字符串）。`preview` 与 `previewContent` 均须显式传 `--viewId <id>`；`previewContent` 还须加 `--output <file>`，媒体写文件，stdout 返回固定摘要对象 `{"previewId":"V7","contentType":"video/mp4","bytesWritten":4096,"interruptedReason":"..."}`（正常结束省略 `interruptedReason`）。日志只到 stderr。退出码见[统一约定](../README.md#退出码)。
- 示例标识是假定的当轮返回值。自动化中从上一步实际 JSON 提取，替换示例 ID 和请求键。每次新业务动作分配不同请求键，保存原意图和键直到结果可核对。只清理本轮明确拥有的资源。绝不能用全局 shutdown 清理共享实例。

## 1. 无界面联调

以下假设已选定一对本地国标对象，S1 下 D7、C1 和 P1 均由使用者授权。没有环境时先显式调用 `demo`，从 operation 的 targets、results、labId 取得本次对象。使用同一实例，不猜测名称。

```sh
ds_review() { java -jar "$JAR" v2 "$@" --instance "$INSTANCE" --json; }
ds_review instance
ds_review credentials
ds_review resolve --kind DEVICE --name 南门球机
ds_review relations --sceneId S1 --deviceId D7 --channelId C1 --includeCandidates true
ds_review capabilities --sceneId S1 --deviceId D7 --channelId C1 --peerId P1 --action play
ds_review openLab --sceneId S1 --requestId open-17 --body '{"pair":{"protocol":"GB28181","initiator":{"kind":"DEVICE","id":"D7","sceneId":"S1"},"responder":{"kind":"PEER","id":"P1","sceneId":"S1"},"channelId":"C1"},"viewId":"agent17"}'
ds_review query --sceneId S1 --labId L1 --requestId query-17 --body '{"type":"CATALOG"}'
ds_review queryResult --sceneId S1 --labId L1 --operationId op-query
ds_review play --sceneId S1 --labId L1 --requestId req-play --async --body '{"media":{"type":"LIVE","stream":"MAIN"},"observationMs":3000,"transport":"UDP"}'
ds_review byRequest --requestId req-play
ds_review wait --operationId op-play --for terminal --timeout 30s
ds_review wait --sceneId S1 --sessionId M1 --for FIRST_PACKET --timeout 5s
ds_review session --sceneId S1 --sessionId M1
ds_review stopSession --sceneId S1 --sessionId M1 --requestId stop-17 --body '{"action":"STOP"}'
ds_review session --sceneId S1 --sessionId M1
```

多候选返回给用户核对。缺本地测试端时显式 quickPair。若尚未注册，定位 `bindingId` 后同步调用 `registration`（默认等待该操作至终态，或 `--async` 后 `wait --operationId`），再回读 `device` 核对当前代 `bindings[].state=REGISTERED`。ONVIF 选择本地客户端，先 discover 或选择授权地址，再查询 SERVICES 和 PROFILES，从实际通道发起 play。不得调用国标注册。

## 2. 接续网页会话

```sh
ds_review operations --sceneId S1 --deviceId D7 --action play --since 2026-12-23T09:00:00Z
ds_review labs --sceneId S1 --sessionId M1
ds_review captures --sceneId S1 --labId L1 --viewId V1 --operationId op-play --state STOPPED
ds_review capture --sceneId S1 --labId L1 --captureId K1
ds_review timeline --sceneId S1 --labId L1 --sessionId M1 --after 0
ds_review extract --sceneId S1 --labId L1 --body '{"scope":"SELECTION","operationIds":["op-play"]}'
ds_review extract --sceneId S1 --labId L1 --body '{"scope":"CAPTURE","captureId":"K1"}'
```

没有录制时按仍可读取的历史提取。检查 availability、range、missingIds。只读接续不创建会话，不结束用户原来的媒体。对端已有平台记录必须由用户在其授权范围内选定。下面的 L2、V2 是独立的外部组合，仅在用户需要同步外部面板粗粒度可见态或保存本地人工核对事项时执行。

```sh
ds_review labExternalView --sceneId S1 --labId L2 --requestId extview-17 --body '{"viewId":"V2","state":"EXPIRED"}'
ds_review noteManualStep --sceneId S1 --labId L2 --requestId note-17 --body '{"viewId":"V2","intent":"VERIFY_RESULT","note":"需在平台侧核实播放结果"}'
ds_review extract --sceneId S1 --labId L2 --body '{"scope":"SELECTION","operationIds":["op-noteManualStep"]}'
```

`effect=SAVED` 仅指批注保存成功。没有平台侧证据，保留 `owner=MANUAL` 和 `PRESENT=UNCONFIRMED`。不得把登录态、带密地址、认证头或凭据写入 note。

## 3. 复制、批量和一次压力任务

仅在明确获准的隔离测试目标和资源范围内执行。以下 `copy.json`、`batch.json`、`pressure.json` 分别取 [OpenAPI](../openapi.json) 的 copyScene、batch、startPressure 的 requestBody 示例，按新场景的实际模板和 peerId 调整。先核对启动计划，不从示例推导当前实例容量。

```sh
ds_review copyScene --sceneId S1 --revision 7 --requestId copy-17 --preview --body @copy.json
ds_review copyScene --sceneId S1 --revision 7 --requestId copy-17 --execute --planId plan-copyScene --body @copy.json
ds_review batch --sceneId S2 --requestId batch-17 --preview --body @batch.json
ds_review batch --sceneId S2 --requestId batch-17 --execute --planId plan-batch --body @batch.json
ds_review taskItems --sceneId S2 --taskId J0
ds_review startPressure --sceneId S2 --requestId load-17 --preview --body @pressure.json
ds_review allocations --planId plan-startPressure
ds_review startPressure --sceneId S2 --requestId load-17 --execute --planId plan-startPressure --async --body @pressure.json
ds_review byRequest --requestId load-17
ds_review task --sceneId S2 --taskId J1
ds_review metrics --sceneId S2 --taskId J1
ds_review stopTask --sceneId S2 --taskId J1 --requestId end-17 --body '{"mode":"EMERGENCY"}'
ds_review wait --sceneId S2 --taskId J1 --for terminal --timeout 2m
ds_review taskItems --sceneId S2 --taskId J1
```

批量持久设备与临时任务不得复用同一占用号段。已有设备模式用 `{"source":"EXISTING","selection":{"deviceIds":["D7"]}}` 替换 pressure.devices，去掉生成参数。核实原状态、实际压力方向、清理三列和报告。断开后可从其他入口查同一任务。重试失败项仍须预览原始名单。

## 4. 失败定位与清理

1. 响应丢失或退出 5，先 byRequest，随后 operation，记录最后成功阶段、issue、evidenceIds 和 effect。不可确定时保留待核，禁止重复创建。
2. 端口冲突用 `ds_review ports --ip 127.0.0.1 --port 5064 --transport UDP` 看实际占用。修改前按最新版重新预检。不得停止未知占用者。
3. 设备已发流而首包超时，先查 session、timeline 和 faults。仅对本轮 faultId 调用 recoverFault，仅对本轮 sessionId 调用 stopSession。若有本轮订阅，按 subscriptionId 退订。逐项回读，保留原始失败与清理异常。

## 5. 转为 Apifox 用例

根据 `extract.steps[].seq` 排序，按 action 找同版 OpenAPI。先按 location 将 parameters 分到 PATH、QUERY、BODY，再解析 key 的 JSON Pointer。转义 `~1` 表示斜杠，`~0` 表示波浪号，数组用从 0 开始的下标。value 按 type 还原为 STRING、INTEGER、NUMBER 或 BOOLEAN。编码和 ID 始终按文本保留。按 Schema 重验，缺项或无法还原的字段列为待补。不要取用历史凭据、媒体地址和一次性会话标识。

| 记录 | 新用例中的调用与变量 | 检查 |
|---|---|---|
| 本地 play | 每轮生成独立 requestId，POST play，从受理体取 `$.operationId` | 仅断言受理。响应丢失先按同键找原操作。 |
| 等待媒体 | GET operation 提取当轮 `$.sessionId`，用它 GET session | 正常播放要求 FIRST_PACKET 和 DECODE 成功。想验证断流时由测试目标单独决定超时断言。 |
| 平台动作 | 仅在平台契约和授权明确时使用平台入口，否则保留人工步骤 | 外部确认缺失必须标注未确认。 |
| 清理 | 无论断言结果如何，仅对新建资源调用停止、恢复和退订 | 检查本地归还、远端确认和恢复明细，旧会话保持。 |

转换与读取不执行测试，也不直接写入 Apifox。集合、参数化、条件等待、循环、断言和回归运行属于 Apifox。
