"""One catalog for Web actions, CLI verbs and HTTP operations."""
from models import *  # noqa: F403 - contract vocabulary


operations = {}
scope = ""


def add(action, route, title, rule, *, query=None, body=None, response=None, page=False,
        flags="", readback="", method=None):
    """v = revision, p = plan, c = destructive confirmation. No mutation for responses."""
    if action in operations or not set(flags) <= set("vpc"):
        raise ValueError(action)
    if body and "$ref" not in body:
        body = model(action[0].upper() + action[1:] + "Input", body)
    if page:
        response = model(action[0].upper() + action[1:] + "Page",
                         obj(items=array(ref(response)), total=COUNT, nextCursor_=ID, asOf=UTC))
    elif response:
        response = ref(response)
    operations[action] = dict(tag=scope, route="/sim/v2" + route, title=title, rule=rule,
                              query=query or {}, body=body, response=response, page=page,
                              flags=flags, readback=readback, method=method or ("POST" if body else "GET"))


def get(action, route, title, response, rule, /, **query):
    add(action, route, title, rule, response=response, query=query)


def listing(action, route, title, response, rule, /, **query):
    add(action, route, title, rule, response=response, query=query, page=True)


def write(action, route, title, body, readback, rule, flags="", method="POST"):
    add(action, route, title, rule, body=body, readback=readback, flags=flags, method=method)


# Required query parameters end in "!". Others are optional conjunctive filters.
scene = "/scenes/{sceneId}"
device = scene + "/devices/{deviceId}"
channel = device + "/channels/{channelId}"
peer = scene + "/peers/{peerId}"
lab = scene + "/labs/{labId}"
session = scene + "/sessions/{sessionId}"
task = scene + "/tasks/{taskId}"
report = "/reports/{reportId}"
template = "/templates/{templateId}"
scope = "工作台 · 实例与能力"
get("instance", "/instance", "选择实例与版本", "Instance", "核对 instanceId、runId 和契约版本。重连先取当前代次。")
listing("capabilities", "/capabilities", "查可用动作与限制", "Capability",
        "无目标时给出动作目录，指定目标后逐项核对角色、版本、网络和前置条件。", sceneId=ID,
        deviceId=ID, channelId=ID, peerId=ID, labId=ID, action=ID, protocol=PROTOCOL,
        version=VERSION, profile=PROFILE, role=ROLE, networkMode=MODE, source=SOURCE,
        managedPeerId=ID, leaseId=ID, profileToken=ID, mediaTransport=MEDIA_TRANSPORT,
        sipTransport=SIP_TRANSPORT, mediaEngine=MEDIA_ENGINE)
listing("resolve", "/objects", "按名称或标识定位对象", "Candidate",
        "返回全部候选和归属。名称仅用于搜索，写入始终用标识。", sceneId=ID, kind=KIND,
        name=NAME, id=ID, deviceId=ID, channelId=ID, peerId=ID, sessionId=ID)
get("workspace", scene + "/workspace", "当前场景概况", "Workspace",
    "按已配置设备计数，排除临时设备。仅返回影响本场景的异常。")
get("operation", "/operations/{operationId}", "读取操作进度与效果", "Operation",
    "200 只保证读到记录。按 state、effect、阶段与清理项判定业务结果。")
get("byRequest", "/requests/{requestId}", "找回原请求", "Operation",
    "用原 Idempotency-Key 读取已受理操作。响应丢失时先查此处。")
listing("operations", "/operations", "检索跨入口操作", "Operation", "按受理时间和操作标识排序，保留原目标。",
        sceneId=ID, deviceId=ID, channelId=ID, peerId=ID, labId=ID, sessionId=ID,
        taskId=ID, action=ID, state=STATE, since=UTC, until=UTC)
listing("allocations", "/plans/{planId}/allocations", "检查身份及端口预分配", "Allocation",
        "预览不占用资源，计划失效后重新预览。", conflictsOnly=BOOL)
write("demo", "/experiences", "立即体验", obj(protocol=PROTOCOL, viewId_=ID), "scene labView",
      "创建隔离场景、示例 IPC、内置素材和本地测试端，返回场景及实验室。失败只重试本次缺项。")
write("resetDemo", scene + "/reset", "重置本次体验", RESET, "scenes",
      "限体验场景。清理本体验，保留长期场景和另存副本。", "vpc")

