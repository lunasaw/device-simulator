"""Synthetic requests and responses. Independent scenarios, not a server."""
from base64 import b64encode, b64decode
from hashlib import sha256

from operations import operations

VERSION = "2.0.0-rc.3"
T = "2026-12-23T10:00:00Z"
T1 = "2026-12-23T10:00:05Z"
END = "2026-12-23T10:05:00Z"
BEGIN = "2026-12-23T09:00:00Z"
WINDOW = dict(start=BEGIN, end=T)
SCENE = dict(sceneId="S1", name="国标联调", revision=7, autoStart=False, demo=False,
             state="RUNNING", deviceCount=1, peerCount=1)
DEVICE = dict(kind="DEVICE", id="D7", sceneId="S1")
CHANNEL = dict(kind="CHANNEL", id="C1", deviceId="D7", sceneId="S1")
PEER = dict(kind="PEER", id="P1", sceneId="S1")
PAIR = dict(protocol="GB28181", initiator=DEVICE, responder=PEER, channelId="C1")
ID_VALUES = dict(sceneId="S1", deviceId="D7", peerId="P1", channelId="C1", labId="L1", templateId="ptz",
                 protocol="GB28181", bindingId="B1", sessionId="M1", subscriptionId="U1", groupId="G1",
                 taskId="J1", operationId="op-play", requestId="req-play", reportId="R1", captureId="K1",
                 fileId="F1", planId="Plan1", viewId="V1", alarmId="A1", faultId="F9", recipeId="Q1",
                 backupId="BK1", previewId="V7", evidenceId="E1", baselineId="R0", start=BEGIN, end=T)
NET = dict(mode="SHARED_IP", bindIp="127.0.0.1", sipPort=5062, soapPort=9090)
ENC = dict(codec="H264", width=1280, height=720, fps=25, bitrateKbps=1500)
MEDIA = dict(mode="ON_DEMAND", main=ENC, sub=dict(ENC, width=640, height=360, bitrateKbps=512), audio="BUILTIN")
SETTINGS = dict(network=dict(mode="SHARED_IP", bindIp="127.0.0.1"), portFirst=5000, portLast=19000,
                gbVersion="2016", profiles=["S"], media=MEDIA, maxDevices=50, maxSessions=20,
                maxConcurrent=10, reportDays=30, storageBytes=100000000, historySeconds=3600,
                logLevel="INFO", logDays=7, autoStartSceneIds=[], observationMs=3000)
IDENTITY = dict(manufacturer="Demo", model="PTZ", serial="DS-007", mac="02:00:00:00:00:07",
                hardware="1", firmware="1", gbId="34020000001320000007",
                onvifUuid="00000000-0000-4000-8000-000000000007")
CODE = "34020000001310000007"
POSE = dict(panDeg=0, tiltDeg=5, zoom=1)
SOURCE = dict(type="BUILTIN")
CHANNEL_CONFIG = dict(channelId="C1", name="入口", enabled=True, gbId=CODE, source=SOURCE,
                      capabilities=["PTZ", "PRESET", "EVENTS", "REPLAY"])
CONFIG = dict(name="南门球机", kind="IPC", identity=IDENTITY, network=NET, protocols=["GB28181", "ONVIF"],
              uppers=[dict(peerId="P1", version="2016")], profiles=["S"], channels=[CHANNEL_CONFIG],
              media=MEDIA, archive=dict(enabled=True, windows=[WINDOW], gaps=[], capacityBytes=5000000, health="HEALTHY"),
              clock=dict(timeZone="Asia/Shanghai", offsetMs=0), alarmRules=[], faultRules=[], groupIds=["G1"], autoStart=False)
POINT = dict(longitude=121.2, latitude=30.9, dwellSeconds=5)
TARGET = dict(scope="BINDING", bindingId="B1")
RULE = dict(type="HEARTBEAT_PAUSE", schedule=dict(trigger="MANUAL"), durationSeconds=60)
POLICY = dict(name="本地上级", source="LOCAL", role="GB_UPPER",
              network=dict(mode="SHARED_IP", bindIp="127.0.0.1", sipPort=5060),
              gbId="34020000002000000001", version="2016")
TEMPLATE = dict(type="DEVICE", kind="IPC", channelCount=1,
                defaults=dict(media=MEDIA, channels=[{k: v for k, v in CHANNEL_CONFIG.items() if k != "gbId"}]))
GEN = dict(rule=dict(startGbId="34020000001320000100", increment=1, prefix="TEST", seed="demo1"),
           populations=[dict(templateId="ptz", count=2)])
LOAD = dict(devices=dict(source="TEMPORARY", generation=GEN, identityPolicy="FIXED"),
            role="GB_DEVICE", peerId="P1", protocol="GB28181", version="2016",
            load=dict(mode="ACTIVE", action="REGISTER", concurrency=2, ratePerSecond=1, durationSeconds=30))
