# Device Simulator 开发候选

设计与验收门槛见 [方案](superpowers/specs/2026-12-08-sip-load-machine-design.md)。当前实现是阶段性草稿；未发布镜像。

要求 Java 17、Maven 及 Linux 容器环境（参考 Compose 使用主机网络，服务只绑定 127.0.0.1）。云电脑无 Docker 时，可用 Java 直接起两个进程做独立协议验证；不能替代 Compose 冷启动。

```bash
mvn -B verify dependency:copy-dependencies
umask 077
mkdir -p .local-lab
tr -dc A-Za-z0-9 </dev/urandom | head -c 48 >.local-lab/key
CP='target/classes:target/dependency/*'
java -cp "$CP" io.github.lunasaw.devicesimulator.peer.SipLabPeer \
  15060 18081 34020000002000000001 .local-lab/key 15
```

在另一个终端运行控制台：

```bash
DS_GB_LAB_PORT=15060 DS_STATE_DIR=.local-lab/state \
DEVICE_SIMULATOR_SIP_PASSWORD_FILE=.local-lab/key \
java -cp 'target/classes:target/dependency/*' io.github.lunasaw.devicesimulator.web.Main
```

打开 127.0.0.1:18090。目标端只用于隔离环境；不要暴露控制台、协议端口及证据 API。若磁盘残留 active-run.fence，不手工删掉骗过清理；在确认目标端在线计数归零及解决故障前不重新发压。当前独立 SIP 验收脚本在 scripts/accept-sip-lab.py，正式档默认 20,000 台、第一轮 30 分钟，报告明确区分尚未覆盖的浏览器、扰动与 GC 测试。

ONVIF 当前驱动以 0.1.2 验证实际本机单播/ SOAP 和小档生命周期，配置 DS_ONVIF_RTSP_MAIN/DS_ONVIF_RTSP_SUB 可对接已建隔离媒体源。稳定身份、组播、真实解码、混跑和资源扩容不以这轮小档替代。

JMeter 只读取管理状态（固定 loopback、默认 4 个线程），输出 JTL 和 HTML，不能代替 SIP 测试。请勿与正式长稳同时跑：

```bash
bash scripts/run-jmeter-status.sh ./status-report 4 10 18090
# 或用独立 Compose profile（用新的报告卷重跑）：
docker compose --profile jmeter run --rm jmeter
```

`resource-snapshot.sh` 在专用实验会话里分别采两个 JVM 的堆、native memory、FD、线程与 RSS；强制 GC 开关仅用于单独的诊断，不用于容量曲线。浏览器全流程测试详见 `scripts/browser-e2e.mjs`；必须用全新的小档 Compose，脚本只允许 2 台 GB，严禁连接正式长稳实例。
