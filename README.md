# device-simulator
基于独立的 SIP Proxy 与 ONVIF Proxy 构建的设备模拟平台，支持任意数量的 ONVIF、GB28181 模拟设备注册，以及设备参数、状态和媒体数据的全量模拟上报。

### Native Sip-Proxy console

The loopback console separates the simulator baseline from **Native TCP acceptance**. In that mode, open **New load test** to review the pinned SIP defaults and select the 128-device smoke or the 10,000 independent TCP profile. The native mode is opt-in and addresses are not supplied by browser clients; see [host setup, evidence and verification](loadtest/native-sip/README.md) and the [implementation checklist](docs/superpowers/plans/2026-12-08-native-pressure-console.md).

### Mac mini 开发小样

在 arm64 Docker 上使用本机测试基础镜像 `sip-accept:1.8.10-arm64`（含 Java 17 JDK、Python 和合成上级 SDK），先运行：

```sh
mvn -Dmaven.compiler.release=17 verify dependency:copy-dependencies -DincludeScope=runtime
docker build -f Dockerfile.unified -t device-simulator:unified-dev .
```

镜像默认通过 18090 提供网页。发布端口时只映射到宿主机回环，并使内外端口与 DS_HTTP_PORT 一致。在隔离网络内，网页提交任务后才会向容器自身的固定回环上级注册。任务页支持 1 台、2 台、128 台和 1 万台。前两种取三个 5 秒窗口，支持镜像内锁定的发布版 SDK。后两种沿用历史实测 SDK 校验，运行前通过 DS_NATIVE_SDK_CLASSPATH 指向只读挂载的原制品。任务生成的临时凭据和报告写入 DS_STATE_DIR。

需要手动操作时，通过 DEVICE_SIMULATOR_SIP_CONFIG_FILE 指定受控的只读 SIP bundle。首页会显示单设备调试入口。手动注册、续期、位置上报及注销使用独立设备状态，注册端口和命令端口分别取自 bundle。原生 TCP 任务始终使用固定回环地址。
