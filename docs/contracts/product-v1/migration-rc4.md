# 从 DS2 2.0.0-rc.3 迁移到 rc.4

以[修订设计](../../superpowers/specs/2026-12-26-peer-role-and-lab-pairing-design.md)为输入。[原版目录](../product-v1-rc.3/README.md)保留 b29160d 的全部文件及摘要。契约审核进度、精确输入和分支见[评审交接](review.md)。本页只列协议约定及消费方必须适配的差异。

## 先决定客户端能否切换

仍使用 138 个 operationId、123 个路径、原方法、原有参数、14 种公共错误、DS2Local 和 X-DS-Token。按实例的 contractVersion 选择客户端，再核对 runId。已保存的 rc.3 字段、请求和旧场景选择值可以继续读取。新版 instance.ok 和 instance.restarted 报告新版本。启用拒绝未知响应字段的生成式客户端须先更新模型。旧版中越权、缺少业务答复或把媒体码流当作解码证据的结果没有兼容承诺。

| 领域 | 迁移动作 | 失败处理 |
|---|---|---|
| 两类配置 | createPeer 使用 PeerCreate，configurePeer.config 使用 PeerUpdate。PeerConfig 仅供读回。新增 GbAddress、RegistrationRef 和 SharedSource | 拒绝改角色或来源。旧客户端编辑时不得原样回传 passwordConfigured、credentialReady |
| 上级 | realm 缺省取有效国标编码前 10 位。registrationPolicy 缺省 OPEN，ALLOWLIST 必填有效 allowlistRef。authMode 原配置沿用 DIGEST，NONE 要独立授权 | 缺少凭据或清单不降级。准入、认证、部署许可分别检查，拒绝或质询不记为在线 |
| 凭据 | 国标口令只写。省略沿用，替换给非空口令，清除只传 clearPassword=true。别名可见。本地有效口令优先，明确指定的失效别名仍拒绝 | 编辑 LATER 保持运行凭据。生效失败保留旧值和状态。日志、证据、计划、导出与备份元数据不得出现原文或带密地址 |
| 外部配置 | 国标目标按授权 targetRef 或 address.ip 与 port 二选一。仅被动 GB_DEVICE、GB_LOWER 可改用 upperPeerId 与 gbId。ONVIF_DEVICE 的直接地址仍为 ip、port、scheme 和可选 path | 导入的外部档案只认别名。地址未获部署许可返回 403 TARGET_DENIED，字段错误指向 /address/ip。每跳重新核对，不将发现或注册当作通用网络许可 |
| 注册与动态身份 | 注册按场景、上级和设备编码分组。读取 runId、upperGeneration、leaseId、target。未识别时省略 resolvedRole。选择后以 pair.managedRole 和原 leaseId 进入实验室。保存用 createPeer，另带 registrationRef 和被动身份 | 注册不自动建档。续期保持引用，过期、注销或重启不能切换原标签。失效引用返回 410 EXPIRED。保存后历史证据仍保持原 origin |
| 授权与目录 | grants 省略共享全部有效源，空数组不授权。对外编码采用 grant.gbId、sharedSources[].gbId、稳定分配的编码，优先级由高到低。目录按租约和事务去重 | 无绑定、无选中通道或映射未取得返回 422 PRECONDITION。已明确未共享返回 403 NOT_SHARED。超时或缺批保留已收条目，complete=false |
| 角色与可用性 | 无目标的 capabilities 保留目录。有目标时重查协议、版本、Profile、来源、配对、授权、租约和启停。可选传 managedPeerId、source、leaseId、profileToken、sipTransport、mediaTransport、mediaEngine | 两端角色不符或试图替外部主控发命令返回 422 ROLE_MISMATCH。不支持的模式返回 422 UNSUPPORTED。按钮检查不能代替执行检查 |
| 系统入站 | session 与 operation 的 initiatedBy 分 LOCAL_CONTROLLER 和 EXTERNAL_INBOUND。入站可以没有 labId，但必须有 operationId。按 operation、byRequest 和 sessionId 查证，避免假造本地请求 | 重传不重建。一个视图关闭只回收它的预览。CANCEL、BYE、撤权、断连、到期按原绑定和代次回收。检查 cleanup.remaining 后重试 |
| 信令与媒体 | 网络 transport 只影响 SIP。国标 play 默认 BUILTIN 与 UDP。ZLM 可选。新请求用 TCP_PASSIVE 或 TCP_ACTIVE 表明接收方方向。旧 TCP 仅在明确 tcpMode 且双方支持时执行。会话仍回传 transport=TCP 和 tcpMode | 不允许默默回落到 UDP。RTSP_TCP、RTSP_UDP 仍属 ONVIF。主动连接还需核准对端被动地址，开端口不能证明已收流 |
| 观测 | 保留 SIGNAL、SEND、FIRST_PACKET、DECODE、PRESENT。解复用以 Evidence.checkpoint=DEMUX 表示。解码证据附 decoder。接收和呈现各自核验 | 缺测不填计数。外部观察不可见时省略对应一侧，返回 UNCONFIRMED。不能从轨道、NAL 或传输数据推断解码与呈现 |

## 评审回放

1. 执行 [README 复核](README.md#复核)，包括旧版摘要、旧版输入、原有正反例和新增选择值。历史回放脚本还可用内存变异测试检查其自身会否拦截漂移。
2. 用 openLab 的扩展示例 C1、C2、C3、C4、C5、C6、C7a、C7b、C8 与 labView 同名选择值配对。检查未选通道、外部主控、无共享、无授权和过期引用的失败无副作用。
3. 使用 registrations.unresolved、createPeer 的 saveLease 输入及 registrations.saved 比对租约和来源。对照 registrations.expiredLease。按 queryResult.missingBatch 和 queryResult.confirmedEmpty 区分部分条目和完整零条目。
4. 用 session.inbound、operation.inbound 和 byRequest.inbound 对照系统入站标识。按 session.tcpActive 与 session.tcpPassive 区分媒体方向。timeline.decoder 另示解复用与解码取证，preview.releasedReader 表示单个读者释放。选择值均需加前缀 ds.v2.，它们是独立静态分支。

## 交付和回退

先交付回环授权和网络精选。单独审核控制契约、原生向量及其 SHA-256，再分别接受 Java、Web 和 CLI 的同版输入。业务依次交付角色和上级、实验室和入站、可选 ZLM、级联与 SIP TCP、ONVIF。每一批用候选 SHA 和输入摘要复验。

切换前保存受保护的旧配置和证据。回退时停止新建操作，先按归属释放预览、订阅、会话、RTP 资源、监听与租约，未清理项登记待查。保留新代只读证据，换回匹配的 rc.3 控制端、Web、CLI 和旧配置。不得让旧进程直接解析新凭据、注册引用或新媒体方向。Apifox 评审分支不参与运行时切换。
