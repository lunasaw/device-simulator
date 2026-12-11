# device-simulator

首个可运行版：一台 GB28181 模拟设备、一个通道、一条本地直播。对接固定的 IPv4 loopback SIP 上级，支持 REGISTER（包括 Digest）、心跳、Catalog，以及 SIP Play → ACK → H.264 PS/RTP → BYE。合成画面每次最多播放 20 秒，不读取录像、摄像头或用户媒体。

## 构建与运行

需要 Java 17+、Maven 3.9+，以及 PATH 中支持 lavfi 与 libx264 的 FFmpeg。构建：

    mvn -B clean package

将 JAR 与同级的 lib/ 目录一起分发。让隔离测试上级监听 127.0.0.1，例如 SIP UDP 15060、RTP UDP 13000；另选未占用的设备 RTP 源端口 13001：

    java -jar target/device-simulator-0.1.0-SNAPSHOT.jar 34020000001320000001 15060 13000 13001

该例通道 ID 为 34020000001310000001。默认 SIP 上级 ID 为 34020000002000000001，可用 DEVICE_SIMULATOR_SIP_SERVER_ID 指定测试 ID；如果测试上级需要 Digest，设置 DEVICE_SIMULATOR_SIP_PASSWORD_FILE 指向仅当前用户可读的本地密码文件。SIP 源地址由测试上级从 REGISTER/Contact 获取，不占用固定 SIP 客户端端口。

SIP 上级从已注册设备查询 Catalog，再对通道点播并发送 ACK。支持单路 UDP SDP（s=Play、t=0 0、PT96 PS/90000、10 位 0 开头的直播 SSRC、recvonly）。预设接收地址及端口不可由 SDP 改写。BYE 停止发送并释放该路 RTP；Ctrl+C 或 SIGTERM 还会尝试 Expires:0 注销并释放本地 SIP/RTP。对端未应答时不宣称已注销。

## 可选：Voglander 单台隔离联调

默认仍为固定接收端口，只接受首版的单一 PS offer。若隔离 Voglander 的 SIP 发送与注册端口已统一，可将 `DEVICE_SIMULATOR_VOGLANDER_COMPAT=true` 和 `DEVICE_SIMULATOR_RTP_RECEIVER_MAX` 一起设置。第三个位置参数此时是获准的 RTP 接收端口下界；上界包含在范围内。最多允许 64 个连续的非特权端口，且不能与 SIP 或模拟器本地 RTP 端口相交。仍只向已配置的 IPv4 loopback 对端发送，媒体只选择 PS，不访问 SDP 的 u=，不增加现场或跨主机支持。

## 验收

    mvn -B -P live-smoke clean verify

验收测试通过实际 JAR 启动进程，用独立环回 SIP 对端验证 Digest、Catalog、ACK 前无媒体、ACK 后收到 PS/RTP 并通过 FFmpeg 解码、BYE 后 RTP 静默且端口可重绑。再打开新直播，验证 SIGTERM 主动注销并释放 SIP 和 RTP。需要 PATH 中的 FFmpeg 和 FFprobe；不接触现场，也不需要 Web 前端、ZLMediaKit 或 Docker。常规 mvn verify 只跑单测，不跑此集成验收。

本版不提供录像回放、ONVIF、TCP、跨机测试、压测或生产部署。信令代码取自 PR #2；PS/RTP 对话与合成素材发送器沿用 3d6224fde5c5d35f2a9b869a7a587d0a700b3b15 中的测试基础并收敛为单路直播。原压测分支和回放实验不受影响。

## 可选：单设备网页调试

使用原 JAR 显式启用网页，不改变默认 CLI 的自动注册行为：

    java -jar target/device-simulator-0.1.0-SNAPSHOT.jar --web 18181 34020000001320000001 15060 13000 13001

打开 http://127.0.0.1:18181/ 。网页仅监听该 IPv4 环回地址，不支持远程访问。启动和打开网页不会发送 REGISTER。按「注册 / 续期」才会发送 REGISTER；收到有效注册应答后才发保活，不后台自动续期。按「注销」发送 Expires:0。关闭进程时对可能在线的这台设备尝试注销。网页不允许设置更多设备、地址、端口或 SIP 凭据。

「上报合成位置」使用 Sip-Proxy 的 MobilePosition Notify（SIP MESSAGE），固定测试坐标为经度 −140、纬度 0，不读真实位置。页面分别显示 SIP 应答码、无最终应答、本地错误；SIP 确认不表示上级已经落库。

位置上报 `Time` 保持已有的无偏移量本地时间格式。用
`DEVICE_SIMULATOR_POSITION_ZONE` 设置 SIP 上级所采用的站点时区，例如
Mac Voglander 验收用 `Asia/Shanghai`，不能依赖 Docker 默认 UTC。
未配置则用 JVM 本地时区；无效配置会在打开网页前退出。不影响原 CLI 模式。

隔离 Linux Docker（使用支持 host networking 的独立测试机）：

    docker build -f Dockerfile.single-gb-web -t device-simulator-web:local .
    docker run --rm --network host --cap-drop ALL --security-opt no-new-privileges \
      --read-only --tmpfs /tmp:rw,nosuid,nodev,size=64m --stop-timeout 20 \
      device-simulator-web:local 18181 34020000001320000001 15060 13000 13001

此镜像与上级分开运行，但要求共享同一个 **隔离本机** 的 IPv4 环回；请先确认端口属于测试上级，且不要接现场。标准 bridge 模式的容器环回与宿主机不同，不能用端口映射代替这个拓扑。不要向外发布网页，也不要用镜像构建参数写入凭据。macOS Docker 到宿主机的环回链路未验，此处不承诺宿主机互通。

    mvn -B -P live-smoke clean verify

包含 CLI 首帧回归和网页式验收：实际 JAR + 独立环回 SIP 对端，无自动注册，手动注册、续期、注销，位置 XML 和 SIP 确认、拒绝、无最终应答，以及跨来源请求拒绝。不连接真实上级，不计容量。

现有 Mac Compose 若已让后端共享 `media` 的网络命名空间，集成时应让调试工具同样使用 `network_mode: service:media`，不要另起后端，也不要默认启用 Docker Desktop 的 host networking。这样 SIP 和网页都留在该命名空间的环回内，不需要改动已有媒体端口映射。如需 Mac 浏览器访问，另行配置经独立验收的 Mac 环回代理，将浏览器同一端口转发到命名空间的网页端口；不要把普通容器端口映射当成对容器环回的代理，也不要关闭 Host/Origin 检查。这不是对当前 Compose 的修改或部署步骤。
