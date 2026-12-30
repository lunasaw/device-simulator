<div align="center">

# 📹 Device Simulator

### 面向 GB28181 / ONVIF / RTSP 的独立虚拟摄像机、多角色协议实验室与信令验收工具

[![Java](https://img.shields.io/badge/Java-17-orange?logo=openjdk)](https://openjdk.org/projects/jdk/17/)
[![Sip-Proxy](https://img.shields.io/badge/Sip--Proxy-1.8.12-blue)](https://github.com/lunasaw/Sip-Proxy)
[![Onvif-Proxy](https://img.shields.io/badge/Onvif--Proxy-0.1.4-blue)](https://github.com/lunasaw/Onvif-Proxy)
[![DS2 Contract](https://img.shields.io/badge/DS2--Contract-2.0.0--rc.4-0ea5e9)](docs/contracts/product-v1/README.md)
[![Vue](https://img.shields.io/badge/Vue-3.5-42b883?logo=vue.js&logoColor=white)](web/package.json)
[![CI](https://github.com/lunasaw/device-simulator/actions/workflows/build.yml/badge.svg)](https://github.com/lunasaw/device-simulator/actions/workflows/build.yml)
[![License](https://img.shields.io/badge/License-Apache--2.0-blue.svg)](LICENSE)
[![GitHub Stars](https://img.shields.io/github/stars/lunasaw/device-simulator?style=flat&color=yellow)](https://github.com/lunasaw/device-simulator/stargazers)
[![PRs Welcome](https://img.shields.io/badge/PRs-welcome-brightgreen.svg)](https://github.com/lunasaw/device-simulator/pulls)

[独立启动与机位素材](STARTUP.md) · [🚀 快速开始](#-快速开始) · [🧭 角色与配对](#-协议角色与九条配对路径) · [🎬 媒体与观测](#-媒体引擎与诚实观测) · [📸 界面预览](#-界面预览) · [📊 证据与边界](#-已验证证据与能力边界) · [📚 文档总览](docs/README.md) · [📋 能力清单](docs/capabilities/device-list.md)

</div>

**Device Simulator** 是一个基于 **Java 17** 的独立视频设备模拟器，面向 **GB/T 28181、ONVIF、RTSP** 协议调试、平台联调、多角色级联验收与隔离契约测试。无需准备实体摄像机，即可在单一本地进程中模拟 IPC、多通道 NVR、本地国标上级/下级与 ONVIF 客户端，并提供同源 8 模块 Web 控制台与脚本化 CLI（`/sim/v1` 与 `/sim/v2`）。

- 国标 SIP 信令能力基于 [Sip-Proxy](https://github.com/lunasaw/Sip-Proxy)（当前 `pom.xml` 锁定 `1.8.12`）
- ONVIF 协议能力基于 [Onvif-Proxy](https://github.com/lunasaw/Onvif-Proxy)（当前 `pom.xml` 锁定 `0.1.4`）
- 控制面契约冻结至 **DS2 `2.0.0-rc.4`**（123 条路径 / 138 个操作 / 231 个模型，见[首期业务契约](docs/contracts/product-v1/README.md)）
- 媒体支持纯 Java 内置合成引擎（`builtin`）与默认 `AUTO` 模式的嵌入式 **ZLMediaKit `MediaServer`**（当前随仓内置 macOS Apple Silicon 二进制，其余架构自动回退或指定外部二进制/服务），配合可选本机 `ffmpeg` 真实接收解码观测
- 内置 Web 控制台位于 [`web/`](web/package.json)，基于 **Vue 3 + Ant Design Vue + Pinia + Vue Router + Tailwind CSS + Vite**，由 JDK 内置 `HttpServer` 同源托管，无数据库、无 Redis、无账号/登录墙
- 配套平台消费映射参考 [Voglander](https://github.com/lunasaw/voglander)（参见[业务映射](docs/capabilities/voglander-mapping.md)）

> 使用 `dev` 分支在 Apple 芯片 Mac 上体验人员检测，请从[独立互动演示](STARTUP.md#apple-芯片-mac-互动演示)开始。演示附带机位、快照和本地预览视频。

> **基线说明**：下文命令、配置项与能力边界以最新 `master@224dcf5` 为准（`pom.xml` 版本为 `0.1.0-SNAPSHOT`，尚无 Git Release Tag 与已发布容器镜像）。

<div align="center">

![Device Simulator Web 控制台概览：7 帧慢速轮播覆盖场景管理、新建场景、工作台、模拟设备、测试中心、运行中心与协议实验室](docs/readme-assets/device-simulator-overview.gif)

<sub><b>历史界面预览（采自 <code>50ae661</code>，2026-12-26）</b>：由本地 <code>127.0.0.1:18090</code> 启用 <code>DS_V2_ENABLED=1</code> 后的运行态录屏抽取 7 帧合成（1280×588，767 KiB，每帧约 2.5s / 总长 17.5s），展示 8 模块控制台布局与纯 Java <code>160×96</code> 合成彩条（源录屏自带手形光标，局部有遮挡）。后续 <code>master@224dcf5</code> 新增的 5 角色测试端、rc.4 配对实验室、嵌入式 ZLM 预览与实时压测明细以当前代码构建界面为准。</sub>

</div>

---

## 🎯 应用场景

- **零实体设备联调视频平台与级联**：模拟单机 IPC、云台球机、多通道 NVR 与国标下级平台，覆盖 UDP/TCP 注册鉴权、固定端口断线重连、心跳、分批目录、状态、位置、PTZ、订阅、告警、广播对讲、设备录像检索回放与实时出流。
- **双向多角色协议实验室排障**：按 5 个协议角色与 9 条合法配对路径（`C1`–`C8`）组合本地/外部端，按 `SIGNAL → SEND → FIRST_PACKET → DECODE → PRESENT`（含 `DEMUX` 附加观测）拆解链路，拒绝把无路由、无应答或不可观测对端伪造成成功。
- **脚本化与 Agent 自动化回归**：通过 `sim`（`/sim/v1`）与 `sim v2`（`/sim/v2`，138 个 OpenAPI 操作）CLI 在无浏览器环境下执行预检、启停、计划预览、幂等写入与条件等待，按退出码 `0–7` 判定结果。
- **隔离 Mock 契约验收**：离线复跑 204 条设备能力契约、Apifox `DS-029.3` 65 个接口场景、DS2 `2.0.0-rc.4` 契约与原生协议向量以及 31 项 `peer_lab` 分阶段能力回归，无需外网或实体设备。
- **多设备压测与独立信令基线**：在测试中心通过真实协议执行器发起受控多设备压测并核对三列清理账本与导出报告；另提供回环实验上级基线与 `compose.unified.yaml` 随包 1 / 2 台原生 TCP 任务。

---

## 🌟 核心特色

| 特色 | 说明 |
| --- | --- |
| **零外部中间件单进程** | 仅依赖 JDK 17 与内置 `HttpServer`，无需 Spring Boot、数据库或 Redis；默认仅绑定 `127.0.0.1`，通过显式环境变量按需开放受控私网/局域网访问。 |
| **五角色与九条显式配对** | 统一抽象 `GB_DEVICE / GB_LOWER / GB_UPPER / ONVIF_DEVICE / ONVIF_CLIENT` 及 `LOCAL / EXTERNAL / DYNAMIC_EXTERNAL` 来源，按真实协议方向校验配对与控制权，禁止替外部主控代发命令。 |
| **双模媒体 + 嵌入式 ZLM** | 默认在无外部依赖时使用纯 Java 合成媒体（`builtin`）；DS2 v2 回环模式下默认 `AUTO` 拉起嵌入式 ZLMediaKit `MediaServer`，支持 GB28181 UDP / TCP 被动 / TCP 主动与实时 HTTP-fMP4 接收预览代理。 |
| **诚实观测与真实解码** | 严格区分 `LOCAL` 源预览与 `RECEIVER` 实收帧；本机存在 `ffmpeg` 时默认自动对实收码流运行 `framecrc` 解码计数；无首包报 `TIMEOUT`，外部不可观测标 `UNCONFIRMED` 且省略计数，`SIGNAL_ONLY` 不分配媒体端口。 |
| **安全护栏与凭据读写分离** | `/sim/v2` 支持 `PREVIEW / EXECUTE` 计划签名、`If-Match` 乐观锁（`412` / `409`）、`Idempotency-Key` 幂等、破坏性二次确认、只写口令（`passwordConfigured` / `credentialReady`）及全链路输出脱敏。 |
| **真实多设备压测与账本** | 测试中心由协议适配器真实创建、注册、出流、采集与回收，支持固定身份/临时生成/已有设备与级联下级，输出逐秒指标、三列清理账本及 JSON / HTML / XLSX / PDF 报告。 |

---

## 🧭 协议角色与九条配对路径

控制面 `2.0.0-rc.4` 与协议实验室严格区分**协议角色**（5 种）与**来源**（本地 `LOCAL`、外部引用 `EXTERNAL`、动态注册来源 `DYNAMIC_EXTERNAL`）。实验室左栏固定为被管侧（`managedSide`），右栏固定为主控侧（`controllerSide`）；反向、同向、双外部、混协议或未授权组合在预检即拒绝（`422 ROLE_MISMATCH` / `403 NOT_SHARED` / `422 PRECONDITION`），无任何副作用。

| 路径 | 协议 | 左栏（被管侧） | 右栏（主控侧） | 协议控制与观测边界 |
| --- | --- | --- | --- | --- |
| **C1** | GB28181 | 本地模拟设备（IPC / NVR） | 本地国标上级（`GB_UPPER`） | 双侧可控；按已生效绑定与共享通道完成注册、目录、PTZ、报警、点播/回放/广播与双向证据核对 |
| **C2** | GB28181 | 本地模拟设备（IPC / NVR） | 外部国标上级（如 Voglander） | 本地控制注册/心跳/报警/故障；被动观测外部入站查询、PTZ、订阅、广播与 `INVITE / BYE`（`EXTERNAL_INBOUND`），不代发上级命令 |
| **C3** | GB28181 | 外部/动态注册国标设备 | 本地国标上级（`GB_UPPER`） | 外部设备自行向本地上级注册形成租约（可按需保存为外部引用）；本地上级按租约查多批目录、控制并本地收流观测 |
| **C4** | GB28181 | 本地国标下级（`GB_LOWER`） | 本地国标上级（`GB_UPPER`） | 多上级级联，按 `uppers[].grants` 独立映射通道与 `sharedCode`，撤权仅释放目标上级会话与订阅 |
| **C5** | GB28181 | 本地国标下级（`GB_LOWER`） | 外部国标上级（如 Voglander） | 本地下级向外部上级注册并公布授权目录，转发入站查询、PTZ、报警与点播，并记录本侧发送与清理证据 |
| **C6** | GB28181 | 外部/动态注册国标下级 | 本地国标上级（`GB_UPPER`） | 本地上级向已注册外部下级查询多批共享目录，按共享通道编码发起控制或点播，与下级平台编码区分寻址 |
| **C7a** | ONVIF | 本地 ONVIF 设备 | 本地 ONVIF 客户端 | 双侧可控；单播发现、SOAP 设备/媒体/PTZ/PullPoint 事件服务及 `RTSP_TCP / RTSP_UDP` 拉流闭环 |
| **C7b** | ONVIF | 外部 ONVIF 设备 | 本地 ONVIF 客户端 | 按部署许可逐跳校验 `address.ip` / XAddr / RTSP / PullPoint 地址，客户端发起查控与拉流，禁止本地启停外部设备 |
| **C8** | ONVIF | 本地 ONVIF 设备 | 外部 ONVIF 客户端 | 本地管理设备与告警；被动观测外部入站 SOAP 与 RTSP 请求并按读者独立释放，零代控守卫 |

详细协议规则与迁移说明见 [角色与协议实验室设计](docs/superpowers/specs/2026-12-26-peer-role-and-lab-pairing-design.md)、[rc.4 迁移指南](docs/contracts/product-v1/migration-rc4.md) 与 [Peer/Lab 能力矩阵](docs/capabilities/peer-lab-matrix.md)。

---

## 🎬 媒体引擎与诚实观测

| 模式 / 组件 | 触发方式 | 能力与限制 |
| --- | --- | --- |
| **内置纯 Java 引擎（`builtin`）** | 无 ZLM 时自动回退，或显式 `--no-zlm` / `DS_MEDIA_ENGINE=builtin` | 零外部二进制；内置 `SyntheticMediaCodec` 生成 `160×96` 彩条 H.264 / PS / RTP / RTSP / PCMA / fMP4 / WAV / JPEG；国标媒体支持 UDP，ONVIF 支持合成 RTSP TCP/UDP |
| **嵌入式 ZLMediaKit（`EmbeddedZlmServer`）** | DS2 v2 回环模式默认 `AUTO`；支持 `--zlm`（强制）、`--no-zlm`（禁用）或 `DS_ZLM_EMBEDDED=auto\|1\|0` | 从类路径 `media/<os>-<arch>/MediaServer` 解压并在实例目录生成 `0600` 临时 `config.ini` 与每次运行随机 `api.secret`；支持 GB28181 UDP / `TCP_PASSIVE` / `TCP_ACTIVE` 及 `ZlmFmp4Reader` 实时 HTTP-fMP4 接收预览代理。**当前随仓仅内置 `darwin-aarch64`（macOS Apple Silicon）**，其余平台在 `AUTO` 模式下自动回退 `builtin`，或通过 `--zlm-binary` / `DS_ZLM_BINARY`、外部 `DS_ZLM_API_URL` + `DS_ZLM_SECRET_FILE` 接入（见 [media/README.md](src/main/resources/media/README.md)） |
| **本机 FFmpeg 解码观测（`FfmpegDecoderObserver`）** | `web.Main` / `SimulatorCli` 默认 `--decoder auto`；可选 `ffmpeg` / `none` / `--no-decoder`（`DS_MEDIA_DECODER`） | 将实收 Annex-B H.264 或 ZLM `.live.mp4` 字节喂给 `ffmpeg -f framecrc -` 统计真实解码帧；不可用或无数据时保持 `DECODE=UNCONFIRMED`，不以码流/轨道数冒充解码成功 |
| **单设备 FFmpeg 循环源（`SingleGbMain`）** | 单机直连与 `-P live-smoke` | 使用 PATH 中的 `ffmpeg` 生成 20 秒循环 H.264 PS/RTP，跨循环保持序号与 PS 时钟连续 |

---

## ✅ 功能模块

<table>
  <tr>
    <td width="50%" valign="top">
      <b>📡 GB28181 设备与多上级级联</b><br/><br/>
      • UDP / TCP 信令（RFC 3261 分帧、固定源端口与断线重注册）、Digest 鉴权、续期、心跳、注销与 <code>MANUAL_OFF</code><br/>
      • 分批 Catalog、DeviceInfo、DeviceStatus、RecordInfo（按设备时区检索）、ConfigDownload<br/>
      • PTZ 与预置位、看守位、目录/报警/位置订阅、语音广播对讲与历史报警开关<br/>
      • 本地 <code>GB_LOWER</code> 多上级独立 <code>grants</code>、<code>sharedCode</code> 映射与撤权隔离
    </td>
    <td width="50%" valign="top">
      <b>📷 ONVIF 设备、外部客户端与 NVR</b><br/><br/>
      • 单播/受控组播 WS-Discovery、稳定 EPR、DeviceInfo / Services / 时钟、WS-Security 与 HTTP Digest<br/>
      • Media1 主辅 Profile 与 URI、PTZ 与预置位、PullPoint 事件、<code>RTSP_TCP / RTSP_UDP</code><br/>
      • 支持 <code>C7a / C7b / C8</code> 逐跳地址授权校验与外部入站按读者独立释放<br/>
      • 多通道 NVR 通道树、1 / 4 / 9 分屏预览、共享监听组与录像回放开关
    </td>
  </tr>
  <tr>
    <td width="50%" valign="top">
      <b>🧪 协议实验室与五阶段时间线</b><br/><br/>
      • 4 组显式配对弹窗、双栏自适应视图（左被管 / 右主控）与能力动态预检<br/>
      • 五阶段状态机：<code>SIGNAL → SEND → FIRST_PACKET → DECODE → PRESENT</code>（含 <code>DEMUX</code> 观测）<br/>
      • 脱敏交互时间线、抓包、系统入站会话（<code>EXTERNAL_INBOUND</code>）与纯只读提取<br/>
      • 动态外部注册租约查看、角色确认、直接进实验室与按需保存为外部引用
    </td>
    <td width="50%" valign="top">
      <b>🎛️ 控制面（/sim/v1 & /sim/v2）与 CLI</b><br/><br/>
      • 保留旧版 <code>/sim/v1/*</code> 与 <code>check / run / wait / start / stop / status / metrics / shutdown</code><br/>
      • 完整实现 DS2 <code>2.0.0-rc.4</code>（138 操作）与 OpenAPI 驱动的 <code>sim v2</code> CLI<br/>
      • <code>PREVIEW / EXECUTE</code>、<code>If-Match</code>、幂等键、<code>--body - / @file</code> 安全凭据输入与退出码 <code>0–7</code><br/>
      • 兼容 <code>SingleGbMain</code> 四参数直连与 <code>--web</code> / <code>--web-config</code>
    </td>
  </tr>
  <tr>
    <td width="50%" valign="top">
      <b>⚡ 测试中心真实压测、基线与报告</b><br/><br/>
      • 专用压力测试支持临时生成（固定/新建身份）、已有设备/分组与级联下级<br/>
      • 覆盖国标主被动、本地上级点播、ONVIF 客户端/设备多模式真实协议执行与停机回收<br/>
      • 实时逐秒指标、三列清理账本、压测配方、基准对比及 JSON / HTML / XLSX / PDF 导出<br/>
      • 独立「模拟器基线」标签用于本机回环实验上级、ONVIF 探测及随包原生 TCP 1/2 台
    </td>
    <td width="50%" valign="top">
      <b>🛡️ 场景管理、运行中心与安全护栏</b><br/><br/>
      • 多场景隔离管理、内置模板、复制导入与启动自动拉起（<code>DS_V2_START_SCENES</code>）<br/>
      • 启动自检、协议服务状态、跨场景端口占用反查与脱敏日志环形缓冲<br/>
      • 默认回环、<code>DS_V2_ALLOW_PRIVATE</code> / <code>DS_V2_CONSOLE_IP</code> 显式内网授权、通配/固定端口双向冲突与回滚<br/>
      • 系统设置区分 <code>saved</code> 与 <code>active</code>，支持本地备份与原子覆盖恢复
    </td>
  </tr>
</table>

---

## 📸 界面预览

> **素材来源与范围说明**：以下 6 张静态截图采自提交 `50ae661`（2026-12-26）在隔离端口上对 `web/dist` 的 **`?mock=1` 离线契约回放**（1024×640，无外联），用于展示 8 模块 Web 控制台的整体信息架构与交互布局；不代表真实设备接入、媒体画质或压测成绩。`master@224dcf5` 在此基础上已进一步补齐 5 角色测试端抽屉、rc.4 配对实验室、嵌入式 ZLM 预览及真实压测实时明细视图。

### 1. 工作台与多通道设备

<table>
  <tr>
    <td align="center"><img src="docs/readme-assets/screens/01-workbench.png" alt="工作台自适应卡片视图与跨场景端口冲突提示" /><br/><b>工作台（自适应卡片视图、端口冲突与鉴权告警）</b></td>
    <td align="center"><img src="docs/readme-assets/screens/02-devices-nvr-4split.png" alt="模拟设备 16 通道 NVR 四分屏分页视图" /><br/><b>模拟设备（16 路 NVR 通道树、四分屏分页 1/4）</b></td>
  </tr>
</table>

### 2. 测试端关系图与协议实验室

<table>
  <tr>
    <td align="center"><img src="docs/readme-assets/screens/03-peers-graph.png" alt="测试端连接关系图（GB28181 与 ONVIF 只读拓扑）" /><br/><b>测试端 · 连接关系图（缩放平移不改授权）</b></td>
    <td align="center"><img src="docs/readme-assets/screens/04-lab-idle.png" alt="协议实验室双栏调试与默认收起的交互时间线" /><br/><b>协议实验室（双栏调试 · 初始待机与收起时序）</b></td>
  </tr>
</table>

### 3. 测试中心与运行中心

<table>
  <tr>
    <td align="center"><img src="docs/readme-assets/screens/05-test-center.png" alt="测试中心压测配置与三列清理账本" /><br/><b>测试中心（临时生成 + 固定身份与三列清理账本，静态 Mock 样例）</b></td>
    <td align="center"><img src="docs/readme-assets/screens/06-runtime-ports.png" alt="运行中心端口占用反查表" /><br/><b>运行中心 · 端口占用反查（跨场景不自动切换）</b></td>
  </tr>
</table>

---

## 🚀 快速开始

### 前置依赖

- **JDK 17+**（编译参数 `-Dmaven.compiler.release=17`）与 **Maven 3.9+**（直接从 Maven Central 拉取 `Sip-Proxy 1.8.12` 与 `Onvif-Proxy 0.1.4`）
- **Node.js 22 / pnpm 12**（仅本地打包内置前端 `web/dist` 时需要；跳过前端构建时 JAR 内 `WebAppAssets` 会返回构建提示页）
- **FFmpeg / FFprobe**（可选；用于本机真实解码观测 `FfmpegDecoderObserver`、`SingleGbMain` 循环流与 `-P live-smoke`，需支持 `lavfi`、`libx264` 与 `setts`）
- **Python 3.11+**（可选；运行 `scripts/mock-contracts.sh`、`docs/capabilities/matrix.py` 与 `docs/contracts/product-v1/` 校验时需要 `PyYAML`、`jsonschema`、`openapi-spec-validator`）

### 先构建前端与可执行包

```sh
pnpm --dir web install --frozen-lockfile
pnpm --dir web build
mvn -B -Dmaven.compiler.release=17 -DskipTests package
```

打包完成后生成 `target/device-simulator-0.1.0-SNAPSHOT.jar`（内含 `/web/` 与 `/v2/openapi.json`）及运行时依赖目录 `target/lib/`。

---

### 方式一：单实例控制台与 CLI（`run --web`，同时提供 `/sim/v1`、`/sim/v2` 与 Web）

```sh
JAR=target/device-simulator-0.1.0-SNAPSHOT.jar
WORK=$(mktemp -d)
INSTANCE="$WORK/instance"
cp examples/local.properties "$WORK/device.properties"

java -jar "$JAR" check --config "$WORK/device.properties"
java -jar "$JAR" run --config "$WORK/device.properties" --instance "$INSTANCE" --web &
SIM_PID=$!
```

默认控制地址为 `http://127.0.0.1:19760/`。`run` 默认以 `loopback` 适配器运行 `/sim/v2`，并默认以 `AUTO` 模式启动嵌入式 ZLM、`auto` 模式启用本机 FFmpeg 解码观测：

- 可选参数：`--v2Adapters loopback|mock`、`--zlm` / `--no-zlm`、`--zlm-port` / `--zlm-rtp-port` / `--zlm-rtp-range` / `--zlm-media-ip` / `--zlm-binary`、`--decoder auto|ffmpeg|none` / `--no-decoder`。
- 多进程并行时请使用独立私有目录并将 `controlPort` 设为 `0`。
- **安全提醒**：`$INSTANCE` 文件（权限 `0600`）包含本机访问令牌，禁止共享、提交或打印。

无界面脚本可去掉 `--web`，并用 `/sim/v1` 或 `/sim/v2` CLI 操控同一实例：

```sh
# /sim/v1 示例：启停示例中的双通道 NVR（D7）
java -jar "$JAR" wait --instance "$INSTANCE" --device D7 --for stopped --timeout 20s --json
java -jar "$JAR" start --instance "$INSTANCE" --device D7
java -jar "$JAR" wait --instance "$INSTANCE" --device D7 --for onvif-ready --timeout 20s --json
java -jar "$JAR" status --instance "$INSTANCE" --device D7 --channel C1 --json
java -jar "$JAR" metrics --instance "$INSTANCE" --json

# /sim/v2 示例（DS2 2.0.0-rc.4，138 操作）
java -jar "$JAR" v2 --help
java -jar "$JAR" v2 instance --instance "$INSTANCE" --json
java -jar "$JAR" v2 peers --sceneId S1 --role GB_UPPER --source LOCAL --instance "$INSTANCE" --json

# 停止设备并关停进程
java -jar "$JAR" stop --instance "$INSTANCE" --device D7 --json
java -jar "$JAR" shutdown --instance "$INSTANCE" --json
wait "$SIM_PID"
```

> **CLI 凭据安全约定**：涉及口令的 `v2` 写入操作（如 `createPeer`、`configurePeer`）须通过标准输入 `--body -` 或仅本人可读的私有文件 `--body @/private/file.json`（`0400`/`0600`）传入，禁止把口令写入命令行参数。详见 [CLI 通用文档](docs/platform/cli.md) 与 [DS2 测试端与实验室 CLI 手册](docs/usage/peer-cli.md)。

---

### 方式二：统一控制台（`web.Main --v2`）与内网国标快速联调

适合长期运行、局域网/跨机联调 Voglander 或测试中心多设备压测。`web.Main` 支持命令行选项与环境变量（完整选项见 `java -cp target/classes:target/lib/* io.github.lunasaw.devicesimulator.web.Main --help`）：

```sh
# 1. 回环一键启动统一控制台（启用 DS2 v2，默认 AUTO 启动嵌入式 ZLM）
WORK=$(mktemp -d)
java -cp "target/classes:target/lib/*" io.github.lunasaw.devicesimulator.web.Main \
  --v2 --port 19090 --state-dir "$WORK/state"

# 2. 使用内置预设 examples/gb-local.env 进行受信任内网联调（端口 19090 + 固定 ZLM 与 RTP 端口段）
set -a && . ./examples/gb-local.env && set +a
export DS_STATE_DIR="$WORK/state"
export DS_V2_CONSOLE_IP="<本机私网IPv4>"   # 可选：同时在该私网网卡暴露 V2 控制台（保留来源校验）
java -cp "target/classes:target/lib/*" io.github.lunasaw.devicesimulator.web.Main
```

常用环境变量（参见 [`examples/gb-local.env`](examples/gb-local.env) 与 [Voglander 内网联调指南](docs/acceptance/voglander-integration.md)）：

| 变量 | 作用 |
| --- | --- |
| `DS_V2_ENABLED=1` / `--v2` | 挂载 `/sim/v2/*` 与 8 模块 V2 控制台（未启用时 `web.Main` 以传统基线控制台模式运行） |
| `DS_V2_ALLOW_PRIVATE=1` | 允许受控私网协议地址与通配监听（默认严格回环） |
| `DS_V2_CONSOLE_IP` | 在指定私网 IPv4 网卡同时提供 V2 控制台（`/api/native/*` 始终仅限本机） |
| `DS_V2_LISTEN_PORT_RANGE` / `DS_V2_RTP_PORT_RANGE` | 限制本地设备/测试端监听端口与 UDP RTP/RTCP 端口范围 |
| `DS_V2_START_SCENES` | 启动时自动拉起的场景列表（如 `S2,S3,S4`；默认不自动拉起） |
| `DS_ZLM_EMBEDDED` / `DS_MEDIA_ENGINE` | 控制嵌入式 ZLM 模式（`auto\|1\|0`）或强制 `builtin` / `zlm`；外部 ZLM 可设 `DS_ZLM_API_URL` 与 `DS_ZLM_SECRET_FILE` |
| `DS_MEDIA_DECODER` / `--decoder` | 本机接收解码观测器：`auto`（默认）、`ffmpeg`（强制）或 `none` |

---

### 方式三：单台 GB28181 设备直连（`SingleGbMain`）

在同一网络命名空间内准备隔离上级（示例：SIP `127.0.0.1:15060`、RTP 接收 `13000`、设备发送 `13001`）：

```sh
JAR=target/device-simulator-0.1.0-SNAPSHOT.jar

# 1. 命令行自动注册并常驻（默认上级 ID 34020000002000000001）
java -jar "$JAR" 34020000001320000001 15060 13000 13001

# 2. 指定测试上级 ID 与仅当前用户可读的口令文件
DEVICE_SIMULATOR_SIP_SERVER_ID=34020000002000000001 \
DEVICE_SIMULATOR_SIP_PASSWORD_FILE=/private/lab.pass \
java -jar "$JAR" 34020000001320000001 15060 13000 13001

# 3. 托管配置模式（Properties 文件放仓库外；可按需搭配 Voglander 兼容开关）
DEVICE_SIMULATOR_SIP_CONFIG_FILE=/private/lab.properties \
DEVICE_SIMULATOR_RTP_RECEIVER_MIN=13000 \
DEVICE_SIMULATOR_RTP_SOURCE_PORT=13001 \
java -jar "$JAR" --web-config 18181
```

- 动态 RTP 端口上级可同时设置 `DEVICE_SIMULATOR_VOGLANDER_COMPAT=true` 与 `DEVICE_SIMULATOR_RTP_RECEIVER_MAX`（最多 64 个连续非特权端口，不得与 SIP/发送端口重叠）；时区通过 `DEVICE_SIMULATOR_POSITION_ZONE` 指定。
- 仅字面地址 `127.0.0.1` 开启媒体；受控私网配置仅提供信令。
- 单设备回环端到端冒烟（需 PATH 中的 FFmpeg/FFprobe）：

```sh
mvn -B -Dmaven.compiler.release=17 -P live-smoke clean verify
```

---

### 方式四：Docker Compose（隔离原生 TCP 1/2 台与基线拓扑）

**1. 统一控制台容器（[compose.unified.yaml](compose.unified.yaml)，默认回环端口 `18090`）**

```sh
pnpm --dir web build
mvn -B -Dmaven.compiler.release=17 -DskipTests clean package
docker compose -f compose.unified.yaml up -d --build --wait
docker compose -f compose.unified.yaml ps
```

停机与查看日志：`docker compose -f compose.unified.yaml logs --tail 50 console` / `docker compose -f compose.unified.yaml stop`。

> **容器入口说明**：
> - `compose.unified.yaml` 默认未开启 `DS_V2_ENABLED=1`，以传统基线控制台模式启动（在「测试中心 → 模拟器基线」使用 `/api/*` 与 `/api/native/*`）；如需挂载 `/sim/v2` 与 8 模块控制台，需显式传入 `DS_V2_ENABLED=1`。
> - 旧版静态手调页面（`index.html`、`device.html`、`single-gb.html`）已由统一 Vue SPA 取代，历史脚本 `scripts/browser-unified.mjs` 与 `scripts/browser-single-gb.mjs` 仍指向旧选择器。
> - `scripts/unified-entrypoint.sh` 默认设置 `DS_NATIVE_RELEASE_ONLY=1`，仅开放 **1 台 / 2 台**原生 TCP 档位；128 台 / 10,000 台需自备指定历史补丁 SDK 并配置 `DS_NATIVE_SDK_CLASSPATH`（见 [loadtest/native-sip/README.md](loadtest/native-sip/README.md)）。

**2. Linux 参考基线拓扑（[compose.yaml](compose.yaml)）**

包含 `peer`（`SipLabPeer`）、`simulator` 与可选 `jmeter` profile，用于 CI 隔离冒烟；[`Dockerfile`](Dockerfile) 在构建阶段自动编译 `web/dist`：

```sh
docker compose config --quiet
docker compose build
```

---

### 方式五：离线契约、能力矩阵与单测自验（无需实体设备 / 外网）

```sh
# 1. 前端单测、类型检查与构建
pnpm --dir web test:unit
pnpm --dir web typecheck
pnpm --dir web build

# 2. Java 17 单元测试（与 CI 共用 scripts/offline-excludes.txt 排除清单）
mvn -B -Dmaven.compiler.release=17 verify "-Dtest=$(scripts/ci-test-excludes.sh)"
# 离线严格门禁还可先审查默认选择清单：java scripts/OfflineSurefire.java

# 3. 204 条设备能力两轮 Mock 契约回归 + 能力矩阵一致性校验（含 31 项 peer_lab）
bash scripts/mock-contracts.sh -Dmaven.compiler.release=17
python3 docs/capabilities/matrix.py

# 4. DS2 2.0.0-rc.4 冻结契约与原生向量全量校验
(cd docs/contracts/product-v1 && \
  python3 build.py && \
  python3 verify.py --oas && \
  python3 check_compat.py --self-test && \
  python3 -B -m unittest test_review_guards && \
  (cd rc4-wire && python3 -B -m unittest discover -v && sha256sum -c SHA256SUMS) && \
  python3 check_apifox.py && \
  sha256sum -c SHA256SUMS)
```

---

## 📊 已验证证据与能力边界

### 已有归档与记录证据（严格限定在各自提交、制品与范围）

| 范围 | 归档 / 记录结果 | 制品与范围限制 | 证据文档 |
| --- | --- | --- | --- |
| **204 条设备能力 Mock 契约** | 两轮连续 **204/204**（GB 98 / ONVIF 64 / MEDIA 28 / CORE 14），失败/跳过/重复均为 0 | `Sip-Proxy 1.8.12` + `Onvif-Proxy 0.1.4`；内存对端与模拟时钟，不含实机/压测（另有 3 条测试工具与 4 条外部观察未计入设备分母） | [full-204.md](docs/acceptance/full-204.md) · [device-list.md](docs/capabilities/device-list.md) |
| **DS2 `2.0.0-rc.4` 控制面契约** | **123** 路径 / **138** 操作 / **231** 模型 / **404** 命名响应，Apifox AI 分支双轮导出一致，原生向量 **21** 条 / **24** 项校验，`93 + 64` 份 SHA-256 锁定，运行时 `openapi.json` 逐字节一致 | 契约静态校验与离线回放（含 `rc.3` 374 条兼容回归），不替代业务或联调验收 | [review.md](docs/contracts/product-v1/review.md) · [rc4-wire](docs/contracts/product-v1/rc4-wire/README.md) |
| **Peer / Lab 31 项分阶段能力（`PL-001`–`PL-031`）** | 能力矩阵已关联 **500** 个去重 JUnit 方法（**835** 次离线调用）；Phase 1 / 2A / 2B / 3 / ONVIF 各阶段独立 QA 均记录 PASS（`26a92c8`、`cca7c8f`、`f72a15c`、`85c7b87`、`81cbbea`、`9e403cd`） | 隔离回环/内存与离线前端回放；矩阵统一状态仍标记为「**已实现，待独立 QA**」（最终全仓独立 QA 与 PR #45–#48 增量尚未单独归档） | [peer-lab-matrix.md](docs/capabilities/peer-lab-matrix.md) · [peer-lab-cases.md](docs/acceptance/peer-lab-cases.md) · [实施计划](docs/superpowers/plans/2026-12-26-peer-lab.md) |
| **旧控制面 Apifox DS-029.3** | 两轮 **65/65** 场景、**527/527** 请求、**1,054/1,054** 断言 | 候选 `52b45ae`，Apifox 本地 Mock 引擎，不含真实设备与平台联调 | [ds-029.3/README.md](docs/acceptance/contracts/ds-029.3/README.md) |
| **8 模块 Web 控制台与双视口回放** | PR #24 首期归档 8/8 双视口回放；Phase 2A 扩展至 410 单测 + 10/10 双视口功能回放 | 离线 `?mock=1` 与同源 `ControlServer --web`；**功能回放不做视觉像素验收** | [ds2-vben-web-acceptance.md](docs/acceptance/ds2-vben-web-acceptance.md) · [实施计划](docs/superpowers/plans/2026-12-26-peer-lab.md) |
| **测试中心多设备压测与 Voglander 联调（开发自验）** | 本机 macOS Apple Silicon：40 / 45 台临时国标设备（5,370 次心跳逐轮核对）、10 路国标并发点播 + FFmpeg 解码、3 路 ONVIF 预览、级联下级 2 通道及清理核对 | **本机开发自验**（非独立 QA），触及 50 台实例配置上限；**严禁外推为平台最大容量、生产性能或长稳结论** | [test-center-pressure-20261227.md](docs/acceptance/test-center-pressure-20261227.md) |
| **历史单设备 `live-smoke`** | Surefire 32 / Failsafe 11；`SingleGbLiveIT` 484 RTP 包、233 H.264 帧 | 提交 `771a18f` 历史样本，仅回环单路，不含跨机与音频 | [baseline.md](docs/acceptance/baseline.md) |
| **原生 TCP 10,000 连接纯信令（历史专项）** | 600s 窗口、心跳 **1,200,000 / 1,200,000**、点播信令 **1,200 / 1,200**、收尾会话/对话 `0 / 0` | **定制补丁 SDK**（基于 Sip-Proxy `553ac85`，**非随包 `1.8.12`**）、Linux 私有回环、**无视频**；短冷却内堆/RSS 未回落至基线，不能排除内存滞留 | [RESULTS.md](loadtest/native-sip/RESULTS.md) · [provenance](loadtest/native-sip/sdk-provenance.json) |

### 已知限制、未验证范围与非目标

- **近期合并待独立 QA 归档**：PR #45–#48（嵌入式 ZLM `MediaServer`、本机 FFmpeg 解码观测、外部上级详情/订阅/广播、真实多设备压测执行器、级联协议闭环）已合入 `master` 并附带对应单测，但尚未完成最终全仓独立 QA 签收归档。
- **嵌入式 ZLM 平台覆盖**：`src/main/resources/media/` 当前仅随仓内置 `darwin-aarch64/MediaServer`；Linux / Windows / macOS Intel 在 `AUTO` 模式下会回退到 `builtin`，需要 ZLM 时请通过 `--zlm-binary` / 外部 ZLM 提供或放入对应平台目录。
- **CI 覆盖边界**：[build.yml](.github/workflows/build.yml) 执行前端单测与构建、`mvn -B verify`（排除 `scripts/offline-excludes.txt` 中的 2 个方法）、`compose.yaml` 2 台冒烟与 `browser-e2e.mjs`，**不执行** `scripts/mock-contracts.sh`、`web test:e2e`、`live-smoke` 与 `docs/contracts/product-v1/` 校验。
- **上游发布版 SDK 客户端基线记录**：发布版 `Sip-Proxy 1.8.10` / `1.8.12` 原生 `@EnableSipClient` / `ClientCommandSender` 路径存在多设备 Digest 身份与续期/注销 `Expires` 缺陷（见 [native-gb-sdk-client-baseline.md](docs/acceptance/native-gb-sdk-client-baseline.md)）；模拟器生产代码未走该路径，不受影响，但属上游记录缺口。
- **容量与档位限制**：随包原生 TCP 仅开放 **1 / 2 台**；ONVIF 32 台冷启动历史不稳定，不作为容量结论；不能对整个模拟器给出通用最大台数。
- **未验证 / 不支持范围**：
  - **GB/T 28181—2011**（契约级 `UNVERIFIED`）、**ONVIF Profile T / M** 完整协议能力（`0.1.4` 范围内 `UNSUPPORTED / UNVERIFIED`）；
  - **Voglander V01–V16 完整隔离验收**（仅提供[验收手册](docs/acceptance/voglander-integration.md)与局部开发自验）；
  - 实体摄像机/公网互通、真实双向对讲音质、大规模并发真实视频流与长稳试验；
  - **非平台产品**：不含用户账号/RBAC、数据库、Redis、云录像代理或平台业务编排。

---

## 🏗️ 技术栈与目录结构

| 类别 | 选型 | 当前版本（`master@224dcf5`） |
| --- | --- | --- |
| 运行时与构建 | Java / Maven | 17 / 3.9+（`0.1.0-SNAPSHOT`） |
| HTTP 控制面 | JDK 内置 `HttpServer` | 随 JDK 17（无 Spring Boot / DB / Redis） |
| GB28181 协议栈 | [Sip-Proxy](https://github.com/lunasaw/Sip-Proxy)（`gb28181-*`） | `1.8.12` |
| ONVIF 协议栈 | [Onvif-Proxy](https://github.com/lunasaw/Onvif-Proxy)（`onvif-*`） | `0.1.4` |
| 可选媒体服务 | 嵌入式 / 外部 ZLMediaKit + 本机 FFmpeg | `EmbeddedZlmServer`（`AUTO`）/ `FfmpegDecoderObserver` |
| 序列化与日志 | Jackson Databind / SLF4J / Logback | `2.19.1` / `2.0.17` / `1.5.18` |
| Web 控制台（`web/`） | Vue 3 / Ant Design Vue / Pinia / Vue Router / Vite | `3.5` / `4.2` / `3.0` / `4.5` / `6.2`（pnpm `12.21.0`） |
| 测试与契约 | JUnit 5 / Mockito / AssertJ / Vitest / Playwright | `5.12.2` / `5.11.0` / `3.25.3` / `3.0.7` / `1.51.1` |

```text
device-simulator/
├── src/main/java/io/github/lunasaw/devicesimulator/
│   ├── core/          # 设备域模型、DeviceManager、共享物理态与指标快照
│   ├── gb/            # GB28181 信令引擎、SingleGbMain 与回环媒体会话
│   ├── onvif/         # ONVIF 服务端适配、共享监听与发现元数据
│   ├── media/         # 合成素材、PS/RTP、RTSP 与录像归档引擎
│   ├── peer/          # 独立实验上级 SipLabPeer
│   ├── web/           # Main、ConsoleServer、ControlServer、SimulatorCli、NativeRuns
│   └── v2/            # DS2 2.0.0-rc.4 控制面（adapter / cli / domain / engine / http / lab / peer / runtime / store / task）
├── src/main/resources/
│   ├── v2/openapi.json               # 运行时冻结契约（与 docs/contracts/product-v1/openapi.json 逐字节一致）
│   └── media/                        # 嵌入式 ZLMediaKit config.ini 模板与平台二进制目录
├── web/               # Vue 3 + Ant Design Vue 8 模块控制台与 Vitest / Playwright 测试
├── examples/          # local.properties 单实例示例与 gb-local.env 内网联调预设
├── scripts/           # mock-contracts.sh、OfflineSurefire.java、ci-test-excludes.sh 与浏览器/HTTP 校验脚本
├── loadtest/          # 原生 Sip-Proxy TCP 信令基准与 JMeter 状态查询场景
└── docs/              # 架构、产品 PRD、DS2 rc.4 契约、能力矩阵（204 + 31 peer_lab）与验收归档
```

---

## 📚 文档与验收导航

| 主题 | 文档入口 |
| --- | --- |
| 设计与产品 | [文档总览](docs/README.md) · [PRD v1.0](docs/product/device-simulator-prd.md) · [五角色与协议实验室设计](docs/superpowers/specs/2026-12-26-peer-role-and-lab-pairing-design.md) · [配置与运行模型](docs/architecture/runtime.md) · [扩展与协议开关](docs/roadmap/extended-build.md) · [嵌入式 ZLM 说明](src/main/resources/media/README.md) |
| 契约与 CLI | [DS2 `2.0.0-rc.4` 契约](docs/contracts/product-v1/README.md) · [OpenAPI 3.0.3](docs/contracts/product-v1/openapi.json) · [rc.3→rc.4 迁移](docs/contracts/product-v1/migration-rc4.md) · [rc.3 归档](docs/contracts/product-v1-rc.3/README.md) · [CLI 通用文档](docs/platform/cli.md) · [测试端与实验室 CLI](docs/usage/peer-cli.md) · [管理接口](docs/platform/management-api.md) |
| 能力矩阵 | [维护说明](docs/capabilities/README.md) · [设备能力清单（204）](docs/capabilities/device-list.md) · [Peer/Lab 矩阵（31）](docs/capabilities/peer-lab-matrix.md) · [GB28181](docs/capabilities/gb28181-matrix.md) · [ONVIF](docs/capabilities/onvif-matrix.md) · [媒体](docs/capabilities/media-matrix.md) · [核心管理](docs/capabilities/core-matrix.md) · [Voglander 映射](docs/capabilities/voglander-mapping.md) |
| 验收归档 | [验收总览](docs/acceptance/README.md) · [204 条设备 Mock](docs/acceptance/full-204.md) · [Peer/Lab 用例索引](docs/acceptance/peer-lab-cases.md) · [DS2 rc.4 交接](docs/contracts/product-v1/review.md) · [测试中心压测与联调（12-27）](docs/acceptance/test-center-pressure-20261227.md) · [Web 双视口回放](docs/acceptance/ds2-vben-web-acceptance.md) · [DS-029.3 Apifox](docs/acceptance/contracts/ds-029.3/README.md) · [原生客户端基线记录](docs/acceptance/native-gb-sdk-client-baseline.md) · [Voglander V01–V16 手册](docs/acceptance/voglander-integration.md) |
| 原生信令基准 | [native-sip 复现说明](loadtest/native-sip/README.md) · [10,000 TCP 历史结果](loadtest/native-sip/RESULTS.md) · [实施清单与 QA 记录](docs/superpowers/plans/2026-12-26-peer-lab.md) |

---

## 🔗 相关项目、安全边界与许可证

- [Voglander](https://github.com/lunasaw/voglander) — 配套开源视频监控与 AI 视觉平台
- [Sip-Proxy](https://github.com/lunasaw/Sip-Proxy) — GB28181 SIP 协议通信框架
- [Onvif-Proxy](https://github.com/lunasaw/Onvif-Proxy) — ONVIF 客户端与服务端协议框架

**安全边界**：默认仅绑定 `127.0.0.1` 回环地址并使用合成素材；实例文件与嵌入式 ZLM 临时配置包含运行期随机令牌/密钥（权限 `0600`），切勿共享、截图或提交至仓库；口令仅通过私有文件或标准输入传入；受控内网参数、原生压测凭据与外部目标仅限授权隔离环境使用。

本项目基于 [Apache-2.0](LICENSE) 许可证开源。
