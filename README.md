# device-simulator

## Native Sip-Proxy console

The loopback console separates the simulator baseline from **Native TCP acceptance**. In that mode, open **New load test** to review the pinned SIP defaults and select a 1-, 2-, 128- or 10,000-device profile. The native mode is opt-in and addresses are not supplied by browser clients; see [host setup, evidence and verification](loadtest/native-sip/README.md) and the [implementation checklist](docs/superpowers/plans/2026-12-08-native-pressure-console.md).

## Mac mini 开发小样

在 arm64 Docker 上使用本机测试基础镜像 `sip-accept:1.8.10-arm64`（含 Java 17 JDK、Python 和合成上级 SDK），先运行：

```sh
mvn -Dmaven.compiler.release=17 verify dependency:copy-dependencies -DincludeScope=runtime
docker build -f Dockerfile.unified -t device-simulator:unified-dev .
```

镜像默认通过 18090 提供网页。发布端口时只映射到宿主机回环，并使内外端口与 DS_HTTP_PORT 一致。在隔离网络内，网页提交任务后才会向容器自身的固定回环上级注册。任务页支持 1 台、2 台、128 台和 1 万台。前两种取三个 5 秒窗口，支持镜像内锁定的发布版 SDK。后两种沿用历史实测 SDK 校验，运行前通过 DS_NATIVE_SDK_CLASSPATH 指向只读挂载的原制品。任务生成的临时凭据和报告写入 DS_STATE_DIR。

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