scope = "场景管理 · 导入与复制"
listing("scenes", "/scenes", "列出场景", "Scene", "切换选中项只更改客户端上下文。", name=NAME, demo=BOOL)
get("scene", scene, "核对场景及自启动", "Scene", "配置与运行分别读取。停止状态也能编辑。")
write("createScene", "/scenes", "按内置场景模板创建", obj(name=NAME, template_=SCENE_TYPE),
      "scene", "默认空场景。初始停止，大规模模板只写生成和压力参数。")
write("editScene", scene, "重命名与设置自启动", obj(name=NAME, autoStart=BOOL),
      "scene", "不改变当前运行状态。", "v", "PUT")
write("importScene", "/scenes/import", "导入本地场景定义",
      obj(fileId=ID, name=NAME, identity_=enum("REALLOCATE PRESERVE", "REALLOCATE")),
      "scene", "按文件格式检查引用、身份、端口和凭据。支持重分配或保留原值，原子导入为停止的新场景。", "p")
write("copyScene", scene + "/copies", "复制或另存场景",
      obj(name=NAME, identity_=enum("REALLOCATE PRESERVE", "REALLOCATE")), "scene devices",
      "预览旧值、新值及引用重映射。保留原值可带占用警告保存，启动仍须重检。", "vp")
write("runScene", scene + "/lifecycle", "启动或停止场景", obj(action=enum("START STOP")),
      "scene devices peers", "仅处理该场景，启动前整体检查冲突。返回逐项结果和受影响会话。", "vp")
write("deleteScene", scene + "/delete", "删除场景", DELETE, "scenes",
      "确认关联、任务和会话。先停止并清理，保留独立报告和平台档案。", "vpc")

scope = "模拟设备 · 设备树与配置"
listing("groups", scene + "/groups", "查看设备分组", "Group", "仅本场景，支持同一设备在多个分组。")
write("createGroup", scene + "/groups", "新建设备分组", obj(name=NAME, deviceIds=array(ID)),
      "groups", "仅关联已有日常设备。")
write("editGroup", scene + "/groups/{groupId}", "调整分组与成员", obj(name=NAME, deviceIds=array(ID)),
      "groups", "全量替换成员，原设备继续运行。", "v", "PUT")
write("deleteGroup", scene + "/groups/{groupId}/delete", "删除分组", DELETE, "groups",
      "列出引用该分组的规则。移除成员关系，保留设备。", "vpc")
listing("devices", scene + "/devices", "查设备及各协议状态", "DeviceState",
        "筛选不改变工作台的设备总数。临时压测实例从任务项读取。", groupId=ID, name=NAME,
        protocol=PROTOCOL, kind=MODEL, abnormal=BOOL, power=enum("OFF STARTING ON LOST STOPPING FAILED"))
get("device", device, "查看设备配置与运行值", "Device", "对照 active、saved、status 和 revision。")
write("createDevice", scene + "/devices", "按模板创建设备", CREATE_DEVICE, "device",
      "单选模板可直接创建，缺省自动开机。指定外部目标或手动端口需先预览。开机失败保留设备。")
write("copyDevice", device + "/copies", "复制单台设备", obj(name=NAME), "device",
      "新身份、新端口，初始关机。关联 IPC 仍引用同场景已有对象。", "vp")
write("configureDevice", device + "/config", "预览并修改设备配置",
      obj(patch=PATCH, apply=CONFIG_MODE), "device",
      "版本基于 saved。返回受影响绑定、通道及会话。失败恢复有效值。", "vp", "PATCH")
write("applyDevice", device + "/pending", "应用或放弃待生效设备配置", RESOLUTION, "device",
      "仅限当前待生效版本。重新核对运行范围和占用。", "vp")
write("power", device + "/power", "开关机或重启", LIFECYCLE, "device",
      "正常停止先结束本机媒体并注销，重启建立新代。NVR 不管理被引用 IPC 的电源。")
write("protocolPower", device + "/protocols/{protocol}/lifecycle", "单独启停协议",
      LIFECYCLE, "device", "仅作用于已启用的协议，另一协议和公共状态保持。")
write("registration", device + "/bindings/{bindingId}/registration", "注册、手动注销与保活",
      obj(action=enum("REGISTER UNREGISTER PAUSE_HEARTBEAT RESUME_HEARTBEAT"), **CONTEXT), "device timeline",
      "仅针对已配置上级。手动注销抑制自动重连，显式注册解除抑制。")
