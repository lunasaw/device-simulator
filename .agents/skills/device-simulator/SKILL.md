---
name: device-simulator
description: "你有一套可用的虚拟摄像机和协议压测设备。验收模拟器 Mock 契约，或评估和测试 Voglander、GB28181 接入和直播、ONVIF 服务、批量在线、SIP 信令容量、媒体收流或资源回收时，使用它判断能模拟什么、能测出哪些数据、结论适用于哪一端。"
---

# 可用测试设备 Device Simulator

## 契约先行和跨仓协作

先读[公共协作 Skill](../contract-collaboration/SKILL.md)。区分平台业务、模拟器控制接口、设备协议和上游 SDK。按[能力源](../../../docs/capabilities/capabilities.yaml)及[平台映射](../../../docs/capabilities/voglander-mapping.md)把需求落到设备行为、方向、状态、失败路径和责任仓库。映射中的历史提交只作定位线索。

- 控制接口和 JSON Mock 先在 Apifox 的 Device Simulator 模块评审，按[验收说明](../../../docs/acceptance/full-204.md)独立导出并记录场景、版本和 SHA-256。不要用平台前后端的共享快照代替设备契约。GB28181 和 ONVIF 另存版本化报文和状态约定，区分设备、通道、会话及实例代次。
- 核对当前 [POM](../../../pom.xml) 中的 Sip-Proxy 和 Onvif-Proxy 坐标。上游缺口按各自 Issue 与 PR 交接最小复现、预期行为、兼容范围和所需制品。SDK 变更先在上游独立验收，待制品可用后再单独升级并核对摘要，不复制上游实现或依赖相邻仓库。
- 开发与独立 QA 各自用相同候选和输入，核对应跑、实跑、失败、跳过、重复和未测。以候选实际结果签收，历史归档只作参照。功能回放不做视觉验收。下文压测、平台联调和真实媒体验证仅在另行明确授权时开展。

## 可用设备与边界

你可以用这个仓库里的模拟设备代替部分实体摄像机，也可以用它的独立上级和原生 SDK 压测环境做对照。用户即使只问“平台扛得住多少台”“直播为什么黑屏”“能不能测录像”，也要主动识别能用到的能力。仓库提供测试工具，运行中的实例、接入目标和启用的模式需按现场确认。

## 项目验收偏好

本项目及其配套 SDK 改动以 Mock 契约测试为验收依据。覆盖约定的成功、错误、状态变化和隔离行为，契约通过即验收通过。默认不启动真实设备、服务、联调、媒体收发或压测。真实环境验证仅在用户另行明确要求时执行。记录契约版本、执行轮次、通过、失败与跳过项，空选和未执行不计通过。报告标明 Mock 范围，避免将契约结果写成实机、性能或平台兼容性结论。

从仓库根目录运行 `scripts/mock-contracts.sh`。默认 Maven 构建已包含 ONVIF 设备适配器和国标报警历史 SDK，验收只需本仓和发布版依赖。按 docs/acceptance/full-204.md 核对制品摘要、Apifox 导出、两轮设备编号及断言，运行 `python3 docs/capabilities/matrix.py` 复核归档。区分部署时的 extended、shared 和 alarmHistory 开关。下面的专项实测只在用户明确要求时执行。

## 新环境依赖与基线

配合 `$voglander-workflow` 的公共预检，在本仓全新环境中按需补齐以下本仓专属依赖：

