# Maven 发布版 SDK 构建与配置

模拟器默认依赖 Sip-Proxy 1.8.11 和 Onvif-Proxy 0.1.4，使用 JDK 17。只需本仓、Maven 和已发布依赖。历史 PR4 私有版本、源码拼装和额外构建 profile 已退役。首次从旧构建迁移请使用干净工作树，避免旧的 target/lib 干扰通配符类路径。

```sh
mvn -DskipTests package
scripts/mock-contracts.sh
python3 docs/capabilities/matrix.py
```

运行 `target/device-simulator-0.1.0-SNAPSHOT.jar` 时保留同级 lib 目录。详见[启动指引](../../README.md)与[两轮 Mock 报告](../acceptance/full-204.md)。extended 是运行时设备功能开关。已有 local 目标可按需配置以下选项。

```properties
onvif.local.extended=true
onvif.local.namespace=lab
onvif.local.channel=C1
onvif.local.shared=true
onvif.local.scopes=onvif://www.onvif.org/location/lab
onvif.local.recordings=true
```

- 不启用 extended 时保留旧模式。启用后直接创建本代适配器。命名空间缺省为 default，稳定身份由命名空间和 deviceId 决定。共享组按命名空间和 HTTP 端口分组，仅允许回环模式。每台设备有独立 UUID 路径及发现端口。自检并发限制为 4，保留首次静默、第二次探测和错误阶段。
- 内置媒体将指定通道映射至 main 和 sub，其余通道使用 C2_main、C2_sub 等唯一标识。Media1 只列 H.264。Media2 可选 H.265。配置外置 main 和 sub 时沿用原固定双流，外置源没有本机多通道编码控制和成像能力。
- `onvif.local.publishedOrigin` 仅接受无路径的显式 HTTP 地址及端口，自检继续访问监听端。通告另需 `announce=true` 和已获准的隔离组播配置。回环不发组播。虚拟网卡以部署命名空间和逻辑标识派生虚拟 MAC 与默认地址，修改不会改变宿主网络、发现端口或发布地址。
- 认证通过目标的 user 和 passwordFile 配置。默认使用 WS-Security，显式 `onvif.local.httpDigest=true` 切换为 HTTP Digest。避免记录认证字段和快照地址。一次性快照只在当前设备代际有效。
- `recordings=true` 要求回环目标，不能与单片 clip、外置 replay 或 recordingDirectory 同时使用。检索读取同一份封片目录，手动任务需配置认证。详见[录像](recordings-progress.md)。
- `gb.lab.alarmHistory=true` 仅供已约定 sip-proxy-1 的上级使用。默认关闭，启用后直接调用 gb28181-common 提供的编解码器。范围及上级接线见[历史报警](sip-handoff.md)。该开关不会替平台切换查询命令。

所有部署选择由配置文件控制。普通 SOAP 输入不能选择任意宿主地址、端口、凭据文件、素材路径或输出目录。验收执行 [Mock 契约脚本](../../scripts/mock-contracts.sh)，无需启动设备。
