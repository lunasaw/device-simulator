# Device Simulator 接口与 Mock 使用指南

适用提交 `52b45ae547e7dc4dc401ea1ae9f5bf54a8825af9`，契约 DS-029.3，Sip-Proxy 1.8.12，Onvif-Proxy 0.1.4。项目 Voglander 的 main 分支，设备模拟器模块 9078889。所有地址、身份和媒体样例均为合成数据。

## 先选服务

| 使用目的 | 入口与身份 | 读回方式 |
| --- | --- | --- |
| 管理本地设备 | `/sim/v1/`，使用本次实例令牌 | 先读 status 获取 runId、sample 和授权别名。写操作后按 deviceId、channelId、sessionId 或 protocol 确认结果 |
| ONVIF 设备 | 从 GetServices 取得 XAddr，保留设备专有前缀 | 以服务命名空间和 SOAP Body 内操作分派。使用返回的订阅、检索和快照地址，结束后退订或结束检索 |
| 单机国标 | 独立服务 `/api/`，挂载服务 `/manual/api/` | 核对 registration、media、heartbeats、events。写操作使用同源头和空请求体 |
| 批量控制台 | `/api/`，批次身份为 runId | 初始化后等 READY，启动后读 STEADY，停止后核对 released 及 remoteUnconfirmed |
| 原生 SIP 任务 | `/api/native/`，根据 config 选择档位 | 202 只说明已接收。用 status 读取 progress、verdicts、reportReady。UNKNOWN 保留待核对 |
| 实验上级 | 单独的 `GET /api/evidence` | activeRegistrations 与 online 分开统计，版本取运行时元数据。观测仅代表实验上级 |

单机独立服务和批量服务都使用 `GET /api/status`。请按目录选择 ID 550058536 或 550058538，本地 Mock 的路径模式必须在单机请求中传 `?apifoxApiId=550058536`，批量请求传 `?apifoxApiId=550058538`。DS-029 已配置全部 19 个同路径请求。该参数只用于 Mock，真实接口不传。真实服务的主机及端口由本次部署决定，调试时不填真实口令、令牌或外部地址。

## 在 Apifox 使用独立 Mock

1. 选择环境「Device Simulator · 本地 Mock 契约」（51200487）。default、dsSoap 都指向 `http://127.0.0.1:4523/m1/6629203-6336767-default`。先在桌面端打开 Voglander 的 main 分支并刷新项目。试调 `GET /sim/v1/status` 并发送 `X-Voglander-Scenario` 值 `ds.v1.status.403`，应收到 HTTP 403 和 `reason=instance token`。若返回随机 200，请检查本地期望开关和客户端同步状态。
2. 打开下表中的接口。请求区给出默认请求，说明中列出约束与选择值，响应区按状态及操作给出示例。SOAP 的各操作有独立 XML 请求，回包检查对应的 Response 或 Fault。
3. 在 Mock 请求中只传一项 `X-Voglander-Scenario`，按表精确填写，不要带多余空格。例如 `ds.v1.status.200` 读取合成状态，`ds.v1.batch.partial` 展示逐台失败，`ds.soap.media2.GetProfiles` 查看 Media2 配置。单机与批量状态分别使用 `ds.single.status.200` 和 `ds.bulk.status.200`。
4. 选择头只用于模拟。缺失、错误或跨接口的值不应命中独立规则。客户端的默认返回不算独立规则命中。规则以固定结果驱动，写后读使用后续步骤明确指定的状态。拒绝类步骤检查客户端如何处理指定响应，服务端能否触发该拒绝要由实现契约测试另验。
5. JPEG 与 MP4 在真实接口返回原始字节。独立 Mock 的 raw 正文按 `Content-Transfer-Encoding: base64` 解码，得到合成的 32×32 测试素材。CSV 与 HTML 保持文本格式。空响应没有 JSON 示例。禁止将 Mock 当作实机媒体、性能或平台验证结果。

## 自动化

在自动化测试的 Device Simulator 目录中选择 **DS-029 Device Simulator · 全接口 Mock 契约**（套件 49868，场景目录 8084333）。单轮串行，使用本地 Mock 环境，不切换到实机环境。历史 DS-028 连接真实服务，独立保留。

本版共 51 个接口定义、303 个状态响应定义、410 条非空响应示例、24 条空响应、434 条独立规则。DSM-001 至 DSM-051 逐个验证接口，另有 14 个组合场景，合计 527 步。每步断言 HTTP 状态和业务响应。JSON 做固定结构与内容对照，XML 核对操作响应或 Fault，二进制检查传输标记和合成正文，CSV 验证文件名和列。步骤 ID 采用 DSM-序号-步骤号，实际请求与规则 ID 可通过步骤和选择值反查。

### 接口与单项场景