RECIPE = dict(name="本地双机", recipe=dict(type="PRESSURE", pressure=LOAD))
STANDARD = dict(protocol="GB28181", version="2016")
PREVIEW = dict(source="LOCAL", deviceId="D7", channelId="C1", stream="MAIN")
REV = dict(revision=7, activeRevision=7, applyState="ACTIVE")
TRACK_BYTES = b"longitude,latitude,altitudeM,dwellSeconds\n121.2,30.9,0,5\n121.3,30.95,0,0\n"
JPEG = b64decode("/9j/4AAQSkZJRgABAQAAAQABAAD/2wBDAAgGBgcGBQgHBwcJCQgKDBQNDAsLDBkSEw8UHRofHh0aHBwgJC4nICIsIxwcKDcpLDAxNDQ0Hyc5PTgyPC4zNDL/2wBDAQkJCQwLDBgNDRgyIRwhMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjL/wAARCAABAAEDASIAAhEBAxEB/8QAFQABAQAAAAAAAAAAAAAAAAAAAAj/xAAUEAEAAAAAAAAAAAAAAAAAAAAA/8QAFAEBAAAAAAAAAAAAAAAAAAAAAP/EABQRAQAAAAAAAAAAAAAAAAAAAAD/2gAMAwEAAhEDEQA/AJ/AB//Z")
DELETE = dict(confirm="DELETE")
RESET = dict(confirm="RESET")
START = dict(action="START")
APPLY = dict(action="APPLY", revision=7)
GROUP = dict(name="入口组", deviceIds=["D7"])
PRESET = dict(action="SAVE_PRESET", name="门口", presetId="preset1")
INPUTS = dict(
    demo=dict(protocol="GB28181"), resetDemo=RESET,
    createScene=dict(name="国标联调", template="GB28181"), editScene=dict(name="联调一", autoStart=False),
    importScene=dict(fileId="sceneFile", name="导入联调", identity="REALLOCATE"),
    copyScene=dict(name="联调副本", identity="REALLOCATE"),
    runScene=dict(action="STOP"), deleteScene=DELETE, createGroup=GROUP, editGroup=GROUP, deleteGroup=DELETE,
    createDevice=dict(templateId="ptz", startNow=True), copyDevice=dict(name="北门球机"),
    configureDevice=dict(patch=dict(network=dict(NET, sipPort=5064)), apply="LATER"),
    applyDevice=APPLY, power=START, protocolPower=START, registration=dict(action="REGISTER", labId="L1"),
    clock=dict(at=T), factoryReset=RESET, deleteDevice=DELETE, channelPower=dict(online=True),
    ptz=dict(command=PRESET), position=dict(point=POINT), track=START,
    importTrack=dict(fileId="trackFile", apply="NOW"), alarm=dict(action="TRIGGER", type="MOTION", labId="L1"),
    injectFault=dict(target=TARGET, rule=RULE), recoverFault=dict(action="RECOVER"),
    openPreview=dict(viewId="V1", source=PREVIEW), previewLease=dict(viewId="V1", action="RELEASE"),
    createTemplate=dict(name="入口设备", value=TEMPLATE), copyTemplate=dict(name="新模板"),
    editTemplate=dict(name="北门设备", value=dict(TEMPLATE, defaults=dict(TEMPLATE["defaults"], name="北门"))),
    applyTemplate=dict(templateId="ptz", templateRevision=1, apply="NOW"),
    deleteTemplate=DELETE, createPeer=POLICY, configurePeer=dict(config=POLICY, apply="NOW"), applyPeer=APPLY,
    peerPower=START, lowerRegistration=dict(action="REGISTER"), deletePeer=DELETE,
    discover=dict(targetRef="loopback", timeoutMs=2000), openLab=dict(pair=PAIR, viewId="V1"),
    quickPair=dict(target=CHANNEL, protocol="GB28181", role="GB_UPPER", viewId="V1"), closeLab=dict(viewId="V1"),
    labExternalView=dict(viewId="V2", state="EXPIRED"),
    query=dict(type="CATALOG"), remotePtz=PRESET, remoteDevice=dict(action="RESTART"),
    play=dict(media=dict(type="LIVE", stream="MAIN"), observationMs=3000, transport="UDP"),
    localPlayback=dict(window=WINDOW, action="REPLAY"), playbackControl=dict(action="SPEED", rate=2),
    stopSession=dict(action="STOP"), subscribe=dict(type="ALARM", leaseSeconds=120),
    subscriptionControl=dict(action="CANCEL"), startCapture=dict(viewId="V1"), stopCapture=dict(action="STOP"),
    noteManualStep=dict(viewId="V2", intent="VERIFY_RESULT", note="需在平台侧核实播放结果"),
    extract=dict(scope="SELECTION", operationIds=["op-play"]), exportHistory=dict(scope="LAB"),
    batch=dict(action="GENERATE", generation=GEN), saveRecipe=RECIPE, editRecipe=RECIPE,
    deleteRecipe=DELETE, exportInventory=dict(selection=dict(deviceIds=["D7"]), format="CSV"),
    startPressure=dict(pressure=LOAD), checkCompatibility=dict(targets=[CHANNEL], standard=STANDARD,
        actions=["query", "play"], peerId="P1"), stopTask=dict(mode="EMERGENCY"),
    retryItems=dict(mode="CLEANUP", itemIds=["i2"]), saveReport=dict(name="门口点播", labId="L1", selection=dict(scope="LAB")),
    markReport=dict(favorite=True, baseline=True), importReport=dict(fileId="reportFile"),
    exportReport=dict(format="JSON"), retest=dict(itemIds=["i2"]), deleteReport=DELETE,
    configureSettings=dict(config=dict(SETTINGS, reportDays=45), apply="NOW"), applySettings=APPLY,
    backup=dict(name="升级前"), restore=dict(sha256="a"*64, confirm="RESTORE"), deleteBackup=DELETE,
    stageFile=dict(purpose="TRACK", format="CSV", sha256=sha256(TRACK_BYTES).hexdigest(),
                   contentBase64=b64encode(TRACK_BYTES).decode()))


