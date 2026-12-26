"""DS2 review models. A trailing underscore makes a field optional."""

schemas = {}


def ref(name):
    return {"$ref": "#/components/schemas/DS2" + name}


def string(example=None, **kw):
    if example is not None:
        kw["example"] = example
    return dict(type="string", minLength=1, **kw)


def integer(low=0, high=None, **kw):
    if high is not None:
        kw["maximum"] = high
    return dict(type="integer", minimum=low, **kw)


def number(low, high):
    return dict(type="number", minimum=low, maximum=high)


def enum(values, default=None):
    result = dict(type="string", enum=values.split())
    if default is not None:
        result["default"] = default
    return result


def array(item, minimum=0, **kw):
    return dict(type="array", items=item, minItems=minimum, **kw)


def obj(**fields):
    required = [k for k in fields if not k.endswith("_")]
    result = dict(type="object", additionalProperties=False,
                  properties={k.rstrip("_"): v for k, v in fields.items()})
    if required:
        result["required"] = required
    return result


def choice(*variants):
    return {"oneOf": list(variants)}


def model(name, schema, description=""):
    if "DS2" + name in schemas:
        raise ValueError(name)
    schemas["DS2" + name] = dict(schema, **({"description": description} if description else {}))
    return ref(name)


def record(name, /, **fields):
    return model(name, obj(**fields))


ID = string("D7", maxLength=96, pattern=r"^[A-Za-z0-9][A-Za-z0-9_.:-]*$")
IDS = array(ID, 1, uniqueItems=True)
TEXT = string("本地测试", maxLength=512, pattern=r".*\S.*")
NAME = string("南门球机", maxLength=96, pattern=r".*\S.*")
UTC = string("2026-12-23T10:00:00Z", format="date-time", pattern="Z$")
COUNT = integer()
POS = integer(1)
BOOL = {"type": "boolean"}
TRUE = dict(BOOL, default=True)
FALSE = dict(BOOL, default=False)
PORT = integer(1, 65535)
IP = string("127.0.0.1", format="ipv4")
GB = string("34020000001320000007", pattern=r"^[0-9]{20}$")
DURATION = integer(1, 3600000, description="毫秒，按单调时钟计时")
VERSION = enum("2011 2016 2022")
PROFILE = enum("S T G M")
PROTOCOL = enum("GB28181 ONVIF")
ROLE = enum("GB_UPPER GB_LOWER GB_DEVICE ONVIF_CLIENT ONVIF_DEVICE")
SOURCE = enum("LOCAL EXTERNAL")
SERVICE = enum("STOPPED STARTING READY STOPPING FAILED")
MODE = enum("SHARED_IP DEDICATED_IP SHARED_LISTENER", "SHARED_IP")
STREAM = enum("MAIN SUB", "MAIN")
EFFECT = enum("NONE SAVED PENDING APPLIED ROLLED_BACK PARTIAL UNKNOWN")
STATE = enum("ACCEPTED RUNNING SUCCEEDED FAILED PARTIAL CANCELLED UNCONFIRMED")
PHASE = enum("VALIDATE SAVE START AUTH REGISTER HEARTBEAT REQUEST SIGNAL BUSINESS APPLY "
             "DISCOVERY ADDRESS PROFILE STREAM_URI SETUP TRIGGER SEND FIRST_PACKET DECODE "
             "PRESENT NOTIFY CONFIRM STOP RELEASE RESTORE")
VERDICT = enum("PASSED FAILED SKIPPED UNCONFIRMED NOT_STARTED")
CODE = enum("INVALID_INPUT INVALID_METHOD TOO_LARGE UNSUPPORTED_MEDIA ORIGIN_DENIED INSTANCE_MISMATCH "
            "TARGET_DENIED NOT_FOUND AMBIGUOUS EXPIRED STALE_REVISION STALE_PLAN PLAN_REQUIRED "
            "IDEMPOTENCY_CONFLICT BUSY RESOURCE_CONFLICT MISSING_REFERENCE ROLE_MISMATCH "
            "NOT_SHARED UNSUPPORTED PRECONDITION LIMIT_REACHED PERSIST_FAILED APPLY_FAILED "
            "UNREACHABLE AUTH_FAILED PEER_REJECTED TIMEOUT OBSERVATION_MISSING RELEASE_PENDING "
            "RESTORE_FAILED INTERRUPTED INTERNAL")
GLOBAL_KINDS = "INSTANCE SCENE TEMPLATE BACKUP SETTINGS PORT FILE OPERATION CREDENTIAL"
SCENE_KINDS = "DEVICE PEER GROUP RULE LAB PREVIEW SESSION SUBSCRIPTION CAPTURE TASK REPORT"
KIND = enum(GLOBAL_KINDS + " " + SCENE_KINDS + " CHANNEL BINDING FAULT ALARM")
ownership = dict(channelId_=ID, protocol_=PROTOCOL, bindingId_=ID, taskId_=ID, generation_=POS)
alarm_ownership = dict(protocol_=PROTOCOL, bindingId_=ID, taskId_=ID, generation_=POS)
TARGET = model("Target", choice(
    obj(kind=enum(GLOBAL_KINDS), id=ID, sceneId_=ID, deviceId_=ID, peerId_=ID, **ownership),
    obj(kind=enum(SCENE_KINDS), id=ID, sceneId=ID, deviceId_=ID, peerId_=ID, **ownership),
    obj(kind=enum("CHANNEL"), id=ID, sceneId=ID, deviceId=ID, peerId_=ID, **ownership),
    obj(kind=enum("CHANNEL"), id=ID, sceneId=ID, peerId=ID, **ownership),
    obj(kind=enum("BINDING"), id=ID, sceneId=ID, deviceId=ID, peerId_=ID, **ownership),
    obj(kind=enum("BINDING"), id=ID, sceneId=ID, peerId=ID, **ownership),
    obj(kind=enum("FAULT"), id=ID, sceneId=ID, deviceId=ID, peerId_=ID, **ownership),
    obj(kind=enum("ALARM"), id=ID, sceneId=ID, deviceId=ID, channelId=ID, peerId_=ID, **alarm_ownership)),
    "场景内对象带 sceneId。通道与绑定须附所属 deviceId 或 peerId；故障附 deviceId；报警附 deviceId 与 channelId。")
DIFF = record("Change", path=string("/network/sipPort"), before_=TEXT, after_=TEXT,
              owner_=TARGET, row_=POS, itemId_=ID)
ISSUE = record("Issue", code=CODE, message=TEXT, phase=PHASE, retryable=BOOL, next=TEXT,
               target_=TARGET, field_=TEXT, evidenceIds_=IDS, changes_=array(DIFF),
               currentRevision_=POS, operationId_=ID)
