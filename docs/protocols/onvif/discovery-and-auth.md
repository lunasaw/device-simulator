# 发现、可信身份与认证

新入口启用 [OnvifOptions](../../../src/main/java/io/github/lunasaw/devicesimulator/onvif/OnvifOptions.java)。单播先用 SDK 本机 Discovery 校验精确 XAddr 与 EPR，再读 SOAP 身份。启动后分别统计 Probe 和 SOAP 结果。匿名仅允许字面回环地址，配置 user 和 passwordFile 后 GetSystemDateAndTime 仍公开。开启 multicast 必须显式配置绑定的私网 IPv4 地址，所在隔离 Linux 网络只有一个活动的非回环接口、无网关和其他路由，支持组播，发现端口为 3702 或按 SDK 默认配置 0。未在本次测试中发送独立 UDP 探测或组播。

配对构建设 namespace 才启用持久身份，默认 SDK 收到该字段会拒绝配置。只有同一 namespace 和 httpPort 的 shared=true 设备才共用服务组，限 127.0.0.1 单播且不能开启 SDK 受管录制。SDK 每台仍独占一个 UDP 端口。设置共享端口 0 时同组按首次分配端口提供服务。更多限制与配对自验见[接入记录](../../roadmap/onvif-progress.md)。

## 基线及目标设计

服务于 `T-ONVIF-DISCOVERY`。以设备 D7 和对照 D8 为例。当前实现见 [默认引擎](../../../src/main/java/io/github/lunasaw/devicesimulator/onvif/OnvifEngine.java) 和 [配对引擎](../../../src/paired/java/io/github/lunasaw/devicesimulator/onvif/PairedOnvifEngine.java)。

## 两条发现路径

| 来源与条件 | 交接 | 当前界限与拟改动 |
| --- | --- | --- |
| 默认引擎和独立客户端 | 仅向已分配的 `127.0.0.1:discoveryPort` 发 UDP 单播 Probe。`Discovery.unicast` 收集 500 ms，`proveStart` 要求唯一答复、XAddr 等于本次 SOAP 端点、EPR 有 UUID 前缀，再检验设备信息的型号和序列号 | 上级无需 REGISTER。启动失败移除当前候选并关闭实例。增加失败分类，区分未收到、身份错误、SOAP 超时、工作池拒绝、启动被取消 |
| Voglander 页面发现 | `POST /api/v1/onvif/discovery?node=…` → `OnvifMedia.discover` → 已启用的 ZLM 节点 `searchOnvifDevice`，超时参数 2500 ms。返回的 `onvif_url` 过网络策略，再按地址去重，最多 100 条 | 当前默认单播不会自动出现在该列表。独立 Linux 隔离网段、专门接口和明确授权均满足后才拟开组播，使用 SDK 独立设备模式，IPv4 `239.255.255.250:3702`。核对媒体节点和模拟器处在同一许可链路。无组播条件走手工登记，并单列结果 |
| 配对构建 | `PairedOnvifEngine` 用稳定 namespace 与设备逻辑 ID 构造 UUID，序列号为 `VDS-` 加 UUID。按 UUID 前缀分派 SOAP，每台独立 UDP 端口。发现窗口 250 ms | `b204db9` 的 Group 仅回环单播。共享 HTTP 不等于共享设备身份或所有 UDP 端口。不能据此启用局域网发现 |

SDK 0.1.2 的客户端使用 2005/04 WS-Discovery，服务端另处理 2009/01。请求 Header 给 Action 和唯一 MessageID，Body 带目标 Types。响应为 ProbeMatches/ProbeMatch，使用 RelatesTo 关联请求，取 EndpointReference/Address、Types、Scopes、XAddrs 和 MetadataVersion。优先以已登记 EPR 识别设备，连接前核对来源、授权网段、发布地址和序列号。相同 EPR 多地址只在确认同一实体后合并。相同地址出现两个身份，隔离该映射，不能覆盖旧凭据。SDK 当前忽略非空 Scopes 的 Probe，返回固定元数据版本，缺少完整的 Hello、Bye 和 Resolve 行为。升级前分开登记基础发现与完整发现模式。[ONVIF Core 第 7 章](https://www.onvif.org/specs/core/ONVIF-Core-Specification.pdf)

## 身份与认证策略

- 默认 0.1.2 由 `OnvifServer` 每次启动生成随机 UUID，序列号取其尾段，停启后须预期变化。拟按稳定实验命名空间、D7 和身份算法版本持久化 UUID 与序列号并设置唯一约束。R17、端口、进程号不参与持久身份。首次导入已登记档案时先比对原值，冲突需操作者另建身份或显式重绑。重启时验证 D7 同一身份、D8 不同、旧地址无效、旧代停止不误删新地址。
- SDK 在 `OnvifServer.Config` 传入成对凭据可校验 WS-Security UsernameToken 的 PasswordDigest、Nonce、Created，时钟接口保持公开。当前两引擎均传空凭据。拟从设备凭据引用加载合成测试账号，启动时以受保护的 GetDeviceInformation 校验。时钟成功只计传输可达。对端未授权时停止业务调用，不降到匿名，不在 URI 携带密码。服务端和 RTSP 认证策略分开设置。
- Core 描述 HTTP Digest 和 WS-Security 的适用条件。当前 SDK 的 UsernameToken 支持不能证明 HTTP Digest、TLS 或完整认证一致性。选用受控入口提供 TLS 时分别验证服务地址发布、证书信任和服务端能力声明，握手失败不得回退明文。上游未支持的方式保留为不可选。[Core 认证与时间要求](https://www.onvif.org/specs/core/ONVIF-Core-Specification.pdf)

## 复测脚本设计

1. 先经独立进程分别向 D7、D8 已分配端点发送单播，断言各得唯一 EPR、XAddr，跨实例读回型号和序列号。停止 D7 后旧地址无回复，D8 时钟及受保护信息查询继续成功。对冷启动无回应拟在总预算内限一次重新探测并单列首次失败，身份冲突直接失败。
2. 另在批准的封闭链路验证组播，应有入组记录、发端关联证据、独立客户端匹配结果及停机后无响应。平台登记另验。清理时撤销本实例的成员关系、监听和注册映射。没有此环境记录“未验证”。
3. 用配置模式的同一合成账户测试正确身份和未提供认证的受保护请求，核对成功字段或拒绝状态。凭据轮换后旧客户端停用，旧订阅回收，重新确认设备身份。不得以公开 UTC 时钟通过代替鉴权。
