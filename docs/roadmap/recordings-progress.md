# 多片设备录像与回放

扩展候选通过 `OnvifServer.Extensions.recordings` 注入 [SharedRecordings](../../src/extended/java/io/github/lunasaw/devicesimulator/onvif/SharedRecordings.java)。默认构建继续使用锁定 SDK。扩展候选需要包含 `RecordingProvider` 的 Onvif-Proxy 源码。构建见 [build-extended.sh](../../scripts/build-extended.sh)。

## 启用条件与数据边界

下列配置在 D7 上提供 C1 的两段相邻预置录像和一个空洞后的独立片段。设备需绑定 `onvifTarget=local` 并具有 C1。启用扩展后，录像目录包含此设备的全部通道。`channel` 选择默认 main、sub 对应的通道，其他通道使用通道 ID 前缀。

```properties
onvif.local.extended=true
onvif.local.recordings=true
onvif.local.channel=C1
device.D7.archive.C1.A=1796083200000,red,120000,time
device.D7.archive.C1.B=1796083320000,blue,120000,time
device.D7.archive.C1.C=1796083455000,green,45000,time
```

仅允许回环地址。不能同时配置 `clip`、`replay` 或 `recordingDirectory`。需要任务接口时另设 `onvif.local.user` 和 `onvif.local.passwordFile` 指向专用凭据，且媒体存储配额大于零。未认证配置只开放只读录像目录、检索和 URI 查询。实例配置不能越过设备启动代际访问下一代存储。

[Archive](../../src/main/java/io/github/lunasaw/devicesimulator/media/Archive.java) 维护已封存的单一索引。ONVIF 将时间连续、编码和类型相同、归属相同的片段组成一条覆盖记录。预置素材按片段边界、标识与源版本生成键，写录任务的首片使用保留标识。记录、视频轨道、任务令牌分别包含设备与通道作用域。一个任务可控制一条手动写录，不能接管计划写录。Active 等待实际接收编码帧，Idle 等待完成封存，每次等待上限 7 秒。故障时通过 SOAP Fault 与任务状态反馈。未封存的数据不出现在检索结果里。

## 能力与证据

| 编号 | 代码路径及行为 | 当前检查与证据缺口 |
| --- | --- | --- |
| ONVIF-REPLAY-005 | 上游 `OnvifRecordingSearch` 每个游标独立持有快照。支持来源和记录过滤、MaxMatches、页长、续租、消费与 EndSearch。每台最多 32 个搜索，每页至多 64 条，租期上限五分钟。客户端按 `earliest < to && from < latest` 做 UTC 半开区间相交 | 内存 SOAP Mock 检查分页、快照隔离、无重项、过期、非法参数不推进、空洞与跨洞。未做当前候选在线验收 |
| ONVIF-REPLAY-011 | 上游 `OnvifRecordingJob` 通过提供者读写手动任务。模拟器复用同一个媒体写入器、存储配额和发布逻辑 | Mock 检查认证开关、模式变更、读回、冲突参数和失败状态。未测真实编码、落盘、配额故障和解码 |
| ONVIF-REPLAY-012 | `DeviceMedia.query`、`continuous` 与两个协议的历史游标共用封片索引和读引用 | Mock 检查同一 UTC 对应同一素材和帧序号、相邻边界、跨通道隔离、释放一条租约不影响另一条。未对比实际协议画面 |
| MEDIA-RTSP-003、ONVIF-REPLAY-009 | [ReplayRequest](../../src/main/java/io/github/lunasaw/devicesimulator/media/ReplayRequest.java) 校验 clock 范围、Scale、Immediate、Rate-Control 和 Frames。[Stream](../../src/main/java/io/github/lunasaw/devicesimulator/media/Stream.java) 为每个读者保留连续区间，允许在其中重新定位。旧代发送与 PLAY 应答按输出顺序串行 | Mock 检查两读者不同窗口、半开末帧、重新定位、拒绝跨洞和越权范围、应答字段及时间戳扩展布局。未连 RTSP，未验接收、解码、速率、旧包残留或代理释放 |

`FindRecordings` 的作用域按 [ONVIF Schema](https://github.com/onvif/specs/blob/development/wsdl/ver10/schema/onvif.xsd) 处理。时间范围由客户端在拿到每页后相交，协议边界见 [Search WSDL](https://www.onvif.org/ver10/search.wsdl)。上游目录有 4096 条保护上限，当前 SDK 客户端有 16 页轮询预算，外部调用方需单独处理超限。

回放 URI 只绑定到核对过的连续区间。取到地址后仍需播放端以 `Range: clock=20261201T000100Z-20261201T000300Z` 等方式明确请求窗口。未指定窗口时从该记录开头播放。重定位支持 `Immediate: yes`。控速范围为正向 0.25 至 8 倍。无节拍传输限交织 TCP 和 1 倍。支持 `all`、`predicted`、`intra` 及正整数毫秒间隔 `intra/N`。当前历史编码按全帧内图像处理。SDP 携带轨道令牌，每个访问单元首包带原始 UTC、标记与 PLAY 的 CSeq 低字节。字段依据 [ONVIF Streaming 第 6 章](https://www.onvif.org/specs/stream/ONVIF-Streaming-Spec.pdf)。不声明反向播放、排队播放、HTTP 隧道或全协议符合性。代理未传入时间窗时不能把 URI 查询成功当作定时播放成功。

## 可复现的内存契约检查

本轮按收紧后的范围仅计 Java 17 编译与 Mock。上游 [Onvif-Proxy](https://github.com/lunasaw/Onvif-Proxy) 候选源码根目录执行以下命令。脚本使用内存提供者、XML 封装解析与请求分派，不启动服务器。36 次请求分派通过，0 跳过。

```bash
javac --release 17 -proc:none -d target/recordings-mock \
  onvif-server/src/main/java/io/github/lunasaw/onvif/server/{OnvifWire,OnvifReplay,RecordingProvider,OnvifRecordingJob,OnvifRecordingSearch}.java \
  scripts/RecordingProviderCheck.java
java -cp target/recordings-mock io.github.lunasaw.onvif.server.RecordingProviderCheck
```

模拟器根目录使用同版扩展候选运行 [ReplayWindowMock](../../scripts/ReplayWindowMock.java)。脚本提供内存设备端口和无网络输出，使用合成素材描述与未启动的读者，仅读取窗口、引用和轨道契约。当前源码检查 37 项通过，0 跳过。两份脚本的计数单位不同。

```bash
javac --release 17 -proc:none -cp 'target/extended/device-simulator.jar:target/extended/lib/*' \
  -d target/recordings-mock scripts/ReplayWindowMock.java
java -cp 'target/recordings-mock:target/extended/device-simulator.jar:target/extended/lib/*' \
  io.github.lunasaw.devicesimulator.media.ReplayWindowMock
```
