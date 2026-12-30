# 调试人物素材交接

需要在新 Mac 上直接看到对应机位，按[互动演示](../../STARTUP.md#apple-芯片-mac-互动演示)执行 `./scripts/vision-mac.sh`。脚本专门创建一轮隔离的 `S1`，由 [VisionDemo](../../src/main/java/io/github/lunasaw/devicesimulator/web/VisionDemo.java) 创建 21 台摄像机。其他启动入口不导入这些设备。

模拟器的 `SourceCatalog` 按场景、设备、通道、主辅流绑定素材。默认目录和验收脚本共用 JAR 中的 `media/vision/index.tsv`。每行依次为素材 ID、显示名、JPEG 和 MP4 的 SHA-256，缺少视频时用 `-` 标明。默认未绑定时仍按原规则处理，目录的缺省素材为无人。登记自定义素材只接收 JPEG 字节，控制面不解析宿主路径或远程 URL。

| 场景 | 默认 ID | 素材 |
| --- | --- | --- |
| P0 人员检测 | `person-present`、`person-absent` | Ultralytics bus.jpg 和 scikit-image coffee（Rachel Michetti，CC0，验收 JPEG） |
| 机器人 | `robot-{north,studio,south}` | 北门、实验室、南厅各 10 秒 |
| 五机位演练 | `route-{amber,navy}-{north,studio,west,plaza,east}` | 橙衣和蓝衣两组，各按北门、实验室、西廊、广场、东门播放 93 秒。任务演练用橙衣组 |
| 几何验收 | `person-shape`、`face-shape` | 各 4.4 秒，仅验证几何图案 |
| 天眼固定回放 | `tianyan-{a,b,c,d}` 和 `tianyan-fixture-{a00,a60,b15,b20,c40,c50}` | 沿用原机位和时间点，D 和 C50 仅有静帧 |

后四组由 Voglander 的 `scripts/vision-mps-chain/export_materials.py` 从原插件和天眼样例导出。共 27 张可绑定的 JPEG，23 段同名 MP4 可从 JAR 的 `media/vision/` 提取离线回放。互动演示按索引校验视频摘要，四张没有视频的图由 FFmpeg 各编码成 2 秒预览片段。`LOCAL` 预览取对应主流或辅流视频，快照返回对应 JPEG。`RECEIVER` 和音频仍走原有网关。单路 C1 回环只做人员检测，不会自动启动其他模型或把录像当作实时抓拍。

```java
var catalog = app.sourceCatalog();
catalog.bind("S1", deviceId, "C1", "main", "person-present");
catalog.bind("S1", deviceId, "C1", "sub", "person-absent");
```

JPEG 限制为 4 MiB、800 万像素。目录对副本进行解码检查，按内容 SHA-256 去重，生成带类型和摘要的 ID。重复登记相同类型和内容返回同一标识。登记失败不影响已有绑定。设备自有 BUILTIN 通道才可绑定。旧会话用 `openSession` 和 `snapshot(session)` 保留原素材和代际。实例退出即释放登记及绑定。

设备启动后，使用既有 `GET /sim/v2/scenes/{sceneId}/devices/{deviceId}/channels/{channelId}/snapshot?stream=MAIN` 获取主流 JPEG。辅流用 `stream=SUB`。未绑定时默认返回无人标牌，自定义 PreviewStreamGateway 保留原有未绑定快照行为。

## 本机验证真实发布和截图

在 Apple Silicon Mac 使用 JDK 17、内置 MediaServer 和带 libx264 的 FFmpeg。脚本启动后默认给 C1 主流绑定内置有人图，切换时使用内置无人图。可通过 `PERSON_JPEG` 与 `ABSENT_JPEG` 分别覆盖为有权使用的本地 JPEG。外部照片、私钥与实例数据不随包分发。

```bash
mvn -Dmaven.compiler.release=17 -DskipTests package
scripts/vision-zlm-smoke.sh
```

一次性运行会建立独立临时目录、启动回环设备和内置 ZLM，依次发布有人和无人画面，再停止服务。脚本使用在线设备 C1 主流的实际 v2 快照，核对素材摘要后按原比例放入 648×864 视频帧。FFmpeg 以 H.264 发布到本次实例的 RTSP 地址。脚本要求 `getMediaList` 命中指定流、H.264 轨道就绪且同一 RTSP 流的累计收流字节数 `totalBytes` 递增。它会解码 ZLM `getSnap` 返回的 JPEG，比较抽样 RGB 和当前绑定帧，拒绝空流、损坏图、旧图或无法区分的素材。保留 `present.jpg` 和 `absent.jpg` 供核对。这是静态素材的实时编码与回环收流，不涉及 SIP 点播、外部摄像头或人物检测模型。

发布端用单线程 libx264 编码，避免 RTSP 客户端在多分片 IDR 的中间接入。联调模式的内置 ZLM 用 TCP 读取 RTSP，只从关键帧截图，解码出错即失败。截图参数位于模拟器 JAR，升级时请同时更新脚本并重新打包。损坏或缺失截图不能作为无人证据。

长时间没有读者时，内置 ZLM 的 `tracks.frames` 可能停止更新，`ready.json` 中的 `frames` 只供观察。用 `scripts/vision-zlm-smoke.sh long-smoke` 复查模型启动等待场景。首次有人截图后保持推流 28 秒，随后依次切换为无人、有人、有人、无人、无人、有人。每一步都重新调用 `getSnap` 并核对画面，结束时自动停止服务。

## 供后端按需切换

在同一终端执行。一个运行目录只供一轮使用，多个会话分别创建目录。

```bash
umask 077
ds=scripts/vision-zlm-smoke.sh
run=$(mktemp -d /tmp/vision-device.XXXXXXXX)
"$ds" serve "$run" >"$run/serve.log" 2>&1 &
pid=$!
while [[ ! -f "$run/ready.json" ]] && kill -0 "$pid" 2>/dev/null; do sleep .1; done
cat "$run/ready.json"
# 后端取得首帧后，依次执行切换。每次都等待 getSnap 取回目标画面。
"$ds" switch "$run" absent
"$ds" switch "$run" present
"$ds" stop "$run"
wait "$pid"
```

`ready.json` 在首帧验证后原子写入。初始状态为 `present`。字段包括本机地址 `host`、动态 `httpPort` 和 `rtspPort`、`apiUrl`、`mediaServerId`、`vhost`、`app`、`stream`、`streamUrl`、设备和通道 ID、素材代际 `generation` 和截图摘要 `sha256`。切换保持同一条流，按顺序调用并等待命令成功后再取图。

复现长时间无人读取的场景时，直接使用内置公交站照片和咖啡照片即可。首份 `ready.json` 出现后，保持无人读取 92 秒，执行多次交替和重复切换，再停止实例。核对每步的图像匹配结果和实例下的 FFmpeg 截图日志，确保没有 `corrupt decoded frame` 或 `concealing`。

调用方在进程内从 `secretFile` 读取密钥，以表单 POST 到 `apiUrl` 下的 `/index/api/getSnap`，参数为 `secret`、`url=streamUrl`、`timeout_sec=5`、`expire_sec=0`。不要把密钥放入 URL、命令行或日志。服务退出时删除密钥文件、运行配置和 `ready.json`。正常退出写 `stopped`，启动或发布失败时检查私有日志。
