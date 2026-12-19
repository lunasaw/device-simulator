# Device Simulator 开发与接口自测报告

> 这是上轮默认 SDK 的历史记录。当前 [33 条扩展候选及 Mock 验收](remaining-33.md)采用独立制品与契约，原有报告及其场景数不计入本轮。

2026-12-19 · [操作入口](../../README.md) · [设备能力逐项清单](../capabilities/device-list.md) · [全部任务](../roadmap/development-backlog.md) · [Apifox 接口、场景和步骤](apifox-trace.md)

## 结论与版本

四阶段代码已整合到本地工作树。204 条设备能力中 **171 条有对应实现，其中 32 条有当前接口证据满足该行判据，139 条仍需专项验证**。其余 33 条中 16 条部分实现，16 条需要上游扩展，1 条缺明确的协议与消费约定。不能据此认定全部设备能力已完成验收。

- Git 基线为 master `771a18f724f90403186984019ae6fd2735aa6fe1`。候选包含本地修改和新增文件，未创建新提交。未切换分支。保留原有未跟踪设计、规则及工作区文件。
- 默认制品为 `target/device-simulator-0.1.0-SNAPSHOT.jar`，SHA-256 为 `0f3536e7bd7403b9ad1d2d22071cdda0b0622c969fa08d5559d084ff99286861`。本轮 92 个构建和脚本输入的摘要清单在 `target/ds-review/source-sha256.txt`，清单 SHA-256 为 `3ca4fd282198e4ee028a04388b6b903f87341a97eb44d2c1f0a98f03964b8a26`。清单覆盖 POM、src 中的 Java 及资源、三个 ds 脚本，排除 Finder 文件。构建输出可重新生成，重新打包的时间戳可能改变 JAR 摘要。
- OpenJDK 17、默认 Sip-Proxy 1.8.10 和 Onvif-Proxy 0.1.2。Maven 离线 package 成功，编译 55 个主源文件及 19 个测试源文件。使用 -DskipTests，仅编译测试源码，未执行单元或集成测试。可选配对构建、历史固定提交和原生基准的证据单列，不参与下表。
- 修改范围为 POM、Java 的 core、gb、media、onvif、web，页面资源、可选配对启动适配与服务声明、示例、接口脚本及文档。入口保留既有位置参数、原手动页、批量和原生程序。没有改上游或平台仓库、公共运行环境，没有单独派发 QA、部署、合并、推送或发布。

## 四阶段与能力数

依据 [capabilities.yaml](../capabilities/capabilities.yaml) 的行级阶段统计。27 个任务组和 211 个 TC 编号保留。3 条测试工具及 4 条外部职责另列，未并入设备分母。验收断言和阶段依赖保持原定义。

| 阶段 | 设备项 | 已实现且已验证 | 已实现但未验证 | 部分实现 | 依赖上游扩展 | 待确认 |
| --- | --- | --- | --- | --- | --- | --- |
| 1 基础、接入及双入口 | 39 | 8 | 24 | 1 | 6 | 0 |
| 2 直播与录像 | 71 | 8 | 54 | 6 | 3 | 0 |
| 3 设备行为 | 88 | 16 | 57 | 7 | 7 | 1 |
| 4 批量及稳定性 | 6 | 0 | 4 | 2 | 0 | 0 |
| 合计 | 204 | 32 | 139 | 16 | 16 | 1 |

按模块查看[核心与入口](../capabilities/core-matrix.md)、[国标](../capabilities/gb28181-matrix.md)、[ONVIF](../capabilities/onvif-matrix.md)和[媒体](../capabilities/media-matrix.md)。设备行没有另归为“尚未实现”“SDK已支持但未接入”或“实验分支已有”的项。标为部分实现、依赖上游及待确认的行均保留未完成原因。

