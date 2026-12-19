# CLI 用于端到端联调

## 当前候选速查

先按[根目录说明](../../README.md)启动并设置 JAR 和 INSTANCE。样例中 D7 已启动，以下按需选用。其他功能的目标别名和批量定义见[部署文件](../architecture/runtime.md)。

```sh
device_simulator_cli() { java -jar "$JAR" "$@" --instance "$INSTANCE" --json; }
device_simulator_cli create --device D9 --onvifTarget local
device_simulator_cli configure --device D9 --name 测试门口
device_simulator_cli start --device D9
device_simulator_cli wait --device D9 --for onvif-ready --timeout 20s
device_simulator_cli status --device D9 --protocol onvif
device_simulator_cli stop --device D9
device_simulator_cli delete --device D9
device_simulator_cli source --device D7 --channel C1 --role main --ref blue
device_simulator_cli snapshot --device D7 --channel C1 --role main
device_simulator_cli recordings --device D7 --channel C1 --startMs 1796083200000 --endMs 1796083440000
device_simulator_cli position --device D7 --ref test
device_simulator_cli alarm --device D7 --channel C2 --type motion --state active
device_simulator_cli alarm --device D7 --channel C2 --type motion --state cleared
device_simulator_cli channel --device D7 --channel C2 --state off
device_simulator_cli channel --device D7 --channel C2 --state on
device_simulator_cli fault --device D7 --type power-loss --duration 5s
device_simulator_cli batch --action create --prefix Cam --count 2 --onvifCount 2 --onvifTarget local
device_simulator_cli start --device Cam1,Cam2 --rate 2 --concurrency 2
device_simulator_cli stop --device Cam1,Cam2
device_simulator_cli delete --device Cam1,Cam2
```

NVR 的 `--channels` 接受契约中的通道数组文本。snapshot 将 JPEG 以 Base64 写入 imageJpeg。显式集合可以用逗号分隔，生命周期或删除还可用 `--all`。批次可从另一调用用 `batch --action cancel --batchId ID` 取消未启动项。默认非等待调用期限 30 秒。等待必须给出 1 ms 至 1 小时内的 `ms`、`s` 或 `m` 时长。命令返回的注册或注销动作受理后，仍需查询协议状态。idle 检查模拟器记录的活动媒体及启停过渡，独立发布者的读者、未确认注销、同机全部子进程需另查。

脚本能在没有浏览器、没有 Voglander 的环境中配置一台设备、等待它进入预期状态、配合外部对端完成真实交互、取得指标并退出。批量使用相同命令加设备选择条件。[SimulatorCli](../../src/main/java/io/github/lunasaw/devicesimulator/web/SimulatorCli.java) 已接入主 JAR。下文的跨端联调顺序和异常退出条件保留为验收要求，本轮只从 HTTP 自测。

## 兼容现有入口

[SingleGbMain](../../src/main/java/io/github/lunasaw/devicesimulator/gb/SingleGbMain.java) 的四个位置参数依次是设备号、上级 SIP 端口、RTP 接收端口和发送端口。CLI 自动注册后常驻，`--web` 和 `--web-config` 等待人工操作。原参数、环境变量和启动意图保留。当前可运行方式只看[根 README](../../README.md)，旧模式私网托管配置仅有信令。

## 一个进程，多个调用者

- `run` 前台持有设备、媒体资源和唯一的 DeviceManager。沿用 JDK HttpServer，在回环地址提供本机控制，`--web` 只决定是否同时提供静态页面。进程由调用脚本管理，无需常驻后台服务。
- `--instance` 指定本轮私有目录内的实例文件。创建时独占，控制口就绪后原子发布本机端口和启动标识。文件只允许本地所有者访问。控制请求检查实例归属，拒绝过期标识、非回环控制地址和跨实例操作。文件不含设备口令。本地调用凭据由所属实例独立保管，禁止出现在参数或日志中。旧文件冲突时先核对所有者，禁止自行覆盖或停止其他进程。
- 后续命令连接这个实例的本地控制入口，复用与页面相同的[动作与读数](management-api.md)。它们不启动另一台设备。`wait` 在 CLI 侧依据只读快照和单调截止时间等待，不在设备内运行测试流程。
- `run` 按配置显式选择要启动的设备和协议。配置未选中启动对象时只开启本机控制。人工联调可用这份空启动配置加 `--web`，再从页面选设备和目标。配置已指定设备时，打开页面直接观察现有运行。前台退出或收到正常终止信号时走同一清理逻辑。进程异常中断按[恢复规则](../architecture/07-persistence.md)核实残留。