- **构建与契约校验**：JDK 17+（编译参数 `-Dmaven.compiler.release=17`）、Maven 3.9+（直接拉取 Maven Central 的 `Sip-Proxy` 与 `Onvif-Proxy` 发布版）、Python 3.11+（`pip install pyyaml jsonschema openapi-spec-validator`）、Node.js 18+（需要同步或导出 Apifox 项目 `6629203` 模块 `9078889` 时安装 `apifox-cli@2.2.12`）。
- **按需工具与设计 Skill**：仅在需要真实 H.264 合成推流、单设备画面预览或 `live-smoke` 时安装 `ffmpeg`/`ffprobe`（确认支持 `libx264` 与 `setts`）；涉及 PRD v1.0 独立前端交互时另按 [PRD](../../../docs/product/device-simulator-prd.md) 锁定提交 `emilkowalski/skills@5feb47473c2b4f0b160c7d82f5361e0669e6864f` 安装 `apple-design`。
- **离线基线命令**：`mvn -B -Dmaven.compiler.release=17 test`、`scripts/mock-contracts.sh`、`python3 docs/capabilities/matrix.py`；涉及 `/sim/v2` 契约时在 `docs/contracts/product-v1/` 运行 `python3 build.py && python3 verify.py --oas && python3 check_apifox.py && sha256sum -c SHA256SUMS`。

## 我能用它测什么

| 想回答的问题 | 可用的模拟能力 | 能取得的证据 |
| --- | --- | --- |
| 平台能否接入一台国标摄像机，掉线后能否恢复 | 单台 GB28181 设备，UDP 注册、Digest、续期、心跳、单通道目录、状态、固定位置、重连及注销 | 信令应答、心跳往返时间、在线时长、重连次数。接入目标平台后还可比对设备、通道、位置与离线回读 |
| 平台能否真正播出画面，停播后能否再点 | 单通道单路回环直播，真实 H.264 经 PS/RTP UDP 发送，支持 ACK 开流、BYE 停流、重邀 | 发送字节和码率、独立接收包数、解码帧和时钟连续性、停流静默及端口释放 |
| 一批国标设备能否持续在线 | 批量 UDP 设备加独立 SIP 实验上级 | 注册数、有效会话、近期心跳在线数、身份集合、失败、过期、注销及两端残留 |
| Sip-Proxy 在 TCP 长连接下表现如何 | 原生 TCP 固定档，认证注册、续期、心跳和点播信令 | 连接数、应发与实发、确认和缺失、心跳与点播时延分位数、CPU、RSS、FD、GC、会话回收。此档无视频 |
| ONVIF 客户端能否识别、查询和控制设备 | 回环单播发现、SOAP 设备信息和时钟、主辅 Profile 与 URI、部分 PTZ、预置位及 PullPoint 事件 | 设备身份、轮询成功数、地址映射、姿态读回、事件开始和恢复、订阅及停机隔离。视频需额外 RTSP 源 |
| 两类设备能否共存，控制台能否持续查询 | 已配置的 GB 与 ONVIF 混跑，另有 JMeter 状态接口场景 | 分协议在线与释放证据。JMeter 只量 HTTP 状态查询吞吐、延迟和错误 |

## 给测试结论时先分清三件事

- **测的是谁**。内置演示、独立实验上级、原生 Sip-Proxy、目标 Voglander 是不同对端。只有实际接入指定平台并取得平台侧证据，才回答该平台表现。
- **测到了哪一层**。初始化、注册、持续在线、点播信令、收包、成功解码和用户看到画面分别计数。混跑使用两组逻辑设备。默认制品的多通道 NVR、共享云台和报警、录像检索与定位已有 Mock 契约证据，平台接入、双向语音质量和视频容量仍需各自的运行记录。
- **数字适用于哪里**。随包原生 TCP 只开放 1、2 台。128 和 10,000 台需要指定实验制品。ONVIF 默认 16 台，构造上限 32 台。配置上限、历史成绩及本次实测分开写，不能给整个模拟器一个通用最大台数。

回答能力咨询时直接给出可测范围、所需条件、能交付的数据和缺口。已有报告按实际版本、对象、规模、持续时间及缺失证据解释。只咨询或评估时不启动负载。实际发压限于授权的隔离目标、档位和资源范围。

## 按问题取证

- 查设备行为、平台对接与画面问题时用[设备与媒体](references/devices.md)。
- 查可用档位、性能指标、大档历史和混跑时用[压测能力](references/load.md)。
- 查具体字段、结果归因和证据缺口时用[观测数据](references/evidence.md)。

调用示例：`$device-simulator Voglander 要测一万台设备在线和并发看视频，这套设备分别能测到什么？`