| 编号 | 接口 | 方法与路径 | 接口 ID | 场景 ID | 规则数 |
| --- | --- | --- | --- | --- | --- |
| DSM-001 | 创建设备 | `POST /sim/v1/devices` | 550013714 | 9186080 | 8 |
| DSM-002 | 修改设备 | `POST /sim/v1/configure` | 550013716 | 9186081 | 8 |
| DSM-003 | 删除设备 | `POST /sim/v1/delete` | 550013718 | 9186082 | 8 |
| DSM-004 | 启停与注册 | `POST /sim/v1/lifecycle` | 550013719 | 9186083 | 12 |
| DSM-005 | 通道启停 | `POST /sim/v1/channels` | 550013720 | 9186084 | 9 |
| DSM-006 | 选择视频源 | `POST /sim/v1/sources` | 550013727 | 9186085 | 8 |
| DSM-007 | 设置位置与轨迹 | `POST /sim/v1/position` | 550013728 | 9186086 | 8 |
| DSM-008 | 注入和恢复告警 | `POST /sim/v1/alarms` | 550013729 | 9186087 | 8 |
| DSM-009 | 注入与撤销故障 | `POST /sim/v1/faults` | 550013730 | 9186088 | 9 |
| DSM-010 | 批量建机与控制 | `POST /sim/v1/batch` | 550013731 | 9186089 | 11 |
| DSM-011 | 检索录像 | `POST /sim/v1/recordings` | 550013733 | 9186090 | 9 |
| DSM-012 | 读取实例状态 | `GET /sim/v1/status` | 550013734 | 9186091 | 19 |
| DSM-013 | 运行指标 | `GET /sim/v1/metrics` | 550013735 | 9186092 | 8 |
| DSM-014 | 关闭本实例 | `POST /sim/v1/shutdown` | 550013736 | 9186093 | 9 |
| DSM-015 | 本机通道快照 | `GET /sim/v1/snapshot` | 550014962 | 9186094 | 8 |
| DSM-016 | ONVIF · 设备服务 | `POST /onvif/device_service` | 550014632 | 9186095 | 14 |
| DSM-017 | ONVIF · Media1 | `POST /onvif/media_service` | 550014633 | 9186096 | 14 |
| DSM-018 | ONVIF · 云台和预置点 | `POST /onvif/ptz_service` | 550014636 | 9186097 | 22 |
| DSM-019 | ONVIF · 事件订阅 | `POST /onvif/events_service` | 550014637 | 9186101 | 11 |
| DSM-020 | ONVIF · 订阅生命周期 | `POST /onvif/events_service/subscription/{subscriptionId}` | 550014638 | 9186106 | 13 |
| DSM-021 | ONVIF · 设备录像管理 | `POST /onvif/recording_service` | 550014639 | 9186107 | 13 |
| DSM-022 | ONVIF · 录像检索 | `POST /onvif/search_service` | 550014640 | 9186108 | 12 |
| DSM-023 | ONVIF · 录像回放地址 | `POST /onvif/replay_service` | 550014641 | 9186109 | 8 |
| DSM-024 | ONVIF · Media2 | `POST /onvif/media2_service` | 550026252 | 9186115 | 12 |
| DSM-025 | ONVIF · Imaging | `POST /onvif/imaging_service` | 550026253 | 9186117 | 9 |
| DSM-026 | ONVIF · 快照读取 | `GET /onvif/snapshot/{lease}` | 550026254 | 9186102 | 4 |
| DSM-027 | 独立 · 单机状态 | `GET /api/status` | 550058536 | 9186103 | 5 |
| DSM-028 | 独立 · 预览 MP4 | `GET /api/preview.mp4` | 550058540 | 9186104 | 4 |
| DSM-029 | 独立 · 注册 | `POST /api/register` | 550058542 | 9186105 | 9 |
| DSM-030 | 独立 · 注销 | `POST /api/unregister` | 550058541 | 9186112 | 9 |
| DSM-031 | 独立 · 上报位置 | `POST /api/position` | 550058543 | 9186113 | 10 |
| DSM-032 | 挂载 · 单机状态 | `GET /manual/api/status` | 550058537 | 9186114 | 5 |
| DSM-033 | 挂载 · 预览 MP4 | `GET /manual/api/preview.mp4` | 550058544 | 9186116 | 4 |
| DSM-034 | 挂载 · 注册 | `POST /manual/api/register` | 550058546 | 9186120 | 9 |
| DSM-035 | 挂载 · 注销 | `POST /manual/api/unregister` | 550058547 | 9186121 | 9 |
| DSM-036 | 挂载 · 上报位置 | `POST /manual/api/position` | 550058549 | 9186123 | 10 |
| DSM-037 | 批量状态 | `GET /api/status` | 550058538 | 9186122 | 6 |
| DSM-038 | 初始化批次 | `POST /api/init` | 550058548 | 9186124 | 5 |
| DSM-039 | 启动批次 | `POST /api/start` | 550058552 | 9186125 | 4 |
| DSM-040 | 停止批次 | `POST /api/stop` | 550058551 | 9186126 | 4 |
| DSM-041 | 销毁批次 | `POST /api/destroy` | 550058550 | 9186127 | 4 |
| DSM-042 | 原生 SIP · 任务配置 | `GET /api/native/config` | 550058687 | 9186128 | 4 |
| DSM-043 | 原生 SIP · 任务状态 | `GET /api/native/status` | 550058688 | 9186129 | 9 |
| DSM-044 | 原生 SIP · 提交任务 | `POST /api/native/start` | 550058686 | 9186130 | 6 |
| DSM-045 | 原生 SIP · 请求停止 | `POST /api/native/stop` | 550058689 | 9186131 | 5 |
| DSM-046 | 原生 SIP · 重置展示状态 | `POST /api/native/reset` | 550058691 | 9186132 | 5 |
| DSM-047 | 原生 SIP · 当前报告 | `GET /api/native/report` | 550058690 | 9186133 | 4 |
| DSM-048 | 原生 SIP · 当前 CSV | `GET /api/native/report/{name}` | 550058693 | 9186134 | 10 |
| DSM-049 | 原生 SIP · 指定批次报告 | `GET /api/native/reports/{runId}` | 550058692 | 9186135 | 4 |
| DSM-050 | 原生 SIP · 指定批次 CSV | `GET /api/native/reports/{runId}/{name}` | 550058694 | 9186136 | 10 |
| DSM-051 | 实验上级 · 注册及心跳观测 | `GET /api/evidence` | 550058695 | 9186137 | 6 |

