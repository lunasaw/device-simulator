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
TEXT = string("本地测试", maxLength=512)
NAME = string("南门球机", maxLength=96)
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
             "SEND FIRST_PACKET DECODE PRESENT STOP RELEASE RESTORE")
VERDICT = enum("PASSED FAILED SKIPPED UNCONFIRMED")
CODE = enum("INVALID_INPUT INVALID_METHOD TOO_LARGE UNSUPPORTED_MEDIA ORIGIN_DENIED INSTANCE_MISMATCH "
            "TARGET_DENIED NOT_FOUND AMBIGUOUS EXPIRED STALE_REVISION STALE_PLAN PLAN_REQUIRED "
            "IDEMPOTENCY_CONFLICT BUSY RESOURCE_CONFLICT MISSING_REFERENCE ROLE_MISMATCH "
            "NOT_SHARED UNSUPPORTED PRECONDITION LIMIT_REACHED PERSIST_FAILED APPLY_FAILED "
            "UNREACHABLE AUTH_FAILED PEER_REJECTED TIMEOUT OBSERVATION_MISSING RELEASE_PENDING "
            "RESTORE_FAILED INTERRUPTED INTERNAL")
KIND = enum("INSTANCE SCENE DEVICE CHANNEL BINDING PEER GROUP TEMPLATE RULE LAB PREVIEW "
            "SESSION SUBSCRIPTION FAULT ALARM CAPTURE TASK REPORT BACKUP SETTINGS PORT FILE OPERATION")
TARGET = record("Target", kind=KIND, id=ID, sceneId_=ID, deviceId_=ID, channelId_=ID,
                peerId_=ID, protocol_=PROTOCOL, bindingId_=ID, taskId_=ID, generation_=POS)
DIFF = record("Change", path=string("/network/sipPort"), before_=TEXT, after_=TEXT,
              owner_=TARGET, row_=POS)
ISSUE = record("Issue", code=CODE, message=TEXT, phase=PHASE, retryable=BOOL, next=TEXT,
               target_=TARGET, field_=TEXT, evidenceIds_=IDS, changes_=array(DIFF),
               currentRevision_=POS, operationId_=ID)
record("Error", runId=ID, requestId=ID, at=UTC, effect=EFFECT, error=ISSUE)
record("Plan", runId=ID, planId=ID, expiresAt=UTC, executable=BOOL, action=ID,
       targets=array(TARGET), sessions=array(ID), changes=array(DIFF), issues=array(ISSUE),
       checks_=array(ref("Capability")), warnings=array(TEXT), requiresRestart=BOOL, requiresConfirmation=BOOL,
       allocations_=array(ref("Allocation")), totalAllocations_=COUNT, nextCursor_=ID)
record("Receipt", runId=ID, operationId=ID, requestId=ID, action=ID,
       state=STATE, replayed=BOOL, acceptedAt=UTC)
STAGE = record("Stage", phase=PHASE, state=enum("NOT_STARTED WAITING SUCCEEDED FAILED TIMEOUT "
                                               "UNCONFIRMED SKIPPED"),
               elapsedMs_=COUNT, windowMs_=DURATION, observer_=TARGET, evidenceIds_=IDS, issue_=ISSUE)
RESULT = record("Result", target=TARGET, state=STATE, effect=EFFECT, issue_=ISSUE,
                before_=TEXT, after_=TEXT, resourceIds_=IDS)
RELEASE = record("Cleanup", local=enum("PENDING RELEASED FAILED NOT_NEEDED"),
                 remote=enum("PENDING CONFIRMED UNCONFIRMED REJECTED NOT_NEEDED"),
                 restored=enum("PENDING RESTORED FAILED NOT_NEEDED"), remaining=array(RESULT))
record("Operation", runId=ID, operationId=ID, requestId=ID, action=ID, state=STATE, effect=EFFECT,
       acceptedAt=UTC, finishedAt_=UTC, targets=array(TARGET), stages=array(STAGE),
       results=array(RESULT), issue_=ISSUE, cleanup_=RELEASE, taskId_=ID, sessionId_=ID,
       labId_=ID, reportId_=ID, fileId_=ID)