| 代码入口 | 实际交付 |
| --- | --- |
| [core](../../src/main/java/io/github/lunasaw/devicesimulator/core) 和 [web](../../src/main/java/io/github/lunasaw/devicesimulator/web) | 共享 DeviceManager、配置事务和代次检查。IPC、NVR、多实例、动态增删通道、模板与持久化、启停、状态、批量限速并行和逐台结果、取消、掉电、断流及心跳故障。CLI 和可选页面读同一快照，外部缺测保留 null |
| [国标](../roadmap/gb-progress.md) | 设备身份和上级隔离，UDP/TCP 信令、认证与续租、心跳及重连、查询、目录分批、远程参数和重启、云台与预置巡航、录像计划与控制、订阅、GPS、告警、多上级及音频。使用锁定 SDK 的请求、解析和事务能力，未做实包专项 |
| [媒体](../roadmap/media-progress.md) | 合成、文件和授权 RTSP 输入、持续共享拉取、主辅 H.264/H.265、PS/RTP、UDP/TCP 双角色、RTCP、JPEG、RTSP、录像预生成和索引、读保护、设备写录、回放和下载控制、PCMA 及同机时钟。未对媒体质量或时钟精度下结论 |
| [ONVIF](../roadmap/onvif-progress.md) | SDK 发现、单播身份自检、受控组播配置、WS-Security、时间与服务、Media1 单通道双 Profile、PTZ、预置、PullPoint、Recording、Search 和 Replay。默认与可选 PR4 通过不同构建隔离。存在下述设备 SDK 边界 |

## 未完成的 33 条

[逐条限制](../capabilities/device-list.md)给出全部编号、实现和缺口。以下按根因合并，不重复计数。

| 范围 | 数量 | 具体原因与处理建议 |
| --- | --- | --- |
| CORE-DOMAIN-003、CORE-API-008 | 2 部分 | 设备、电源、通道选择和指定录像片通过同一个设备对象。SDK 里的云台、预置、订阅及合成事件仍有独立状态。需要可选外置状态提供者，不能用异步复制冒充原子共享 |
| ONVIF-DISCOVERY-003、009 及 ONVIF-DEVICE-009 | 3 部分 | 默认每次重绑 EPR 和线级序列号变化。稳定身份与共享 HTTP 仅配对版，既有冷启动问题本轮没有做规模复验 |
| ONVIF-MEDIA-004、005，ONVIF-REPLAY-005、009、011、012 及 MEDIA-RTSP-003 | 7 部分 | 一个 SDK 端点只选一通道和一对 Profile。缺完整编码选项和实帧对照。单片搜索与回放、受管一次录制不能覆盖多片动态分页、时窗和跨协议一致性。内置回放不支持全部 ONVIF RTP 扩展和反向播放 |
| ONVIF-PTZ-011 及 ONVIF-EVENT-006、007、009 | 4 部分 | 缺轴移动会停止原变倍，运动中写预置被接受。默认事件源固定，主题和属性同步受限，MessageLimit 超界时返回 Fault |
| ONVIF-DISCOVERY-004 至 006、008、010 及 ONVIF-DEVICE-006 至 008 | 8 上游 | 需补发现范围匹配、Hello/Bye、Resolve、HTTP Digest、独立发布地址、虚拟网卡读写与 SOAP 重启。现有本机重启和 GB TeleBoot 不能替代 SOAP SystemReboot |
| ONVIF-MEDIA-006 至 011、ONVIF-PTZ-012、ONVIF-EVENT-008 | 8 上游 | 服务端需增加编码器写入、Media2、HEVC 映射、受控快照 URI、Imaging、共享 PTZ 与事件注入。设备 JPEG 预览和独立 HEVC 源已接入，SOAP 端点尚不具备相应能力 |
| GB-EVENT-010 | 1 待确认 | SDK Alarm 查询分支对应单次通知，缺历史列表语义。当前明确返回 501。需实际消费方提供请求、空集和多条应答样本，确定时间过滤与分页后接入 |

[国标 SDK 最小输入与兼容措施](../roadmap/gb-progress.md)和[ONVIF HTTP 复现及接口建议](../roadmap/onvif-progress.md)记录了锁定包、历史提交、期望与实际值。默认 SDK 直接升级到核过的 0.1.3 仍缺这些设备回调。本轮没有在模拟器内另写完整协议栈。

## 本地使用及接入