### 跨接口场景

| 场景 | 场景 ID | 步骤 | 验证目标 |
| --- | --- | --- | --- |
| DSM-052 设备创建、更新、删除与查无结果 | 9186138 | 7 | 创建 D7 后按返回的逻辑 ID 定位，改名，再删除。删除后单查应返回 404，列表为空。 |
| DSM-053 启动冲突、切源、通道与故障恢复 | 9186139 | 11 | 重复启动不应创建新设备，切源和离线后检查通道，清除掉电故障后恢复。 |
| DSM-054 定位、告警、录像与观测 | 9186141 | 7 | 同一设备按通道回读，区分空录像与失败、发送指标与不可观测指标。 |
| DSM-055 批量进度、取消与部分失败 | 9186143 | 5 | 批次取消引用活动 ID，独立失败分支要求 results 同时有成功与失败。 |
| DSM-056 实例隔离与关停 | 9186140 | 4 | 先拒绝旧代请求，再读回本代并提交正确的 runId。 |
| DSM-057 单机注册、定位、预览与注销 | 9186142 | 9 | 未注册定位被拒，注册成功后检查心跳，播放中下载预览，注销后恢复离线。 |
| DSM-058 挂载注册、定位、预览与注销 | 9186144 | 9 | 未注册定位被拒，注册成功后检查心跳，播放中下载预览，注销后恢复离线。 |
| DSM-059 批量初始化、启动、停止与回收 | 9186145 | 7 | 异步操作须经状态接口读回，最终核对本地释放和远端未确认数。 |
| DSM-060 原生任务与普通任务互斥 | 9186146 | 8 | 使用 tcp-single 合成档位，普通批次应被隔离，排空结束后恢复空闲。 |
| DSM-061 按任务 ID 读取报告 | 9186147 | 4 | 提取 runId，检查 HTML、CSV 及报告不可用响应。 |
| DSM-062 订阅、拉取、续租与过期隔离 | 9186150 | 6 | 提取订阅地址末段，退订后再次访问应返回 404 Fault。 |
| DSM-063 快照租约只消费一次 | 9186151 | 3 | 从设备返回的 URI 提取合成租约，首次成功，复用失败。 |
| DSM-064 录像检索分页与释放 | 9186152 | 4 | 提取 SearchToken，用同一令牌查询状态、结果，再释放。 |
| DSM-065 云台与预置位生命周期 | 9186153 | 9 | 运动后停止，在静止状态设置预置位并回读、调用、删除。 |

## 结果解释

管理接口 400 为输入错误，403 为来源、实例或令牌不符，404 为目标或筛选范围不存在，405 为方法不符，409 为状态冲突或部分失败，422 为能力或配置未获允许，500 为内部操作异常。每个接口以具体说明为准。标为「契约保留」和「仅前端容错」的示例只检查客户端行为。批量操作失败须检查 results，取消只影响尚未执行的项。离线回放与 Apifox 在线运行分开记录。

本次脱敏导出 SHA-256 为 `c60e22f66604e408f7067a8e0926aa97914d333267dbd902e6f8c430a00149e1`。原管理接口与原有 29 条选择规则保留 ID。更新响应定义时 Apifox 重新分配示例 ID，请以本版导出中的 renumbered 映射追溯。后续修改应先更新接口与规则，再同步场景的固定断言并重新导出。


## DS-029.3 本地 Mock 引擎验证

2026-12-19 使用 Apifox CLI 2.2.12，按套件 49868 的顺序读取 65 个场景的最新运行配置，组成一个本地集合执行。两轮实发 HTTP 均到达 Apifox 桌面端的本地 Mock 服务。每轮覆盖 434 条独立规则，527 个请求、1,054 条断言全部通过，失败、待执行和跳过为 0。逐步核对了 65 个分组、527 条步骤树记录和 CLI 日志，未采用与明细不符的汇总字段 stats.steps.total。两轮报告在本机保存，未上传云端。验证只覆盖 Mock 契约。

[Apifox 本地 Mock URL 和同路径接口选择说明](https://docs.apifox.com/mock/)