record("Error", runId=ID, requestId=ID, at=UTC, effect=EFFECT, error=ISSUE)
record("Plan", runId=ID, planId=ID, expiresAt=UTC, executable=BOOL, action=ID,
       targets=array(TARGET), sessions=array(ID), changes=array(DIFF), issues=array(ISSUE),
       checks_=array(ref("Capability")), warnings=array(TEXT), requiresRestart=BOOL, requiresConfirmation=BOOL,
       allocations_=array(ref("Allocation")), totalAllocations_=COUNT, nextCursor_=ID,
       affected_=array(TARGET), revisions_=array(obj(target=TARGET, revision=POS)),
       applies_=enum("IMMEDIATE DEFERRED STOPPED"), requiresStop_=BOOL)
record("Receipt", runId=ID, operationId=ID, requestId=ID, action=ID,
       state=STATE, replayed=BOOL, acceptedAt=UTC)
STAGE = record("Stage", phase=PHASE, state=enum("NOT_STARTED WAITING SUCCEEDED FAILED TIMEOUT "
                                               "UNCONFIRMED SKIPPED"),
               elapsedMs_=COUNT, windowMs_=DURATION, observer_=TARGET, target_=TARGET,
               evidenceIds_=IDS, issue_=ISSUE)
RESULT = record("Result", target=TARGET, state=STATE, effect=EFFECT, issue_=ISSUE,
                before_=TEXT, after_=TEXT, resourceIds_=IDS, itemId_=ID, stages_=array(STAGE))
RELEASE = record("Cleanup", local=enum("PENDING RELEASED FAILED NOT_NEEDED"),
                 remote=enum("PENDING CONFIRMED UNCONFIRMED REJECTED NOT_NEEDED"),
                 restored=enum("PENDING RESTORED FAILED NOT_NEEDED"), remaining=array(RESULT))
INITIATED_BY = dict(enum("LOCAL_CONTROLLER EXTERNAL_INBOUND"), readOnly=True)
MEDIA_ENGINE = enum("BUILTIN ZLM")
TCP_MODE = enum("TCP_PASSIVE TCP_ACTIVE")
MEDIA_TRANSPORT = enum("UDP TCP TCP_PASSIVE TCP_ACTIVE RTSP_TCP RTSP_UDP")
ORIGIN = enum("LOCAL_DEVICE LOCAL_LOWER EXTERNAL_PEER DYNAMIC_EXTERNAL")
MANAGED_GB = enum("GB_DEVICE GB_LOWER")
record("Operation", initiatedBy_=INITIATED_BY, mediaEngine_=dict(MEDIA_ENGINE, readOnly=True), runId=ID, operationId=ID, requestId=ID, action=ID, state=STATE, effect=EFFECT,
       acceptedAt=UTC, finishedAt_=UTC, targets=array(TARGET), stages=array(STAGE),
       results=array(RESULT), issue_=ISSUE, cleanup_=RELEASE, taskId_=ID, sessionId_=ID,
       labId_=ID, reportId_=ID, fileId_=ID, sceneId_=ID, viewId_=ID, previewId_=ID, captureId_=ID,
       subscriptionId_=ID, faultId_=ID, alarmId_=ID, deviceId_=ID, peerId_=ID, parentOperationId_=ID)
record("Instance", instanceId=ID, runId=ID, version=TEXT, contractVersion=TEXT, startedAt=UTC,
       defaultSceneId=ID, supportedActions=array(ID), historyFrom=UTC, requestRetentionSeconds=POS)
record("Capability", action=ID, method=enum("GET POST PUT PATCH"), path=TEXT,
       parameters=array(TEXT), prerequisites=array(TEXT), example=TEXT,
       support=enum("SUPPORTED CONDITIONAL UNVERIFIED UNSUPPORTED"), available=BOOL,
       reason_=TEXT, code_=CODE, version_=TEXT, role_=ROLE, source_=SOURCE, networkMode_=MODE, evidenceIds_=IDS,
       target_=TARGET, protocol_=PROTOCOL, profiles_=array(PROFILE, 1, uniqueItems=True),
       constraints_=array(obj(parameter=TEXT, required=BOOL, defaultValue_=TEXT,
                              minimum_=integer(), maximum_=integer(), choices_=array(TEXT))))
record("Candidate", target=TARGET, name=NAME, sceneName_=NAME, role_=ROLE, state=TEXT)
WINDOW = record("Window", start=UTC, end=UTC)
CONFIG_MODE = enum("NOW LATER", "NOW")
REVISION = dict(revision=POS, activeRevision=POS, applyState=enum("ACTIVE PENDING APPLYING ROLLED_BACK"))
RESOLUTION = obj(revision=POS, action=enum("APPLY DISCARD"))
LIFECYCLE = obj(action=enum("START STOP RESTART"))
DELETE = obj(confirm=enum("DELETE"))
RESET = obj(confirm=enum("RESET"))
socket_options = dict(advertisedIp_=IP, sipPort_=PORT, soapPort_=PORT, rtspPort_=PORT, discoveryPort_=PORT,
                      transport_=enum("UDP TCP", "UDP"))
NETWORK = model("Network", choice(
    obj(mode=enum("SHARED_IP"), bindIp_=IP, **socket_options),
    obj(mode=enum("DEDICATED_IP"), bindIp=IP, **socket_options),
    obj(mode=enum("SHARED_LISTENER"), bindIp_=IP, listenerId=ID, **socket_options)),
    "缺省共享 IP、独立端口。独立地址必须已配置在本机。共享监听按服务及协议身份检查路由。")
IDENTITY = record("Identity", manufacturer=NAME, model=NAME, serial=ID,
                  mac=string("02:00:00:00:00:07", pattern=r"^([0-9A-F]{2}:){5}[0-9A-F]{2}$"),
                  hardware=TEXT, firmware=TEXT, gbId_=GB,
                  onvifUuid_=string("00000000-0000-4000-8000-000000000007", format="uuid"))
record("Allocation", ordinal=POS, identity=IDENTITY, channelCodes=array(GB), network=NETWORK,
       target_=TARGET, issues=array(ISSUE))
POINT = record("Point", longitude=number(-180, 180), latitude=number(-90, 90),
               altitudeM_=number(-12000, 100000), dwellSeconds_=COUNT)
speed = dict(number(0, 1000), exclusiveMinimum=True)
TRACK = model("Track", choice(
    obj(mode=enum("FIXED MANUAL"), points=array(POINT, 1, maxItems=1)),
    obj(mode=enum("RANDOM"), points=array(POINT, 1, maxItems=1), speedMps=speed, radiusM=POS),
    obj(mode=enum("ROUTE"), points=array(POINT, 2), speedMps=speed,
        repeat_=enum("ONCE LOOP PING_PONG", "ONCE"))))
