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

需要手动操作时，通过 DEVICE_SIMULATOR_SIP_CONFIG_FILE 指定受控的只读 SIP bundle。首页会显示单设备调试入口。手动注册、续期、位置上报及注销使用独立设备状态，注册端口和命令端口分别取自 bundle。原生 TCP 任务始终使用固定回环地址。

## 单设备直播 JAR

一台 GB28181 模拟设备、一个通道、一条本地直播。对接固定的 IPv4 loopback SIP 上级，支持 REGISTER（包括 Digest）、心跳、Catalog，以及 SIP Play → ACK → H.264 PS/RTP → BYE。合成画面每次最多播放 20 秒，不读取录像、摄像头或用户媒体。

### 构建与运行

需要 Java 17+、Maven 3.9+，以及 PATH 中支持 lavfi 与 libx264 的 FFmpeg。构建：

    mvn -B clean package

将 JAR 与同级的 lib/ 目录一起分发。让隔离测试上级监听 127.0.0.1，例如 SIP UDP 15060、RTP UDP 13000；另选未占用的设备 RTP 源端口 13001：

    java -jar target/device-simulator-0.1.0-SNAPSHOT.jar 34020000001320000001 15060 13000 13001

该例通道 ID 为 34020000001310000001。默认 SIP 上级 ID 为 34020000002000000001，可用 DEVICE_SIMULATOR_SIP_SERVER_ID 指定测试 ID；如果测试上级需要 Digest，设置 DEVICE_SIMULATOR_SIP_PASSWORD_FILE 指向仅当前用户可读的本地密码文件。SIP 源地址由测试上级从 REGISTER/Contact 获取，不占用固定 SIP 客户端端口。

SIP 上级从已注册设备查询 Catalog，再对通道点播并发送 ACK。支持单路 UDP SDP（s=Play、t=0 0、PT96 PS/90000、10 位 0 开头的直播 SSRC、recvonly）。预设接收地址及端口不可由 SDP 改写。BYE 停止发送并释放该路 RTP；Ctrl+C 或 SIGTERM 还会尝试 Expires:0 注销并释放本地 SIP/RTP。对端未应答时不宣称已注销。

### 可选：Voglander 单台隔离联调

默认仍为固定接收端口，只接受首版的单一 PS offer。若隔离 Voglander 的 SIP 发送与注册端口已统一，可将 `DEVICE_SIMULATOR_VOGLANDER_COMPAT=true` 和 `DEVICE_SIMULATOR_RTP_RECEIVER_MAX` 一起设置。第三个位置参数此时是获准的 RTP 接收端口下界；上界包含在范围内。最多允许 64 个连续的非特权端口，且不能与 SIP 或模拟器本地 RTP 端口相交。仍只向已配置的 IPv4 loopback 对端发送，媒体只选择 PS，不访问 SDP 的 u=，不增加现场或跨主机支持。

### 验收

    mvn -B -P live-smoke clean verify

验收测试通过实际 JAR 启动进程，用独立环回 SIP 对端验证 Digest、Catalog、ACK 前无媒体、ACK 后收到 PS/RTP 并通过 FFmpeg 解码、BYE 后 RTP 静默且端口可重绑。再打开新直播，验证 SIGTERM 主动注销并释放 SIP 和 RTP。需要 PATH 中的 FFmpeg 和 FFprobe；不接触现场，也不需要 Web 前端、ZLMediaKit 或 Docker。常规 mvn verify 只跑单测，不跑此集成验收。

信令代码取自 PR #2；PS/RTP 对话与合成素材发送器沿用 3d6224fde5c5d35f2a9b869a7a587d0a700b3b15 中的测试基础并收敛为单路直播。原压测分支和回放实验不受影响。