def issue(code, message, phase="VALIDATE", retry=False, next_step="核对对象与输入", **details):
    return dict(code=code, message=message, phase=phase, retryable=retry, next=next_step, **details)


def page(*items):
    return dict(items=list(items), total=len(items), asOf=T1)


def receipt(action, replayed=False):
    accepted = {"startCapture": BEGIN, "stopSession": "2026-12-23T10:00:04Z",
                "stopCapture": T1, "retryItems": T1}
    return dict(runId="run1", operationId="op-" + action, requestId="req-" + action, action=action,
                state="ACCEPTED", replayed=replayed, acceptedAt=accepted.get(action, T))


def operation(action, state="SUCCEEDED", effect="APPLIED", targets=None, **values):
    body = receipt(action)
    del body["replayed"]
    body.update(state=state, effect=effect, targets=targets or [CHANNEL],
                finishedAt=T1, stages=[], results=[])
    body.update(values)
    return body


def stage(phase, state="SUCCEEDED", **details):
    return dict(phase=phase, state=state, **details)


SUCCESS = [stage("SIGNAL", elapsedMs=18), stage("SEND", elapsedMs=46),
           stage("FIRST_PACKET", elapsedMs=61, observer=PEER, windowMs=3000),
           stage("DECODE", elapsedMs=112, observer=PEER), stage("PRESENT", state="UNCONFIRMED")]
TIMEOUT = issue("TIMEOUT", "已发流，3 秒观察期内上级收包为零", "FIRST_PACKET", True,
                "检查接收端端口及指定会话的断流故障", evidenceIds=["E1"])
NO_PACKET = SUCCESS[:2] + [stage("FIRST_PACKET", "TIMEOUT", elapsedMs=3000, windowMs=3000, observer=PEER,
                                  issue=TIMEOUT), stage("DECODE", "NOT_STARTED"), stage("PRESENT", "NOT_STARTED")]
UNKNOWN = SUCCESS[:2] + [stage(p, "UNCONFIRMED") for p in ("FIRST_PACKET", "DECODE", "PRESENT")]
PLAY_OP = operation("play", sessionId="M1", labId="L1", stages=SUCCESS)
CLEAN = dict(local="RELEASED", remote="CONFIRMED", restored="NOT_NEEDED", remaining=[])
COUNTERS = dict(packets=10, bytes=12000, kbps=96)
SESSION = dict(runId="run1", sessionId="M1", operationId="op-play", sceneId="S1", generation=1, labId="L1",
               target=CHANNEL, type="LIVE", state="ACTIVE", stages=SUCCESS, sender=COUNTERS,
               receiver=dict(COUNTERS, decodedFrames=1), stream="MAIN", startedAt=T, protocol="GB28181",
               transport="UDP", ssrc="0100000001", source="PROTOCOL", receiverObservation="OBSERVED")
BIND = dict(bindingId="B1", peerId="P1", generation=1, gbId=IDENTITY["gbId"], state="REGISTERED",
            heartbeat="FRESH", lastAckAt=T, expiresAt=END, sharedChannels=[dict(channelId="C1", gbId=CODE)])
CHAN = dict(channelId="C1", source=SOURCE, online=True, capabilities=CHANNEL_CONFIG["capabilities"],
            activeStreams=1, recording=True, ptz=dict(pose=POSE, moving=False, direction="STOP", speed=0, presets=[]))
STATUS = dict(deviceId="D7", sceneId="S1", generation=1, name="南门球机", kind="IPC", power="ON", network="UP",
              uptimeMs=20000, gb="READY", onvif="READY", bindings=[BIND], channels=[CHAN], faultIds=[], sessionIds=["M1"])
PEER_STATE = dict(peerId="P1", sceneId="S1", name="本地上级", role="GB_UPPER", source="LOCAL",
                  state="READY", associations=[DEVICE], lastSeenAt=T)
LAB = dict(labId="L1", sceneId="S1", viewId="V1", pair=PAIR, openedAt=BEGIN, sessionIds=["M1"], activeFaultIds=[],
           captureIds=[], externalView="NOT_APPLICABLE")