SCHEDULE = model("Schedule", choice(
    obj(trigger=enum("MANUAL")), obj(trigger=enum("AT"), at=UTC),
    obj(trigger=enum("PERIODIC"), intervalSeconds=POS),
    obj(trigger=enum("RANDOM"), minSeconds=POS, maxSeconds=POS),
    obj(trigger=enum("SCENE"), event=enum("START STOP"))))
FAULT_SCHEDULE = model("FaultSchedule", choice(
    obj(trigger=enum("MANUAL")), obj(trigger=enum("AT"), at=UTC),
    obj(trigger=enum("RANDOM"), minSeconds=POS, maxSeconds=POS),
    obj(trigger=enum("TIMELINE"), offsetsMs=array(COUNT, 1, uniqueItems=True))))
ALARM_KIND = enum("MOTION TAMPER VIDEO_LOSS INPUT STORAGE")
ALARM_RULE = record("AlarmRule", type=ALARM_KIND, schedule=SCHEDULE, clearAfterSeconds_=POS, channelId_=ID)
FAULT_KIND = enum("POWER_LOSS NETWORK_LOSS HEARTBEAT_PAUSE STREAM_LOSS AUTH_REJECT STORAGE_ERROR")
FAULT_RULE = record("FaultRule", type=FAULT_KIND, schedule=FAULT_SCHEDULE, durationSeconds_=POS)
PERSISTENT_FAULT_SCOPE = model("PersistentFaultScope", choice(
    obj(scope=enum("DEVICE")), obj(scope=enum("CHANNEL"), channelId=ID),
    obj(scope=enum("PROTOCOL"), protocol=PROTOCOL), obj(scope=enum("BINDING"), bindingId=ID)),
    "持久故障规则作用域，禁止绑定一次性运行时会话。")
FAULT_SCOPE = model("FaultScope", choice(
    obj(scope=enum("DEVICE")), obj(scope=enum("CHANNEL"), channelId=ID),
    obj(scope=enum("PROTOCOL"), protocol=PROTOCOL), obj(scope=enum("BINDING"), bindingId=ID),
    obj(scope=enum("SESSION"), sessionId=ID)))
record("Fault", faultId=ID, deviceId=ID, target=FAULT_SCOPE, rule=FAULT_RULE,
       state=enum("SCHEDULED ACTIVE RECOVERING RECOVERED FAILED"), affected=array(TARGET),
       startedAt_=UTC, remainingMs_=COUNT, recoveredAt_=UTC, issue_=ISSUE)
record("Alarm", alarmId=ID, channelId=ID, type=ALARM_KIND, state=enum("ACTIVE CLEARED"),
       changedAt=UTC, deliveries=array(obj(
           target=TARGET, subscriptionId_=ID, protocol=PROTOCOL,
           state=enum("PENDING SENT CONFIRMED UNCONFIRMED FAILED SKIPPED"),
           sentAt_=UTC, confirmedAt_=UTC, evidenceIds_=IDS, issue_=ISSUE)))


def fault_assignments(persistent):
    """Only allow the subset valid for the selected scope. Sessions are never persisted."""
    variants = [
        (obj(scope=enum("DEVICE")), "POWER_LOSS NETWORK_LOSS STORAGE_ERROR"),
        (obj(scope=enum("CHANNEL"), channelId=ID), "STREAM_LOSS"),
        (obj(scope=enum("PROTOCOL"), protocol=PROTOCOL), "NETWORK_LOSS"),
        (obj(scope=enum("BINDING"), bindingId=ID), "HEARTBEAT_PAUSE AUTH_REJECT"),
    ]
    if not persistent:
        variants.append((obj(scope=enum("SESSION"), sessionId=ID), "STREAM_LOSS"))
    return choice(*(obj(target=target, rule=obj(type=enum(kinds), schedule=FAULT_SCHEDULE, durationSeconds_=POS),
                        **({} if persistent else {"labId_": ID})) for target, kinds in variants))


FAULT_CONFIG = model("FaultConfig", fault_assignments(True))
POSE = record("Pose", panDeg=number(-180, 180), tiltDeg=number(-90, 90), zoom=number(1, 100))
PRESET = record("Preset", presetId=ID, name=NAME, pose=POSE)
PTZ = model("PtzCommand", choice(
    obj(action=enum("MOVE"), pan=number(-1, 1), tilt=number(-1, 1), zoom=number(-1, 1),
        timeoutMs=DURATION), obj(action=enum("STOP")), obj(action=enum("GOTO"), pose=POSE),
    obj(action=enum("SAVE_PRESET"), presetId=ID, name=NAME),
    obj(action=enum("CALL_PRESET DELETE_PRESET"), presetId=ID),
    obj(action=enum("CRUISE"), presetIds=IDS, dwellSeconds=POS),
    obj(action=enum("SCAN"), leftDeg=number(-180, 180), rightDeg=number(-180, 180),
        speed=number(0.01, 1))))
PTZ_STATE = record("PtzState", pose=POSE, moving=BOOL, direction=TEXT,
                   speed=number(0, 1), presets=array(PRESET))
ENCODING = record("Encoding", codec=enum("H264 H265"), width=POS, height=POS,
                  fps=integer(1, 120), bitrateKbps=POS)
MEDIA = record("Media", mode=enum("ON_DEMAND CONTINUOUS SIGNAL_ONLY", "ON_DEMAND"),
               main=ENCODING, sub=ENCODING, audio=enum("BUILTIN ECHO MUTED", "BUILTIN"))
ARCHIVE = record("Archive", enabled=BOOL, windows=array(WINDOW), gaps=array(WINDOW),
                 capacityBytes=COUNT, health=enum("HEALTHY FULL ERROR"))
CLOCK = record("Clock", timeZone=string("Asia/Shanghai", pattern=r".*\S.*"),
               offsetMs={"type": "integer", "format": "int64"})
REALM = string("3402000000", maxLength=64, pattern=r".*\S.*")
SIP_TRANSPORT = enum("UDP TCP")
POLICY = record("ChannelGrant", channelId=ID, gbId_=GB)
UPPER = record("Upper", peerId=ID, gbId_=GB, grants_=array(POLICY), credentialRef_=ID,
               version_=VERSION, expiresSeconds_=POS, heartbeatSeconds_=POS, reconnect_=TRUE,
               transport_=SIP_TRANSPORT, realm_=REALM)
CHANNEL_SOURCE = model("ChannelSource", choice(
    obj(type=enum("BUILTIN")), obj(type=enum("IPC"), ipcId=ID,
                                   access_=enum("DIRECT ONVIF_RTSP", "DIRECT"))))
