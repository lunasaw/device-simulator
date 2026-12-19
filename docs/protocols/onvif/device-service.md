# Device Service 与平台在线判定

新入口的 `OnvifBinding` 通过 SDK 读取设备型号和实际序列号，并向管理快照公开当前 SOAP 地址及最近外部请求时间。默认 SDK 每次重启产生新序列号，配置 serial 与 wireSerial 不能混用。管理入口本地重启和远程 SOAP SystemReboot 的能力不同。后者以及虚拟网卡读写等待上游补充。已执行的身份、时钟、服务目录和分类能力 HTTP 用例见[本轮记录](../../roadmap/onvif-progress.md)。

## 基线及目标设计

服务于 `T-ONVIF-DEVICE`。默认设备地址是动态分配的 `http://127.0.0.1:{port}/onvif/device_service`。配对模式另有设备路径前缀。客户端按发现结果或授权登记地址访问，不在代码中截短路径。操作及类型参见 [Device WSDL](https://www.onvif.org/ver10/device/wsdl/devicemgmt.wsdl) 和 [Core 第 8 章](https://www.onvif.org/specs/core/ONVIF-Core-Specification.pdf)。

| 调用与载荷 | 设备响应、状态与平台使用 | 验收边界 |
| --- | --- | --- |
| GetDeviceInformation，空操作体 | 返回 Manufacturer、Model、FirmwareVersion、SerialNumber、HardwareId。SDK 默认厂商 `Voglander Lab`，型号取设备 ID，固件 `1.0`，硬件 `ONVIF-MEDIA1-LAB` | `OnvifSoap.identity` 仅读设备信息。`inspect` 还取服务与媒体配置。拟允许模板填报，修改型号后调整当前“型号等于逻辑 ID”判断，改用存档身份比对 |
| GetServices，IncludeCapability 布尔值 | 客户端传 false，解析 Service 列表的 Namespace、XAddr、Version。默认 Device、Media1、PTZ、Events，录像按配置附加 | 逐个 POST 到声明地址，缺项记未支持，不以拼接 URL 代替。拟对 true 核验嵌入能力数据和版本，当前仅以 false 路径为依据 |
| GetCapabilities，Category | 按 Media、PTZ、Events 或 All 查询对应服务地址及能力。`OnvifClient.mediaCapability` 只查 Media | 不将 GetServices 成功计作 GetCapabilities 验收。交叉比对两份服务地址和实际方法可达性 |
| GetSystemDateAndTime，空操作体 | 返回 UTCDateTime，客户端解析日历年月日和时分秒。模拟器 `tick` 要求非空且仍是当前活动实例 | 单独核对校时偏差、跨日、命令时区。拟将录像虚拟时间独立映射，不以录像游标驱动认证时钟 |
| GetNetworkInterfaces、SetNetworkInterfaces，拟新增 | InterfaceToken、NetworkInterface 描述虚拟网卡及地址。返回 RebootNeeded。只有模板授权的模拟参数可变，禁止改宿主网卡、路由或系统 DNS | 先验配置版本、地址政策和资源可用性，出错保留旧读数。需重启时只写候选，重启完成后新端点读回。Voglander 业务设置的允许网段是平台策略，无此写设备操作 |
| SystemReboot，拟新增 | 交给本设备生命周期，先确认任务被接受再释放。恢复配置、身份和地址后发起新探测 | 并发相同操作合并到在途重启。响应丢失先对照代际和探测结果，不连续重启。新服务失败时恢复上一有效配置，无法恢复标离线 |

## 在线认定与故障分界

设备端验收由独立 SOAP 客户端进行。启动后读 GetDeviceInformation，停止后确认端点不可达，再启动并核对身份。CLI 与页面分别列出监听状态、本机自检和最近外部请求，不能把自检结果写成其他平台的在线结论。以下为一个平台消费者的判断方式。

Voglander 的 `onvif-presence.vue` 通过 `POST /api/v1/onvif/devices/{id}/presence/probe` 调用 `OnvifPresence.check`，读回 `GET /api/v1/onvif/devices/{id}/presence`。平台用受信厂商和序列号检查 GetDeviceInformation。无历史样本为 unknown，序列号为空为 unverified，受信身份变化为 identity-changed。服务映射出的 422、504、502 分别对应 authentication-required、unreachable、unverified。连续两次 unreachable 才转 offline，恢复后刷新 lastSeenAt。未配置监控时不能假设定时探测已运行。启用后默认 30 秒一个调度间隔，每轮最多尝试三台匹配受信规则的相机。

验收在隔离平台对 D7 执行探测，记录 checkedAt、lastSeenAt、failedProbes 和身份摘要。停机后观察两次明确超时，再恢复 D7 并重查。拒绝连接等其他异常按实际映射判断，不强求统一转 offline。同步检查 D8 不受影响。内部时钟探测、平台 presence、媒体可读性各有来源和采样时间，失去观察者时展示未知。移除登记前停止本次预览、订阅及检索，平台自行清理档案，模拟器只清本实例资源。