EVIDENCE = dict(evidenceId="E1", seq=81, runId="run1", sceneId="S1", at="2026-12-23T10:00:00.046Z", elapsedMs=46,
                actor=DEVICE, recipient=PEER, observation="SENT", protocol="RTP", message="PS/RTP",
                fields=[dict(key="ssrc", value="0100000001")], operationId="op-play", labId="L1", sessionId="M1")
COUNTS = dict(planned=2, executed=2, passed=2, failed=0, skipped=0, unconfirmed=0, notStarted=0, inProgress=0)
RESOURCES = dict(cpuPercent=7, memoryBytes=52428800, bandwidthKbps=96, activeStreams=1, portsUsed=3, warnings=[])
METRIC = dict(sampleAt=T1, resources=RESOURCES, counts=COUNTS, attempts=2, registered=2, online=2,
              heartbeatAcks=2, reconnects=0, requests=2, accepted=2, receiverObservation="NOT_APPLICABLE",
              concurrency=1, successRate=1, p50Ms=8, p95Ms=12, p99Ms=12)
TASK = dict(taskId="J1", sceneId="S1", operationId="op-startPressure", type="PRESSURE", state="RUNNING",
            counts=COUNTS, pressure=LOAD, identityPolicy="FIXED", startedAt=T, latest=METRIC)
REPORT = dict(reportId="R1", sceneId="S1", name="兼容性", type="COMPATIBILITY", revision=7,
              favorite=False, baseline=False, createdAt=T1, counts=COUNTS,
              conditions=dict(standard=STANDARD, targets=[CHANNEL], role="GB_UPPER", durationMs=5000,
                              configuration=[dict(key="transport", value="UDP")], versions=[dict(key="Sip-Proxy", value="1.8.12")]))
ALARM = dict(alarmId="A1", channelId="C1", type="MOTION", state="ACTIVE", changedAt=T, deliveries=[])
FAULT = dict(faultId="F9", deviceId="D7", target=TARGET, rule=RULE, state="ACTIVE", affected=[DEVICE],
             startedAt=T, remainingMs=55000)
TEMPLATE_ROW = dict(templateId="ptz", name="云台球机", revision=1, builtIn=True, value=TEMPLATE)
ALLOCATION = dict(ordinal=1, identity=IDENTITY, channelCodes=[CODE], network=NET, target=DEVICE, issues=[])
STEP = dict(seq=1, action="play", actor=PEER, target=CHANNEL, operationId="op-play",
            parameters=[dict(key="/sceneId", value="S1", type="STRING", location="PATH"),
                        dict(key="/labId", value="L1", type="STRING", location="PATH"),
                        dict(key="/media/type", value="LIVE", type="STRING", location="BODY"),
                        dict(key="/media/stream", value="MAIN", type="STRING", location="BODY"),
                        dict(key="/transport", value="UDP", type="STRING", location="BODY"),
                        dict(key="/observationMs", value="3000", type="INTEGER", location="BODY")],
            owner="SIMULATOR", observed=SUCCESS, suggestions=["接收端首包应在约定窗口内到达"],
            sessionId="M1", evidenceIds=["E1"])


def file(data, fmt):
    return dict(fileId="F1", format=fmt, sizeBytes=len(data), sha256=sha256(data).hexdigest(), expiresAt=END,
                contentBase64=b64encode(data).decode())