CHANNEL = record("ChannelConfig", channelId=ID, name=NAME, enabled=BOOL, source=CHANNEL_SOURCE,
                 gbId_=GB, capabilities_=array(enum("PTZ PRESET CRUISE SCAN AUDIO EVENTS POSITION REPLAY")))
MODEL = enum("IPC NVR")
CONFIG = record("DeviceConfig", name=NAME, kind=MODEL, identity=IDENTITY, network=NETWORK,
                protocols=array(PROTOCOL, 1, uniqueItems=True), uppers=array(UPPER), profiles=array(PROFILE),
                channels=array(CHANNEL, 1), media=MEDIA, archive=ARCHIVE, clock=CLOCK,
                alarmRules=array(ALARM_RULE), faultRules=array(FAULT_CONFIG),
                track_=TRACK, groupIds=array(ID, uniqueItems=True), autoStart=BOOL, onvifCredentialRef_=ID)
IDENTITY_OVERRIDES = model("IdentityOverrides", dict(
    obj(manufacturer_=NAME, model_=NAME, serial_=ID,
        mac_=string("02:00:00:00:00:07", pattern=r"^([0-9A-F]{2}:){5}[0-9A-F]{2}$"),
        hardware_=TEXT, firmware_=TEXT, gbId_=GB,
        onvifUuid_=string("00000000-0000-4000-8000-000000000007", format="uuid")),
    minProperties=1), "新建设备时按需覆盖的固有身份子字段，未传字段沿用模板或由实例分配。")
MEDIA_PATCH = model("MediaPatch", dict(
    obj(mode_=enum("ON_DEMAND CONTINUOUS SIGNAL_ONLY"), main_=ENCODING, sub_=ENCODING,
        audio_=enum("BUILTIN ECHO MUTED")),
    minProperties=1), "局部修改媒体配置，未传子字段保留原值。")
ARCHIVE_PATCH = model("ArchivePatch", dict(
    obj(enabled_=BOOL, windows_=array(WINDOW), gaps_=array(WINDOW), capacityBytes_=COUNT,
        health_=enum("HEALTHY FULL ERROR")),
    minProperties=1), "局部修改模拟录像配置，未传子字段保留原值。")
CLOCK_PATCH = model("ClockPatch", dict(
    obj(timeZone_=string("Asia/Shanghai", pattern=r".*\S.*"),
        offsetMs_={"type": "integer", "format": "int64"}),
    minProperties=1), "局部修改时钟配置，未传子字段保留原值。")
override_props = dict(schemas["DS2DeviceConfig"]["properties"], identity=IDENTITY_OVERRIDES,
                      media=MEDIA_PATCH, archive=ARCHIVE_PATCH, clock=CLOCK_PATCH)
OVERRIDES = model("DeviceOverrides", dict(type="object", additionalProperties=False,
                  properties=override_props, minProperties=1),
                  "仅用于新建。按顶层及局部子字段覆盖，数组全量提交。")
PATCH = model("DevicePatch", dict(type="object", additionalProperties=False, minProperties=1,
              properties={k: prop for k, prop in override_props.items()
                          if k not in ("identity", "kind")}),
              "编辑已存在设备时禁止换类型或固有身份。支持局部修改媒体、录像与时钟，数组全量提交。")
TEMPLATE_CHANNEL = record("TemplateChannel", channelId=ID, name=NAME, enabled=BOOL,
                          source=obj(type=enum("BUILTIN")),
                          capabilities_=schemas["DS2ChannelConfig"]["properties"]["capabilities"])
TEMPLATE_DEFAULTS = model("TemplateDefaults", dict(type="object", minProperties=1, additionalProperties=False,
    properties=dict(name=NAME, protocols=array(PROTOCOL, 1, uniqueItems=True), profiles=array(PROFILE, uniqueItems=True),
                    channels=array(TEMPLATE_CHANNEL, 1), media=MEDIA, archive=ARCHIVE, clock=CLOCK,
                    track=TRACK, alarmRules=array(ALARM_RULE), autoStart=BOOL)),
    "模板只保存独立参数。通道 ID 为模板内的槽位，不携带设备身份、凭据、分组或场景引用。")
CREATE_DEVICE = record("CreateDevice", templateId=ID, templateRevision_=POS, overrides_=OVERRIDES,
                       channelCount_=POS, startNow_=TRUE)
BINDING = record("Binding", bindingId=ID, peerId=ID, generation=COUNT, gbId=GB,
                 state=enum("IDLE REGISTERING REGISTERED REJECTED EXPIRED MANUAL_OFF RECONNECTING"),
                 heartbeat=enum("NONE FRESH STALE PAUSED"), lastAckAt_=UTC, expiresAt_=UTC,
                 sharedChannels=array(POLICY), issue_=ISSUE, leaseId_=ID, transport_=SIP_TRANSPORT,
                 upperGeneration_=POS, lastHeartbeatAt_=UTC)
CHANNEL_STATE = record("ChannelState", channelId=ID, source=CHANNEL_SOURCE, online=BOOL,
                       capabilities=array(ID), activeStreams=COUNT, recording=BOOL,
                       ptz_=PTZ_STATE, issue_=ISSUE, sourceStages_=array(STAGE), generation_=COUNT,
                       sourceTarget_=TARGET, lastFrameAt_=UTC)
DEVICE_STATE = record("DeviceState", deviceId=ID, sceneId=ID, generation=COUNT, name=NAME, kind=MODEL,
                      power=enum("OFF STARTING ON STOPPING LOST FAILED"), network=enum("UP DOWN"),
                      uptimeMs=COUNT, gb=SERVICE, onvif=SERVICE, bindings=array(BINDING),
                      channels=array(CHANNEL_STATE), faultIds=array(ID), sessionIds=array(ID),
                      position_=POINT, deviceTime_=UTC, storage_=ARCHIVE, issue_=ISSUE,
                      trajectory_=obj(state=enum("STOPPED MOVING DWELLING PAUSED FINISHED"),
                                      mode=enum("FIXED MANUAL RANDOM ROUTE"), pointIndex_=COUNT,
                                      remainingMs_=COUNT, direction_=enum("FORWARD BACKWARD")))
record("Device", saved=CONFIG, active=CONFIG, status=DEVICE_STATE, **REVISION)
record("Segment", segmentId=ID, channelId=ID, window=WINDOW, simulated=dict(type="boolean", enum=[True]), bytes=COUNT)
record("Group", groupId=ID, sceneId=ID, revision=POS, name=NAME, deviceIds=array(ID))