record("Instance", instanceId=ID, runId=ID, version=TEXT, contractVersion=TEXT, startedAt=UTC,
       defaultSceneId=ID, supportedActions=array(ID), historyFrom=UTC, requestRetentionSeconds=POS)
record("Capability", action=ID, method=enum("GET POST PUT PATCH DELETE"), path=TEXT,
       parameters=array(TEXT), prerequisites=array(TEXT), example=TEXT,
       support=enum("SUPPORTED CONDITIONAL UNVERIFIED UNSUPPORTED"), available=BOOL,
       reason_=TEXT, version_=TEXT, role_=ROLE, networkMode_=MODE, evidenceIds_=IDS)
record("Candidate", target=TARGET, name=NAME, sceneName_=NAME, role_=ROLE, state=TEXT)
WINDOW = record("Window", start=UTC, end=UTC)
CONFIG_MODE = enum("NOW LATER", "NOW")
REVISION = dict(revision=POS, activeRevision=POS, applyState=enum("ACTIVE PENDING APPLYING ROLLED_BACK"))
RESOLUTION = obj(revision=POS, action=enum("APPLY DISCARD"))
LIFECYCLE = obj(action=enum("START STOP RESTART"))
DELETE = obj(confirm=enum("DELETE"))
RESET = obj(confirm=enum("RESET"))
NETWORK = record("Network", mode=MODE, bindIp_=IP, advertisedIp_=IP,
                 sipPort_=PORT, soapPort_=PORT, rtspPort_=PORT, discoveryPort_=PORT,
                 transport_=enum("UDP TCP", "UDP"), listenerId_=ID)
IDENTITY = record("Identity", manufacturer=NAME, model=NAME, serial=ID,
                  mac=string("02:00:00:00:00:07", pattern=r"^([0-9A-F]{2}:){5}[0-9A-F]{2}$"),
                  hardware=TEXT, firmware=TEXT, gbId_=GB,
                  onvifUuid_=string("00000000-0000-4000-8000-000000000007", format="uuid"))
record("Allocation", ordinal=POS, identity=IDENTITY, channelCodes=array(GB), network=NETWORK,
       target_=TARGET, issues=array(ISSUE))
POINT = record("Point", longitude=number(-180, 180), latitude=number(-90, 90),
               altitudeM_=number(-12000, 100000), dwellSeconds_=COUNT)
TRACK = record("Track", mode=enum("FIXED MANUAL RANDOM ROUTE"), points=array(POINT, 1),
               speedMps_=number(0, 1000), repeat_=enum("ONCE LOOP PING_PONG", "ONCE"),
               radiusM_=POS)
SCHEDULE = model("Schedule", choice(
    obj(trigger=enum("MANUAL")), obj(trigger=enum("AT"), at=UTC),
    obj(trigger=enum("PERIODIC"), intervalSeconds=POS),
    obj(trigger=enum("RANDOM"), minSeconds=POS, maxSeconds=POS),
    obj(trigger=enum("TIMELINE"), offsetsMs=array(COUNT, 1, uniqueItems=True)),
    obj(trigger=enum("SCENE"), event=enum("START STOP"))))
ALARM_KIND = enum("MOTION TAMPER VIDEO_LOSS INPUT STORAGE")
ALARM_RULE = record("AlarmRule", type=ALARM_KIND, schedule=SCHEDULE, clearAfterSeconds_=POS)
FAULT_KIND = enum("POWER_LOSS NETWORK_LOSS HEARTBEAT_PAUSE STREAM_LOSS AUTH_REJECT STORAGE_ERROR")
FAULT_RULE = record("FaultRule", type=FAULT_KIND, schedule=SCHEDULE, durationSeconds_=POS)
FAULT_SCOPE = model("FaultScope", choice(
    obj(scope=enum("DEVICE")), obj(scope=enum("CHANNEL"), channelId=ID),
    obj(scope=enum("PROTOCOL"), protocol=PROTOCOL), obj(scope=enum("BINDING"), bindingId=ID),
    obj(scope=enum("SESSION"), sessionId=ID)))
