# 设备模拟器独立启动

在 `device-simulator` 仓库根目录执行。开发版用 `dev`，主干版用 `master`。控制台可以独立使用，无需运行 Voglander、Redis 或外部数据库。要注册到平台，再启动 [Voglander 后端](https://github.com/lunasaw/voglander/blob/dev/STARTUP.md)和[管理端](https://github.com/lunasaw/voglander-vben-frontend/blob/dev/STARTUP.md)。

## Apple 芯片 Mac 互动演示

**本仓是第一个终端。** 使用 macOS 26 或更新版本的 Apple 芯片 Mac 和原生 arm64 终端。仓库内置的 `darwin-aarch64/MediaServer` 最低部署版本为 macOS 26.0，旧系统未验证。无需另装 ZLM 或 Docker。

准备 JDK 17、Maven 3.9+、Node.js 22.22 或 24.16、Corepack 和带 libx264 的 FFmpeg。确认 `/usr/libexec/java_home -v 17` 能找到 JDK，`ffmpeg` 在 PATH 中，实际路径使用英文字母、数字和 `_./+-` 这些字符，避免空格。首次需要联网下载 pnpm，并从 npm 和 Maven Central 获取依赖。脚本会编译控制台和模拟器，无需预装全局 pnpm、准备本地 JAR 或导入素材。若 Maven 下载失败，恢复网络后可运行 `MAVEN_ARGS=-U ./scripts/vision-mac.sh` 重试。

演示用的模拟器和后端各自启动一套内置 ZLM。模拟器在回环地址动态选择三个互不重复、超过 `46063` 的 HTTP、RTSP 和 RTP 端口，RTP 媒体范围为 `33000–33063`。后端使用 HTTP `28082`、RTSP `28554`、RTMP `21935`、RTP `21000`、RTC `28000` 和媒体范围 `32000–32063`。脚本自动交换实际地址，P0 仍使用模拟器发布的那路画面。普通控制台的端口设置不变。

在本仓根目录执行以下命令，跳过第 1 至 5 节。

```bash
./scripts/vision-mac.sh
```

等终端显示「模拟器已就绪」，在[本机控制台](http://127.0.0.1:19090/) 查看 `S1` 下的 21 个机位。按[后端互动演示](https://github.com/lunasaw/voglander/blob/dev/STARTUP.md#apple-芯片-mac-互动演示)启动第二个终端，最后启动[管理端](https://github.com/lunasaw/voglander-vben-frontend/blob/dev/STARTUP.md#apple-芯片-mac-互动演示)。不需要创建上级、录入 SIP 口令或选择本地文件。

| 机位 | 数量 | 自动绑定到 `C1` 的画面 |
| --- | --- | --- |
| `D1` 人员检测 | 1 | 主流 `person-present`，辅流 `person-absent`。主流同步发布给后端 |
| 机器人 | 3 | `robot-north` 北门、`robot-studio` 实验室、`robot-south` 南厅 |
| 五机位 | 5 | `north` 北门、`studio` 实验室、`west` 西廊、`plaza` 广场、`east` 东门。主流 `route-amber-*`，辅流 `route-navy-*` |
| 几何 | 2 | `person-shape` 和 `face-shape` |
| 天眼 | 10 | `tianyan-a/b/c/d` 四路和 `tianyan-fixture-*` 六个时间点 |

[素材索引](src/main/resources/media/vision/index.tsv)含 27 张图和 23 个视频。演示按同名文件绑定快照与本地视频预览。四张没有 MP4 的图在启动时由 FFmpeg 生成静帧预览。控制台本地预览默认看主流，只有一份素材的机位主辅流相同。**仅 P0 一路进入后端**。其余机位供本地预览，旧合成插件独立运行。

管理端的 `mps-observer` 启动检测后，等第一帧显示有人。在**本模拟器终端**输入 `0` 并回车切到无人，等管理端出现离开事件，再输入 `1` 回车切回有人。脚本会用 ZLM 截图确认切换。非交互终端可另开同仓终端执行 `./scripts/vision-mac.sh absent` 或 `./scripts/vision-mac.sh present`。初次启动后端时保持有人。

每轮使用 `~/.voglander/vision-mac/device.XXXXXXXX` 下的私有实例，`current` 指向本轮目录。先停管理端和后端，再在此终端按 Ctrl+C。重新启动会载入相同的机位和素材，不继承上轮的操作、任务和账号。常驻控制台和演示共用 `19090`，同时只能开一个。

## 普通启动与自动验收

| 启动方式 | 机位与素材 | 人工操作 |
| --- | --- | --- |
| 普通控制台 `web.Main --v2` | 空状态下只有 `S1`，不预建外部上级或摄像机。素材在 [vision 目录](src/main/resources/media/vision/) | 第一次按第 3 节建机、绑定和注册。再次使用相同的状态目录，按需恢复场景 |
| 第 5 节单独检查片源 | 私有实例的 `S1` 下创建一台设备，`C1` 主流自动绑定公交站图 | 在原终端切换无人和有人，无需填写素材路径 |
| [后端单路自动验收](https://github.com/lunasaw/voglander/blob/dev/docs/acceptance/vision/macos-mps-yolo.md#新-mac-复现单路人员检测) | 脚本自行启动上面那路片源并登记临时通道，还会自动切换两张图 | 只运行后端验收命令，跳过本页第 2、3、5 节 |

普通场景保存的是设备和上级配置。`SourceCatalog.bind` 的快照绑定仅在当前进程有效。普通国标实时流、静态快照、[合成插件的演练片源](https://github.com/lunasaw/voglander/blob/dev/STARTUP.md#机位与素材如何对应)是三个不同入口。相同名称不会自动将 MP4 变为国标直播。

## 1. 编译

准备 JDK 17、Maven 3.9+、Node.js 22 和 pnpm 12。模拟器有自己的 Web 界面，先构建 `web/dist` 再运行 Maven。直接运行默认 JAR 的入口是单设备命令行，控制台使用下节的 `web.Main`。

```bash
java -version
mvn -version
node --version
corepack pnpm@12.21.0 --dir web install --frozen-lockfile
corepack pnpm@12.21.0 --dir web build
mvn -B -Dmaven.compiler.release=17 -DskipTests package
test -f target/classes/web/index.html
test -f target/classes/media/vision/index.tsv
```

若环境未安装 Corepack，可直接用 pnpm 12 执行上面两条 `--dir web` 命令。依赖版本见 [pom.xml](pom.xml)，模拟器使用 SIP `1.8.12` 和 ONVIF `0.1.4`，不需要另外启动这两个 SDK 的测试服务。

## 2. 启动控制台

使用本机回环地址，保留自己的状态目录。示例只选用 [gb-local.env](examples/gb-local.env) 的端口约定，首次启动不自动拉起历史场景。

```bash
(
  set -eu
  umask 077
  export DS_V2_START_SCENES=""
  export DS_V2_LISTEN_PORT_RANGE=20100-20999 DS_V2_RTP_PORT_RANGE=33100-33163
  export DS_ZLM_EMBEDDED=auto DS_ZLM_HTTP_PORT=29190 DS_ZLM_RTP_PORT=29191
  export DS_ZLM_RTP_PORT_RANGE=33000-33063 DS_ZLM_MEDIA_IP=127.0.0.1
  exec java -cp "target/classes:target/lib/*" io.github.lunasaw.devicesimulator.web.Main \
    --v2 --port 19090 --state-dir "$HOME/.device-simulator/local-dev"
)
```

打开 [模拟器控制台](http://127.0.0.1:19090/)，应能看到场景和模拟设备页面。若提示需要构建前端，先检查 `target/classes/web/index.html`。无参数的 `web.Main` 默认用 `18090`，另一套 CLI 的 `run` 默认用 `19760`。此处明确选用 `19090`。Ctrl+C 停止，重启时沿用相同状态目录。

## 3. 新机创建第一个国标机位

1. 空目录初始化为 `S1` 默认场景。原工作站的 `S4`、`D4`、`P5` 是已保存的实例编号，不要求新机有相同编号。
2. 在模拟设备页添加一台单通道国标摄像机。添加外部国标上级，填入 Voglander「业务设置」显示的平台编码、鉴权域、传输协议和 SIP 口令。同机时目标用 `127.0.0.1:19060`，分机使用平台可达地址，并先配置对应网卡监听。不要把管理 API 的 `19818` 填到 SIP 端口。
3. 将上级绑定到设备并使配置生效，启动场景与设备，点击「发送注册」。确认平台设备在线、能看到 `C1`、能点播并截图。具体排查见[国标接入](docs/acceptance/voglander-integration.md)。
4. 模拟器内置 ZLM 在支持的平台按 AUTO 启动，使用 HTTP `29190`、RTP `29191` 和 `33000–33063`。后端内置 ZLM 的 HTTP 端口为 `28082`。两者进程与数据分开。

## 4. 插件机位素材

[默认素材目录](src/main/resources/media/vision/)随 Git 提交。可直接打开 MP4 或 JPEG，对照[机位索引](src/main/resources/media/vision/index.tsv)和[素材绑定说明](docs/media/person-assets.md)。编译后同一目录位于 `target/classes/media/vision/`。素材可用不代表已向平台注册相应数量的在线设备。

| 场景 | 文件名前缀或 ID | 使用方式 |
| --- | --- | --- |
| 人员检测 | `person-present`、`person-absent` | 公交站有人、咖啡无人，见下方切换命令 |
| 机器人 | `robot-north`、`robot-studio`、`robot-south` | 北门、实验室、南厅 |
| 五机位演练 | `route-amber-*`、`route-navy-*` | 两组角色各含北门、实验室、西廊、广场、东门 |
| 几何检测 | `person-shape`、`face-shape` | 人形与头像，有正例和负例 |
| 天眼 | `tianyan-*` | 原始机位与固定时间点，D、C50 仅有静帧 |

共 27 张 JPEG、23 段 MP4。快照绑定使用同名 JPEG，MP4 可独立回放。下面的专用回环脚本只发布人员检测的两张图，普通国标注册不会自动将所有视频轮播到 C1。

## 5. 单独检查人员检测片源

此入口与上方常驻控制台分开。要求 Apple 芯片 Mac、JDK 17、带 libx264 的 FFmpeg，使用独立临时目录和动态回环端口。已完成第 1 节后，在同一 Bash 终端执行。

```bash
umask 077
unset PERSON_JPEG ABSENT_JPEG
ds=./scripts/vision-zlm-smoke.sh
run=$(mktemp -d /tmp/vision-device.XXXXXXXX)
"$ds" serve "$run" >"$run/serve.log" 2>&1 &
pid=$!
echo "日志目录 $run"
```

等 `$run/ready.json` 出现，初始 `material` 为 `present`。若进程退出，检查 `serve.log` 与 `ffmpeg.log`。切换和停止也在原终端执行。

```bash
"$ds" switch "$run" absent
"$ds" switch "$run" present
"$ds" stop "$run"
wait "$pid"
```

每次切换会校验 ZLM 抓拍，可检查该目录的 `absent.jpg` 和 `present.jpg`。仅启动此脚本不会在正式平台创建任务。要复现含推理和证据权限的 P0 验收，直接在后端按[联调说明](https://github.com/lunasaw/voglander/blob/dev/docs/acceptance/vision/macos-mps-yolo.md)运行 `--product`，它会自行启动并关闭专用模拟器。