# 测试端、配对、媒体会话和时间线
response_policy = enum("STANDARD REJECT_AUTH REJECT_BUSY", "STANDARD")
local_peer = dict(name=NAME, source=enum("LOCAL"), network_=NETWORK, autoStart_=FALSE, credentialRef_=ID)
external_peer = dict(name=NAME, source=enum("EXTERNAL"), credentialRef_=ID)
DIRECT_ADDRESS = record("OnvifAddress", ip=IP, port=PORT, scheme=enum("HTTP HTTPS"),
                        path_=string("/onvif/device_service", pattern=r"^/[A-Za-z0-9_./-]+$"))
GB_ADDRESS = record("GbAddress", ip=IP, port=PORT)
REGISTRATION_REF = record("RegistrationRef",
                          target=obj(kind=enum("PEER"), id=ID, sceneId=ID, generation_=POS,
                                     bindingId_=ID, peerId_=ID, protocol_=enum("GB28181")),
                          runId=ID, upperGeneration=POS, leaseId=ID)
SHARED_SOURCE = record("SharedSource", channelId=ID, deviceId=ID, sourceChannelId=ID, gbId_=GB)
PASSWORD = string(writeOnly=True, format="password", maxLength=512, pattern=r".*\S.*",
                  description="仅用于写入。省略保留，明文不会出现在响应、差异或导出中。")
CREDENTIAL_STATUS = dict(passwordConfigured_=dict(BOOL, readOnly=True), credentialReady_=dict(BOOL, readOnly=True))


def peer_shapes(mode):
    """Disjoint branches keep read, write and portable/imported representations separate."""
    local_gb = dict(**local_peer, gbId_=GB, version_=VERSION, responsePolicy_=response_policy, realm_=REALM)
    remote_gb = dict(**external_peer, version_=VERSION, transport_=SIP_TRANSPORT, realm_=REALM)
    if mode == "read":
        secrets = [CREDENTIAL_STATUS]
    elif mode == "import":
        secrets = [{}]
    else:
        secrets = [dict(password_=PASSWORD)]
        if mode == "update":
            secrets.append(dict(clearPassword=dict(BOOL, enum=[True], writeOnly=True)))
    options = [obj(**local_peer, role=enum("ONVIF_CLIENT"), profiles_=array(PROFILE, uniqueItems=True)),
               obj(**external_peer, role=enum("ONVIF_DEVICE ONVIF_CLIENT"), targetRef=ID, profiles_=array(PROFILE))]
    if mode != "import":
        options.append(obj(**external_peer, role=enum("ONVIF_DEVICE"), address=DIRECT_ADDRESS, profiles_=array(PROFILE)))
    for secret in secrets:
        options += [
            obj(**local_gb, role=enum("GB_UPPER"), authMode_=enum("DIGEST NONE", "DIGEST"),
                registrationPolicy_=enum("OPEN", "OPEN"), **secret),
            obj(**local_gb, role=enum("GB_UPPER"), authMode_=enum("DIGEST NONE", "DIGEST"),
                registrationPolicy=enum("ALLOWLIST"), allowlistRef=ID, **secret),
            obj(**local_gb, role=enum("GB_LOWER"), sharedSources_=array(SHARED_SOURCE), uppers_=array(UPPER), **secret),
            obj(**remote_gb, role=enum("GB_UPPER GB_LOWER GB_DEVICE"), targetRef=ID, gbId_=GB, **secret),
        ]
        if mode != "import":
            reference = dict(registrationRef_=REGISTRATION_REF) if mode == "create" else {}
            options += [obj(**remote_gb, role=enum("GB_UPPER GB_LOWER GB_DEVICE"), address=GB_ADDRESS, gbId_=GB, **secret),
                        obj(**remote_gb, role=MANAGED_GB, upperPeerId=ID, gbId=GB, **reference, **secret)]
    return choice(*options)


PEER_CREATE = model("PeerCreate", peer_shapes("create"),
                    "本地上级的注册准入、鉴权和部署许可分别核对。被动目标可携带本次租约的引用。")
PEER_UPDATE = model("PeerUpdate", peer_shapes("update"),
                    "完整替换同角色、同来源的配置。省略口令保留，清除与替换互斥。")
PEER_CONFIG = model("PeerConfig", peer_shapes("read"),
                    "已保存或生效的配置。外部地址、别名或被动身份互斥，响应不携带写入凭据或临时注册引用。")
PEER_STATE = record("PeerState", peerId=ID, sceneId=ID, name=NAME, source=SOURCE, role=ROLE,
                    state=enum("STOPPED STARTING READY STOPPING FAILED EXTERNAL"),
                    associations=array(TARGET), lastResult_=RESULT, lastSeenAt_=UTC, issue_=ISSUE,
                    bindings_=array(BINDING), registeredCount_=COUNT, channelCount_=COUNT, lastHeartbeatAt_=UTC,
                    discoveredCount_=COUNT, visitedCount_=COUNT, generation_=COUNT, lastInteractionAt_=UTC,
                    listenAddress_=GB_ADDRESS, advertisedAddress_=GB_ADDRESS, transport_=SIP_TRANSPORT,
                    alarmCount_=COUNT, **CREDENTIAL_STATUS)
record("Peer", saved=PEER_CONFIG, active=PEER_CONFIG, status=PEER_STATE, **REVISION)
VIEW_URL = string("https://voglander.local/diagnostics", maxLength=512, pattern=r"^https?://\S+$")
record("Endpoint", targetRef=ID, alias=NAME, role=ROLE, address=TEXT, reachable_=BOOL,
       authenticated_=BOOL, credentialReady=BOOL, detectedProfiles_=array(PROFILE),
       discoveredAt_=UTC, issue_=ISSUE, credentialRefs_=array(ID), lastAccessAt_=UTC, peerId_=ID, sceneId_=ID,
       diagnosticViewUrl_=VIEW_URL, embedSupport_=enum("SUPPORTED UNSUPPORTED UNKNOWN"))
record("CredentialRef", credentialRef=ID, alias=NAME, protocol=enum("GB28181 ONVIF ANY"),
       scope=enum("LOCAL EXTERNAL ANY"), ready=BOOL, updatedAt_=UTC)
LEASE = dict(runId_=ID, upperGeneration_=POS, leaseId_=ID, origin_=ORIGIN, resolvedRole_=MANAGED_GB)
record("Registration", target=TARGET, state=BINDING, authenticated=BOOL, channelCount=COUNT,
       deviceGbId_=GB, upperPeerId_=ID, remoteAddress_=GB_ADDRESS, transport_=SIP_TRANSPORT,
       expiresAt_=UTC, lastHeartbeatAt_=UTC, alarmCount_=COUNT, lastInteractionAt_=UTC,
       catalogChannels_=array(ref("QueryEntry")), catalogComplete_=BOOL, **LEASE)