record("Fault", faultId=ID, deviceId=ID, target=FAULT_SCOPE, rule=FAULT_RULE,
       state=enum("SCHEDULED ACTIVE RECOVERING RECOVERED FAILED"), affected=array(TARGET),
       startedAt_=UTC, remainingMs_=COUNT, recoveredAt_=UTC, issue_=ISSUE)
record("Alarm", alarmId=ID, channelId=ID, type=ALARM_KIND, state=enum("ACTIVE CLEARED"),
       changedAt=UTC, notifications=array(RESULT))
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
CLOCK = record("Clock", timeZone=string("Asia/Shanghai"), offsetMs={"type": "integer", "format": "int64"})
POLICY = record("ChannelGrant", channelId=ID, gbId_=GB)
UPPER = record("Upper", peerId=ID, gbId_=GB, grants_=array(POLICY), credentialRef_=ID,
               version_=VERSION, expiresSeconds_=POS, heartbeatSeconds_=POS, reconnect_=TRUE)
CHANNEL_SOURCE = model("ChannelSource", choice(
    obj(type=enum("BUILTIN")), obj(type=enum("IPC"), ipcId=ID,
                                   access_=enum("DIRECT ONVIF_RTSP", "DIRECT"))))
CHANNEL = record("ChannelConfig", channelId=ID, name=NAME, enabled=BOOL, source=CHANNEL_SOURCE,
                 gbId_=GB, capabilities_=array(enum("PTZ PRESET CRUISE SCAN AUDIO EVENTS POSITION REPLAY")))
MODEL = enum("IPC NVR")
CONFIG = record("DeviceConfig", name=NAME, kind=MODEL, identity=IDENTITY, network=NETWORK,
                protocols=array(PROTOCOL, 1, uniqueItems=True), uppers=array(UPPER), profiles=array(PROFILE),
                channels=array(CHANNEL, 1), media=MEDIA, archive=ARCHIVE, clock=CLOCK,
                alarmRules=array(ALARM_RULE), faultRules=array(obj(target=FAULT_SCOPE, rule=FAULT_RULE)),
                track_=TRACK, groupIds=array(ID), autoStart=BOOL, onvifCredentialRef_=ID)
OVERRIDES = model("DeviceOverrides", dict(type="object", additionalProperties=False,
                  properties=schemas["DS2DeviceConfig"]["properties"], minProperties=1),
                  "按顶层字段替换，数组全量提交。已有对象不得通过此入口换类型或固有身份。")
CREATE_DEVICE = record("CreateDevice", templateId=ID, templateRevision_=POS, overrides_=OVERRIDES,
                       channelCount_=POS, startNow_=TRUE)
BINDING = record("Binding", bindingId=ID, peerId=ID, generation=POS, gbId=GB,
                 state=enum("IDLE REGISTERING REGISTERED REJECTED EXPIRED MANUAL_OFF RECONNECTING"),
                 heartbeat=enum("NONE FRESH STALE PAUSED"), lastAckAt_=UTC, expiresAt_=UTC,
                 sharedChannels=array(POLICY), issue_=ISSUE)
CHANNEL_STATE = record("ChannelState", channelId=ID, source=CHANNEL_SOURCE, online=BOOL,
                       capabilities=array(ID), activeStreams=COUNT, recording=BOOL,
                       ptz_=PTZ_STATE, issue_=ISSUE)
DEVICE_STATE = record("DeviceState", deviceId=ID, sceneId=ID, generation=COUNT, name=NAME, kind=MODEL,
                      power=enum("OFF STARTING ON STOPPING LOST FAILED"), network=enum("UP DOWN"),
                      uptimeMs=COUNT, gb=SERVICE, onvif=SERVICE, bindings=array(BINDING),
                      channels=array(CHANNEL_STATE), faultIds=array(ID), sessionIds=array(ID),
                      position_=POINT, deviceTime_=UTC, storage_=ARCHIVE, issue_=ISSUE)
record("Device", saved=CONFIG, active=CONFIG, status=DEVICE_STATE, **REVISION)
record("Segment", segmentId=ID, channelId=ID, window=WINDOW, simulated=dict(type="boolean", enum=[True]), bytes=COUNT)
record("Group", groupId=ID, sceneId=ID, revision=POS, name=NAME, deviceIds=array(ID))