## 命令范围

下文用 `sim` 简写 `java -jar "$JAR"`。除 `check` 外都要求 `--instance`。运行中可用 `--device`、`--channel`、`--protocol`、`--session` 筛选。写操作必须明确目标，批量须明确集合或本轮全部。未知目标和不支持的能力直接返回原因。

| 命令 | 用途 | 可判定结果 |
| --- | --- | --- |
| `check --config FILE` | 只读校验配置、身份冲突、来源、目标范围和依赖 | 输出可用能力与缺项，不联网上线，不占用业务端口 |
| `run --config FILE --instance FILE [--web]` | 按配置启动实例 | 控制入口可访问只表示本地进程就绪。注册或对外可达需另验 |
| `status`、`metrics` | 读取设备、通道、会话和[指标](observability.md) | 一次读取一份带时间和范围的快照，诊断信息不污染机器输出 |
| `wait --for 条件 --timeout 时长` | 等待限定对象满足条件 | 必须有截止。首次等待可在期限内等待实例文件出现。终态失败立即返回，超时给出最后一次观测 |
| `start`、`stop`、`restart`、`register`、`unregister` | 改变设备电源或单独控制国标绑定 | 返回实际结果，停止设备后控制进程仍在。重复停止可安全执行 |
| `channel`、`source`、`position`、`alarm`、`fault` | 设置通道状态、切换获准素材、设置位置、触发及恢复事件或断流 | 只改变设备自身条件。不能通过本地动作伪造上级点播、订阅、确认或已收帧 |
| `shutdown` | 关停当前实例 | 先停止新动作再清理，输出最终资源摘要，正常退出后移除本次实例文件。未确认项单列 |

`wait` 的条件按协议和范围定义。`gb-registered` 要求已收到本次注册成功终响应且租期有效。`onvif-ready` 只说明服务已监听且本地身份自检通过。`sending` 要求目标会话在本轮采样中发送字节递增，`idle` 要求指定范围无活动或预留媒体且已释放本地发送资源。`stopped` 要求目标设备已停、无本地在途任务。停止前后要比对同一开机代次和会话，旧样本不能满足新一轮等待。多设备默认要求全部命中，逐台返回未命中原因，空集合拒绝。等待空闲时对已选设备或通道核对会话数为零。未知设备和从未存在的会话不能算作已释放。若 RTSP 出口不提供逐读者统计，`sending` 或 `idle` 无法判断读者时返回“不支持观测”（退出码 2），改由外部读者取证。已有统计但暂时缺测时等到截止仍未确认则返回 5。不得将发布者字节或空值用作成功条件。

## 脚本可以给设备哪些输入

| 目的 | 命令片段 | 外部对端需要做的事 |
| --- | --- | --- |
| 通道离线与恢复 | `channel --device D7 --channel C1 --state off`，随后设为 `on` | 查目录，确认只有 C1 改变，恢复后重新邀请 |
| 切换主流素材 | `source --device D7 --channel C1 --role main --ref gate` | 重新点播并解出 gate 的机位标记 |
| 触发与恢复告警 | `alarm --device D7 --channel C1 --type motion --state active`，随后设为 `cleared` | 先发起订阅，再核对开始、恢复和退订 |
| 定位 | `position --device D7 --ref routeA` | 查询或按订阅周期接收测试轨迹 |
| 中断指定会话 | `fault --device D7 --session S1 --type stream-loss --duration 5s` | 确认停止收帧，恢复后重新点播 |

