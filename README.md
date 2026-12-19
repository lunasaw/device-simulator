# device-simulator

默认 Maven 构建使用 Sip-Proxy 1.8.12 和 Onvif-Proxy 0.1.4。运行 `scripts/mock-contracts.sh` 即可连续执行两轮 204 条设备契约，不需要上游工作树。参阅[构建和协议开关](docs/roadmap/extended-build.md)及[验收报告](docs/acceptance/full-204.md)。

## 独立运行 IPC 和 NVR

使用 JDK 17、Maven、FFmpeg、FFprobe。在项目根目录运行。保留打包产生的 `target/lib/`。示例使用本机合成素材，不自动注册外部平台。下面的设备实例使用同一个前台服务和一个私有目录。可在同一个 shell 内后台启动，然后使用 CLI 或[本机页面](http://127.0.0.1:19760/)操作。

```sh
mvn -Dmaven.compiler.release=17 -DskipTests package
JAR=target/device-simulator-0.1.0-SNAPSHOT.jar
WORK=$(mktemp -d)
INSTANCE="$WORK/instance"
cp examples/local.properties "$WORK/device.properties"
java -jar "$JAR" check --config "$WORK/device.properties"
java -jar "$JAR" run --config "$WORK/device.properties" --instance "$INSTANCE" --web &
SIM_PID=$!
java -jar "$JAR" wait --instance "$INSTANCE" --device D7 --for stopped --timeout 20s --json
java -jar "$JAR" start --instance "$INSTANCE" --device D7
java -jar "$JAR" wait --instance "$INSTANCE" --device D7 --for onvif-ready --timeout 20s --json
java -jar "$JAR" status --instance "$INSTANCE" --device D7 --channel C1 --json
java -jar "$JAR" metrics --instance "$INSTANCE" --json
```

去掉 `--web` 即可无界面运行。D7 为双通道录像机，D8 为独立摄像机。默认 ONVIF 只发布各自 C1 的主辅流，从状态的 `onvif.soap` 读取各自真实设备服务地址。示例控制端口是 19760。多个进程要使用不同的私有目录，并把各自配置里的 `controlPort` 设成 0，启动输出中有实际地址。实例文件含访问令牌，禁止共享或打印。关停并等待本轮子进程退出可执行以下命令。

```sh
java -jar "$JAR" stop --instance "$INSTANCE" --device D7 --json
java -jar "$JAR" shutdown --instance "$INSTANCE" --json
wait "$SIM_PID"
```

再次使用同一路径启动会从实例旁的状态目录恢复设备配置。部署目标、文件路径、凭据引用和素材由 [UTF-8 配置文件](examples/local.properties)提供。首次启动后设备变化通过页面或 CLI 保存。接入自己的获准平台请看[配置映射](docs/architecture/runtime.md)，旧参数和既有控制台用法见下文。

[常用命令与退出码](docs/platform/cli.md) · [设备端能力](docs/capabilities/README.md) · [204 条能力验收](docs/acceptance/full-204.md) · [Apifox DS-029.3 契约与两轮 Mock 报告](docs/acceptance/contracts/ds-029.3/README.md) · [历史 DS-028 场景和步骤](docs/acceptance/apifox-trace.md)

## Native Sip-Proxy console

The loopback console separates the simulator baseline from **Native TCP acceptance**. In that mode, open **New load test** to review the pinned SIP defaults and select a 1-, 2-, 128- or 10,000-device profile. The native mode is opt-in and addresses are not supplied by browser clients; see [host setup, evidence and verification](loadtest/native-sip/README.md) and the [implementation checklist](docs/superpowers/plans/2026-12-08-native-pressure-console.md).

## 一个容器运行单设备演示和原生压测

需要 JDK 17、Maven 3.9+、Python 3 和 Docker Compose。先释放本机 18090。首次构建运行以下命令。

```sh
mvn -B -Dmaven.compiler.release=17 clean package
docker compose -f compose.unified.yaml up -d --build --wait
```

[控制台首页](http://127.0.0.1:18090/) 的两个入口共用一个容器和一个 HTTP 端口。浏览器刷新或切换页面不会注销设备或停止压测。

- [单设备手动调试](http://127.0.0.1:18090/manual/) 选择「注册 / 续期」后，容器内的免认证测试上级会通过 UDP 发起点播。页面展示本机合成源预览和测试上级接收的 RTP 包数。点击「注销」停止，重新注册可再次点播。演示上级只接受配对的回环设备，不会联系外部平台。
- [新建压测任务](http://127.0.0.1:18090/#new-task) 选择 1 台或 2 台，再提交。原生 TCP 任务启动独立 SDK 实例，验证注册、心跳、点播信令和注销。空载观察约 75 秒，核验完成后可打开报告。此任务不传输视频。与单设备演示并行时，两者共享容器 CPU 和内存，正式性能测量建议先注销演示设备。

```sh
docker compose -f compose.unified.yaml ps
docker compose -f compose.unified.yaml logs --tail 50 console
docker compose -f compose.unified.yaml stop
docker compose -f compose.unified.yaml start
```

只发布宿主机回环端口。报告文件和未完成任务标记保存在 `console-state` 卷。重启后网页不会恢复历史图表，未确认清理的任务需要人工复核。请等任务完成后再重建容器，保留数据卷。原有 `compose.yaml` 是独立的 Linux 基线验证拓扑，请勿用它启动此控制台。

- `compose.unified.yaml` 显式启用 `DS_SINGLE_DEMO=1`。接入已有上级时，挂载只读配置文件并设置 `DEVICE_SIMULATOR_SIP_CONFIG_FILE`，它优先于演示开关。媒体目的地址依旧限于容器自身回环。
- 默认使用随包发布 SDK，入口脚本设置 `DS_NATIVE_RELEASE_ONLY=1`，页面和 API 均只接受 1 台、2 台。128 台、1 万台需要挂载[历史实测 SDK](loadtest/native-sip/README.md) 并显式配置 `DS_NATIVE_SDK_CLASSPATH`。原生测试口令在容器里随机生成，网页无需输入。
- 默认构建基于 Maven JDK 17 镜像。离线构建可指定 `UNIFIED_RUNTIME` 为已备好的 Linux 镜像，包含 JAVA_HOME 指向的完整 JDK 17、/usr/bin/python3（3.11+）、Bash、FFmpeg（libx264 和 setts）、GNU coreutils、flock 和 unzip。

### 统一控制台验收

以下命令创建独立的临时实例，使用 Playwright 和支持 H.264 的 Chrome。脚本只对指定的回环演示实例提交 1 台任务，检查并行直播、自动点播、注销重播、任务核验和报告。环境变量 `NATIVE_PLAYWRIGHT_MODULE` 可指定本机 Playwright 模块入口。

```sh
export DS_HTTP_PORT=18092
docker compose -p gb-unified-check -f compose.unified.yaml up -d --build --wait
SIP_CHROMIUM_PATH=/path/to/chrome node scripts/browser-unified.mjs
docker compose -p gb-unified-check -f compose.unified.yaml down
unset DS_HTTP_PORT
```

## 单台 GB28181 设备

单设备模式提供一个通道和一路持续直播。设备用 FFmpeg 生成 20 秒 H.264 测试画面，在同一 SIP 会话中循环推送 PS/RTP，跨循环保持 RTP 序号、时间戳和 PS 时钟连续。模拟器只使用合成素材，不读取录像或摄像头。

### 构建与启动

需要 Java 17+、Maven 3.9+ 和支持 lavfi、libx264 的 FFmpeg。构建后将 JAR 与同级的 `lib/` 目录一起分发。

```sh
mvn -B -Dmaven.compiler.release=17 clean package
JAR=target/device-simulator-0.1.0-SNAPSHOT.jar
```

在同一网络命名空间内准备隔离上级。本例中 SIP 上级监听 `127.0.0.1:15060`，RTP 接收端口为 13000，设备发送端口为 13001。以下三种启动方式任选其一。

1. **命令行自动注册**。进程启动后立即注册。

   ```sh
   java -jar "$JAR" 34020000001320000001 15060 13000 13001
   ```

2. **独立调试页**。打开 [单设备调试](http://127.0.0.1:18181/)，点击「注册 / 续期」。

   ```sh
   java -jar "$JAR" --web 18181 34020000001320000001 15060 13000 13001
   ```

   前两种方式使用默认上级 ID `34020000002000000001`，可用 `DEVICE_SIMULATOR_SIP_SERVER_ID` 指定其他测试 ID。需要 Digest 时，用 `DEVICE_SIMULATOR_SIP_PASSWORD_FILE` 指向仅当前用户可读的测试密码文件。

3. **统一控制台**。提供只读的 SIP 配置文件后，在[控制台首页](http://127.0.0.1:18090/)打开「单设备手动调试」，或直接访问 [/manual/](http://127.0.0.1:18090/manual/)。设备的注册、直播和位置上报独立于批量任务。

   ```sh
   export DEVICE_SIMULATOR_SIP_CONFIG_FILE=/path/to/lab.properties
   export DEVICE_SIMULATOR_RTP_RECEIVER_MIN=13000
   export DEVICE_SIMULATOR_RTP_SOURCE_PORT=13001
   java -cp "$JAR" io.github.lunasaw.devicesimulator.web.Main
   ```

   配置文件使用 Java Properties 格式。以下示例中的密码要换成隔离上级的测试口令，文件保存在仓库外。省略 `commandPort` 时使用注册端口。独立调试页也可用相同配置启动，命令为 `java -jar "$JAR" --web-config 18181`。

   ```properties
   host=127.0.0.1
   port=15060
   commandPort=15061
   serverId=34020000002000000001
   deviceId=34020000001320000001
   password=replace-with-lab-password
   revision=1
   ```

### 单设备工作区

从「设备压测台 → 单设备手动调试」进入 `/manual/`。独立模式在根路径提供相同面板，仅显示本页导航。

- 「注册配置」显示实际 SIP 目的地址、端口、平台 ID 和凭据配置状态。变更配置需要修改服务端启动参数或配置文件后重启。密码、认证头和原始报文不进入网页。
- 「直播预览」用 FFmpeg 把同一份本机 PS 合成源封装成静音 MP4。只有正在推流时才开放预览。暂停或关闭网页不会停播。平台收流、解码需在上级另行核对。发送码率按过去一秒成功发出的 RTP 字节数计算，包含 RTP 头。
- 「心跳趋势」显示最近 30 次心跳的往返耗时，失败标红。自动重连按实际发起的重试次数累计。信令记录保留最近 100 条，可按点播、注册、心跳或异常筛选。记录在进程内保存，刷新网页保留，重启清空。
- 预览依赖浏览器的 H.264 解码能力。网页每秒读取一次状态，连接中断时暂停预览并禁用操作，恢复后重新同步。

### 点播和重连

- 网页启动和刷新均不触发注册。首次点击注册成功后，页面显示通道 ID 和直播状态。上级从 REGISTER/Contact 取得设备地址，查询 Catalog，再向示例通道 `34020000001310000001` 发送 INVITE。收到匹配的 ACK 后开始推流，收到 BYE 释放端口，可以立即用新 Call-ID 再次点播。重复的旧 ACK 或 BYE 不会启动或停止新流。
- 设备每 10 秒发送一次心跳，并按上级实际确认的有效期单独安排续期。心跳事务超时、续期失联或上级暂时不可用时，设备释放原直播并自动重新注册，重试间隔从 1 秒逐步增加到最多 30 秒。重新上线后由上级重新点播。认证挑战后仍收到 401、403 或 407 时停止重试，请检查凭据。
- 点击「注销」会取消重连并停止推流。退出时等待在途信令结束，再尝试发送 `Expires: 0` 注销。未收到确认时，页面或日志会标明结果未确认。
- 单设备网页可上报固定合成坐标。通过 `DEVICE_SIMULATOR_POSITION_ZONE` 指定上级站点的时区，例如 `Asia/Shanghai`。

### Voglander 兼容配置

只对字面地址 `127.0.0.1` 开启媒体。受控私网配置仅提供信令。Docker 中模拟器、上级和媒体接收端须共享同一回环网络。注册响应只接受注册端口，目录和直播命令还可来自配置的命令端口。直播命令的 Via 和 From 应匹配实际发送端口。

默认使用固定 RTP 接收端口，支持单路 UDP SDP（`s=Play`、`t=0 0`、PT96 PS/90000、10 位 0 开头的直播 SSRC、recvonly）。若上级动态分配 RTP 端口，同时设置 `DEVICE_SIMULATOR_VOGLANDER_COMPAT=true` 和 `DEVICE_SIMULATOR_RTP_RECEIVER_MAX`。下界取命令行 RTP 接收端口或配置模式的 `DEVICE_SIMULATOR_RTP_RECEIVER_MIN`（默认 31000），上界包含在范围内，最多 64 个连续非特权端口。接收范围不可与 SIP 注册端口、命令端口或设备 RTP 发送端口（配置模式默认 32091）重叠。多格式请求只选 PS，SDP 无法改写目标地址。

### 验收

```sh
mvn -B -Dmaven.compiler.release=17 -P live-smoke clean verify
```

需要 PATH 中的 FFmpeg 和 FFprobe。打包测试使用独立本机对端，覆盖 Digest、目录、短租约续期、掉线重连、心跳期间 SIGTERM 注销、网页手动注册和分端口点播。持续收流跨过原 20 秒循环和 22 秒会话超时点，核对 RTP 顺序、解码帧和 PS 时间戳，再检查停播、立即重播、掉线时停止发送、重连后重新点播及主动注销。常规 `mvn verify` 仅执行单元测试。

信令代码取自 PR #2；PS/RTP 对话与合成素材发送器沿用 3d6224fde5c5d35f2a9b869a7a587d0a700b3b15 中的测试基础并收敛为单路直播。原压测分支和回放实验不受影响。


桌面与窄屏浏览器回归可在构建后执行 `node scripts/browser-single-gb.mjs`。使用已安装的 Playwright 和支持 H.264 的 Chrome，可通过 `NATIVE_PLAYWRIGHT_MODULE`、`SIP_CHROMIUM_PATH` 指定模块入口文件和浏览器路径，设置 `SINGLE_UI_DIR` 保存截图。脚本在回环地址分配临时端口，启动独立 JAR 和测试上级，不连接现役平台。