# 测试端、配对、媒体会话和时间线
PEER_CONFIG = record("PeerConfig", name=NAME, source=SOURCE, role=ROLE, network_=NETWORK,
                     targetRef_=ID, credentialRef_=ID, gbId_=GB, version_=VERSION,
                     sharedSources_=array(obj(channelId=ID, deviceId=ID, sourceChannelId=ID)),
                     profiles_=array(PROFILE), uppers_=array(UPPER), autoStart_=FALSE,
                     responsePolicy_=enum("STANDARD REJECT_AUTH REJECT_BUSY", "STANDARD"))
PEER_STATE = record("PeerState", peerId=ID, sceneId=ID, name=NAME, source=SOURCE, role=ROLE,
                    state=enum("STOPPED STARTING READY STOPPING FAILED EXTERNAL"),
                    associations=array(TARGET), lastResult_=RESULT, lastSeenAt_=UTC, issue_=ISSUE)
record("Peer", saved=PEER_CONFIG, active=PEER_CONFIG, status=PEER_STATE, **REVISION)
record("Endpoint", targetRef=ID, alias=NAME, role=ROLE, address=TEXT, reachable_=BOOL,
       authenticated_=BOOL, credentialReady=BOOL, detectedProfiles_=array(PROFILE),
       discoveredAt_=UTC, issue_=ISSUE)
record("Registration", target=TARGET, state=BINDING, authenticated=BOOL, channelCount=COUNT)
PAIR = record("Pair", protocol=PROTOCOL, initiator=TARGET, responder=TARGET, channelId_=ID)
record("Relation", relationId=ID, pair=PAIR, source=SOURCE,
       state=enum("UNTRIED READY FAILED OFFLINE EXPIRED UNCONFIRMED"), eligible=BOOL,
       lastAt_=UTC, lastOperationId_=ID, issue_=ISSUE)
record("Lab", labId=ID, sceneId=ID, pair=PAIR, openedAt=UTC, sessionIds=array(ID),
       activeFaultIds=array(ID), captureIds=array(ID), closedAt_=UTC,
       externalView=enum("NOT_APPLICABLE UNSELECTED AVAILABLE UNAVAILABLE EXPIRED"))
CONTEXT = dict(labId_=ID)
QUERY = enum("CATALOG DEVICE_INFO STATUS SERVICES CAPABILITIES TIME PROFILES STREAM_URI "
             "SNAPSHOT_URI POSITION PTZ_STATUS PRESETS EVENTS RECORDINGS STORAGE")
ENTRY = record("QueryEntry", target=TARGET, name=NAME, online_=BOOL, sharedCode_=GB,
               profileToken_=ID, uri_=TEXT, encoding_=ENCODING, segment_=ref("Segment"),
               position_=POINT, pose_=PTZ_STATE, fields_=array(ref("Field")))
FIELD = record("Field", key=TEXT, value=TEXT)
record("QueryResult", operationId=ID, type=QUERY, complete=BOOL, entries=array(ENTRY),
       total=COUNT, nextCursor_=ID, issue_=ISSUE)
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
                 labId_=ID, target=TARGET, type=SESSION_KIND,
                 state=enum("NEGOTIATING ACTIVE PAUSED INTERRUPTED STOPPING RELEASED FAILED"),
                 stages=array(STAGE), sender_=COUNTERS, receiver_=COUNTERS, reverseSender_=COUNTERS,
                 reverseReceiver_=COUNTERS, stream_=STREAM, startedAt=UTC, endedAt_=UTC,
                 protocol_=PROTOCOL, transport_=enum("UDP TCP RTSP_TCP RTSP_UDP"),
                 ssrc_=ID, cursor_=UTC, fileId_=ID, issue_=ISSUE, cleanup_=RELEASE)
PREVIEW_INPUT = model("PreviewInput", choice(
    obj(source=enum("LOCAL"), deviceId=ID, channelId=ID, stream_=STREAM),
    obj(source=enum("RECEIVER AUDIO"), sessionId=ID)))
record("Preview", previewId=ID, viewId=ID, source=PREVIEW_INPUT, expiresAt=UTC,
       state=enum("OPENING READY UNAVAILABLE RELEASED"), mediaPath_=TEXT, issue_=ISSUE)
