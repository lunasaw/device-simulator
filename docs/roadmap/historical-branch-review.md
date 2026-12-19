# 历史分支复用审计

以 771a18f 的本地 origin 引用为边界。用 git for-each-ref、git merge-base --is-ancestor、git diff --name-only HEAD...引用 和 git show 读取，未切换、合并或启动分支。下列 SHA 为分支尖端，实验实测对象可能是其中较早提交。文档名可在指定提交内用 git ls-tree -r --name-only 定位。没有本轮执行或可核报告时只确认存在夹具。

S 表示 Sip-Proxy 1.8.10，P 表示 ONVIF 配对路径 0.1.2-pr4-b204db9。列出该行相关依赖。除纯文档、1347401、9eec17d 外，其余对应 POM 同时含 GB 1.8.10、默认 ONVIF 0.1.2 与可选 PR4。涉及 P 的实验不能认定默认制品已支持。

| origin 分支及完整 SHA | 主干祖先 / 相关 SDK | 能力和历史证据 | 接入建议 | 风险及补验 |
| --- | --- | --- | --- | --- |
| ci/browser-gb-signaling-only-20k · `98dd6d34c871e305663461e409b1008562e89e29` | 否 / S | 浏览器发压与数量/比例重复运行。browser-sip-20k.md 指向 b71964c 实现树，正式档与小样分离，未取 CI 产物 | 只迁浏览器动作和对端核对，不迁假设页面结构 | 选择器与旧审批不同，复验刷新、六次提交和真实窗口 |
| ci/browser-sip-20k-isolated · `11fc73bcc033ab9241d5a6751ca77312cb6f6898` | 否 / S | 组合候选上的浏览器生命周期。browser-sip-20k.yml，工作流条件不作达标记录 | 移植证据目录和断言，不覆盖当前首页 | 候选包含额外路径，分开验证纯信令与媒体 |
| ci/full-device-sim-proof · `fa6ac585f4f521ec149ac5ee83c76c0fe2047017` | 否 / S+P | GC、扰动与分片取证。sip_memory_probe.py 和 PairedOnvifScaleCheck，未核最终大档 | 提取采样和恢复判据，保留独立观察者 | 诊断影响延迟，隔离采样与正式长稳 |
| ci/isolated-combined-32-media-reference · `4b8e2a0aab15236f14354362d00d686861b4417c` | 否 / S+P | GB 与 ONVIF 同机解码。combined-media-reference-result.md 记录验证器 9e1cbe2 与 f141ebb 同时 16+16 路，交集 300.237 秒 | 复用时间窗交集、每路解码和清理，非默认应用 | 验证器独立于产品镜像，重新固定相同候选与媒体中继 |
| ci/isolated-gb-media-16-route-reference · `3d6224fde5c5d35f2a9b869a7a587d0a700b3b15` | 否 / S | GB 16 路 PS/RTP。gb-media-scale-result.md 的实测源码 029d828，1080p25，交集超过 300 秒 | 已借用发送器思路；仅提取 GbMediaScaleSmoke 断言及隔离方式 | 旧版固定回放，复验长期直播、多游标和旧 BYE |
| ci/isolated-multi-peer-sip-verification · `b71964cb9bc58d2128c2781297daa026e474cf21` | 否 / S | 四个独立上级核对两万身份。sip_shard_evidence.py 按分片核集合，未取完整通过报告 | 复用每片 ID 摘要和双端取样 | 四上级不能代表单上级，另测热点与分片故障 |
| ci/isolated-sip-long-verification · `fe1ef4bc5242885ba41ec112b2dd46cc6737f447` | 否 / S | 长稳工作流。supplemental-sip-20k.yml，未核 30 分钟记录 | 提取持续采样条件 | 旧窗口和硬件影响，缺样与超时必须失败 |
| ci/main-loopback-gb-playback-smoke · `080f0856df4cb537fda9d5484c956e1eab967d57` | 否 / S | 明确 SDP 的打包回放。GbPlaybackMainSmoke 与镜像脚本，未核平台链路 | 复用构建后独立回环验收，在新入口注册夹具 | 固定四秒与当前二十秒不一致，验真实范围查询 |
| ci/native-gb-sdk-client-baseline · `7ab52c0809aa9fae0f39078e20f68fd593b07cbe` | 否 / S | 原生客户端双身份阻断。native-gb-sdk-client-baseline.md，六例共八次认证重试均 403 | 仅复用 OrdinaryJainRegistrar 反例，保留现有 GbEngine | 上游全局路由、Expires 与身份问题，重验 401 后注销和双 ID |
| ci/sip-engine-sharding-candidate · `02614b3240378886baeea8be172eb1a75ff76f29` | 否 / S | 固定回环的 SIP 分片。ShardedGbEngineTest，未核容量 | 仅在单进程实测达限后参考分片映射 | 原前缀算法与 NVR 映射冲突，验滚动与重启 |
| ci/sip-explicit-post-steady-disturbance · `44aadb6e03881df1b356d7a0102cfc13f5138521` | 否 / S | 稳态后受控扰动。PerturbationTest 和独立采样脚本，未核正式窗口 | 接入场景步骤，原稳态证据单独封存 | 扰动污染基线，核恰好指定集合离线再上线 |
| ci/sip-lab-playback-dispatch · `54c21f8ce1b77a2aa7f149b483e2472a2af0ec8a` | 否 / S | 回放对话分派。LabPlaybackDispatcherTest，夹具级 | 提取预约、ACK 与撤销测试并入共享会话路由 | 重复注册同一 SIP socket 会串包，验直播回放同存 |
| ci/sip-playback-negotiation-proof · `495a1d01376ffa6693a4741f30de8575cc334621` | 否 / S | 历史 SDP 协商。LabPlaybackNegotiationTest 及 PLAY_BACK 匹配逻辑 | 作为独立历史协商策略，复用原有对端校验 | 需补 UNIX/NTP、时区、PlayBack 拼法及非法窗口 |
| ci/sip-real-ps-playback-proof · `a0373c08af7d0e9e8d1bd31dcef0f9fbe515ec5f` | 否 / S | 固定合成 PS 回放。gb-playback-loopback.md 记录 36 包、18 帧和 BYE 回收 | 复用 LocalGbPlaybackDecodeIT 独立重组验证 | 固定样片无法证明 seek，补内容时码与下载末帧 |
| ci/sip-streaming-window-candidate · `190ece2ee0c73f0b09f4c9bc9a11ff50966205e4` | 否 / S | 避免确认阻塞整批。WindowCheck 针对单个未决请求 | 对照现有 operations 窗口，评估滑动补位 | 取消和迟到响应，验公平、在途上限与清理 |
| codex/single-gb-lifecycle · `60c47b4024ffb93ee7938a45ec00acc84464d265` | 是 / S | 单机长期直播、注销重开及统一演示。主干 B1/B2 包含同实现，浏览器本轮未跑 | 已并入 #11，作为回归基线 | 多通道改造时保留单机与原生并行 |
| docs/sip-load-machine-design · `c7e3756de0488aab9ee7e702122190fc7b8c2b5e` | 是 / 无 | 原始压力机设计。文档，无 POM | 已纳入设计史，提取验收目标 | 不继承原审批假设和档位成绩 |
| feat/isolated-pressure-machine-phase1 · `bd724fa7e2c395b741c45d93744a4277a3ce752c` | 是 / S+P | 早期压力机与控制台。Coordinator、peer 和实验配对路径 | 已在祖先链，沿用小档证据采集 | 静态 UI 与真实对端分测，重验清理未知 |
| release/single-gb28181-v1 · `134740189f998fd0ce0920078ee539763f421feb` | 是 / S | 单设备首版。单设备固定回环路径，非最新直播 | 已并入 #6，不替换当前 JAR | 旧时限与实现差异，跨周期回归 |
| test/onvif-finite-archive-replay · `9f8d16aa40d452236284ce823033a292de96358a` | 否 / P | 有限归档检索和整片 RTSP。onvif-finite-archive-replay.md 记录红蓝各 18/18 帧，空洞未开流 | 复用色块、像素与 EOF 断言，接入统一归档 | 按 UTC 选文件不等于时窗定位，补 PLAY Range、跨片 |
| test/onvif-isolated-multicast · `b15d7ee5e1a36e7ea44e8c1321716f3229045032` | 否 / P | 独立隔离组播。onvif-isolated-multicast.md 单相机 Linux 内桥，独立客户端，非 Group | 借拓扑与发现证据检查，默认仍单播 | 网卡与路由前提，复验退组和不影响其他端点 |
| test/onvif-operation-matrix · `2841346cfdac78cc4661a4d49e3a23ae04f980f6` | 否 / P | SOAP 操作矩阵。onvif-operation-matrix.md 覆盖认证、云台、PullPoint、只读归档，不验回放字节 | 复用写后读回、隔离和发现负例 | 仅静默时重试，保留首次失败，不放宽身份 |
| test/onvif-paired-rtsp-decode · `c573163c6365d11c24542f950a2a516b0b745562` | 否 / P | 双路真实 RTSP。onvif-paired-rtsp-smoke.md 记录红蓝各 3 帧及释放 | 迁移 check-onvif-paired-rtsp.py 的机位与资源判据 | MediaMTX 与 ZLM 有差异，补代理与 URI 到期 |
| test/paired-final-compose · `4c41884f729637d5b4105205a13475fec42274d8` | 否 / S+P | 同基础镜像双协议。paired-final-compose.md 区分两相机 URI 与派生图层 GB 解码 | 复用层前缀和 class 清单比对 | 派生验证器有额外依赖，重验最终镜像行为 |
| test/paired-onvif-compose · `992af5b55090ad2bd2c0a6df8aaf5586c18fff80` | 否 / P | 固定源码冷构建配对版。onvif-paired-compose.md 与独立 PairedComposeConsoleProbe | 保留配对 profile，提取无本机缓存的构建检查 | 私有 SDK 不能混入默认制品，验身份和启动隔离 |
| test/paired-sip-onvif-mixed-scale · `308e1f2ff59c2ef42d3400cc3ae9ea7a2f4641a1` | 否 / S+P | 19000+1000 混跑验证器。paired-mixed-wire-check.md 明确区分 plan 和 mixed，未核完整成绩 | 复用 ShardedSipPeerAudit 和独立 SOAP 抽验机制 | 候选放宽上限，不能照搬，先小档测所有身份和隔离 |
| test/release-candidate-dual-arch · `84619b1e114ea1e91ee20b63b7487a0cac2b6a99` | 否 / S+P | 双架构候选。release-candidate.md 仅最小启动及制品检查 | 只取镜像和依赖清单思路 | 架构、依赖树不同，重新做协议与媒体验收 |
| work/single-gb-web-lab-3f1efc2 · `9eec17d19a6e6ae53d1a4640a33b017c8f8f9985` | 否 / S | 单设备 Web 与站点时区。PositionTimeTest、SingleGbWebIT，同类逻辑在当前树 | 分支未直接合并，按行为比对，避免重复引入 | 跨日、夏令时、位置回读 |
| work/unified-console-mac · `c6c8382c23525957db0a90ec2e845fb43ba46842` | 是 / S | Mac 统一控制台打包。Dockerfile.unified 与报告可读检查 | 已并入 #10，保留预构建模式 | 运行时工具依赖，复验无缓存冷启动 |
| work/unified-simulator-console · `11e69f51b4d670bec2a9563d4cd7bf6d38555566` | 是 / S | 控制台单台快捷入口。旧表单与统一页整合历程 | 已在祖先链，复用入口，保留当前限制 | 验证切页不触发注册或停止 |
| work/voglander-single-device-live · `e3aff1352c61b6388855482153e7facb624c9ec6` | 是 / S | Voglander 单机兼容协商。已合入的有界端口和多格式选择 | 已并入 #8，在现有策略上扩展 | 不得弱化目标限制，复验端口边界与无 PS 拒绝 |

优先提取对端与断言，随后按当前领域接口重新接入。GB 回放依次比对 495a1d0、54c21f8、a0373c0，保留当前直播时钟。ONVIF 先比对 2841346 和 c573163，再验证 9f8d16a 的局限。多上级、组播和容量验证各自隔离。禁止用整分支覆盖当前主干或将不同版本结果拼成一个验收结论。