READS = dict(
    instance=dict(instanceId="demo", runId="run1", version="candidate", contractVersion=VERSION, startedAt=BEGIN,
                  defaultSceneId="S1", supportedActions=list(operations), historyFrom=BEGIN, requestRetentionSeconds=86400),
    capabilities=page(dict(action="play", method="POST", path=operations["play"]["route"],
                           parameters=["sceneId", "labId", "Idempotency-Key", "media", "observationMs", "transport"],
                           prerequisites=["当前代本地上级就绪，通道在线且获授权"],
                           example="""sim v2 play --instance "$INSTANCE" --json --sceneId S1 --labId L1 --requestId req-play --body '{"media":{"type":"LIVE","stream":"MAIN"}}'""",
                           support="CONDITIONAL", available=True, role="GB_UPPER", version="2016", networkMode="SHARED_IP")),
    resolve=page(dict(target=DEVICE, name="南门球机", sceneName="国标联调", state="ON")),
    workspace=dict(scene=SCENE, configured=1, running=1, offline=0, alerts=[], recentOperationIds=["op-play"], activeStreams=1),
    operation=PLAY_OP, byRequest=PLAY_OP, operations=page(PLAY_OP), allocations=page(ALLOCATION),
    scenes=page(SCENE), scene=SCENE, groups=page(dict(groupId="G1", sceneId="S1", revision=7, **GROUP)),
    devices=page(STATUS), device=dict(saved=CONFIG, active=CONFIG, status=STATUS, **REV),
    channel=CHAN, alarms=page(ALARM), faults=page(FAULT),
    segments=page(dict(segmentId="seg1", channelId="C1", window=WINDOW, simulated=True, bytes=4500000)),
    snapshot=file(JPEG, "JPEG"), preview=dict(previewId="V7", viewId="V1", source=PREVIEW, expiresAt=END,
      state="READY", mediaPath="/sim/v2/scenes/S1/previews/V7/content"),
    templates=page(TEMPLATE_ROW), template=TEMPLATE_ROW, peers=page(PEER_STATE),
    peer=dict(saved=POLICY, active=POLICY, status=PEER_STATE, **REV),
    registrations=page(dict(target=DEVICE, state=BIND, authenticated=True, channelCount=1)),
    endpoints=page(dict(targetRef="loopback", alias="本机", role="ONVIF_DEVICE", address="127.0.0.1:9090",
                        credentialReady=True, discoveredAt=T)),
    credentials=page(dict(credentialRef="gb-upper-a", alias="本地测试上级凭据", protocol="GB28181",
                          scope="LOCAL", ready=True, updatedAt=T)),
    relations=page(dict(relationId="rel1", pair=PAIR, source="LOCAL", state="READY", eligible=True, lastAt=T)),
    labs=page(LAB), labView=LAB,
    queryResult=dict(operationId="op-query", type="CATALOG", complete=True, total=1,
                     entries=[dict(target=CHANNEL, name="入口", online=True, sharedCode=CODE)]),
    sessions=page(SESSION), session=SESSION,
    subscriptions=page(dict(subscriptionId="U1", labId="L1", target=CHANNEL, type="ALARM", expiresAt=END, state="ACTIVE")),
    notifications=page(dict(subscriptionId="U1", seq=1, receivedAt=T1, target=CHANNEL, evidenceId="E2", alarm=ALARM)),
    timeline=dict(items=[EVIDENCE], earliestSeq=1, lastSeq=81, nextAfter=81, history="COMPLETE", fromTime=BEGIN, toTime=T1),
    evidence=EVIDENCE, capture=dict(captureId="K1", labId="L1", viewId="V1", state="STOPPED", startedAt=BEGIN, endedAt=T1,
                                  operationIds=["op-play"], operationCount=1),
    extract=dict(labId="L1", range=dict(start=BEGIN, end=T1), availability="COMPLETE", steps=[STEP],
                 missingIds=[], evidence=[EVIDENCE]),
    recipes=page(dict(recipeId="Q1", sceneId="S1", revision=7, **RECIPE)), tasks=page(TASK), task=TASK,
    taskItems=page(dict(itemId="i1", ordinal=1, target=dict(DEVICE, id="temp1", taskId="J1"), state="PASSED")),
    metrics=page(METRIC), reports=page(REPORT), report=REPORT,
    findings=page(dict(itemId="i1", action="play", target=CHANNEL, verdict="PASSED", stages=SUCCESS, evidenceIds=["E1"]),
                  dict(itemId="i2", action="query", target=CHANNEL, verdict="PASSED", stages=[stage("BUSINESS")],
                       evidenceIds=["E3"])),
    reportEvidence=page(dict(evidenceId="E3", seq=77, runId="run1", sceneId="S1", labId="L1",
        actor=DEVICE, recipient=PEER, at=T, elapsedMs=0, protocol="XML", message="Catalog",
        fields=[dict(key="SN", value="701")], operationId="op-query", observation="RECEIVED", phase="BUSINESS"),
        EVIDENCE),
    compareReports=dict(baselineId="R0", currentId="R1", differences=[], newFailures=[], recovered=[],
                        incomparable=[], trend=[dict(reportId="R1", counts=COUNTS, at=T1)]),
    runtime=dict(runId="run1", sampleAt=T1, resources=RESOURCES, checks=[], services=[dict(name="GB", state="READY", owner=DEVICE)]),
    ports=page(dict(ip="127.0.0.1", port=5062, transport="UDP", shared=False, owners=[DEVICE], purpose="SIP", state="LISTENING")),
    streams=page(SESSION), logs=page(dict(seq=1, level="INFO", at=T, message="设备启动", target=DEVICE)),
    settings=dict(active=SETTINGS, saved=SETTINGS, **REV),
    backups=page(dict(backupId="BK1", name="升级前", createdAt=T, formatVersion="2", sha256="a"*64,
                      revision=7, sizeBytes=12000, objects=[DEVICE, PEER])),
    file=file("rowId,name,templateId,groupId,startNow,overrides\nD7,南门球机,ptz,G1,false,\n".encode(), "CSV"))

READS["captures"] = page(READS["capture"])


# The named variants use exact, endpoint-specific X-Voglander-Scenario header values.
ERRORS = {
    400: ("INVALID_INPUT", "字段、标识或格式无效"),
    403: ("TARGET_DENIED", "未获准访问目标或实例"),
    404: ("NOT_FOUND", "对象不存在或不属于当前范围"),
    405: ("INVALID_METHOD", "请求方法不支持"),
    409: ("BUSY", "对象正在执行互斥操作"),
    410: ("EXPIRED", "历史或租约已过期"),
    412: ("STALE_REVISION", "配置已被其他入口修改"),
    413: ("TOO_LARGE", "请求超过本入口上限"),
    415: ("UNSUPPORTED_MEDIA", "要求 application/json"),
    422: ("UNSUPPORTED", "版本、角色或目标不支持此操作"),
    428: ("PLAN_REQUIRED", "缺少版本、有效预览或确认"),
    429: ("LIMIT_REACHED", "实例资源不足"),
    500: ("INTERNAL", "返回结果前出现异常，先按原请求标识回读"),
    503: ("UNREACHABLE", "本地依赖暂不可用"),
}