SUB_TYPE = enum("ALARM POSITION CATALOG EVENTS")
record("Subscription", subscriptionId=ID, labId=ID, target=TARGET, type=SUB_TYPE, expiresAt=UTC,
       state=enum("PENDING ACTIVE EXPIRED CANCELLED FAILED"), lastNotificationAt_=UTC, issue_=ISSUE)
record("Notification", subscriptionId=ID, receivedAt=UTC, target=TARGET,
       evidenceId=ID, alarm_=ref("Alarm"), point_=POINT, channel_=CHANNEL_STATE)
EVIDENCE = record("Evidence", evidenceId=ID, seq=POS, runId=ID, at=UTC, elapsedMs=COUNT,
                  actor=TARGET, recipient=TARGET, observation=enum("SENT RECEIVED CONFIRMED LOCAL"),
                  protocol=enum("SIP SDP XML SOAP DISCOVERY RTSP RTP RTCP CONTROL PLAYER"),
                  message=TEXT, fields=array(FIELD), raw_=string(maxLength=65536),
                  operationId_=ID, labId_=ID, sessionId_=ID, relatedId_=ID, change_=DIFF)
record("EventPage", items=array(EVIDENCE), earliestSeq=POS, lastSeq=COUNT,
       nextAfter=COUNT, history=enum("COMPLETE PARTIAL EXPIRED"), fromTime=UTC, toTime=UTC)
record("Capture", captureId=ID, labId=ID, state=enum("RECORDING STOPPED"),
       startedAt=UTC, endedAt_=UTC, operationIds=array(ID))
STEP = record("Step", seq=POS, action=ID, actor=TARGET, target=TARGET, operationId_=ID,
              parameters=array(FIELD), owner=enum("SIMULATOR PLATFORM MANUAL"),
              observed=array(STAGE), suggestions=array(TEXT), sessionId_=ID, evidenceIds=array(ID))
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
    obj(type=enum("DEVICE"), kind=MODEL, channelCount=POS, defaults=OVERRIDES),
    obj(type=enum("TRACK"), track=TRACK), obj(type=enum("FAULT"), fault=FAULT_RULE)))
record("Template", templateId=ID, name=NAME, revision=POS, builtIn=BOOL, value=TEMPLATE_VALUE)
RULE = record("NumberRule", startGbId=GB, increment=POS, prefix=NAME, seed=ID)
PART = record("Population", templateId=ID, count=POS, overrides_=OVERRIDES,
              initialPower_=enum("OFF ON", "OFF"), groupId_=ID)
GENERATION = record("Generation", rule=RULE, populations=array(PART, 1))
SELECTION = model("Selection", choice(obj(deviceIds=IDS), obj(groupIds=IDS)))
BATCH = model("Batch", choice(
    obj(action=enum("GENERATE"), generation=GENERATION),
    obj(action=enum("IMPORT"), fileId=ID, startNow_=FALSE),
    obj(action=enum("EDIT"), selection=SELECTION, patch=OVERRIDES, apply=CONFIG_MODE),
    obj(action=enum("START STOP RESTART"), selection=SELECTION, ratePerSecond=POS, concurrency=POS),
    obj(action=enum("GROUP"), selection=SELECTION, groupId=ID),
    obj(action=enum("DELETE"), selection=SELECTION, confirm=enum("DELETE"))))
TEMP = obj(source=enum("TEMPORARY", "TEMPORARY"), generation=GENERATION,
           identityPolicy_=enum("FIXED FRESH", "FIXED"))
EXISTING = obj(source=enum("EXISTING"), selection=SELECTION)
STRATEGY = enum("FIXED FRESH EXISTING")
LOAD = model("Load", choice(
    obj(mode=enum("ACTIVE"), action=enum("REGISTER HEARTBEAT POSITION ALARM RECONNECT QUERY LIVE STOP ACCESS"),
        concurrency=POS, ratePerSecond=POS, durationSeconds=POS, intervalSeconds_=POS),
    obj(mode=enum("PASSIVE"), durationSeconds=POS)))
PRESSURE = record("Pressure", devices=choice(TEMP, EXISTING), role=ROLE, peerId=ID,
                  protocol=PROTOCOL, load=LOAD, version_=VERSION, profiles_=array(PROFILE),
                  channelIds_=IDS, observationMs_=DURATION)