write("clock", device + "/clock", "校准模拟设备时钟", obj(at=UTC), "device",
      "只更新指定设备时钟偏移，运行计时与其他设备不变。", "v")
write("factoryReset", device + "/factory-reset", "恢复设备出厂设置", RESET, "device",
      "停机、撤销待应用配置和本机运行资源。保留固有身份和对象标识。", "vpc")
write("deleteDevice", device + "/delete", "删除模拟设备", DELETE, "devices",
      "先处理 NVR 引用和活动会话。仅释放本地对象，引用未解除时拒绝。", "vpc")

scope = "模拟设备 · 通道与物理状态"
get("channel", channel, "读取选中通道", "ChannelState", "按通道标识读取来源、可用能力及出流状态。")
write("channelPower", channel + "/state", "切换通道在线状态", obj(online=BOOL, **CONTEXT),
      "channel", "仅切换此通道门控，关联 IPC 离线时不能强制显示在线。")
write("ptz", channel + "/ptz", "控制本地云台和预置位", obj(command=PTZ, **CONTEXT), "channel",
      "按通道能力执行。控制共享物理姿态，读回位置，不修改视频。")
write("position", device + "/position", "手动更新设备位置", obj(point=POINT, **CONTEXT),
      "device", "限可移动设备。切换到手动运行模式，按当前有效订阅通知。")
write("track", device + "/trajectory", "控制移动轨迹", obj(action=enum("START PAUSE RESUME STOP"), **CONTEXT),
      "device timeline", "先由设备配置保存轨迹。暂停保留游标，停止后回到起点。")
write("importTrack", device + "/trajectory/import", "导入坐标轨迹", obj(fileId=ID, apply=CONFIG_MODE),
      "device", "只接受轨迹 JSON 或 CSV，不要求地图服务。无效行按字段报错。", "vp")
listing("alarms", channel + "/alarms", "查询报警与通知", "Alarm", "区分触发、发出和已确认。", since=UTC, until=UTC)
write("alarm", channel + "/alarms", "触发或恢复报警", choice(
      obj(action=enum("TRIGGER"), type=ALARM_KIND, **CONTEXT),
      obj(action=enum("CLEAR"), alarmId=ID, **CONTEXT)), "alarms notifications",
      "恢复仅对本通道已触发的事件生效，通知受共享和订阅限制。")
listing("faults", device + "/faults", "查看生效故障与恢复记录", "Fault",
        "包含剩余时长和影响对象，关闭实验室仍可查。", active=BOOL, bindingId=ID, channelId=ID)
write("injectFault", device + "/faults", "施加受控故障", fault_assignments(False),
      "faults", "限模拟对象。预览明确影响、触发时间和关联会话。", "p")
write("recoverFault", device + "/faults/{faultId}/recover", "恢复指定故障", obj(action=enum("RECOVER"), **CONTEXT),
      "faults device", "撤销该故障与后续触发，其他故障继续生效。")
listing("segments", channel + "/recordings", "检索模拟录像区间", "Segment",
        "只返回请求范围与可用窗口的交集，扣除全部缺口。", **{"start!": UTC, "end!": UTC})
get("snapshot", channel + "/snapshot", "获取本地静态图", "File", "通道在线且素材可用时返回 JPEG，不产生点播。", stream=STREAM)
write("openPreview", scene + "/previews", "打开独占预览或试听",
      obj(viewId=ID, source=PREVIEW_INPUT, **CONTEXT), "preview",
      "本地预览不发协议点播。接收画面只取指定会话的真实解码帧。")
get("preview", scene + "/previews/{previewId}", "读取预览租期和媒体路径", "Preview",
    "路径相对当前实例，按同源、viewId 与实例约束访问。接收端无证据时不给画面。", **{"viewId!": ID})
get("previewContent", scene + "/previews/{previewId}/content", "读取独占视听流", "File",
    "校验 viewId 归属与租期。视频返回分片 MP4，音频返回分片 MP4 或 WAV。失效后须重新开预览。", **{"viewId!": ID})
write("previewLease", scene + "/previews/{previewId}/lease", "续租或关闭独占预览",
      obj(viewId=ID, action=enum("RENEW RELEASE")), "preview", "仅租约所属视图可操作，关闭不停止协议会话。")