def failure(status, action, code=None, message=None, *, effect="NONE", phase="VALIDATE",
            next_step=None, **details):
    default_code, default_message = ERRORS[status]
    retry = status in (429, 500, 503)
    fix = "回读原请求状态后再重试" if retry else "重新读取对象、修正输入或检查支持范围"
    return dict(runId="run1", requestId="req-" + action, at=T, effect=effect,
                error=issue(code or default_code, message or default_message, phase, retry, next_step or fix, **details))


def needs_plan(name):
    return "p" in operations[name]["flags"] or name == "createDevice"


def path_example(name, key):
    if key == "templateId" and name in ("editTemplate", "deleteTemplate"):
        return "entryCustom"
    if key == "operationId" and name == "queryResult":
        return "op-query"
    if key == "labId" and name in ("noteManualStep", "labExternalView"):
        return "L2"
    if key == "peerId" and name in ("discover", "lowerRegistration"):
        return "P3" if name == "discover" else "P4"
    if key == "sessionId" and name == "playbackControl":
        return "M3"
    if key == "taskId" and name == "retryItems":
        return "J2"
    if key == "reportId" and name == "retest":
        return "R2"
    if key == "sceneId" and name == "resetDemo":
        return "S0"
    return ID_VALUES[key]


def plan(name):
    target = dict(kind="SCENE", id=path_example(name, "sceneId"))
    route = operations[name]["route"]
    for variable, kind in (("deviceId", "DEVICE"), ("peerId", "PEER"), ("templateId", "TEMPLATE"),
                           ("recipeId", "RULE"), ("reportId", "REPORT"), ("groupId", "GROUP"),
                           ("taskId", "TASK"), ("backupId", "BACKUP"), ("labId", "LAB")):
        if "{" + variable + "}" in route:
            target = dict(kind=kind, id=path_example(name, variable))
            if kind not in ("TEMPLATE", "BACKUP"):
                target["sceneId"] = "S1"
    if name in ("configureSettings", "applySettings"):
        target = dict(kind="SETTINGS", id="instance")
    body = dict(runId="run1", planId="plan-" + name, expiresAt=END, executable=True, action=name,
                targets=[target], sessions=[], changes=[], issues=[], warnings=[],
                requiresRestart=False, requiresConfirmation="c" in operations[name]["flags"])
    if name in ("deleteScene", "factoryReset", "restore", "runScene", "resetDemo", "deleteDevice"):
        body.update(sessions=["M1"], affected=[DEVICE, CHANNEL, dict(kind="SESSION", id="M1", sceneId="S1")],
                    warnings=["当前媒体会话将中断"])
    if name in ("deleteScene", "restore", "runScene", "resetDemo"):
        body["affected"].append(PEER)
    if name == "resetDemo":
        body.update(sessions=["M0"], affected=[dict(DEVICE, sceneId="S0", id="D0"),
                    dict(PEER, sceneId="S0", id="P0"), dict(kind="SESSION", sceneId="S0", id="M0")])
    if name == "copyScene":
        body.update(affected=[DEVICE, CHANNEL, PEER],
                    changes=[dict(path="/devices/D7/identity/serial", before="DS-007", after="DS-008"),
                             dict(path="/devices/D7/network/sipPort", before="5062", after="5064")])
    if "v" in operations[name]["flags"]:
        body["revisions"] = [dict(target=target, revision=7)]
    if name == "restore":
        body["revisions"] = [dict(target=dict(kind="SETTINGS", id="instance"), revision=7),
                             dict(target=dict(kind="SCENE", id="S1"), revision=7)]
    if name == "configureDevice":
        body.update(changes=[dict(path="/network/sipPort", before="5062", after="5064")],
                    sessions=["M1"], requiresRestart=True, applies="DEFERRED",
                    affected=[CHANNEL, dict(kind="BINDING", id="B1", deviceId="D7", sceneId="S1")])
    if name == "checkCompatibility":
        body.update(checks=[dict(READS["capabilities"]["items"][0], target=CHANNEL),
                           dict(action="query", target=CHANNEL, method="POST", path=operations["query"]["route"],
                                parameters=["sceneId", "labId", "Idempotency-Key", "type"],
                                prerequisites=["授权目录可查"], support="CONDITIONAL", available=True,
                                example="""sim v2 query --instance "$INSTANCE" --json --sceneId S1 --labId L1 --requestId req-query --body '{"type":"CATALOG"}'""")])
    if name in ("batch", "startPressure"):
        body.update(allocations=[dict(ordinal=i, identity=dict(IDENTITY, serial=f"TEST{i}",
                      mac=f"02:00:00:00:01:0{i}", gbId=str(int(GEN["rule"]["startGbId"]) + i - 1),
                      onvifUuid=f"00000000-0000-4000-8000-00000000010{i}"),
                      channelCodes=[f"3402000000131000010{i}"], network=dict(NET, sipPort=5100+i, soapPort=9200+i),
                      issues=[]) for i in (1, 2)], totalAllocations=2)
    return body


