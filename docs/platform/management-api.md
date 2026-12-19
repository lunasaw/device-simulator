# CLI 和 Web 共用的设备操作

## 候选 v1

仅绑定 127.0.0.1，限定 Host、Origin 和本机令牌 `X-DS-Token`。基础路径 `/sim/v1/`，GET 用于 status、metrics、snapshot。POST 用于 devices、configure、delete、lifecycle、channels、sources、position、alarms、faults、batch、recordings、shutdown。请求体为 JSON 对象，至多 65536 字节。拒绝未知字段或非法选择器。写操作完成后用 status 再读，批量失败读 results。snapshot 成功返回 JPEG，其他返回体读取 ok、action、runId、at、version 及可选 reason。shutdown 要求本实例 runId。

| HTTP | 含义 |
| --- | --- |
| 400、405 | 输入或方法错误 |
| 403、404 | 凭据、来源、实例不符或目标不存在 |
| 409、422 | 当前状态冲突、批量部分失败或未授权的配置与能力 |
| 500 | 未能完成服务端操作，例如持久化错误 |

SOAP 在设备服务地址调用，按 GetServices 再发现。管理接口没有代替上级点播、PTZ、订阅或回放的成功开关。链接及编号在[步骤追溯表](../acceptance/apifox-trace.md)。

两个入口服务于同一台正在运行的设备。联调脚本使用 [CLI](cli.md)，人工联调使用[指标和操作页](web-console.md)。设备未启用页面时仍可独立运行。当前版本的接口及步骤见[Apifox 追溯表](../acceptance/apifox-trace.md)。JSON 样例和 Mock 在 Apifox 维护。

## 已有入口与兼容

- [SingleGbWeb](../../src/main/java/io/github/lunasaw/devicesimulator/gb/SingleGbWeb.java) 独立模式用 `/api/`，挂载模式用 `/manual/api/`。读取 status、preview.mp4，提交 register、unregister、position。保留同源检查、动作头和原请求格式。
- [ConsoleServer](../../src/main/java/io/github/lunasaw/devicesimulator/web/ConsoleServer.java) 的 `/api/status` 读取批次，init、start、stop、destroy 控制普通任务。原生 SDK 工具仍使用 `/api/native/`。旧 init 有数量缺省值，新入口要求显式数量，不能隐式启动大批量。
- 两种模式的 `/api/status` 含义不同。兼容层按实际挂载入口转换，不能把现有批量字段直接当作某台国标设备的状态。

## 只维护一份业务逻辑

CLI 启动和 Web 配置共用配置解析、目标检查和能力判断。运行中的 CLI 子命令与浏览器都进入同一进程的本地控制处理器。处理器只转换输入、核对来源并调用 DeviceManager 或目标设备方法。协议端对同一物理状态的修改也调用这些方法。页面不执行命令行，CLI 不解析页面或模拟点击。

| 动作 | CLI | 人工入口 | 同一份结果 |
| --- | --- | --- | --- |
| 校验并启动 | check、run、start | 选择目标、设备和素材，检查后启动 | 实际配置摘要、能力与启动失败项 |
| 看设备和会话 | status、metrics、wait | 首页、设备详情、异常筛选 | 同一份[指标快照](observability.md)，等待和筛选均为只读 |
| 上下线 | register、unregister、stop、restart | 注册、注销、停止、重启 | 状态、应答和失败原因，停机不影响旁路设备 |
| 改通道与输入 | channel、source | 通道启停、选择已配置输入 | 当前可用性、实际源和下次会话生效项 |
| 定位、告警与异常 | position、alarm、fault | 设置位置、触发或恢复、断流或恢复 | 当前物理状态、影响对象、发送结果 |
| 批量与退出 | 指定设备集合、shutdown | 核对范围后启停，显式结束本次实例 | 逐台结果、已释放数、未确认及失败原因 |

操作语义按[生命周期](../architecture/05-lifecycle-and-state.md)执行。重复请求不重复创建绑定或流。冲突时返回忙或当前状态。已接收、已生效、对端已确认分开显示。控制请求失败保留旧值，超时先读回。设备协议的认证、上级范围和媒体目标校验不能由本地操作绕过。

## 范围边界

控制默认仅本机，监听与发布地址分开。浏览器写操作保持同源检查，CLI 只接本轮受保护的本地实例。源、凭据和目标使用部署配置中的引用，界面与诊断不回显秘密。不会因为对接外部平台而开放远程管理。

不建设通用模板管理、租户角色系统、工作流、异步操作中心或报告服务。已有工具独立保留。需要调整 HTTP 契约时先按工作区 Apifox 规范登记并导出同版脱敏样例，现有接口兼容性另测。