scope = "模拟设备 · 全局模板"
listing("templates", "/templates", "查内置与自定义模板", "Template", "只看模板不会改变对象。", type=TEMPLATE_KIND, name=NAME)
get("template", template, "查看模板内容", "Template", "核对版本和设备、轨迹或故障类型。")
write("createTemplate", "/templates", "保存自定义模板", obj(name=NAME, value=TEMPLATE_VALUE),
      "template", "模板不得包含具体场景的运行资源或登录态。")
write("copyTemplate", template + "/copies", "复制模板", obj(name=NAME), "template",
      "可复制内置模板，新模板独立演进。", "v")
write("editTemplate", template, "更新自定义模板", obj(name=NAME, value=TEMPLATE_VALUE),
      "template", "仅影响后续应用。禁止直接修改内置模板。", "v", "PUT")
write("applyTemplate", device + "/templates", "重新应用指定版本模板",
      obj(templateId=ID, templateRevision=POS, apply=CONFIG_MODE, faultScope_=PERSISTENT_FAULT_SCOPE),
      "device", "设备模板替换可配置默认值，轨迹替换轨迹，故障追加持久规则（禁止 SESSION）。保留身份及独立引用。", "vp")
write("deleteTemplate", template + "/delete", "删除自定义模板", DELETE, "templates",
      "既有设备继续使用自己的配置快照。", "vpc")


scope = "测试端 · 上下级与客户端"
listing("peers", scene + "/peers", "查看本地与外部测试端", "PeerState",
        "这里只列持久对象。待确认的外部注册在所属上级的 registrations 中查看。", role=ROLE, source=SOURCE, name=NAME)
get("peer", peer, "查看测试端配置和运行值", "Peer", "外部目标的运行状态只展示最近可观测证据。")
write("createPeer", scene + "/peers", "创建测试角色或保存外部目标", PEER_CREATE,
      "peer", "本地默认停止。国标目标使用授权引用、部署允许的地址或所属上级下的被动身份。注册引用按当前租约核验。外部保存不联网。")
write("configurePeer", peer + "/config", "更新连接与分上级共享范围",
      obj(config=PEER_UPDATE, apply=CONFIG_MODE), "peer relations",
      "不可更换角色或来源。口令省略保留，清除后重验凭据。LATER 不改变当前有效配置。撤权仅中断对应绑定和通道。", "vp", "PUT")
write("applyPeer", peer + "/pending", "处理待生效测试端配置", RESOLUTION, "peer",
      "重新检查绑定影响，失败保留原有效版本。", "vp")
write("peerPower", peer + "/lifecycle", "启停本地测试端", LIFECYCLE,
      "peer", "外部角色拒绝。停止只清理该角色负责的资源。")
write("lowerRegistration", peer + "/bindings/{bindingId}/registration", "控制模拟下级的注册",
      obj(action=enum("REGISTER UNREGISTER PAUSE_HEARTBEAT RESUME_HEARTBEAT"), **CONTEXT),
      "registrations", "限本地下级的指定上级，暂停心跳不改其他绑定。")
write("deletePeer", peer + "/delete", "移除本地测试端或目标引用", DELETE, "peers",
      "引用未解除时拒绝。外部目标不调用关机或平台删除。", "vpc")
listing("registrations", peer + "/registrations", "读取注册及心跳证据", "Registration",
        "按上级、国标身份和租约合并。未确认角色不推断。免鉴权记录 authenticated=false，目录完整性单独回读。", bindingId=ID, gbId=GB)
listing("endpoints", "/endpoints", "查看获准地址和发现结果", "Endpoint",
        "只返回可选别名、脱敏地址与同窗能力声明，无凭据值。发现不等于鉴权。", role=ROLE, sceneId=ID, peerId=ID, operationId=ID)
listing("credentials", "/credentials", "查看部署级凭据别名", "CredentialRef",
        "只读返回部署配置中已登记的凭据别名及就绪状态，严禁返回口令或密钥值。",
        protocol=enum("GB28181 ONVIF ANY"), scope=enum("LOCAL EXTERNAL ANY"), ready=BOOL)
write("discover", peer + "/discovery", "ONVIF 单播或范围发现",
      obj(targetRef=ID, timeoutMs=DURATION, **CONTEXT), "endpoints",
      "限就绪的本地 ONVIF 客户端，targetRef 指向获准单地址或发现范围。")