[根目录说明](../../README.md)提供可复制启动和停机命令，[CLI 速查](../platform/cli.md)给出 wait 条件、选择器、超时、批量与退出码。传入 `run --config examples/local.properties --instance "$INSTANCE" --web` 后访问 [http://127.0.0.1:19760/](http://127.0.0.1:19760/)。这是启动后的示例地址，本轮测试进程已退出。取消 --web 只保留本机控制。多个实例分别用私有目录，控制端口可设 0。

第三方平台按[部署映射](../architecture/runtime.md)注册目标别名、固定地址、凭据文件和媒体许可。给设备和通道分配独立国标号，ONVIF 通过实际 XAddr 加入。控制页面只选部署授权范围内的别名，外部联调不依赖 Voglander 业务 API。禁止将控制令牌、设备口令或真实服务地址复制进测试报告。

## Apifox 资产

已通过 Apifox MCP 查询方法、工作流和参数定义，核对 [Voglander 项目 6629203](https://app.apifox.com/project/6629203) 与 main 6336767，单独建立 Device Simulator 模块 9078889。入口按服务实际路径组织，没有新建平台业务路由。

| 资产 | 标识及范围 |
| --- | --- |
| 接口目录 102127880 | 新建 23 个接口定义，含本机管理 15 个、SDK SOAP 服务路径 8 个。按路径复用不同 SOAP 操作。新建记录内回填服务映射、契约和示例，未修改既有业务接口，既有接口更新 0 |
| Mock | 回读 29 条独立 JSON 规则及示例引用。14 个 JSON 路径各有成功、鉴权失败，JPEG 路径仅 JSON 失败。SOAP 保留 XML 请求与响应约束。仓库无手写 Mock，未把 Mock 调用当作候选执行 |
| 专用环境 51195170 | 仅本机回环，管理端口 19761，SOAP 端口 19762。运行时注入 dsToken 和随机 dsPrefix，不将真实凭据写入环境或报告 |
| 场景目录 8084264 | 27 个可执行场景，DS-001 为 9185313，DS-002 至 DS-027 顺次为 9185315 至 9185340。全部步骤已回读，关联 262 个请求与 11 个延时 |
| 套件目录 355202 | DS-028 套件 ID **49691**。按 001 至 025、027、026 顺序运行。动态使用接口返回的设备、通道、运行标识、预置、订阅及录像令牌。无活动媒体时没有有效媒体 sessionId 可供提取，使用空闲及未知会话反例 |

[追溯表](apifox-trace.md)列全 23 个接口 ID、场景编号、步骤 ID、关联请求 ID、预期状态码和两轮执行结果。真实请求由 Apifox 官方 CLI 2.2.12 启动，MCP 的 listTestReports 与 getTestReport 分别核对概览。报告需要项目访问权。仅上传概览，逐请求内容与凭据未上传。

## 独立回归

每轮从新建私有目录、全新实例标识和合成数据开始。三个运行器独立启停进程。下表各行是独立请求计数，不能换算为能力 TC 数或独立平台验收数。

| 运行器 | 第一轮 | 第二轮 | 每轮失败 / 跳过 / 未执行 |
| --- | --- | --- | --- |
| 本地管理 HTTP | 212/212，9 组 | 212/212，9 组 | 0 / 0 / 0 |
| 本地 ONVIF 脚本的管理请求 | 81/81 | 81/81 | 0 / 0 / 0 |
| 本地 ONVIF SOAP | 536/536，32 组 | 537/537，32 组 | 0 / 0 / 0 |
| SDK 差异诊断 | 19 次，复现 6 种差异 | 19 次，复现 6 种差异 | 诊断均已执行，不计功能通过 |
| Apifox DS-028 | [报告 28234865](https://app.apifox.com/link/project/6629203/api-test/test-report/28234865)，262/262 | [报告 28234912](https://app.apifox.com/link/project/6629203/api-test/test-report/28234912)，262/262 | 0 / 0 / 0 |

两轮各 27 个场景均执行。每轮 CLI 断言总数 524，failed 和 pending 均为 0，进程退出码 0。云端统计中 steps.passed 为 262，断言的 passed 计数未有效填充，故只报告断言总数与失败数。CLI 实际步骤名称与 MCP 的 262 个请求有序列表逐项相等，覆盖全部 23 个路径。每轮 192 个预期 200，另有 70 个预期拒绝，包含 400、403、404、409 和 422。11 个延时是执行步骤，不是跳过的请求。

第二轮比第一轮多一次 GetRecordingJobState 状态轮询，其他 SOAP 操作计数相同。每轮管理脚本包含 104 次预期拒绝或故障。SOAP 脚本管理层另有 12 次预期错误，SOAP 有 116 次预期 Fault。各脚本验证实际状态码、失败后原值、设备间隔离和清理。6 种诊断差异为网卡查询、编码清单、快照 URI、MessageLimit=17、缺轴变倍、运动中写预置。复现差异只证明限制存在。

- 两轮 Apifox 候选 runId 分别为 `6d8b2a2d-6d66-4546-b550-bc13847b746e` 和 `74de2e0b-cd75-4169-b4f2-9991f2b5f7d7`。DS-026 最后执行，读取关停前状态和末次资源数，随后核实进程退出与实例文件移除。本地管理脚本每轮 5 个实例全部正常退出，远端未确认 0。SOAP 以删除后读回和实例退出核对。仅覆盖本次本机实例。
- 本机脱敏明细在 `target/ds-review/verified1/` 和 `target/ds-review/verified2/`，分别有 http.json、soap.json、apifox.json，属于可重建构建输出。场景与步骤索引已保留在文档。前期试跑、中间制品和可选配对自验未计入本表。
- DS-005、006 只读取本机实验上级条件下的注册、心跳暂停和恢复。DS-008 只验证同机两种服务的状态隔离。DS-010、018 验空闲、非法会话与缺测。DS-012 验令牌和 URI。DS-015 验触发与恢复，协议复位未发实包。DS-025 验错误实例标识，双进程另由本地脚本补验。DS-027 验设备重启，进程退出重载由本地脚本验证。

## 发现与修复

| 问题 | 处理和回归证据 |
| --- | --- |
| Apifox 首次试跑缺少服务关联，生成无效请求地址 | 分别绑定 default、dsSoap 并读回。正式运行直接选专用环境，不依赖手工替换地址 |
| CLI 首次执行未产生可回查的云端概览 | 改用官方 overview 模式，解析实际 URL，同时核对退出码、请求数、断言数和 MCP 报告 |
| NVR 原先只允许停机更换通道表 | 支持在线整表校验及差异更新，隔离已移除通道的旧回调。DS-004 检查新增、下线、撤销和查询拒绝 |
| 持久化及并发的异常路径原先覆盖不足 | 增加只读目录写失败后原值、旧托管文件导入、重启旧令牌、批次取消和多上级计数的 HTTP 回归。验证未启动项不再启动、已启动设备可独立清理 |
| 代码审查发现关键帧指令仅检查活动会话，反馈仅读首块，外部源分块重连 | 新增完整帧调度与参数集检查、复合反馈解析、持续共享解码、最后读者释放和同机时钟对齐。仅编译与接口回归，未实测媒体效果 |
| 默认 ONVIF SDK 的六类不符预期行为 | 保留可执行差异诊断和建议，不修改依赖仓库或放宽原验收断言 |

## 复跑与维护

使用 JDK 17 和当前项目构建依赖，Python 3、PyYAML、Node、FFmpeg 和 FFprobe。管理脚本的写失败场景依赖普通用户的目录权限。确保回环 19761 和 19762 可供本轮使用，运行账号能访问 Apifox 项目，使用官方 CLI 本地登录或运行环境的 APIFOX_ACCESS_TOKEN。运行器会创建自己的一次性候选和实验依赖，不应对常驻服务执行套件。

```sh
mvn -Dmaven.compiler.release=17 -DskipTests package
CHECK_DIR=$(mktemp -d)
npm install --prefix "$CHECK_DIR/runner" --ignore-scripts --no-audit --no-fund apifox-cli@2.2.12
for ROUND in 1 2
do
  python3 scripts/ds-http.py --report "$CHECK_DIR/http-$ROUND.json" || break
  python3 scripts/ds-onvif-http.py --report "$CHECK_DIR/soap-$ROUND.json" || break
  python3 scripts/ds-http.py --apifox "$CHECK_DIR/runner/node_modules/.bin/apifox" --report "$CHECK_DIR/apifox-$ROUND.json" || break
done
python3 docs/capabilities/matrix.py --write
python3 docs/capabilities/matrix.py
```

接口变更先在独立模块核对路径和服务，再维护契约、示例、规则及场景。同步运行器的精确数量检查并核对实际变更的步骤。能力状态和缺口仅在维护源更新，由脚本生成清单、矩阵和任务。规则 ID 与选择头在 Apifox 维护，仓内不复制 Mock。

## 未覆盖

本轮未运行浏览器、前端交互或视觉验收、专项 CLI 测试、额外单元及集成套件、独立 SIP 或发现报文专项、实际 RTP 收流、RTSP 播放、视频解码和音视频质量专项、真实平台联调、性能压测、大规模设备或长期稳定性测试。没有将设备注册、发送计数、SDK 服务自检、JPEG、回放地址或 HTTP 成功推断成外部接收、解码、展示或容量达标。未进行云端 Mock 匹配或前端消费者验收。