STANDARD = model("Standard", choice(obj(protocol=enum("GB28181"), version=VERSION),
                                    obj(protocol=enum("ONVIF"), profiles=array(PROFILE, 1, uniqueItems=True))))
CHECKS = record("Compatibility", targets=array(TARGET, 1), standard=STANDARD, actions=IDS,
                peerId=ID, observationMs_=DURATION)
RECIPE = model("Recipe", choice(obj(type=enum("GENERATION"), generation=GENERATION),
                                obj(type=enum("PRESSURE"), pressure=PRESSURE)))
record("SavedRecipe", recipeId=ID, sceneId=ID, name=NAME, revision=POS, recipe=RECIPE)
COUNTS = record("Counts", planned=COUNT, executed=COUNT, passed=COUNT, failed=COUNT,
                skipped=COUNT, unconfirmed=COUNT, notStarted=COUNT, inProgress=COUNT)
RESOURCES = record("Resources", cpuPercent=number(0, 100), memoryBytes=COUNT, bandwidthKbps=COUNT,
                   activeStreams=COUNT, portsUsed=COUNT, warnings=array(ISSUE))
METRICS = record("Metrics", sampleAt=UTC, resources=RESOURCES, counts=COUNTS,
                 attempts=COUNT, registered=COUNT, online=COUNT, heartbeatAcks=COUNT, reconnects=COUNT,
                 requests=COUNT, accepted=COUNT, firstPackets=COUNT, firstFrames=COUNT,
                 concurrency=COUNT, successRate_=number(0, 1), p50Ms_=COUNT, p95Ms_=COUNT, p99Ms_=COUNT)
TASK_TYPE = enum("BATCH PRESSURE COMPATIBILITY EXPORT")
record("Task", taskId=ID, sceneId=ID, operationId=ID, type=TASK_TYPE,
       state=enum("QUEUED RUNNING STOPPING CLEANING SUCCEEDED FAILED PARTIAL CANCELLED UNCONFIRMED"),
       counts=COUNTS, startedAt_=UTC, endedAt_=UTC, pressure_=PRESSURE, batch_=BATCH,
       compatibility_=CHECKS, identityPolicy_=STRATEGY, cleanup_=RELEASE,
       reportId_=ID, latest_=METRICS, issue_=ISSUE)
record("TaskItem", itemId=ID, ordinal=POS, target_=TARGET, device_=DEVICE_STATE, result_=RESULT,
       cleanup_=RELEASE, state=enum("PENDING RUNNING PASSED FAILED SKIPPED UNCONFIRMED"))
REPORT_TYPE = enum("MANUAL PRESSURE COMPATIBILITY")
CONDITIONS = record("Conditions", standard=STANDARD, targets=array(TARGET, 1), role=ROLE,
                    durationMs=COUNT, configuration=array(FIELD), identityPolicy_=STRATEGY,
                    pressure_=PRESSURE, versions=array(FIELD))
FINDING = record("Finding", itemId=ID, action=ID, target=TARGET, verdict=VERDICT, stages=array(STAGE),
                 issue_=ISSUE, evidenceIds=array(ID))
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
       contentBase64=string(format="byte"))
record("Backup", backupId=ID, name=NAME, createdAt=UTC, formatVersion=ID, sha256=DIGEST,
       revision=POS, sizeBytes=COUNT, objects=array(TARGET))

# Structured JSON payloads transported inside the staging and download envelopes.
record("SceneDocument", formatVersion=enum("2"), name=NAME,
       devices=array(obj(deviceId=ID, config=CONFIG)), peers=array(obj(peerId=ID, config=PEER_CONFIG)),
       groups=array(obj(groupId=ID, name=NAME, deviceIds=array(ID))),
       recipes=array(obj(name=NAME, recipe=RECIPE)))
record("ReportDocument", formatVersion=enum("2"), report=REPORT,
       findings=array(FINDING), evidence=array(EVIDENCE))
record("InventoryRow", rowId=ID, name=NAME, templateId=ID, groupId_=ID, startNow_=FALSE,
       overrides_=OVERRIDES)