表内省略 `--instance`。引用均来自本次配置，S1 用状态查询返回的实际本地会话标识替换。手动提前恢复使用同目标的 `fault --clear`。命令不会直接写入外部平台结果。

## 一次国标联调如何编排

以下为外部脚本的**伪代码**，展示命令和控制流程。使用独占临时目录、受控上级和独立接收器。每一步都有截止，首个失败立即转入清理。退出清理的每一步都记录自身结果，即使某一步失败也继续回收其他本轮资源。

```text
sim check --config "$CONFIG"
在本轮私有目录选取未使用的 "$INSTANCE"
try
    前台子进程 = 启动 sim run --config "$CONFIG" --instance "$INSTANCE"
    同时观察子进程退出和控制就绪，最多 20 秒
    若提前退出，记录启动失败并立即跳到 finally
    核对实例文件属于本次启动，后续命令固定这个实例
    sim wait --instance "$INSTANCE" --device D7 --for gb-registered --timeout 20s
    sim status --instance "$INSTANCE" --device D7 --json
    外部上级查目录、邀请 C1 并确认，独立接收器开始收流
    sim wait --instance "$INSTANCE" --device D7 --channel C1 --for sending --timeout 10s
    sim metrics --instance "$INSTANCE" --device D7 --channel C1 --json
    独立接收器核对 C1 画面和时码，上级停播
    sim wait --instance "$INSTANCE" --device D7 --channel C1 --for idle --timeout 10s
finally
    外部上级结束本轮未完成的对话
    若确认本轮实例仍在，sim shutdown --instance "$INSTANCE" --timeout 15s --json
    若控制不可用，仅向本轮仍存活的子进程请求正常退出
    最多等待子进程退出 15 秒，记录未退出项
    对端核对静默与注销，释放本轮接收器
    返回首个业务失败，业务成功时返回清理结果
```

示例只有一个目标会话。多读者时先比较操作前后状态取得本次新增会话的标识，再用 `--session` 限定等待与查询。无法唯一关联就明确报未确认。

ONVIF 联调先等 `onvif-ready`，再由外部客户端发现、读设备、取 Profile 和 URI、PLAY、解码、TEARDOWN。测告警时由对端先订阅，CLI 触发和恢复，对端核实通知、续期及退订。录制回放、音频与云台同样由对端发起协议命令。其他平台只需替换授权目标与外部步骤。

## 输出与失败约定

短命令默认输出缩进 JSON，`--json` 在标准输出只写一份机器可读结果。包括格式版本、实例与设备范围、采样时间、动作或条件、状态、原因、逐项结果及必要指标。长编号保持字符串，时间使用 UTC，缺测值显式标明。日志只写标准错误。输出字段变化应兼容已发布脚本，正式契约和样例遵循工作区规范。

| 退出码 | 含义 | 脚本处理 |
| --- | --- | --- |
| 0 | 所请求动作已完成或条件成立 | 继续下一步。状态查询成功仅表示读到了快照 |
| 2 | 参数、配置、目标或能力不合法 | 修正输入，禁止扩大目标范围重试 |
| 3 | 实例不可达、标识不匹配或启动失败 | 记录实例和进程状态，不接管其他实例 |
| 4 | 操作被拒、执行失败或批量部分失败 | 保存具体失败对象，清理本轮已启动部分 |
| 5 | 等待或操作超时 | 保存最后状态，结果未知时先回读 |
| 6 | 停止后资源残留或远端释放未确认 | 报告本地与远端差异，保留待核实项 |

以上用于新增命令。失败、超时、脚本取消均在外部 finally 或 trap 内尝试本轮 shutdown 并等待子进程退出。不得用清理成功覆盖原失败。无控制口时只向本轮确认的子进程请求正常退出。服务退出后仍由独立对端核对远端残留。