listing("relations", scene + "/relations", "查看方向与配对候选", "Relation",
        "保留失败与过期关系。选择对象时包含可用候选，不发出命令。", deviceId=ID,
        channelId=ID, peerId=ID, protocol=PROTOCOL, relationId=ID, includeCandidates=BOOL)

scope = "协议实验室 · 信令与媒体"
listing("labs", scene + "/labs", "定位调试会话", "Lab", "按两端和通道稳定定位，关闭后在留存期内可追溯。",
        deviceId=ID, channelId=ID, peerId=ID, sessionId=ID, protocol=PROTOCOL, viewId=ID,
        relationId=ID, since=UTC, until=UTC)
get("labView", lab, "查看配对和关联会话", "Lab", "只读取当前组合，不推断外部平台对象。")
write("openLab", scene + "/labs", "打开或复用调试组合", obj(pair=PAIR, viewId=ID),
      "labView", "同视图同组合及租约可复用。动态注册在 pair.managedRole 明确角色。仅查看不建档。失效租约拒绝，不自动切换。")
write("quickPair", scene + "/labs/quick-pair", "准备本地对端并配对",
      obj(target=TARGET, protocol=PROTOCOL, role=ROLE, viewId=ID), "labView peer",
      "按用户选定角色准备本地服务并打开标签，保留外部关系。注册和访问需另行发起。")
write("closeLab", lab + "/close", "关闭观察视图", obj(viewId=ID), "labView",
      "只回收本视图预览，不停止媒体、订阅、任务、设备或故障。")
write("labExternalView", lab + "/external-view", "上报外部诊断视图可见状态",
      obj(viewId=ID, state=enum("UNSELECTED AVAILABLE UNAVAILABLE EXPIRED")), "labView",
      "仅由所属视图同步外部平台面板粗粒度状态，不传递登录态、令牌或平台记录 ID。本地对端拒绝。")
write("query", lab + "/queries", "发送协议查询",
      choice(obj(type=enum(QUERY_NAMES), stream_=STREAM, profileToken_=ID, timeoutMs_=DURATION),
             obj(type=enum("RECORDINGS"), window=WINDOW, timeoutMs_=DURATION)),
      "queryResult timeline", "仅就绪的本地主控可发起。按租约及授权查询，目录缺批或无业务应答不得回读为完整空列表。")
get("queryResult", lab + "/queries/{operationId}", "读取目录、能力或录像结果", "QueryResult",
    "只读已收到的响应。按 complete 区分对端缺批和本地分页。", cursor=ID, limit=integer(1, 200, default=50))
write("remotePtz", lab + "/ptz", "由测试端发起云台操作", PTZ, "timeline channel",
      "要求可控且已授权。本地查 channel。外部另发 PTZ_STATUS 查询，以新查询的 operationId 查 queryResult。")
write("remoteDevice", lab + "/device-control", "协议校时、重启或恢复出厂",
      choice(obj(action=enum("SET_TIME"), at=UTC), obj(action=enum("RESTART")),
             obj(action=enum("FACTORY_RESET"), confirm=enum("RESET"))),
      "timeline device", "仅允许本实例受控设备和支持的协议动作。按新代状态、时间或身份读回。", "pc")
write("play", lab + "/sessions", "发起点播、回放、下载或语音",
      obj(media=PLAY, observationMs_=DURATION, transport_=MEDIA_TRANSPORT, mediaEngine_=MEDIA_ENGINE, tcpMode_=TCP_MODE),
      "session timeline", "本地主控须明确选择授权通道。国标默认 BUILTIN UDP。TCP_PASSIVE 或 TCP_ACTIVE 按接收方确定，旧 TCP 需明确方向。未获支持返回 422，不降级。")
write("localPlayback", channel + "/playback", "本地查看或下载模拟录像",
      obj(window=WINDOW, action=enum("REPLAY DOWNLOAD"), stream_=STREAM), "session segments file",
      "只使用可用索引区间，不向对端发请求，不计入协议指标。下载完成后用 session.fileId 读取文件。")
listing("sessions", scene + "/sessions", "按对象查询媒体会话", "Session",
        "区分发送端、接收端与本地回放，保留近期已释放终态。", labId=ID, deviceId=ID,
        channelId=ID, peerId=ID, taskId=ID, active=BOOL)