CONFLICT = dict(path="/network/sipPort", before="5062", after="5064",
                owner=dict(kind="DEVICE", sceneId="S2", id="D9"))
BUSY = issue("RESOURCE_CONFLICT", "UDP 5064 已由另一场景占用", changes=[CONFLICT],
             field="/patch/network/sipPort", next_step="按 IP、传输和端口查看归属")
NO_RECEIVER = {k: v for k, v in dict(SESSION, stages=UNKNOWN, receiverObservation="UNAVAILABLE").items()
               if k != "receiver"}
UNRELEASED = issue("RELEASE_PENDING", "对端未确认注销", "RELEASE", False, "核对对端租约")
PARTIAL = dict(local="RELEASED", remote="UNCONFIRMED", restored="NOT_NEEDED",
               remaining=[dict(itemId="i2", target=dict(DEVICE, id="temp2", taskId="J1"), state="UNCONFIRMED",
                               effect="UNKNOWN", issue=UNRELEASED)])
RESIDUAL = dict(local="RELEASED", remote="CONFIRMED", restored="FAILED",
                remaining=[dict(itemId="i2", target=dict(DEVICE, id="D8"), state="FAILED", effect="PARTIAL", before="OFF", after="ON",
                                issue=issue("RESTORE_FAILED", "原关机状态未恢复", "RESTORE", True, "仅重试 i2"))])
TO = dict(SESSION, state="INTERRUPTED", stages=NO_PACKET, issue=TIMEOUT,
          receiver=dict(packets=0, bytes=0, kbps=0, decodedFrames=0))
CHANGED = dict(CONFIG, network=dict(NET, sipPort=5064))
RECOVERED = dict(SESSION, sessionId="M2", operationId="op-play2", startedAt=T1)
FIND = dict(itemId="i2", action="play", target=CHANNEL, verdict="FAILED",
            stages=NO_PACKET, issue=TIMEOUT, evidenceIds=["E1"])
