# GB28181 设备端对接说明

## 新配置入口

[本次实现与证据边界](../../roadmap/gb-progress.md)列出 98 项国标能力对应的候选路径、上游缺口和旧实验迁移。以下配置仅作用于新入口，旧位置参数与批量入口保持原有限制。设备登记 gbTarget=lab 时读取下表中的部署项。设备及通道各自给出 20 位 gbId，不能与其他设备或通道重复。

| 属性 | 取值与生效条件 |
| --- | --- |
| gb.lab.host、gb.lab.port | 上级字面 IPv4 地址和 SIP 端口。缺省地址 127.0.0.1，端口必填 |
| gb.lab.serverId、gb.lab.passwordFile | 缺省上级编号 34020000002000000001。Digest 使用部署提供的单行口令文件，建议绝对路径且仅所有者可读 |
| gb.lab.transport、gb.lab.commandPort | udp 为缺省，命令端口可显式另配。tcp 共用一条到上级的持久连接，命令端口须与注册端口一致 |
| gb.lab.profile、gb.lab.zone | lab 与 sdk 使用 UTF-8，2016 使用 GB2312，2022 使用 GB18030。站点时区默认 UTC。sdk 使用 NTP 兼容时间，识别 PlayBack、streamprofile 及 streamMode |
| gb.lab.mediaHost、gb.lab.mediaMinPort、gb.lab.mediaMaxPort | 默认不启用媒体。显式配置接收端口后，最大连续 64 个，不能与信令端口交叠。只填下限表示单端口。媒体目的地址默认 127.0.0.1，私网上级必须同时指明媒体地址 |
| gb.lab.allowPrivate | 缺省 false。仅获准的隔离私网部署允许 true，显式列出 RFC1918 目标。禁止将控制口对外发布 |
| gb.lab.audioSourceId | 允许发起广播的音频源编号，默认沿用 serverId。反向邀请的信令仍只向配置中的上级发送 |
| gb.lab.alarmHistory | 缺省 false。仅对已约定 `sip-proxy-1` 的上级设为 true，需加载候选 SDK 的独立 history 包。见[历史报警](subscription-and-events.md#历史报警查询扩展) |
| gb.lab.pairAudio | 缺省 false。启用后按同一通道配对广播反向接收和上级 Play 音频邀请，Talk 保持独立 |

信令明细与计数来自同一绑定，保留有限事件，不输出密码、认证头和 XML 正文。新入口不提供本机伪造点播、发送 ACK、设置订阅或声明收流成功的动作。

## 基线与设计依据

本组文件按上级实际发送的消息组织。实现依据为 [模拟器](../../../src/main/java/io/github/lunasaw/devicesimulator/gb/GbEngine.java) 在 771a18f 的分派路径、Sip-Proxy 1.8.10 和 Voglander 55bdcf6d。下文“拟”“建议”和流程图描述目标行为。具体操作的事实、用例和排期从[能力矩阵](../../capabilities/README.md)按 GB 组号查找。所有设备能力可直接由独立 SIP 上级驱动。专项中的 Voglander API、缓存和页面只解释一种消费方式。换上级时按配置选择版本与兼容参数，[CLI 和 Web](../../platform/management-api.md)不调用上级的业务接口。

| 业务 | 请求方向及关键节点 | 任务 |
| --- | --- | --- |
| [注册与在线](registration.md) | 设备到上级，注册租期和心跳新鲜度分开取证 | T-GB-REG |
| [目录和查询](query-and-catalog.md) | 上级查询，设备以独立事务返回结果 | T-GB-QUERY、T-GB-CATALOG |
| [实时点播](live-stream.md) | 上级发 INVITE，设备等 ACK，接收端独立解码 | T-GB-LIVE |
| [历史录像](recording-and-playback.md) | 按通道检索，建立历史会话，INFO 控制，接收结束 | T-GB-PLAYBACK |
| [控制与配置](device-control.md) | 写入、读回、重启确认效果 | T-GB-CONFIG |
| [云台和镜头](ptz.md) | 通道动作、停止、预置位和巡航 | T-GB-PTZ |
| [订阅与告警](subscription-and-events.md) | 请求、租约、反向通知与恢复 | T-GB-EVENT |
| [位置](mobile-position.md) | 设备采集、按请求或订阅上报、独立上级核对内容 | T-GB-GPS |
| [音频](audio-and-talk.md) | 广播反向邀请与平台直接对讲分别测试 | T-GB-TALK |

## 标准与实现的适用边界

[国家标准目录](https://std.samr.gov.cn/search/stdPage?q=GB%2FT28181)列明 2011、2016 已废止。[公安部标准信息](https://ywtb.mps.gov.cn/gabzh/portal/stdDetail/313810)与[国家标准全文公开系统](https://openstd.samr.gov.cn/bzgk/std/newGbInfo?hcno=8BBC2475624A6C31DC34A28052B3923D)确认 2022 版自 2023-07-01 实施。条文交叉核对位置为 Sip-Proxy 固定快照 [2022 文本](https://github.com/lunasaw/Sip-Proxy/blob/553ac85f27f09732d4cf8783f1251d40b4634bf7/doc/protocol/2022/GBT-28181-2022.md)、[2016 文本](https://github.com/lunasaw/Sip-Proxy/blob/553ac85f27f09732d4cf8783f1251d40b4634bf7/doc/protocol/2016/GB28181-2016.md)，可按章节查同目录 PDF。转写存在 OCR 与标点误差，实施时用正式标准核对字段顺序、枚举及附录。本设计未做标准认证。下文条号默认 2022 版。

| 目标档 | 协商和默认行为建议 | 互操作测试 |
| --- | --- | --- |
| 现有实验室 | 维持 UTF-8、短租期、固定环回、可选有界 Voglander 模式 | 存量 JAR 正反例全保留，不能从 ASCII 报文推出中文可用 |
| 2016 兼容 | 按 6.10 宜用 GB2312，按设备模板确定编码和旧字段集合 | 旧单点坐标、中文名称、未知可选字段、无版本头 |
| 2022 目标 | 6.10 使用 GB 18030，附录 I 在注册及响应识别 X-GB-Ver，3.0 对应 2022，2.0 对应 2016 | 核对成功和挑战头，验不在 GB2312 的字符、位置列表、streamnumber、扩展查询 |
| 旧版或未知 | 1.0、1.1 仅记录为 2011 及修订，缺头记未知。只接受配置允许的交集 | 禁止静默启用扩展或从失败包猜版本，无法定位时保留诊断 |

业务适配应优先走[SDK 扩展清单](../../roadmap/gb-sdk.md)。按上级绑定确定编码，先查原始字节长度、Content-Type、XML 声明，再按约定解码。按编码后的字节数写 Content-Length。不要沿用目前将整个数据报转为 UTF-8 字符串再交解析器的方式处理 GB 18030。回归加中文和混合字节分片，拒绝外部实体、超限报文和重复关键节点。版本头仅表示对端声明。

## 共用时序及错误语义

R17 在实验室启动 D7，设备标识 34020000001320000007，C1 通道 34020000001310000007，SN 701 用于首次录像检索，后续新请求另发 SN。编号取自现有 132/131 兼容约定，NVR 新模板按附录 E 另配主设备类型和子通道编号。Voglander 的 HTTP 地址以下均相对 /api/v1。抓包用脱敏关联键，runId 与代际只保存在模拟器映射，不向国标 XML 强加内部字段。

1. 按配置的上级、传输和端口识别来源，分开核对 Request-URI、To、From 与 XML DeviceID。多台共享监听器时，先查设备绑定再查通道隶属，拒绝跨设备引用。路由不明的回包仅计数。用 [RFC 3261](https://www.rfc-editor.org/rfc/rfc3261.html) 第 9、12、13、17 节处理事务、ACK 与 CANCEL 特例。响应相关键含上级、代际、Call-ID、CSeq 数字和方法、Via branch。对话键含双方 tag，CSeq 每方向递增。
2. [MESSAGE](https://www.rfc-editor.org/rfc/rfc3428.html) 携带 Application/MANSCDP+xml。XML 根 Query、Control、Notify、Response 配合 CmdType 分流，SN 为数字串原样关联。事务接收、业务响应、状态已应用、接收方已消费各存时间和失败原因。反向 MESSAGE 是独立事务。用上级、代际、目标、根、CmdType、SN 和规范化业务体摘要去重操作。对话内命令另核对对话和顺序。批次按内容区分，不能仅凭相同 SN 丢弃第二批。重复事务回缓存应答，重复控制禁止二次副作用。
3. 拟复用 SDK 事务计时，区分 UDP 重传与 TCP 回应等待。保留现有实验室 2300 ms 截止作为独立档，禁止应用层和栈双重重发。每项设置业务总截止和最大在途，超限时分开报无响应、结果不完整、回读不符。业务写超时先回读，未知状态不自动重放。幂等缓存至少覆盖配置的事务重传窗口，容量耗尽拒绝新操作，保留停止名额。注销、代际变化、超时、测试清理撤销未完成工作，隔离迟到回包并保留有界终态。
4. 可识别且来源合法的错误按事务类型区分格式错误、目标未知、未支持方法、不可接受 SDP、资源不足。不伪造“执行成功”。旧实现对不支持的查询发 501，对部分不匹配请求静默忽略。拟新增处理需保留 ACK 无响应和非本绑定丢弃语义。每个矩阵断言还需覆盖重复、迟到、另一设备不受影响以及关闭后端口和定时器回到基线。