get("session", session, "读取媒体阶段和释放状态", "Session", "未观测时省略计数。只认本次会话与代次。")
write("playbackControl", session + "/controls", "暂停、继续、调速或定位",
      CONTROL, "session", "仅适用可控回放。落入缺口或越界时拒绝，保留原游标。")
write("stopSession", session + "/stop", "结束本轮媒体会话", obj(action=enum("STOP")), "session",
      "按精确 sessionId 停止。未知会话不视为已释放，已释放会话返回原清理结果。")
write("subscribe", lab + "/subscriptions", "订阅报警、事件、目录或位置",
      obj(type=SUB_TYPE, leaseSeconds=POS, intervalSeconds_=POS), "subscriptions notifications",
      "按角色和共享范围建立独立租约。位置上报周期为正数。")
listing("subscriptions", scene + "/subscriptions", "查看订阅和到期时间", "Subscription",
        "租约和最近通知分别判定。", labId=ID, subscriptionId=ID, type=SUB_TYPE)
write("subscriptionControl", scene + "/subscriptions/{subscriptionId}/control", "续订或退订",
      choice(obj(action=enum("RENEW"), leaseSeconds=POS), obj(action=enum("CANCEL"))),
      "subscriptions", "限原订阅，退订或过期后不再产生本租约的新通知。")
listing("notifications", scene + "/subscriptions/{subscriptionId}/notifications", "核对实际收到的通知",
        "Notification", "按租约和递增 seq 核对，退订不删除历史。after 与 cursor 互斥，无新通知不代表已解除报警。", since=UTC, until=UTC, after=COUNT)

scope = "协议实验室 · 时间线与录制"
get("timeline", scene + "/events", "续读脱敏信令与媒体时序", "EventPage",
    "按场景单调序号增量读。断开后用 nextAfter 续查，缺失区间显式返回。",
    after=COUNT, limit=integer(1, 200, default=50), waitMs=integer(0, 30000, default=0),
    labId=ID, operationId=ID, sessionId=ID, taskId=ID, deviceId=ID, channelId=ID,
    peerId=ID, bindingId=ID, includeHeartbeat=BOOL, correlation=ID, since=UTC, until=UTC)
get("evidence", scene + "/events/{evidenceId}", "查看单条消息和关联", "Evidence",
    "提供时间、双方、方向、原文与解析字段。无证据时不可补写。")
write("startCapture", lab + "/captures", "开始本标签操作录制", obj(viewId=ID), "capture",
      "每个调试标签可独立录制。仅记录动作意图和脱敏观测，不录音视频。")
listing("captures", lab + "/captures", "检索本标签的录制记录", "Capture",
        "按操作归属、时间窗和状态定位。关闭标签后在留存期内可读，不恢复旧租约。", viewId=ID,
        state=enum("RECORDING STOPPED"), operationId=ID, since=UTC, until=UTC)
get("capture", lab + "/captures/{captureId}", "读取录制状态与动作", "Capture", "按操作受理顺序返回标识。")
write("stopCapture", lab + "/captures/{captureId}/stop", "结束录制",
      obj(action=enum("STOP")), "capture extract", "只冻结录制范围，协议会话继续。")
write("noteManualStep", lab + "/manual-steps", "标注外部人工步骤",
      obj(viewId=ID, intent=enum("SELECT_RECORD START_PLAY STOP_PLAY VERIFY_RESULT OTHER"),
          note=TEXT, relatedOperationId_=ID),
      "extract timeline", "只在本地追加脱敏意图。外部目标须已由用户选择。无代操作、无平台登录态，观测保持未确认。")
EXTRACT = model("ExtractInput", choice(obj(scope=enum("LAB")), obj(scope=enum("CAPTURE"), captureId=ID),
                                      obj(scope=enum("SELECTION"), operationIds=IDS),
                                      obj(scope=enum("TIME"), window=WINDOW)))
add("extract", lab + "/extract", "提取动作、观测与断言建议",
    "只读，以原顺序返回。过期和人工步骤保留缺项，不重放，不写入 Apifox。",
    body=EXTRACT, response="Extract")
write("exportHistory", lab + "/exports", "导出选中操作或完整脱敏记录", EXTRACT,
      "file", "只生成本地 JSON，明确实际可用范围。")

scope = "测试中心 · 批量生成与规则"
write("batch", scene + "/batches", "批量生成、导入、修改、分组或启停", BATCH,
      "task taskItems", "按直接参数或已保存 GENERATION 版本生成。预览解析 Excel 或 CSV、固定成员和冲突行。仅删除需明确确认。", "p")