PAIR = record("Pair", protocol=PROTOCOL, initiator=TARGET, responder=TARGET, channelId_=ID,
              managedRole_=MANAGED_GB, leaseId_=ID, profileToken_=ID)
record("Relation", relationId=ID, pair=PAIR, source=SOURCE,
       state=enum("UNTRIED READY FAILED OFFLINE EXPIRED UNCONFIRMED"), eligible=BOOL,
       lastAt_=UTC, lastOperationId_=ID, issue_=ISSUE, bindingId_=ID, **LEASE)
record("Lab", labId=ID, sceneId=ID, viewId=ID, pair=PAIR, openedAt=UTC, sessionIds=array(ID),
       activeFaultIds=array(ID), captureIds=array(ID), closedAt_=UTC, previewIds_=array(ID),
       subscriptionIds_=array(ID), relationId_=ID,
       externalView=enum("NOT_APPLICABLE UNSELECTED AVAILABLE UNAVAILABLE EXPIRED"),
       externalViewUrl_=VIEW_URL, bindingId_=ID, **LEASE)
CONTEXT = dict(labId_=ID)
QUERY_NAMES = ("CATALOG DEVICE_INFO STATUS SERVICES CAPABILITIES TIME PROFILES STREAM_URI "
               "SNAPSHOT_URI POSITION PTZ_STATUS PRESETS EVENTS STORAGE")
QUERY = enum(QUERY_NAMES + " RECORDINGS")
ENTRY = record("QueryEntry", target=TARGET, name=NAME, online_=BOOL, sharedCode_=GB,
               profileToken_=ID, uri_=TEXT, encoding_=ENCODING, segment_=ref("Segment"),
               position_=POINT, pose_=PTZ_STATE, fields_=array(ref("Field")))
FIELD = record("Field", key=TEXT, value=TEXT)
record("QueryResult", operationId=ID, type=QUERY, complete=BOOL, entries=array(ENTRY),
       total=COUNT, nextCursor_=ID, issue_=ISSUE, leaseId_=ID, upperGeneration_=POS)
SESSION_KIND = enum("LIVE REPLAY DOWNLOAD BROADCAST TALK")
PLAY = model("Play", choice(
    obj(type=enum("LIVE"), stream_=STREAM, profileToken_=ID),
    obj(type=enum("REPLAY DOWNLOAD"), window=WINDOW, stream_=STREAM, segmentId_=ID),
    obj(type=enum("BROADCAST TALK"), audio_=enum("BUILTIN ECHO", "BUILTIN"))))
CONTROL = model("PlaybackControl", choice(obj(action=enum("PAUSE RESUME")),
                obj(action=enum("SEEK"), at=UTC),
                obj(action=enum("SPEED"), rate=number(0.125, 16))))
COUNTERS = record("StreamCounters", packets=COUNT, bytes=COUNT, kbps=COUNT,
                  decodedFrames_=COUNT, levelDbfs_=number(-120, 0), firstPacketAt_=UTC,
                  firstFrameAt_=UTC, lossPercent_=number(0, 100), jitterMs_=COUNT)
SESSION = record("Session", runId=ID, sessionId=ID, operationId=ID, sceneId=ID, generation=POS,
                 labId_=ID, target=TARGET, type=SESSION_KIND, peerId_=ID, bindingId_=ID, taskId_=ID,
                 state=enum("NEGOTIATING ACTIVE PAUSED INTERRUPTED STOPPING RELEASED FAILED"),
                 stages=array(STAGE), sender_=COUNTERS, receiver_=COUNTERS, reverseSender_=COUNTERS,
                 reverseReceiver_=COUNTERS, stream_=STREAM, startedAt=UTC, endedAt_=UTC,
                 protocol_=PROTOCOL, transport_=enum("UDP TCP RTSP_TCP RTSP_UDP"),
                 ssrc_=ID, cursor_=UTC, fileId_=ID, issue_=ISSUE, cleanup_=RELEASE,
                 rate_=number(0.125, 16), window_=WINDOW, source_=enum("LOCAL PROTOCOL"),
                 audio_=enum("BUILTIN ECHO"), direction_=enum("DEVICE_TO_PEER PEER_TO_DEVICE DUPLEX"),
                 receiverObservation_=enum("OBSERVED UNAVAILABLE NOT_APPLICABLE"),
                 initiatedBy_=INITIATED_BY, mediaEngine_=dict(MEDIA_ENGINE, readOnly=True),
                 tcpMode_=TCP_MODE, leaseId_=ID, upperGeneration_=POS, profileToken_=ID)
PREVIEW_INPUT = model("PreviewInput", choice(
    obj(source=enum("LOCAL"), deviceId=ID, channelId=ID, stream_=STREAM),
    obj(source=enum("RECEIVER"), sessionId=ID),
    obj(source=enum("AUDIO"), sessionId=ID, direction_=enum("FORWARD REVERSE", "FORWARD"))))
record("Preview", previewId=ID, viewId=ID, source=PREVIEW_INPUT, expiresAt=UTC,
       state=enum("OPENING READY UNAVAILABLE RELEASED"), mediaPath_=TEXT, issue_=ISSUE, labId_=ID)
SUB_TYPE = enum("ALARM POSITION CATALOG EVENTS")
record("Subscription", subscriptionId=ID, labId=ID, target=TARGET, type=SUB_TYPE, expiresAt=UTC,
       state=enum("PENDING ACTIVE EXPIRED CANCELLED FAILED"), lastNotificationAt_=UTC, issue_=ISSUE)
record("Notification", subscriptionId=ID, seq=POS, receivedAt=UTC, target=TARGET,
       evidenceId=ID, alarm_=ref("Alarm"), point_=POINT, channel_=CHANNEL_STATE)
EVIDENCE = record("Evidence", evidenceId=ID, seq=POS, runId=ID, sceneId=ID, at=UTC, elapsedMs=COUNT,
                  actor=TARGET, recipient=TARGET, observation=enum("SENT RECEIVED CONFIRMED LOCAL"),
                  protocol=enum("SIP SDP XML SOAP DISCOVERY RTSP RTP RTCP CONTROL PLAYER"),
                  message=TEXT, fields=array(FIELD), raw_=string(maxLength=65536),
                  operationId_=ID, labId_=ID, sessionId_=ID, relatedId_=ID, change_=DIFF,
                  bindingId_=ID, subscriptionId_=ID, taskId_=ID, phase_=PHASE, correlation_=ID,
                  checkpoint_=enum("DEMUX"), decoder_=TEXT, origin_=ORIGIN, generation_=POS,
                  upperGeneration_=POS, leaseId_=ID, initiatedBy_=INITIATED_BY)