MULTI = dict(CONFIG, uppers=[*CONFIG["uppers"], dict(peerId="P2", version="2016")])
EXTRA = {
    "instance": {
        "originDenied": (403, failure(403, "instance", "ORIGIN_DENIED", "仅允许本机同源控制请求")),
    },
    "createDevice": {
        "invalid": (400, failure(400, "createDevice", "INVALID_INPUT", "设备名称不可为空白", field="/overrides/name")),
        "conflict": (409, failure(409, "createDevice", "RESOURCE_CONFLICT", "端口被占用", changes=[CONFLICT])),
        "persistence": (500, failure(500, "createDevice", "PERSIST_FAILED", "配置落盘失败，已保留旧值", phase="SAVE")),
    },
    "configureDevice": {
        "conflict": (412, failure(412, "configureDevice", currentRevision=8,
                     changes=[dict(path="/uppers/0/peerId", before="P1", after="P2")])),
        "blocked": (200, dict(plan("configureDevice"), executable=False, issues=[BUSY])),
    },
    "power": {
        "faultActive": (409, failure(409, "power", "BUSY", "设备存在生效中的断电故障，请先恢复故障",
                        target=dict(kind="FAULT", id="F9", deviceId="D7", sceneId="S1"),
                        next_step="调用 recoverFault 恢复断电故障后再开机")),
    },
    "device": {
        "notFound": (404, failure(404, "device", "NOT_FOUND", "指定设备不存在或不属于该场景")),
        "pending": (200, dict(READS["device"], revision=8, saved=CHANGED, applyState="PENDING")),
        "rollback": (200, dict(READS["device"], revision=9, applyState="ROLLED_BACK")),
        "registered": (200, dict(READS["device"], saved=MULTI, active=MULTI, status=dict(STATUS, bindings=[BIND, dict(BIND, bindingId="B2", peerId="P2")]))),
        "rejected": (200, dict(READS["device"], saved=MULTI, active=MULTI, status=dict(STATUS, bindings=[BIND,
            dict(bindingId="B2", peerId="P2", generation=1, gbId=IDENTITY["gbId"], state="REJECTED",
                 heartbeat="NONE", sharedChannels=[], issue=issue("AUTH_FAILED", "乙拒绝注册", "AUTH"))]))),
    },
    "resolve": {"ambiguous": (200, page(READS["resolve"]["items"][0],
                 dict(target=dict(DEVICE, sceneId="S2", id="D8"), name="南门球机", sceneName="乙", state="OFF")))},
    "play": {
        "denied": (403, failure(403, "play", "NOT_SHARED", "通道不在该上级的共享范围")),
        "role": (422, failure(422, "play", "ROLE_MISMATCH", "外部上级必须自行发起点播")),
        "new": (202, dict(receipt("play"), requestId="req-play2", operationId="op-play2", acceptedAt=T1)),
    },
    "byRequest": {"timeout": (200, dict(PLAY_OP, stages=NO_PACKET, state="FAILED", effect="PARTIAL", issue=TIMEOUT))},
    "operation": {
        "timeout": (200, dict(PLAY_OP, stages=NO_PACKET, state="FAILED", effect="PARTIAL", issue=TIMEOUT)),
        "unknown": (200, dict(PLAY_OP, stages=UNKNOWN, state="UNCONFIRMED", effect="PARTIAL",
                         issue=issue("OBSERVATION_MISSING", "接收侧不可见", "FIRST_PACKET"))),
        "released": (200, operation("stopSession", targets=[dict(kind="SESSION", id="M1", sceneId="S1")], sessionId="M1", cleanup=CLEAN)),
        "created": (200, operation("createDevice", targets=[DEVICE], deviceId="D7", results=[
                     dict(target=DEVICE, state="SUCCEEDED", effect="APPLIED")])),
        "pressure": (200, {k:v for k,v in operation("startPressure", state="RUNNING", taskId="J1",
                  targets=[dict(kind="TASK", id="J1", sceneId="S1")]).items() if k != "finishedAt"}),
        "rollback": (200, operation("applyDevice", state="FAILED", effect="ROLLED_BACK", targets=[DEVICE],
                      issue=issue("APPLY_FAILED", "监听失败，已恢复原值", "APPLY"))),
        "recovered": (200, dict(PLAY_OP, operationId="op-play2", requestId="req-play2", sessionId="M2",
                             acceptedAt=T1, finishedAt="2026-12-23T10:00:06Z")),
    },
    "session": {
        "timeout": (200, TO), "unknown": (200, NO_RECEIVER), "recovered": (200, RECOVERED),
        "released": (200, dict(TO, state="RELEASED", endedAt=T1, cleanup=CLEAN)),
    },
    "timeline": {"expired": (200, dict(READS["timeline"], items=[], history="EXPIRED", earliestSeq=82))},
    "extract": {
        "timeout": (200, dict(READS["extract"], steps=[dict(STEP, observed=NO_PACKET)])),
        "missing": (200, dict(READS["extract"], availability="EXPIRED", missingIds=["op-play"], steps=[], evidence=[])),
    },
    "task": {
        "unconfirmed": (200, dict(TASK, state="UNCONFIRMED", endedAt=T1, cleanup=PARTIAL, issue=UNRELEASED)),
        "restoreFailed": (200, dict(TASK, taskId="J2", operationId="op-existing", state="PARTIAL", pressure=dict(LOAD, devices=dict(source="EXISTING",
                    selection=dict(deviceIds=["D7", "D8"]))), identityPolicy="EXISTING", endedAt=T1, cleanup=RESIDUAL)),
        "clean": (200, dict(TASK, state="SUCCEEDED", endedAt="2026-12-23T10:00:30Z", cleanup=CLEAN, reportId="RP1")),
    },
    "faults": {"recovered": (200, page(dict(FAULT, state="RECOVERED", remainingMs=0, recoveredAt=T1)))},
    "peerPower": {"external": (403, failure(403, "peerPower", "TARGET_DENIED", "不能启停外部目标"))},
    "compareReports": {"regression": (200, dict(READS["compareReports"], currentId="R2",
                         differences=[dict(path="/conditions/networkMode", before="SHARED_IP", after="DEDICATED_IP")],
                         newFailures=[FIND], trend=[dict(reportId="R2", counts=dict(COUNTS, passed=1, failed=1), at=T1)]))},
    "retest": {
        "missingScene": (422, failure(422, "retest", "MISSING_REFERENCE", "原场景或目标已删除，无法复测历史报告")),
    },
    "startPressure": {
        "limitReached": (429, failure(429, "startPressure", "LIMIT_REACHED", "并发设备数超过当前实例限额")),
    },
    "batch": {"duplicate": (200, dict(plan("batch"), allocations=[], totalAllocations=0, executable=False, issues=[
                  issue("RESOURCE_CONFLICT", "导入行设备编码重复", changes=[dict(row=3, path="/identity/gbId")])]))},
    "previewContent": {
        "expired": (410, failure(410, "previewContent")),
        "wrongView": (403, failure(403, "previewContent", "TARGET_DENIED", "viewId 与该独占预览租约不匹配")),
    },
}

for name in ("play", "createDevice", "startPressure"):
    EXTRA.setdefault(name, {}).update(
        replay=(202, receipt(name, True)),
        mismatch=(409, failure(409, name, "IDEMPOTENCY_CONFLICT", "请求标识已绑定其他内容")))
for name in ("deleteScene", "factoryReset", "restore"):
    EXTRA.setdefault(name, {})["stale"] = (409, failure(409, name, "STALE_PLAN", "影响范围已变化，请重新预览",
                                                       changes=[dict(path="/sessions", after="M2")]))
