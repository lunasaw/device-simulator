<div align="center">

# 📹 Device Simulator

### 面向 GB28181 / ONVIF / RTSP 的独立虚拟摄像机、协议实验室与信令验收工具

[![Java](https://img.shields.io/badge/Java-17-orange?logo=openjdk)](https://openjdk.org/projects/jdk/17/)
[![Sip-Proxy](https://img.shields.io/badge/Sip--Proxy-1.8.12-blue)](https://github.com/lunasaw/Sip-Proxy)
[![Onvif-Proxy](https://img.shields.io/badge/Onvif--Proxy-0.1.4-blue)](https://github.com/lunasaw/Onvif-Proxy)
[![Vue](https://img.shields.io/badge/Vue-3.5-42b883?logo=vue.js&logoColor=white)](web/package.json)
[![CI](https://github.com/lunasaw/device-simulator/actions/workflows/build.yml/badge.svg)](https://github.com/lunasaw/device-simulator/actions/workflows/build.yml)
[![License](https://img.shields.io/badge/License-Apache--2.0-blue.svg)](LICENSE)
[![GitHub Stars](https://img.shields.io/github/stars/lunasaw/device-simulator?style=flat&color=yellow)](https://github.com/lunasaw/device-simulator/stargazers)
[![PRs Welcome](https://img.shields.io/badge/PRs-welcome-brightgreen.svg)](https://github.com/lunasaw/device-simulator/pulls)

[🚀 快速开始](#-快速开始) · [📸 界面截图](#-界面截图) · [📊 已验证证据与能力边界](#-已验证证据与能力边界) · [✅ 功能模块](#-功能模块) · [📚 文档总览](docs/README.md) · [📋 能力清单](docs/capabilities/device-list.md)

</div>

**Device Simulator** 是一个基于 **Java 17** 的独立视频设备模拟器，面向 **GB/T 28181、ONVIF、RTSP** 协议调试、平台联调与隔离契约验收。无需准备实体摄像机，即可在单一本地进程中模拟 IPC、多通道 NVR、本地测试上级/下级与 ONVIF 客户端，并提供同源 Web 控制台与脚本化 CLI（`/sim/v1` 与 `/sim/v2`）。

- 国标 SIP 信令能力基于 [Sip-Proxy](https://github.com/lunasaw/Sip-Proxy)（当前 `pom.xml` 锁定 `1.8.12`）
- ONVIF 协议能力基于 [Onvif-Proxy](https://github.com/lunasaw/Onvif-Proxy)（当前 `pom.xml` 锁定 `0.1.4`）
- 配套平台与消费者映射参考 [Voglander](https://github.com/lunasaw/voglander)（参见[业务映射](docs/capabilities/voglander-mapping.md)）
- 内置控制台位于 [`web/`](web/package.json)，基于 **Vue 3 + Ant Design Vue + Pinia + Vue Router + Tailwind CSS + Vite**，经 JDK 内置 `HttpServer` 同源托管，无数据库、无 Redis、无登录墙

> **基线说明**：下文命令与能力边界以已提交的 `master@78bc3c9` 为准（`pom.xml` 版本为 `0.1.0-SNAPSHOT`，尚无 Git Release Tag 与已发布镜像）。

<div align="center">

![Device Simulator 开发预览概览：7 帧慢速轮播覆盖场景管理、新建场景、工作台、模拟设备、测试中心、运行中心与协议实验室](docs/readme-assets/device-simulator-overview.gif)

<sub><b>开发预览（非 `master@78bc3c9` 发布基线）</b>：由本地 <code>127.0.0.1:18090</code> 工作树运行态录屏（<code>03:43–04:48</code>，已裁切浏览器与桌面区域）抽取 7 帧合成的慢速轮播动图（1280×588，767 KiB，每帧停留约 2.5s / 总长 17.5s）。画面展示的是工作树中 <code>DS_V2_ENABLED=1</code> 统一控制台预览与纯 Java <code>160×96</code> 合成彩条（非实机/外网联调）；源录屏自带白色手形光标（场景管理 <code>S2</code> 与测试中心右栏标题有局部遮挡，无法裁除）。</sub>

</div>

---

## 🎯 应用场景

- **零实体设备联调视频平台**：模拟单机 IPC、云台球机与多通道 NVR，提供注册鉴权、心跳、目录、状态、位置、PTZ、告警、设备录像检索与实时出流。
- **回环协议排障与五阶段定位**：在同一本地实例内配对设备端与测试端，按 `SIGNAL → SEND → FIRST_PACKET → DECODE → PRESENT` 拆解失败环节，避免把“不可观测”误报为 0 包。
- **脚本化自动化回归**：通过 `sim`（`/sim/v1`）与 `sim v2`（`/sim/v2`）CLI 在无浏览器环境下执行检查、启停、条件等待、预览计划与幂等写入，按退出码 `0–7` 判定结果。
- **隔离 Mock 契约验收**：离线复跑 204 条设备能力契约、Apifox `DS-029.3` 65 个接口场景及 `DS2 2.0.0-rc.3` 138 个控制面操作，无需外网、上游源码或真实设备。
- **受控信令基准与对照**：使用 `compose.unified.yaml` 随包 1 / 2 台原生 TCP 任务做隔离验证；定制补丁制品下另有原生 TCP 10,000 连接纯信令历史基准（无视频，详见下文边界）。

---

## 🌟 核心特色

| 特色 | 说明 |
| --- | --- |
| **零外部中间件单进程** | 仅依赖 JDK 17 与内置 `HttpServer`，无需 Spring Boot、数据库或 Redis；状态与临时文件落在私有目录，默认只绑定 `127.0.0.1`。 |
| **双入口同源状态** | Web 控制台与 CLI 共用同一实例、同一套设备动作与指标，避免出现“页面显示一套、脚本读到另一套”。 |
| **诚实观测与拒绝伪造** | 严格区分 `LOCAL` 源画面与 `RECEIVER` 实收解码帧；外部不可观测对端标 `UNCONFIRMED` 且省略接收计数；无首包报 `TIMEOUT`；`SIGNAL_ONLY` 不分配媒体端口。 |
| **安全护栏与并发控制** | 控制面 `/sim/v2` 支持 `PREVIEW / EXECUTE` 计划签名、`If-Match` 乐观锁（冲突 `412` / 过期计划 `409`）、`Idempotency-Key` 幂等、破坏性操作二次确认与日志脱敏。 |
| **单机、批量与实验上级解耦** | 逻辑设备、协议身份与通道分别寻址，同一物理态单写；独立实验上级与目标平台证据分开统计，防止混用结论。 |
| **双模合成媒体（可选 FFmpeg）** | 既有 `SingleGbMain` 与本地预览使用 FFmpeg 生成合成 H.264/PS；PR #25 的 `v2.adapter` 在无 FFmpeg 时内置纯 Java `SyntheticMediaCodec`（160×96 彩条 H.264 / PS / RTP / PCMA / fMP4 / WAV / JPEG）回退。 |

---

## 📸 界面截图

> **素材来源与局限声明**：以下 6 张静态截图采集自隔离端口 `http://127.0.0.1:19877/` 上当前工作树构建产物 `web/dist` 的 **`?mock=1` 离线契约回放**模式（1024×640，无外联、未触碰 `18090`），仅用于展示界面结构与交互布局，**属于开发预览**，不代表 `master@78bc3c9` 纯净构建，也不代表真实设备接入、媒体画质或压测成绩。部分工作树 UI 细节见图下说明。

### 1. 工作台与多通道设备

<table>
  <tr>
    <td align="center"><img src="docs/readme-assets/screens/01-workbench.png" alt="工作台自适应卡片视图与跨场景端口冲突提示" /><br/><b>工作台（自适应卡片视图、端口冲突与鉴权告警）</b></td>
    <td align="center"><img src="docs/readme-assets/screens/02-devices-nvr-4split.png" alt="模拟设备 16 通道 NVR 四分屏分页视图" /><br/><b>模拟设备（16 路 NVR 通道树、四分屏分页 1/4）</b></td>
  </tr>
</table>

<sub>*工作台筛选栏中两个下拉框在当前工作树离线预览下占位文本渲染为空；`NVR-003` 卡片外框显示警告色但不含内联错误文案。*</sub>

### 2. 测试端关系图与协议实验室

<table>
  <tr>
    <td align="center"><img src="docs/readme-assets/screens/03-peers-graph.png" alt="测试端连接关系图（GB28181 与 ONVIF 只读拓扑）" /><br/><b>测试端 · 连接关系图（缩放平移不改授权）</b></td>
    <td align="center"><img src="docs/readme-assets/screens/04-lab-idle.png" alt="协议实验室双栏调试与默认收起的交互时间线" /><br/><b>协议实验室（双栏调试 · 初始待机与收起时序）</b></td>
  </tr>
</table>

<sub>*连接关系图中央连线状态标签存在轻微纵向重叠（当前工作树 UI 细节）。协议实验室另在本次 `?mock=1` 复核中发现点击「验证首包超时」存在重复追加 `Play LIVE` 的未修复前端 Mock 问题，故此处仅展示初始干净视图。*</sub>

### 3. 测试中心与运行中心

<table>
  <tr>
    <td align="center"><img src="docs/readme-assets/screens/05-test-center.png" alt="测试中心压测配置与三列清理账本" /><br/><b>测试中心（临时生成 + 固定身份与三列清理账本）</b></td>
    <td align="center"><img src="docs/readme-assets/screens/06-runtime-ports.png" alt="运行中心端口占用反查表" /><br/><b>运行中心 · 端口占用反查（跨场景不自动切换）</b></td>
  </tr>
</table>

<sub>*测试中心右侧 `task-press-001` 为内置静态 Mock 样例，非真实压测记录；运行中心 `?mock=1` 样例中「占用端口」KPI 显示 `—`、表格「状态」列为空（以真实后端运行时为准）。*</sub>

---

## 📊 已验证证据与能力边界

### 已有归档证据（严格限定在各自提交、制品与范围）

| 范围 | 归档结果 | 制品与范围限制 | 证据文档 |
| --- | --- | --- | --- |
| **204 条设备能力 Mock 契约** | 两轮连续 **204/204**（CORE 14 / GB 98 / ONVIF 64 / MEDIA 28），失败/跳过/重复均为 0 | 候选 `f098356`，Sip-Proxy `1.8.12` + Onvif-Proxy `0.1.4`；内存对端与模拟时钟，不含实机/FFmpeg/压测（另有 3 条测试工具与 4 条外部观察未入分母） | [full-204.md](docs/acceptance/full-204.md) |
| **旧控制面 Apifox DS-029.3** | 两轮 **65/65** 场景、**527/527** 请求、**1,054/1,054** 断言 | 候选 `52b45ae`，Apifox 本地 Mock 引擎，不含真实设备与平台联调 | [ds-029.3/README.md](docs/acceptance/contracts/ds-029.3/README.md) |
| **DS2 `2.0.0-rc.3` 控制面与 `sim v2` CLI** | **138** ops / **226** schemas / **374** mocks / **55/55** SHA-256，全量单测与契约回归通过（71 项） | PR #23（基线 `314d520`），默认隔离 Mock 网关，不含外网直连、Voglander 联调或压测 | [ds2-v2-mock-contracts.md](docs/acceptance/ds2-v2-mock-contracts.md) |
| **8 模块 Web 控制台（`web/`）** | 单测 9/9、类型检查与 Vite 构建、`mvn verify` 74/74、Playwright `1440×900` 与 `390×844` 功能回放 **8/8** | PR #24（6 条离线 `?mock=1` + 2 条 `ControlServer --web` 同源 `/sim/v2`）；**不做视觉像素验收** | [ds2-vben-web-acceptance.md](docs/acceptance/ds2-vben-web-acceptance.md) |
| **历史单设备 `live-smoke`** | Surefire 32 / Failsafe 11 通过；`SingleGbLiveIT` 记录 484 个 RTP 包、233 个 H.264 帧 | 提交 `771a18f` 历史样本，仅回环单路，不含跨机与音频 | [baseline.md](docs/acceptance/baseline.md) |
| **原生 TCP 10,000 连接纯信令（历史专项）** | 600s 窗口、心跳 **1,200,000 / 1,200,000**、点播信令 **1,200 / 1,200**、收尾会话/对话 `0 / 0` | **定制补丁 SDK**（基于 Sip-Proxy `553ac85`，**非随包 `1.8.12`**）、Linux 私有回环、**无视频**；短冷却内堆/RSS 未回落至基线，不能排除内存滞留 | [RESULTS.md](loadtest/native-sip/RESULTS.md) · [provenance](loadtest/native-sip/sdk-provenance.json) |

### 已实现但缺独立归档 / 当前未验证边界

- **PR #25 `v2.adapter` 回环真实协议与媒体适配器（`0bcbee2`）**：代码与 10 个 `@Test` 用例已合入 `master`，但 `docs/acceptance/` 尚无对应独立验收归档报告；详见[设计文档](docs/superpowers/specs/2026-12-25-ds2-real-protocol-adapters-design.md)。
- **CI 覆盖范围**：[build.yml](.github/workflows/build.yml) 执行前端单测与构建、`mvn -B verify`、`compose.yaml` 2 台冒烟与 `browser-e2e.mjs`，**不执行** `scripts/mock-contracts.sh`、`web test:e2e` 与 `live-smoke`。
- **随包原生压测档位**：`compose.unified.yaml` 默认启用 `DS_NATIVE_RELEASE_ONLY=1`，仅开放 **1 台 / 2 台**；128 台与 10,000 台需自备指定历史补丁 SDK。
- **ONVIF 规模检查**：`OnvifScaleCheck` 32 台在历史记录中曾两次 `Start failed`、第三次单跑 960/960，不作为稳定容量结论。
- **协议与场景未验证 / 不支持**：
  - **GB/T 28181—2011**（`UNVERIFIED`）、**ONVIF Profile T / M**（`0.1.4` 范围内 `UNSUPPORTED` / `UNVERIFIED`）；
  - **Voglander V01–V16 隔离联调**（当前仅为[验收手册](docs/acceptance/voglander-integration.md)，未在现行 `master` 实跑）；
  - 实机/外网设备互通、真实双向对讲音质、真实视频硬解画质、UDP 20,000 台冷路径压测与大规模并发视频流；
  - **非平台产品**：不含用户账号/RBAC、数据库、Redis、云录像代理或平台业务编排。

---

## ✅ 功能模块

<table>
  <tr>
    <td width="50%" valign="top">
      <b>📡 GB28181 设备与级联</b><br/><br/>
      • 注册、Digest 鉴权、续期、心跳、注销与重连抑制（<code>MANUAL_OFF</code>）<br/>
      • Catalog（含分批/授权过滤）、DeviceInfo、DeviceStatus、RecordInfo、ConfigDownload<br/>
      • PTZ 控制与预置位、报警/位置/通道订阅与历史报警开关（默认关闭）<br/>
      • <code>GB_UPPER</code> / <code>GB_LOWER</code> 本地测试端配对（<code>v2.adapter</code>）
    </td>
    <td width="50%" valign="top">
      <b>📷 ONVIF 与多通道 NVR</b><br/><br/>
      • 回环单播 WS-Discovery、DeviceInfo / Services / 时钟 / 鉴权（WS-Security 或 HTTP Digest）<br/>
      • Media1 主辅 Profile 与 URI、PTZ 状态与预置位、PullPoint 事件<br/>
      • NVR 多通道配置、关联通道与分屏预览（1 / 4 / 9 分屏与翻页保护）<br/>
      • 共享监听组与录像检索回放开关（详见 <a href="docs/roadmap/extended-build.md">构建与开关</a>）
    </td>
  </tr>
  <tr>
    <td width="50%" valign="top">
      <b>🎬 合成媒体与本地预览</b><br/><br/>
      • 单机 FFmpeg 合成 20 秒循环 H.264 PS/RTP，跨循环保持序号与 PS 时钟连续<br/>
      • <code>v2.adapter</code> 内置纯 Java 合成 <code>160×96</code> 彩条 H.264 / PS / RTP / RTSP / PCMA / fMP4 / WAV / JPEG<br/>
      • 严格分离 <code>LOCAL</code> 源画面预览与 <code>RECEIVER</code> 实收解码帧<br/>
      • 支持 <code>SIGNAL_ONLY</code>（不分配媒体端口）与 <code>viewId</code> 租约回收
    </td>
    <td width="50%" valign="top">
      <b>🧪 协议实验室与时间线</b><br/><br/>
      • 多标签配对会话、自由调试与专项调试切换<br/>
      • 五阶段状态机：<code>SIGNAL → SEND → FIRST_PACKET → DECODE → PRESENT</code><br/>
      • 默认收起时序的脱敏交互时间线、抓包与纯只读提取<br/>
      • 外部人工核对步骤标注（不保存平台凭据）
    </td>
  </tr>
  <tr>
    <td width="50%" valign="top">
      <b>🎛️ 控制面（/sim/v1 & /sim/v2）与 CLI</b><br/><br/>
      • 保留旧版 <code>/sim/v1/*</code> 与 <code>check / run / wait / start / stop / status / metrics / shutdown</code><br/>
      • 新增 <code>/sim/v2/*</code>（DS2 <code>2.0.0-rc.3</code>，138 操作）与 OpenAPI 驱动的 <code>sim v2</code> CLI<br/>
      • <code>PREVIEW / EXECUTE</code>、<code>If-Match</code> 乐观锁、幂等键与退出码 <code>0–7</code><br/>
      • 兼容 <code>SingleGbMain</code> 四参数直连与 <code>--web</code> / <code>--web-config</code>
    </td>
    <td width="50%" valign="top">
      <b>🧰 测试中心、场景与运行中心</b><br/><br/>
      • 多场景隔离管理、内置模板、复制与导入（无场景打包导出入口）<br/>
      • 压测任务默认「临时生成 + 固定身份」、三列清理账本、实例级本地报告<br/>
      • 启动自检、协议服务状态、端口占用反查与脱敏日志环形缓冲<br/>
      • 系统设置区分 <code>saved</code> 与 <code>active</code>，支持本地备份与原子覆盖恢复
    </td>
  </tr>
</table>

---

## 🚀 快速开始

### 前置依赖

- **JDK 17+**（编译参数 `-Dmaven.compiler.release=17`）与 **Maven 3.9+**（直接拉取 Maven Central 的 `Sip-Proxy 1.8.12` 与 `Onvif-Proxy 0.1.4`）
- **Node.js 22 / pnpm**（仅在本地打包内置前端 `web/dist` 时需要；若跳过前端构建，JAR 内 `WebAppAssets` 会返回构建提示页）
- **FFmpeg / FFprobe**（仅 `SingleGbMain`、`live-smoke` 与 FFmpeg 预览封装需要，需支持 `lavfi`、`libx264` 与 `setts`）
- **Python 3.11+**（含 `PyYAML`、`jsonschema`，运行 `scripts/mock-contracts.sh` 与 `docs/capabilities/matrix.py` 时需要）

### 方式一：构建并启动设备实例控制台（推荐，含 `/sim/v1`、`/sim/v2` 与 8 模块 Web）

在仓库根目录执行（先构建 `web/dist`，`mvn package` 会将其打入 JAR 的 `/web/` 并生成 `target/lib/`）：

```sh
pnpm --dir web install --frozen-lockfile
pnpm --dir web build
mvn -B -Dmaven.compiler.release=17 -DskipTests package

JAR=target/device-simulator-0.1.0-SNAPSHOT.jar
WORK=$(mktemp -d)
INSTANCE="$WORK/instance"
cp examples/local.properties "$WORK/device.properties"

java -jar "$JAR" check --config "$WORK/device.properties"
java -jar "$JAR" run --config "$WORK/device.properties" --instance "$INSTANCE" --web &
SIM_PID=$!
```

默认控制地址为 [`http://127.0.0.1:19760/`](http://127.0.0.1:19760/)。`run` 默认启用 `/sim/v2` 的回环适配器（可用 `--v2Adapters loopback|mock` 或配置项 `v2.adapters=mock|loopback` 切换）。多进程运行时请使用各自独立的私有目录并将 `controlPort` 设为 `0`。

> **安全提醒**：`$INSTANCE` 文件（权限 `0600`）包含本机访问令牌，禁止共享、提交或打印。

去掉 `--web` 即可无界面运行。下面继续用 CLI 启停示例中的双通道 NVR（`D7`）并正常关停实例：

```sh
java -jar "$JAR" wait --instance "$INSTANCE" --device D7 --for stopped --timeout 20s --json
java -jar "$JAR" start --instance "$INSTANCE" --device D7
java -jar "$JAR" wait --instance "$INSTANCE" --device D7 --for onvif-ready --timeout 20s --json
java -jar "$JAR" status --instance "$INSTANCE" --device D7 --channel C1 --json
java -jar "$JAR" metrics --instance "$INSTANCE" --json

# 停止设备并关停进程
java -jar "$JAR" stop --instance "$INSTANCE" --device D7 --json
java -jar "$JAR" shutdown --instance "$INSTANCE" --json
wait "$SIM_PID"
```

访问新版 `/sim/v2` CLI（138 个操作与 OpenAPI 对等）：

```sh
java -jar "$JAR" v2 --help
java -jar "$JAR" v2 instance --instance "$INSTANCE" --json
```

完整命令、条件等待与退出码 `0–7` 见 [CLI 文档](docs/platform/cli.md) 与 [DS2 契约说明](docs/contracts/product-v1/README.md)。

### 方式二：单台 GB28181 设备直连（`SingleGbMain`）

在同一网络命名空间内准备隔离上级（示例：SIP `127.0.0.1:15060`、RTP 接收 `13000`、设备发送 `13001`）：

```sh
# 1. 命令行自动注册并常驻（默认上级 ID 34020000002000000001）
java -jar "$JAR" 34020000001320000001 15060 13000 13001

# 2. 指定测试上级 ID 与仅当前用户可读的口令文件
DEVICE_SIMULATOR_SIP_SERVER_ID=34020000002000000001 \
DEVICE_SIMULATOR_SIP_PASSWORD_FILE=/private/lab.pass \
java -jar "$JAR" 34020000001320000001 15060 13000 13001

# 3. 托管配置模式（Properties 文件放仓库外；可搭配 Voglander 兼容开关）
DEVICE_SIMULATOR_SIP_CONFIG_FILE=/private/lab.properties \
DEVICE_SIMULATOR_RTP_RECEIVER_MIN=13000 \
DEVICE_SIMULATOR_RTP_SOURCE_PORT=13001 \
java -jar "$JAR" --web-config 18181
```

- 动态 RTP 端口上级可同时设置 `DEVICE_SIMULATOR_VOGLANDER_COMPAT=true` 与 `DEVICE_SIMULATOR_RTP_RECEIVER_MAX`（最多 64 个连续非特权端口，不得与 SIP/发送端口重叠）。
- 仅字面地址 `127.0.0.1` 开启媒体；受控私网配置仅提供信令。
- 上级站点时区可通过 `DEVICE_SIMULATOR_POSITION_ZONE` 指定（如 `Asia/Shanghai`）。
- 单设备回环端到端冒烟（需 PATH 中的 FFmpeg/FFprobe）：

```sh
mvn -B -Dmaven.compiler.release=17 -P live-smoke clean verify
```

### 方式三：Docker Compose（隔离原生 TCP 1/2 台与基线拓扑）

**1. 统一控制台容器（[compose.unified.yaml](compose.unified.yaml)，默认端口 `18090`）**

先打包 `web/dist` 与 JAR，再启动容器（仅发布宿主机回环端口）：

```sh
pnpm --dir web build
mvn -B -Dmaven.compiler.release=17 clean package
docker compose -f compose.unified.yaml up -d --build --wait
docker compose -f compose.unified.yaml ps
```

停机与日志：

```sh
docker compose -f compose.unified.yaml logs --tail 50 console
docker compose -f compose.unified.yaml stop
```

> **重要入口变更提示（PR #24 后）**：旧版 7 个静态页面（`index.html`、`device.html`、`single-gb.html` 及其 JS/CSS）已移除，改由统一 SPA 托管。在 `master@78bc3c9` 中：
> - `ConsoleServer`（`web.Main`）默认**未挂载 `/sim/v2`**，访问首页进入控制台模式（可在「测试中心 → 模拟器基线」使用 `/api/*` 与 `/api/native/*`）；
> - 原先文档中的 `/#new-task` 页面与 `/manual/` 独立手调页前端界面**暂未在新 SPA 中单独还原**（后端 `/manual/api/*` 与 `/api/native/*` 接口仍在，受影响旧脚本 `scripts/browser-unified.mjs` 与 `scripts/browser-single-gb.mjs` 仍指向旧 DOM 选择器）；
> - `compose.unified.yaml` 默认设置 `DS_NATIVE_RELEASE_ONLY=1`，仅允许 1 台 / 2 台原生 TCP 档位；128 台 / 10,000 台需自备指定补丁 SDK 并配置 `DS_NATIVE_SDK_CLASSPATH`，详见 [loadtest/native-sip/README.md](loadtest/native-sip/README.md)。

**2. Linux 参考基线拓扑（[compose.yaml](compose.yaml)）**

含 `peer`（`SipLabPeer`）与 `simulator` 及可选 `jmeter` profile，用于 CI 隔离冒烟；`Dockerfile` 会在构建阶段自动编译 `web/dist`：

```sh
docker compose config --quiet
docker compose build
```

### 方式四：离线契约与单测自验（无需真实设备 / 外网）

```sh
# 1. 前端单测与构建
pnpm --dir web test:unit
pnpm --dir web build

# 2. Java 17 单测与 DS2 v2 契约回归
mvn -B -Dmaven.compiler.release=17 test

# 3. 既有 204 条设备能力两轮 Mock 契约回归 + 能力矩阵一致性校验
bash scripts/mock-contracts.sh -Dmaven.compiler.release=17
python3 docs/capabilities/matrix.py

# 4. DS2 2.0.0-rc.3 冻结契约校验
(cd docs/contracts/product-v1 && sha256sum -c SHA256SUMS)
```

---

## 🏗️ 技术栈

| 类别 | 选型 | 当前版本（`master@78bc3c9`） |
| --- | --- | --- |
| 运行时与构建 | Java / Maven | 17 / 3.9+（`0.1.0-SNAPSHOT`） |
| HTTP 控制面 | JDK 内置 `HttpServer` | 随 JDK 17（无 Spring Boot / DB / Redis） |
| GB28181 协议栈 | [Sip-Proxy](https://github.com/lunasaw/Sip-Proxy)（`gb28181-*`） | `1.8.12` |
| ONVIF 协议栈 | [Onvif-Proxy](https://github.com/lunasaw/Onvif-Proxy)（`onvif-*`） | `0.1.4` |
| 序列化与日志 | Jackson Databind / SLF4J / Logback | `2.19.1` / `2.0.17` / `1.5.18` |
| Web 控制台（`web/`） | Vue 3 / Ant Design Vue / Pinia / Vue Router / Vite | `3.5` / `4.2` / `3.0` / `4.5` / `6.2` |
| 测试与契约 | JUnit 5 / Mockito / AssertJ / Vitest / Playwright | `5.12.2` / `5.11.0` / `3.25.3` / `3.0.7` / `1.51.1` |

---

## 📚 文档与验收导航

| 主题 | 文档入口 |
| --- | --- |
| 设计与产品 | [文档总览](docs/README.md) · [PRD v1.0](docs/product/device-simulator-prd.md) · [配置与运行模型](docs/architecture/runtime.md) · [扩展与协议开关](docs/roadmap/extended-build.md) · [v2 回环适配器设计](docs/superpowers/specs/2026-12-25-ds2-real-protocol-adapters-design.md) |
| 契约与 CLI | [DS2 `2.0.0-rc.3` 契约](docs/contracts/product-v1/README.md) · [OpenAPI 3.0.3](docs/contracts/product-v1/openapi.json) · [CLI 命令与退出码](docs/platform/cli.md) · [管理接口](docs/platform/management-api.md) |
| 能力矩阵 | [维护说明](docs/capabilities/README.md) · [设备能力清单](docs/capabilities/device-list.md) · [GB28181](docs/capabilities/gb28181-matrix.md) · [ONVIF](docs/capabilities/onvif-matrix.md) · [媒体](docs/capabilities/media-matrix.md) · [核心管理](docs/capabilities/core-matrix.md) · [Voglander 映射](docs/capabilities/voglander-mapping.md) |
| 验收归档 | [验收总览](docs/acceptance/README.md) · [204 条设备 Mock](docs/acceptance/full-204.md) · [DS2 控制面 Mock](docs/acceptance/ds2-v2-mock-contracts.md) · [Web 双视口回放](docs/acceptance/ds2-vben-web-acceptance.md) · [DS-029.3 Apifox](docs/acceptance/contracts/ds-029.3/README.md) · [历史 Apifox 步骤](docs/acceptance/apifox-trace.md) · [基线账本](docs/acceptance/baseline.md) · [Voglander V01–V16 手册](docs/acceptance/voglander-integration.md) |
| 原生信令基准 | [native-sip 复现说明](loadtest/native-sip/README.md) · [10,000 TCP 历史结果](loadtest/native-sip/RESULTS.md) · [原生控制台实现清单](docs/superpowers/plans/2026-12-08-native-pressure-console.md) |

---

## 🔗 相关项目、安全边界与许可证

- [Voglander](https://github.com/lunasaw/voglander) — 配套开源视频监控与 AI 视觉平台
- [Sip-Proxy](https://github.com/lunasaw/Sip-Proxy) — GB28181 SIP 协议通信框架
- [Onvif-Proxy](https://github.com/lunasaw/Onvif-Proxy) — ONVIF 客户端与服务端协议框架

**安全边界**：默认仅绑定 `127.0.0.1` 回环地址并使用合成素材；实例文件含访问令牌，切勿共享、截图或提交至仓库；原生压测口令、托管配置与私有凭据文件仅限隔离环境使用，不要接入未经授权的外部目标。

本项目基于 [Apache-2.0](LICENSE) 许可证开源。