record("EventPage", items=array(EVIDENCE), earliestSeq=COUNT, lastSeq=COUNT,
       nextAfter=COUNT, history=enum("COMPLETE PARTIAL EXPIRED"), fromTime_=UTC, toTime_=UTC)
record("Capture", captureId=ID, labId=ID, viewId=ID, state=enum("RECORDING STOPPED"),
       startedAt=UTC, endedAt_=UTC, operationIds=array(ID, uniqueItems=True), operationCount=COUNT)
PARAMETER = record("RecordedParameter", key=string("/media/type", pattern=r"^/"), value=TEXT,
                   type=enum("STRING INTEGER NUMBER BOOLEAN"), location=enum("PATH QUERY BODY"))
STEP = record("Step", seq=POS, action=ID, actor=TARGET, target=TARGET, operationId_=ID,
              parameters=array(PARAMETER), owner=enum("SIMULATOR PLATFORM MANUAL"),
              observed=array(STAGE), suggestions=array(TEXT), sessionId_=ID, evidenceIds=array(ID),
              at_=UTC, intent_=TEXT, missingParameters_=array(TEXT), client_=enum("WEB CLI API EXTERNAL"))
record("Extract", labId=ID, range=WINDOW, availability=enum("COMPLETE PARTIAL EXPIRED"),
       steps=array(STEP), missingIds=array(ID), evidence=array(EVIDENCE))

# 场景、资源模板和批量操作
SCENE_TYPE = enum("EMPTY DEMO GB28181 ONVIF DUAL NVR CASCADE MOBILE ALARM FAULT LOAD", "EMPTY")
SCENE = record("Scene", sceneId=ID, name=NAME, revision=POS, autoStart=BOOL, demo=BOOL,
               state=enum("STOPPED STARTING RUNNING PARTIAL STOPPING FAILED"),
               deviceCount=COUNT, peerCount=COUNT, issue_=ISSUE)
record("Workspace", scene=SCENE, configured=COUNT, running=COUNT, offline=COUNT,
       alerts=array(ISSUE), recentOperationIds=array(ID), activeStreams=COUNT)
TEMPLATE_KIND = enum("DEVICE TRACK FAULT")
TEMPLATE_VALUE = model("TemplateValue", choice(
    obj(type=enum("DEVICE"), kind=MODEL, channelCount=POS, defaults=TEMPLATE_DEFAULTS),
    obj(type=enum("TRACK"), track=TRACK), obj(type=enum("FAULT"), fault=FAULT_RULE)))
record("Template", templateId=ID, name=NAME, revision=POS, builtIn=BOOL, value=TEMPLATE_VALUE)
RULE = record("NumberRule", startGbId_=GB, increment=POS, prefix=NAME, seed=ID)
PART = record("Population", templateId=ID, templateRevision_=POS, count=POS, overrides_=OVERRIDES,
              initialPower_=enum("OFF ON", "OFF"), groupId_=ID)
GENERATION = record("Generation", rule=RULE, populations=array(PART, 1),
                    links_=array(obj(nvrOrdinal=POS, channelId=ID, ipcOrdinal=POS,
                                     access_=enum("DIRECT ONVIF_RTSP", "DIRECT")), uniqueItems=True))
SELECTION = model("Selection", choice(obj(deviceIds=IDS), obj(groupIds=IDS)))
BATCH = model("Batch", choice(
    obj(action=enum("GENERATE"), generation=GENERATION),
    obj(action=enum("GENERATE"), recipeId=ID, recipeRevision=POS),
    obj(action=enum("IMPORT"), fileId=ID, startNow_=FALSE),
    obj(action=enum("EDIT"), selection=SELECTION, patch=PATCH, apply=CONFIG_MODE),
    obj(action=enum("START STOP RESTART"), selection=SELECTION, ratePerSecond=POS, concurrency=POS),
    obj(action=enum("GROUP"), selection=SELECTION, groupId=ID),
    obj(action=enum("DELETE"), selection=SELECTION, confirm=enum("DELETE"))))
TEMP = obj(source=enum("TEMPORARY", "TEMPORARY"), generation=GENERATION,
           identityPolicy_=enum("FIXED FRESH", "FIXED"))
EXISTING = obj(source=enum("EXISTING"), selection=SELECTION)
STRATEGY = enum("FIXED FRESH EXISTING")


def active_load(actions):
    return obj(mode=enum("ACTIVE"), action=enum(actions), concurrency=POS, ratePerSecond=POS,
               durationSeconds=POS, intervalSeconds_=POS)


PASSIVE = model("PassiveLoad", obj(mode=enum("PASSIVE"), durationSeconds=POS),
                "外部请求按实际观测计数，不能指定外部用户的并发量和速率。")
LOAD = model("Load", choice(active_load("REGISTER HEARTBEAT POSITION ALARM RECONNECT"), PASSIVE))
pressure_fields = dict(devices=choice(TEMP, EXISTING), peerId=ID, channelIds_=IDS, observationMs_=DURATION)
PRESSURE = model("Pressure", choice(
    obj(**pressure_fields, protocol=enum("GB28181"), role=enum("GB_DEVICE"), version_=VERSION, load=LOAD),
    obj(**pressure_fields, protocol=enum("GB28181"), role=enum("GB_LOWER"), version_=VERSION,
        load=LOAD, lowerId=ID),
    obj(**pressure_fields, protocol=enum("GB28181"), role=enum("GB_UPPER"), version_=VERSION,
        load=active_load("QUERY LIVE STOP")),
    obj(**pressure_fields, protocol=enum("ONVIF"), role=enum("ONVIF_CLIENT"),
        profiles_=array(PROFILE, 1, uniqueItems=True), load=active_load("ACCESS QUERY LIVE STOP")),
    obj(**pressure_fields, protocol=enum("ONVIF"), role=enum("ONVIF_DEVICE"),
        profiles_=array(PROFILE, 1, uniqueItems=True), load=PASSIVE)),
    "role 表示执行负载的一方。外部上级或客户端发起的请求仅能从模拟设备侧被动统计。")
STANDARD = model("Standard", choice(obj(protocol=enum("GB28181"), version=VERSION),
                                    obj(protocol=enum("ONVIF"), profiles=array(PROFILE, 1, uniqueItems=True))))
CHECKS = record("Compatibility", targets=array(TARGET, 1, uniqueItems=True), standard=STANDARD, actions=IDS,
                peerId=ID, observationMs_=DURATION, networkMode_=MODE, role_=ROLE)
RECIPE = model("Recipe", choice(obj(type=enum("GENERATION"), generation=GENERATION),
                                obj(type=enum("PRESSURE"), pressure=PRESSURE)))
record("SavedRecipe", recipeId=ID, sceneId=ID, name=NAME, revision=POS, recipe=RECIPE,
       snapshots_=array(obj(templateId=ID, revision=POS, value=TEMPLATE_VALUE)), allocationVersion_=ID)