listing("recipes", scene + "/recipes", "查看已保存规则与压测参数", "SavedRecipe", "仅包含规则，不含运行会话。")
write("saveRecipe", scene + "/recipes", "保存生成规则或压力参数", obj(name=NAME, recipe=RECIPE),
      "recipes", "固定身份持久保存 seed、编号规则和模板快照，不保存临时实例。")
write("editRecipe", scene + "/recipes/{recipeId}", "调整已保存参数", obj(name=NAME, recipe=RECIPE),
      "recipes", "不改变已启动任务。更换规则须重新核对身份。", "v", "PUT")
write("deleteRecipe", scene + "/recipes/{recipeId}/delete", "删除生成或压力配置", DELETE,
      "recipes", "保留运行中任务和历次报告。", "vpc")
write("exportInventory", scene + "/inventory", "导出设备清单",
      obj(format=enum("CSV XLSX"), selection=SELECTION), "file", "只含选定设备清单和标识，不含场景包、凭据或运行会话。")

scope = "测试中心 · 专项任务"
write("startPressure", scene + "/pressure", "预览并启动单实例压测",
      choice(obj(pressure=PRESSURE), obj(recipeId=ID, recipeRevision=POS)),
      "task taskItems metrics", "只对授权目标执行。校验角色、身份、速率、资源上限。外部上级点播只被动统计。", "p")
write("checkCompatibility", scene + "/compatibility", "批量验证协议兼容性", CHECKS,
      "task taskItems report findings", "预览逐项返回适用动作与缺失条件。只执行选定目标和标准专项。", "p")
listing("tasks", "/tasks", "查询全实例任务", "Task", "每项含场景归属。客户端离线不会取消任务。",
        sceneId=ID, type=TASK_TYPE, active=BOOL, deviceId=ID)
get("task", task, "读取进度及清理结果", "Task", "同任务标识跨入口回读，区分未执行和执行失败。")
listing("taskItems", task + "/items", "查看任务设备和失败行", "TaskItem",
        "可按单台临时设备、来源行或待清理项定位，失败项保留前后值。", itemId=ID, deviceId=ID,
        ordinal=POS, row=POS, rowId=ID, failedOnly=BOOL, cleanupPending=BOOL)
listing("metrics", task + "/metrics", "读取历史负载与资源采样", "Metrics",
        "按采样时间递增。上级实际请求数独立于模拟设备数量。", since=UTC, until=UTC)
write("stopTask", task + "/stop", "取消或紧急停止任务", obj(mode=enum("CANCEL EMERGENCY")),
      "task taskItems", "先关闭新负载入口，再结束本轮资源。紧急停止中断在途项，仍保留清理报告。")
write("retryItems", task + "/retries", "仅重试失败行或恢复项",
      obj(mode=enum("FAILED_ITEMS CLEANUP"), itemIds=IDS),
      "task taskItems", "批量失败项使用原行键。清理仅限未恢复项。禁止重启整轮压测。", "p")


scope = "测试中心 · 本地报告"
listing("reports", "/reports", "检索报告与收藏", "Report", "实例级检索，原场景已删除时仍可用原 sceneId 过滤。",
        sceneId=ID, type=REPORT_TYPE, favorite=BOOL, name=NAME, since=UTC, until=UTC)
get("report", report, "查看测试条件与计数", "Report", "只读本地实例级报告，不依赖原场景仍存在，保留原身份与运行条件。")
listing("findings", report + "/items", "核对专项结果", "Finding",
        "实际执行和缺少证据逐项列明。", verdict=VERDICT, itemId=ID)
listing("reportEvidence", report + "/evidence", "读取留存证据", "Evidence",
        "按报告快照读取脱敏交互，不依赖原实例或原场景仍在线。", itemId=ID, evidenceId=ID)
write("saveReport", scene + "/reports", "保存手动调试或专项报告",
      choice(obj(name=NAME, labId=ID, selection=EXTRACT), obj(name=NAME, taskId=ID)),
      "report findings", "保存观测、条件及证据，不保存实际音视频。任务自动报告可另存。")
write("markReport", report, "收藏报告或标记基准", obj(favorite=BOOL, baseline=BOOL),
      "report", "只改索引属性，不改历史事实。", "v", "PUT")