COUNTS = record("Counts", planned=COUNT, executed=COUNT, passed=COUNT, failed=COUNT,
                skipped=COUNT, unconfirmed=COUNT, notStarted=COUNT, inProgress=COUNT)
RESOURCES = record("Resources", cpuPercent=number(0, 100), memoryBytes=COUNT, bandwidthKbps=COUNT,
                   activeStreams=COUNT, portsUsed=COUNT, warnings=array(ISSUE))
METRICS = record("Metrics", sampleAt=UTC, resources=RESOURCES, counts=COUNTS,
                 attempts=COUNT, registered=COUNT, online=COUNT, heartbeatAcks=COUNT, reconnects=COUNT,
                 requests=COUNT, accepted=COUNT, firstPackets_=COUNT, firstFrames_=COUNT,
                 concurrency=COUNT, successRate_=number(0, 1), p50Ms_=COUNT, p95Ms_=COUNT, p99Ms_=COUNT,
                 receiverObservation=enum("OBSERVED PARTIAL UNAVAILABLE NOT_APPLICABLE"),
                 receiverSamples_=COUNT, requestConcurrency_=COUNT, requestedConcurrency_=COUNT,
                 attemptedPerSecond_=dict(type="number", minimum=0), released_=COUNT, cleanupPending_=COUNT)
TASK_TYPE = enum("BATCH PRESSURE COMPATIBILITY")
record("Task", taskId=ID, sceneId=ID, operationId=ID, type=TASK_TYPE,
       state=enum("QUEUED RUNNING STOPPING CLEANING SUCCEEDED FAILED PARTIAL CANCELLED UNCONFIRMED"),
       counts=COUNTS, startedAt_=UTC, endedAt_=UTC, pressure_=PRESSURE, batch_=BATCH,
       compatibility_=CHECKS, identityPolicy_=STRATEGY, cleanup_=RELEASE,
       reportId_=ID, latest_=METRICS, issue_=ISSUE)
record("TaskItem", itemId=ID, ordinal=POS, target_=TARGET, device_=DEVICE_STATE, result_=RESULT,
       cleanup_=RELEASE, state=enum("PENDING RUNNING PASSED FAILED SKIPPED UNCONFIRMED NOT_STARTED"),
       rowId_=ID, row_=POS, allocation_=ref("Allocation"), before_=DEVICE_STATE, after_=DEVICE_STATE,
       action_=ID, stages_=array(STAGE), issue_=ISSUE, parentItemId_=ID)
REPORT_TYPE = enum("MANUAL PRESSURE COMPATIBILITY")
CONDITIONS = record("Conditions", standard=STANDARD, targets=array(TARGET, 1), role=ROLE,
                    durationMs=COUNT, configuration=array(FIELD), identityPolicy_=STRATEGY,
                    pressure_=PRESSURE, versions=array(FIELD), peer_=TARGET, networkMode_=MODE,
                    actualDurationMs_=COUNT, runId_=ID)
FINDING = record("Finding", itemId=ID, action=ID, target=TARGET, verdict=VERDICT, stages=array(STAGE),
                 issue_=ISSUE, evidenceIds=array(ID), peer_=TARGET, standard_=STANDARD, role_=ROLE,
                 networkMode_=MODE, cleanup_=RELEASE, executedAt_=UTC, ordinal_=POS, rowId_=ID)
REPORT = record("Report", reportId=ID, sceneId=ID, name=NAME, type=REPORT_TYPE, revision=POS,
                favorite=BOOL, baseline=BOOL, createdAt=UTC, counts=COUNTS, conditions=CONDITIONS,
                sourceReportId_=ID, taskId_=ID, cleanup_=RELEASE, metrics_=METRICS)
record("Comparison", baselineId=ID, currentId=ID, differences=array(DIFF),
       newFailures=array(FINDING), recovered=array(FINDING), incomparable=array(FINDING),
       trend=array(obj(reportId=ID, counts=COUNTS, at=UTC)))

# 系统维护、文件与备份
SETTINGS = record("Settings", network=NETWORK, portFirst=PORT, portLast=PORT, gbVersion=VERSION,
                  profiles=array(PROFILE), media=MEDIA, maxDevices=POS, maxSessions=POS,
                  maxConcurrent=POS, reportDays=integer(1, default=30), storageBytes=POS,
                  historySeconds=POS, logLevel=enum("ERROR WARN INFO DEBUG"), logDays=POS,
                  autoStartSceneIds=array(ID), observationMs=DURATION)
record("SettingsState", active=SETTINGS, saved=SETTINGS, **REVISION)
record("Runtime", runId=ID, sampleAt=UTC, resources=RESOURCES, checks=array(RESULT),
       services=array(obj(name=NAME, state=SERVICE, owner=TARGET, issue_=ISSUE)))
record("Port", ip=IP, port=PORT, transport=enum("UDP TCP"), shared=BOOL,
       owners=array(TARGET), purpose=TEXT, state=enum("RESERVED LISTENING IN_USE EXTERNAL"))
record("Log", seq=POS, level=enum("DEBUG INFO WARN ERROR"), at=UTC, message=TEXT,
       target_=TARGET, operationId_=ID, sessionId_=ID)
DIGEST = string("a" * 64, pattern="^[0-9a-f]{64}$")
FILETYPE = enum("CSV XLSX JSON HTML PDF JPEG MP4 WAV")
record("File", fileId=ID, format=FILETYPE, sizeBytes=COUNT, sha256=DIGEST, expiresAt=UTC,
       contentBase64={"type": "string", "format": "byte"})
record("Backup", backupId=ID, name=NAME, createdAt=UTC, formatVersion=ID, sha256=DIGEST,
       revision=POS, sizeBytes=COUNT, objects=array(TARGET))

# Structured JSON payloads transported inside the staging and download envelopes.
IMPORT_PEER = model("ImportedPeer", peer_shapes("import"),
                    "导入外部连接只使用部署方授权别名，禁止携带直接地址、口令或平台登录态。")
record("SceneDocument", formatVersion=enum("2"), name=NAME,
       devices=array(obj(deviceId=ID, config=CONFIG)), peers=array(obj(peerId=ID, config=IMPORT_PEER)),
       groups=array(obj(groupId=ID, name=NAME, deviceIds=array(ID))),
       recipes=array(obj(name=NAME, recipe=RECIPE)))
record("ReportDocument", formatVersion=enum("2"), report=REPORT,
       findings=array(FINDING), evidence=array(EVIDENCE))
record("InventoryRow", rowId=ID, name=NAME, templateId=ID, groupId_=ID, startNow_=FALSE,
       overrides_=OVERRIDES)