write("importReport", scene + "/reports/import", "导入离线报告", obj(fileId=ID),
      "report", "只接受同主版本报告 JSON，按新标识隔离，不启动测试。")
write("exportReport", report + "/exports", "导出离线报告", obj(format=enum("HTML PDF JSON XLSX")),
      "file", "JSON 使用 DS2ReportDocument。脱敏后生成本地文件，不携带脚本、登录态或媒体。")
get("compareReports", report + "/comparison", "比较基准与本轮趋势", "Comparison",
    "先展示条件差异，再比较同目标和动作。不可比较项单列。", **{"baselineId!": ID}, since=UTC, until=UTC)
write("retest", report + "/retests", "复测所选兼容性失败项", obj(itemIds=IDS), "task report",
      "重新校验原场景、目标和能力，只接受失败专项，原场景或目标已删除时拒绝；新建任务和报告，原记录不变。", "p")
write("deleteReport", report + "/delete", "删除本地报告", DELETE, "reports",
      "仅移除本地快照和独占证据。", "vpc")

scope = "运行中心 · 归属与日志"
get("runtime", "/runtime", "查看启动自检、服务及资源", "Runtime", "返回全实例采样，不更改当前场景。")
listing("ports", "/runtime/ports", "按地址与端口反查占用", "Port",
        "共享监听列所有归属。外部占用仅显示可确认信息，不抢占。", ip=IP, port=PORT, transport=enum("UDP TCP"),
        sceneId=ID, deviceId=ID, taskId=ID)
listing("streams", "/runtime/sessions", "追溯全局会话与媒体流", "Session",
        "按设备、任务或会话定位，两端传输观测分列。", sceneId=ID, sessionId=ID, taskId=ID, deviceId=ID, active=BOOL)
listing("logs", "/runtime/logs", "查询系统日志", "Log", "按 seq 递增。after 与 cursor 互斥，实例级记录不伪造场景归属。",
        sceneId=ID, operationId=ID, sessionId=ID, deviceId=ID, since=UTC, until=UTC,
        level=enum("DEBUG INFO WARN ERROR"), after=COUNT)

scope = "系统设置 · 配置与备份"
get("settings", "/settings", "读取有效与待应用设置", "SettingsState", "仅实例级默认值和限额，已有具体值保留。")
write("configureSettings", "/settings", "预检并保存系统设置", obj(config=SETTINGS, apply=CONFIG_MODE),
      "settings runtime ports", "检查现有占用、服务、受影响会话和生效方式。写入失败不覆盖原值。", "vp", "PUT")
write("applySettings", "/settings/pending", "处理待应用设置", RESOLUTION, "settings runtime",
      "复查运行范围，应用失败回退。", "vp")
listing("backups", "/backups", "查看实例级备份", "Backup", "只列本实例完整备份，无单场景打包入口。")
write("backup", "/backups", "创建完整本地备份", obj(name=NAME), "backups",
      "仅备份本地持久数据和引用，排除凭据、登录态与运行会话。")
write("restore", "/backups/{backupId}/restore", "覆盖恢复实例备份",
      obj(sha256=DIGEST, confirm=enum("RESTORE")), "settings scenes runtime",
      "核对版本、摘要、全部受影响对象和会话，由计划绑定当前实例版本。原子替换，回滚或报告遗留。", "pc")
write("deleteBackup", "/backups/{backupId}/delete", "删除指定备份", DELETE, "backups",
      "只删除指定备份，活动环境不变。", "vpc")
write("stageFile", "/files", "暂存受限导入文件",
      choice(obj(purpose=enum("SCENE REPORT"), format=enum("JSON"), sha256=DIGEST,
                 contentBase64=string(format="byte")),
             obj(purpose=enum("INVENTORY"), format=enum("CSV XLSX"), sha256=DIGEST,
                 contentBase64=string(format="byte")),
             obj(purpose=enum("TRACK"), format=enum("CSV JSON"), sha256=DIGEST,
                 contentBase64=string(format="byte"))), "operation",
      "只暂存。JSON 分别使用 DS2SceneDocument、DS2Track、DS2ReportDocument，清单按 DS2InventoryRow 解列。无自动导入或协议交互。")
get("file", "/files/{fileId}", "读取脱敏导出或下载文件", "File", "仅允许未过期的本轮输出。校验摘要和长度。")
