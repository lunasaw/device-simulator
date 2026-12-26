"""Additional PRD cases linked to real operation names. All data is synthetic."""
from base64 import b64encode
from hashlib import sha256
from pathlib import Path

import examples as ex
from peer_examples import register as register_peer_examples

WIRE = Path(__file__).resolve().parent / "wire"
CASES = {}
REQUESTS = {}


def case(action, key, body, status=200):
    if key in ex.EXTRA.get(action, {}) or key in CASES.get(action, {}):
        raise ValueError((action, key))
    CASES.setdefault(action, {})[key] = (status, body)


def request(action, key, body):
    if key in REQUESTS.setdefault(action, {}):
        raise ValueError((action, key))
    REQUESTS[action][key] = body


def ref(kind, resource, scene="S1", **kwargs):
    return dict(kind=kind, id=resource, sceneId=scene, **kwargs)


def outcome(target, **kwargs):
    return dict(target=target, state="SUCCEEDED", effect="APPLIED", **kwargs)


def event(key, seq, ms, actor, recipient, protocol, message, source, fields, **kwargs):
    at = f"2026-12-23T10:00:00.{ms:03d}Z"
    return dict(evidenceId=key, seq=seq, runId="run1", sceneId="S1", at=at, elapsedMs=ms,
                actor=actor, recipient=recipient, observation="RECEIVED", protocol=protocol,
                message=message, raw=(WIRE / source).read_text(),
                fields=[dict(key=k, value=v) for k, v in fields.items()], **kwargs)


# Two independent protocols reach the same identity, with separate pairs and controllers.
p2, p3, p4 = [ref("PEER", code) for code in ("P2", "P3", "P4")]
onvif_pair = dict(protocol="ONVIF", initiator=p3, responder=ex.DEVICE, channelId="C1")
onvif_lab = dict(ex.LAB, labId="L3", pair=onvif_pair, viewId="V3", sessionIds=[])
external_lab = dict(ex.LAB, labId="L2", viewId="V2", pair=dict(ex.PAIR, responder=p2),
                    sessionIds=[], externalView="EXPIRED",
                    externalViewUrl="https://voglander.local/diagnostics")
request("demo", "onvif", dict(protocol="ONVIF", viewId="V3"))
request("openLab", "onvif", dict(pair=onvif_pair, viewId="V3"))
request("query", "onvif", dict(type="DEVICE_INFO"))
request("query", "history", dict(type="RECORDINGS", window=ex.WINDOW))
request("createPeer", "direct", dict(name="测试目标", source="EXTERNAL", role="ONVIF_DEVICE",
        address=dict(ip="127.0.0.1", scheme="HTTP", port=9090), credentialRef="test-ref"))
request("createPeer", "lower", dict(name="模拟下级", source="LOCAL", role="GB_LOWER",
        gbId="34020000002000000004", uppers=[dict(peerId="P1", grants=[dict(channelId="LC1")])],
        sharedSources=[dict(channelId="LC1", deviceId="D7", sourceChannelId="C1")]))
request("importScene", "preserve", dict(fileId="sceneFile", name="保留原值导入", identity="PRESERVE"))
case("labView", "onvif", onvif_lab)
case("labView", "platformExpired", external_lab)
case("labExternalView", "localRejected",
     ex.failure(422, "labExternalView", "ROLE_MISMATCH", "本地对端不使用外部诊断视图"), 422)
case("operation", "externalView", ex.operation("labExternalView", targets=[ref("LAB", "L2")], labId="L2",
     viewId="V2", results=[outcome(ref("LAB", "L2"))]))
case("endpoints", "platform", ex.page(dict(targetRef="voglander", alias="Voglander 平台", role="GB_UPPER",
     address="127.0.0.1:5060", credentialReady=True, credentialRefs=["gb-upper-ext"],
     diagnosticViewUrl="https://voglander.local/diagnostics", embedSupport="SUPPORTED")))
case("labs", "pairing", ex.page(ex.LAB, external_lab, onvif_lab))
case("relations", "pairing", ex.page(ex.READS["relations"]["items"][0],
     dict(relationId="rel2", pair=external_lab["pair"], source="EXTERNAL", state="FAILED",
          eligible=True, lastAt=ex.T, issue=ex.issue("AUTH_FAILED", "仅乙拒绝鉴权", "AUTH")),
     dict(relationId="rel3", pair=onvif_pair, source="LOCAL", state="READY", eligible=True, lastAt=ex.T)))
case("peer", "lower", dict(saved=REQUESTS["createPeer"]["lower"], active=REQUESTS["createPeer"]["lower"],
     status=dict(peerId="P4", sceneId="S1", name="模拟下级", source="LOCAL", role="GB_LOWER",
                 state="READY", associations=[ex.PEER, ex.CHANNEL], bindings=[
                     dict(bindingId="B1", generation=1, peerId="P1", gbId="34020000002000000004", state="IDLE",
                          heartbeat="NONE", sharedChannels=[dict(channelId="LC1", gbId=ex.CODE)])]), **ex.REV))
for key, code, phase, message in [
        ("unreachable", "UNREACHABLE", "ADDRESS", "目标不可达"),
        ("auth", "AUTH_FAILED", "AUTH", "目标鉴权失败"),
        ("unsupported", "UNSUPPORTED", "PROFILE", "无适用 Profile")]:
    case("operation", key, ex.operation("query", "FAILED", "NONE", [ref("PEER", "EX1")],
         stages=[ex.stage(phase, "FAILED")], issue=ex.issue(code, message, phase)))
case("operation", "peerRejected", ex.operation("registration", "FAILED", "NONE",
     [ref("BINDING", "B2", deviceId="D7")],
     issue=ex.issue("PEER_REJECTED", "外部上级拒绝本次注册请求", "REGISTER")))
case("queryResult", "onvif", dict(operationId="op-info", type="DEVICE_INFO", complete=True, total=1,
     entries=[dict(target=ex.DEVICE, name=ex.CONFIG["name"],
                   fields=[dict(key="SerialNumber", value=ex.IDENTITY["serial"])])]))
case("capabilities", "unverified", ex.page(dict(action="play", method="POST",
     path=ex.operations["play"]["route"], parameters=["media"], prerequisites=["当前协议组合已验证"],
     example=ex.READS["capabilities"]["items"][0]["example"], support="UNVERIFIED",
     available=False, reason="2011 档共享监听尚未取证", role="GB_UPPER", version="2011", networkMode="SHARED_LISTENER")))
case("remotePtz", "unsupported", ex.failure(422, "remotePtz", "UNSUPPORTED", "所选通道不支持云台"), 422)
case("template", "custom", dict(ex.TEMPLATE_ROW, templateId="entryCustom", name="入口设备", builtIn=False, revision=7))

# Local-only preview, a mixed NVR, recording gaps, presets and notifications.
ipc = dict(type="IPC", ipcId="D7")
source = dict(ipc, access="ONVIF_RTSP")
channels = [dict(channelId=f"C{i}", name=f"通道{i}", enabled=True, source=src)
            for i, src in enumerate((ex.SOURCE, ipc, source), 1)]
request("createDevice", "nvr", dict(templateId="nvr-4", channelCount=3,
        overrides=dict(protocols=["ONVIF"], uppers=[], profiles=["S"], channels=channels)))
request("createDevice", "off", dict(templateId="ptz", startNow=False))
request("createDevice", "customPort", dict(templateId="ptz", overrides=dict(network=dict(ex.NET, sipPort=5064))))
request("createDevice", "partialIdentity", dict(templateId="ptz",
        overrides=dict(identity=dict(gbId="34020000001320000099"))))
request("configureDevice", "partialMedia", dict(patch=dict(media=dict(mode="SIGNAL_ONLY")), apply="NOW"))
request("registration", "unregister", dict(action="UNREGISTER"))
request("registration", "retryB", dict(action="REGISTER", labId="L2"))
request("applyDevice", "pending", dict(action="APPLY", revision=8))
request("remotePtz", "call", dict(action="CALL_PRESET", presetId="preset1"))
request("injectFault", "loss", dict(target=dict(scope="SESSION", sessionId="M1"),
        rule=dict(type="STREAM_LOSS", schedule=dict(trigger="MANUAL")), labId="L1"))
request("alarm", "clear", dict(action="CLEAR", alarmId="A1"))
request("openPreview", "receiver", dict(viewId="V1", labId="L1", source=dict(source="RECEIVER", sessionId="M2")))
request("openPreview", "audio", dict(viewId="V1", labId="L1", source=dict(source="AUDIO", sessionId="M4", direction="REVERSE")))
request("play", "talk", dict(media=dict(type="TALK", audio="ECHO"), transport="UDP"))
request("play", "onvif", dict(media=dict(type="LIVE", profileToken="main"), transport="RTSP_TCP"))
request("localPlayback", "download", dict(window=dict(start=ex.BEGIN, end="2026-12-23T09:15:00Z"), action="DOWNLOAD"))
request("playbackControl", "seekGap", dict(action="SEEK", at="2026-12-23T09:20:00Z"))
source_error = ex.issue("UNREACHABLE", "访问映射 IPC 的 RTSP 服务失败", "SETUP", True, "检查原 IPC 的取流服务")
case("channel", "sourceFailed", dict(channelId="C3", source=source, sourceTarget=ex.DEVICE, online=False,
     capabilities=[], activeStreams=0, recording=False, generation=2, issue=source_error,
     sourceStages=[ex.stage(k) for k in ("ADDRESS", "AUTH", "PROFILE", "STREAM_URI")] +
                  [ex.stage("SETUP", "FAILED", issue=source_error), ex.stage("DECODE", "NOT_STARTED")]))
case("channel", "preset", dict(ex.CHAN, ptz=dict(ex.CHAN["ptz"], presets=[
     dict(presetId="preset1", name="门口", pose=ex.POSE)])))
case("segments", "gap", ex.page(
     dict(segmentId="seg1", channelId="C1", window=REQUESTS["localPlayback"]["download"]["window"],
          simulated=True, bytes=1000000),
     dict(segmentId="seg2", channelId="C1", window=dict(start="2026-12-23T09:30:00Z", end=ex.T),
          simulated=True, bytes=2000000)))
case("playbackControl", "gap", ex.failure(422, "playbackControl", "PRECONDITION", "目标时间在模拟录像缺口内"), 422)
case("session", "replay", dict(runId="run1", sessionId="M3", operationId="op-localPlayback", sceneId="S1",
     generation=1, target=ex.CHANNEL, type="REPLAY", state="PAUSED", source="LOCAL", stream="MAIN",
     cursor="2026-12-23T09:10:00Z", window=ex.WINDOW, rate=2, startedAt=ex.T, stages=[ex.stage("DECODE")]))
case("session", "talk", dict(runId="run1", sessionId="M4", operationId="op-talk", sceneId="S1",
     generation=1, target=ex.CHANNEL, type="TALK", source="PROTOCOL", state="ACTIVE", labId="L1", direction="DUPLEX", audio="ECHO",
     sender=dict(ex.COUNTERS, levelDbfs=-14), receiver=dict(ex.COUNTERS, levelDbfs=-14),
     reverseSender=dict(ex.COUNTERS, levelDbfs=-16), reverseReceiver=dict(ex.COUNTERS, levelDbfs=-16),
     receiverObservation="OBSERVED", protocol="GB28181", startedAt=ex.T, stages=ex.SUCCESS[:3]))
case("preview", "receiver", dict(previewId="V8", viewId="V1", labId="L1", expiresAt=ex.END,
     source=REQUESTS["openPreview"]["receiver"]["source"], state="READY",
     mediaPath="/sim/v2/scenes/S1/previews/V8/content"))
case("preview", "missing", dict(previewId="V9", viewId="V1", labId="L1", expiresAt=ex.END,
     source=dict(source="RECEIVER", sessionId="M1"), state="UNAVAILABLE",
     issue=ex.issue("OBSERVATION_MISSING", "缺少接收端证据", "FIRST_PACKET")))
case("alarms", "cleared", ex.page(dict(ex.ALARM, state="CLEARED", changedAt=ex.T1, deliveries=[
     dict(target=ex.PEER, protocol="GB28181", subscriptionId="U1", state="CONFIRMED",
          sentAt=ex.T, confirmedAt=ex.T1, evidenceIds=["E2"]),
     dict(target=p2, protocol="GB28181", subscriptionId="U2", state="UNCONFIRMED", sentAt=ex.T)])))
case("subscriptions", "cancelled", ex.page(dict(ex.READS["subscriptions"]["items"][0], state="CANCELLED",
                                               lastNotificationAt=ex.T1)))
case("device", "manualOff", dict(ex.READS["device"], saved=ex.MULTI, active=ex.MULTI,
     status=dict(ex.STATUS, bindings=[dict(bindingId="B1", peerId="P1", generation=1, gbId=ex.IDENTITY["gbId"],
         state="MANUAL_OFF", heartbeat="NONE", sharedChannels=ex.BIND["sharedChannels"]),
         dict(ex.BIND, bindingId="B2", peerId="P2")], sessionIds=["M5"])))
case("device", "off", dict(ex.READS["device"], status=dict(ex.STATUS, power="OFF", generation=0, uptimeMs=0,
     gb="STOPPED", onvif="STOPPED", sessionIds=[], bindings=[], channels=[
         dict(ex.CHAN, online=False, recording=False, activeStreams=0)])))
case("operation", "partialStart", ex.operation("createDevice", "PARTIAL", "PARTIAL", [ex.DEVICE], deviceId="D7",
     stages=[ex.stage("SAVE"), ex.stage("START"), ex.stage("REGISTER", target=ex.PEER),
             ex.stage("REGISTER", "FAILED", target=p2, issue=ex.issue("AUTH_FAILED", "乙拒绝注册", "REGISTER"))],
     results=[outcome(ex.DEVICE), outcome(ex.PEER), dict(target=p2, state="FAILED", effect="NONE",
              issue=ex.issue("AUTH_FAILED", "乙拒绝注册", "REGISTER"))]))

# The SIP exchange and the isolated sender evidence use the same SSRC as the native fixtures.
sip_context = dict(operationId="op-play", labId="L1", sessionId="M1", correlation="live-1")
sip = [
    event("SIP1", 78, 0, ex.PEER, ex.DEVICE, "SIP", "INVITE", "01-invite.sip",
          {"Call-ID": "live-1@127.0.0.1"}, phase="REQUEST", **sip_context),
    event("SIP2", 79, 18, ex.DEVICE, ex.PEER, "SIP", "200 OK", "02-accepted.sip",
          {"y": ex.SESSION["ssrc"]}, relatedId="SIP1", phase="SIGNAL", **sip_context),
    event("SIP3", 80, 19, ex.PEER, ex.DEVICE, "SIP", "ACK", "03-ack.sip",
          {"CSeq": "1 ACK"}, relatedId="SIP2", phase="SIGNAL", **sip_context),
    dict(ex.EVIDENCE, correlation="live-1", phase="SEND")]
soap_context = dict(operationId="op-info", labId="L3", phase="BUSINESS")
soap = [
    event("SOAP1", 82, 47, p3, ex.DEVICE, "SOAP", "GetDeviceInformation", "get-device-information.xml",
          {"action": "GetDeviceInformation"}, **soap_context),
    event("SOAP2", 83, 50, ex.DEVICE, p3, "SOAP", "GetDeviceInformationResponse", "device-information.xml",
          {"SerialNumber": ex.IDENTITY["serial"]}, relatedId="SOAP1", **soap_context)]
case("timeline", "initial", dict(items=[], earliestSeq=0, lastSeq=0, nextAfter=0, history="COMPLETE"))
case("timeline", "timeout", dict(ex.READS["timeline"], items=sip))
case("timeline", "onvif", dict(ex.READS["timeline"], items=soap, lastSeq=83, nextAfter=83))
case("evidence", "onvif", soap[-1])
case("capture", "recording", dict(captureId="K1", labId="L1", viewId="V1", state="RECORDING", startedAt=ex.BEGIN,
     operationIds=["op-query", "op-play"], operationCount=2))
case("capture", "complete", dict(ex.READS["capture"], operationIds=["op-query", "op-play", "op-stopSession"],
                                 operationCount=3))
case("captures", "complete", ex.page(CASES["capture"]["complete"][1]))
request("extract", "recording", dict(scope="CAPTURE", captureId="K1"))
request("extract", "interval", dict(scope="TIME", window=dict(start=ex.BEGIN, end=ex.T1)))
request("exportHistory", "selected", dict(scope="SELECTION", operationIds=["op-play"]))
recorded_query = dict(seq=1, operationId="op-query", actor=ex.PEER, target=ex.CHANNEL, action="query",
                      owner="SIMULATOR", client="WEB", parameters=[
                          dict(key="/sceneId", value="S1", location="PATH", type="STRING"),
                          dict(key="/labId", value="L1", location="PATH", type="STRING"),
                          dict(key="/type", value="CATALOG", location="BODY", type="STRING")],
                      observed=[ex.stage("BUSINESS")], suggestions=["目录只含已共享通道"], evidenceIds=["E3"])
recorded_stop = dict(seq=3, operationId="op-stopSession", actor=ex.PEER, target=ex.CHANNEL, action="stopSession",
                     sessionId="M1", owner="SIMULATOR", client="WEB", parameters=[
                         dict(key="/sceneId", value="S1", location="PATH", type="STRING"),
                         dict(key="/action", value="STOP", location="BODY", type="STRING"),
                         dict(key="/sessionId", value="M1", location="PATH", type="STRING")],
                     observed=[ex.stage("RELEASE")], suggestions=["仅释放本轮会话"], evidenceIds=[])
catalog = event("E3", 77, 0, ex.DEVICE, ex.PEER, "SIP", "Catalog", "catalog-response.sip", {"SN": "701"},
                operationId="op-query", labId="L1", phase="BUSINESS")
case("extract", "recording", dict(ex.READS["extract"], evidence=[catalog, *sip], steps=[
     recorded_query, dict(ex.STEP, seq=2, observed=ex.NO_PACKET, client="WEB",
                          evidenceIds=[item["evidenceId"] for item in sip]), recorded_stop]))
case("extract", "manual", dict(ex.READS["extract"], labId="L2", steps=[
    dict(seq=1, action="noteManualStep", operationId="op-noteManualStep", actor=p2, target=ex.CHANNEL,
         owner="MANUAL", intent=ex.INPUTS["noteManualStep"]["note"], parameters=[],
         observed=[ex.stage("PRESENT", "UNCONFIRMED")], suggestions=["由平台用户独立核对显示结果"], evidenceIds=[])],
    evidence=[]))
case("extract", "partial", dict(ex.READS["extract"], availability="PARTIAL", missingIds=["op-query"]))
case("operation", "manual", ex.operation("noteManualStep", effect="SAVED", targets=[p2], labId="L2",
                                        results=[dict(target=p2, state="SUCCEEDED", effect="SAVED")]))
case("operation", "preview", ex.operation("openPreview", previewId="V7", results=[outcome(ref("PREVIEW", "V7"))]))
case("operation", "capture", ex.operation("startCapture", targets=[ref("LAB", "L1")], labId="L1", captureId="K1",
                                         finishedAt=ex.BEGIN, viewId="V1",
                                         results=[outcome(ref("CAPTURE", "K1"))]))
case("operation", "alarm", ex.operation("alarm", alarmId="A1", labId="L1",
                                        results=[outcome(ref("ALARM", "A1", deviceId="D7", channelId="C1"))]))
case("operation", "fault", ex.operation("injectFault", faultId="F9", targets=[ex.DEVICE],
                                       results=[outcome(ref("FAULT", "F9", deviceId="D7"))]))
case("operation", "subscription", ex.operation("subscribe", labId="L1", subscriptionId="U1",
                                              results=[outcome(ref("SUBSCRIPTION", "U1"))]))
case("operation", "staged", ex.operation("stageFile", targets=[dict(kind="FILE", id="trackFile")], fileId="trackFile",
                                        results=[outcome(dict(kind="FILE", id="trackFile"))]))
case("operation", "batch", ex.operation("batch", "PARTIAL", "PARTIAL", targets=[ref("TASK", "J0")], taskId="J0",
     results=[outcome(ex.DEVICE, itemId="i1"), dict(target=ref("TASK", "J0"), itemId="i2", state="FAILED",
              effect="NONE", issue=dict(ex.BUSY, field="/overrides/network/sipPort", changes=[dict(ex.CONFLICT, row=3)]))]))
case("operation", "copied", ex.operation("copyScene", targets=[dict(kind="SCENE", id="S1")], sceneId="S2",
                                        results=[outcome(dict(kind="SCENE", id="S2"))]))
case("scene", "copy", dict(ex.SCENE, name="联调副本", sceneId="S2", revision=1, state="STOPPED"))
case("byRequest", "created", ex.EXTRA["operation"]["created"][1])
case("byRequest", "pressure", ex.EXTRA["operation"]["pressure"][1])
case("operation", "interrupted", dict(ex.PLAY_OP, runId="run1", state="UNCONFIRMED", effect="UNKNOWN",
     stages=ex.UNKNOWN, issue=ex.issue("INTERRUPTED", "原进程已停止，原会话不得续用", "RESTORE")))
case("instance", "restarted", dict(ex.READS["instance"], runId="run2", startedAt=ex.END, historyFrom=ex.END))

# A fixed recipe, reuse of an existing group and an independent fresh-identity plan.
request("batch", "saved", dict(action="GENERATE", recipeId="Q2", recipeRevision=7))
request("batch", "linked", dict(action="GENERATE", generation=dict(rule=ex.GEN["rule"],
        populations=[dict(templateId="ptz", count=1), dict(templateId="nvr-4", count=1)],
        links=[dict(nvrOrdinal=2, channelId="C1", ipcOrdinal=1, access="ONVIF_RTSP")])))
request("batch", "delete", dict(action="DELETE", selection=dict(deviceIds=["D7"]), confirm="DELETE"))
request("startPressure", "saved", dict(recipeId="Q1", recipeRevision=7))
request("startPressure", "fresh", dict(pressure=dict(ex.LOAD, devices=dict(ex.LOAD["devices"], identityPolicy="FRESH"))))
request("startPressure", "existing", dict(pressure=ex.EXTRA["task"]["restoreFailed"][1]["pressure"]))
invitation = dict(ex.LOAD, role="GB_UPPER", channelIds=["C1"], load=dict(ex.LOAD["load"], action="LIVE"))
passive = dict(ex.LOAD, role="GB_DEVICE", peerId="P2", load=dict(mode="PASSIVE", durationSeconds=30))
request("startPressure", "invite", dict(pressure=invitation))
request("startPressure", "passive", dict(pressure=passive))
request("copyScene", "preserve", dict(name="原值副本", identity="PRESERVE"))
request("saveRecipe", "generation", dict(name="两台设备", recipe=dict(type="GENERATION", generation=ex.GEN)))
case("recipes", "saved", ex.page(
    dict(ex.READS["recipes"]["items"][0], allocationVersion="a1", snapshots=[dict(templateId="ptz", revision=1, value=ex.TEMPLATE)]),
    dict(recipeId="Q2", sceneId="S1", revision=7, **REQUESTS["saveRecipe"]["generation"],
         snapshots=[dict(templateId="ptz", revision=1, value=ex.TEMPLATE)])))
allocs = ex.plan("startPressure")["allocations"]
fresh = [dict(a, identity=dict(a["identity"], serial=f"NEW{i}", gbId=f"3402000000132000020{i}",
                               mac=f"02:00:00:00:02:0{i}", onvifUuid=f"00000000-0000-4000-8000-00000000020{i}"),
              channelCodes=[f"3402000000131000020{i}"]) for i, a in enumerate(allocs, 1)]
case("allocations", "fixed", ex.page(*allocs))
case("allocations", "fresh", ex.page(*fresh))
case("startPressure", "fresh", dict(ex.plan("startPressure"), allocations=fresh, planId="plan-fresh",
                                   warnings=["外部平台可能新增正式档案"]))
case("startPressure", "existing", dict(runId="run1", planId="plan-existing", expiresAt=ex.END, executable=True,
     action="startPressure", targets=[ex.DEVICE, ref("DEVICE", "D8")], sessions=["M1"], changes=[], issues=[],
     affected=[ref("BINDING", "B1", deviceId="D7")], warnings=["保持 D7 原有会话"], requiresRestart=False,
     requiresConfirmation=False))
collision = ex.issue("RESOURCE_CONFLICT", "固定身份已由另一场景使用", field="/pressure/devices/generation/rule/startGbId",
                     changes=[dict(path="/allocations/0/identity/gbId", after=allocs[0]["identity"]["gbId"],
                                   owner=ex.CONFLICT["owner"])])
case("startPressure", "collision", dict(ex.plan("startPressure"), executable=False, issues=[collision],
     allocations=[dict(allocs[0], issues=[collision]), allocs[1]]))
case("startPressure", "wrongRole", ex.failure(422, "startPressure", "ROLE_MISMATCH",
                                               "外部上级请求不能由模拟设备设定主动并发"), 422)
case("metrics", "invite", ex.page(dict(ex.METRIC, requestedConcurrency=2, requestConcurrency=2,
     receiverObservation="OBSERVED", receiverSamples=2, firstPackets=1, firstFrames=1,
     counts=dict(ex.COUNTS, passed=1, failed=1), successRate=0.5)))
case("metrics", "passive", ex.page(dict({k: v for k, v in ex.METRIC.items() if k != "successRate"},
     requests=1, accepted=1, requestConcurrency=1, receiverObservation="UNAVAILABLE", concurrency=0,
     counts=dict(ex.COUNTS, passed=0, executed=1, notStarted=1, unconfirmed=1))))
case("taskItems", "temporary", ex.page(*[
    dict(itemId=f"i{i}", ordinal=i, target=ref("DEVICE", f"temp{i}", taskId="J1"),
         allocation=a, state="PASSED", device=dict(ex.STATUS, deviceId=f"temp{i}", name=a["identity"]["serial"],
         channels=[dict(ex.CHAN, activeStreams=0)], sessionIds=[], bindings=[
             dict(ex.BIND, gbId=a["identity"]["gbId"], sharedChannels=[dict(channelId="C1", gbId=a["channelCodes"][0])])]))
    for i, a in enumerate(allocs, 1)]))
case("taskItems", "restoreFailed", ex.page(dict(itemId="i2", ordinal=2, target=ref("DEVICE", "D8"),
     state="PASSED", cleanup=ex.RESIDUAL, before=dict(CASES["device"]["off"][1]["status"], deviceId="D8"),
     after=dict(ex.STATUS, deviceId="D8", sessionIds=[], channels=[dict(ex.CHAN, activeStreams=0)]))))
case("taskItems", "stopped", ex.page(dict(itemId="i1", ordinal=1, state="PASSED", cleanup=ex.CLEAN),
                                      dict(itemId="i2", ordinal=2, state="NOT_STARTED")))
stopped_counts = dict(ex.COUNTS, executed=1, passed=1, notStarted=1)
case("task", "stopped", dict(ex.TASK, state="CANCELLED", endedAt=ex.T1, counts=stopped_counts,
     latest=dict(ex.METRIC, counts=stopped_counts, registered=1, attempts=1, requests=1, accepted=1,
                 heartbeatAcks=1, online=0, concurrency=0), cleanup=ex.CLEAN, reportId="RP2"))
restored = dict(local="RELEASED", remote="NOT_NEEDED", restored="RESTORED", remaining=[])
case("operation", "cleanupRetry", ex.operation("retryItems", targets=[ref("TASK", "J2")], taskId="J3",
     acceptedAt=ex.T1, finishedAt=ex.END, parentOperationId="op-existing", cleanup=restored,
     results=[outcome(ref("DEVICE", "D8"), itemId="i2", before="ON", after="OFF")]))
case("task", "cleanupRetry", dict(taskId="J3", operationId="op-retryItems", sceneId="S1", type="PRESSURE",
     state="SUCCEEDED", startedAt=ex.T1, endedAt=ex.END, counts=dict(ex.COUNTS, planned=1, executed=1, passed=1),
     identityPolicy="EXISTING", cleanup=restored))
prior = CASES["taskItems"]["restoreFailed"][1]["items"][0]
case("taskItems", "cleanupRetry", dict(ex.page(dict(itemId="i2", parentItemId="i2", ordinal=1,
     target=prior["target"], action="CLEANUP", state="PASSED", cleanup=restored,
     before=prior["after"], after=prior["before"])), asOf=ex.END))
case("report", "pressure", dict(ex.REPORT, type="PRESSURE", taskId="J1", reportId="RP1", name="注册压测",
     createdAt=ex.END, cleanup=ex.CLEAN, metrics=ex.METRIC, conditions=dict(ex.REPORT["conditions"], role="GB_DEVICE",
     targets=[item["target"] for item in CASES["taskItems"]["temporary"][1]["items"]],
     pressure=ex.LOAD, identityPolicy="FIXED", peer=ex.PEER, durationMs=30000, actualDurationMs=30000)))
fixed_report = CASES["report"]["pressure"][1]
case("report", "fresh", dict(fixed_report, taskId="J4", reportId="RP4", createdAt="2026-12-23T10:10:00Z",
     metrics=dict(ex.METRIC, sampleAt="2026-12-23T10:06:05Z"),
     conditions=dict(fixed_report["conditions"], targets=[ref("DEVICE", f"fresh{i}", taskId="J4") for i in (1, 2)],
                     identityPolicy="FRESH", pressure=REQUESTS["startPressure"]["fresh"]["pressure"])))
case("compareReports", "identity", dict(baselineId="RP1", currentId="RP4",
     differences=[dict(path="/conditions/identityPolicy", before="FIXED", after="FRESH")],
     newFailures=[], recovered=[], incomparable=[],
     trend=[dict(reportId=r["reportId"], counts=r["counts"], at=r["createdAt"])
            for r in (fixed_report, CASES["report"]["fresh"][1])]))
case("report", "failure", dict(ex.REPORT, reportId="R2", counts=dict(ex.COUNTS, failed=1, passed=1),
     conditions=dict(ex.REPORT["conditions"], networkMode="DEDICATED_IP")))
case("findings", "failure", ex.page(ex.READS["findings"]["items"][1] | {"itemId": "i1"}, ex.FIND))
case("findings", "skipped", ex.page(dict(itemId="i3", target=ex.CHANNEL, action="remotePtz", verdict="SKIPPED",
     stages=[ex.stage("VALIDATE", "SKIPPED")], evidenceIds=[], issue=ex.issue("UNSUPPORTED", "云台不可用"))))
case("reportEvidence", "failure", ex.page(catalog, *sip))
case("template", "updated", dict(ex.TEMPLATE_ROW, templateId="entryCustom", name="北门设备",
                                 builtIn=False, revision=8, value=ex.INPUTS["editTemplate"]["value"]))
case("deleteTemplate", "builtIn", ex.failure(422, "deleteTemplate", "PRECONDITION", "内置模板不可删除"), 422)
case("configureSettings", "blocked", dict(ex.plan("configureSettings"), executable=False, issues=[
     dict(ex.BUSY, field="/config/network/sipPort", changes=[dict(ex.CONFLICT, path="/network/sipPort")])]))
case("ports", "conflict", ex.page(dict(ip="127.0.0.1", port=5064, transport="UDP", shared=False,
     owners=[ex.CONFLICT["owner"]], purpose="SIP", state="LISTENING")))
case("workspace", "conflict", dict(ex.READS["workspace"], alerts=[dict(ex.BUSY, target=ex.DEVICE)]))
case("copyScene", "preserve", dict(ex.plan("copyScene"), planId="plan-preserve",
     warnings=["身份和端口有占用，只保存为停止副本"], changes=[dict(path="/network/sipPort", before="5062",
     after="5062", owner=ex.DEVICE)]))
case("runScene", "occupied", dict(ex.plan("runScene"), planId="plan-occupied", targets=[dict(kind="SCENE", id="S2")],
     revisions=[dict(target=dict(kind="SCENE", id="S2"), revision=1)], executable=False, sessions=[],
     affected=[], warnings=[], issues=[ex.issue("RESOURCE_CONFLICT", "原设备仍在运行", target=ex.DEVICE)]))
for name in ("factoryReset", "deleteScene", "restore"):
    case(name, "unconfirmedPlan", ex.failure(428, name, "PLAN_REQUIRED", "缺少当前范围的显式执行确认"), 428)


# Preflight and recovery examples for controlled, non-destructive comparisons.
request("runScene", "start", dict(action="START"))
request("configureSettings", "port", dict(config=dict(ex.SETTINGS, network=dict(ex.SETTINGS["network"], sipPort=5064)),
                                           apply="LATER"))
request("startPressure", "lower", dict(pressure=dict(ex.LOAD, role="GB_LOWER", lowerId="P4")))
request("batch", "import", dict(action="IMPORT", fileId="inventoryFile", startNow=False))
request("createTemplate", "track", dict(name="路线模板", value=dict(type="TRACK",
        track=dict(mode="ROUTE", speedMps=1, repeat="PING_PONG", points=[ex.POINT, dict(ex.POINT, longitude=121.3)]))))
request("createTemplate", "fault", dict(name="暂停保活", value=dict(type="FAULT", fault=ex.RULE)))
request("applyTemplate", "fault", dict(templateId="faultCustom", templateRevision=1, apply="LATER", faultScope=ex.TARGET))
request("applyTemplate", "updated", dict(templateId="entryCustom", templateRevision=8, apply="NOW"))
request("retryItems", "failed", dict(mode="FAILED_ITEMS", itemIds=["i2"]))
case("scene", "demo", dict(ex.SCENE, sceneId="S0", name="本次体验", demo=True))
case("labView", "demo", dict(ex.LAB, sceneId="S0", pair=dict(ex.PAIR, initiator=ref("DEVICE", "D0", "S0"),
     responder=ref("PEER", "P0", "S0")), labId="L0", viewId="V0", openedAt=ex.T, sessionIds=[]))
case("operation", "demo", ex.operation("demo", targets=[dict(kind="SCENE", id="S0")], sceneId="S0", labId="L0",
     viewId="V0", results=[outcome(dict(kind="SCENE", id="S0")), outcome(ref("DEVICE", "D0", "S0")),
     outcome(ref("PEER", "P0", "S0")), outcome(ref("LAB", "L0", "S0"))]))
case("session", "signalOnly", dict(runId="run1", sessionId="M6", operationId="op-signal", sceneId="S1",
     generation=1, target=ex.CHANNEL, type="LIVE", state="ACTIVE", labId="L1", source="PROTOCOL",
     protocol="GB28181", startedAt=ex.T, receiverObservation="NOT_APPLICABLE",
     stages=[ex.stage("SIGNAL")] + [ex.stage(ph, "SKIPPED") for ph in ("SEND", "FIRST_PACKET", "DECODE", "PRESENT")]))
case("taskItems", "batch", ex.page(
    dict(itemId="i1", ordinal=1, row=2, rowId="ipc", state="PASSED", target=ex.DEVICE, result=outcome(ex.DEVICE)),
    dict(itemId="i2", ordinal=2, row=3, rowId="nvr", state="FAILED",
         issue=dict(ex.BUSY, field="/overrides/network/sipPort", changes=[dict(ex.CONFLICT, row=3)]))))
case("task", "batch", dict(taskId="J0", sceneId="S1", operationId="op-batch", type="BATCH",
     state="PARTIAL", counts=dict(ex.COUNTS, passed=1, failed=1), batch=REQUESTS["batch"]["import"],
     startedAt=ex.T, endedAt=ex.T1))
case("batch", "confirmDelete", dict(ex.plan("batch"), planId="plan-delete-selected", targets=[ex.DEVICE],
     allocations=[], totalAllocations=0, sessions=["M1"], requiresConfirmation=True,
     affected=[ex.CHANNEL], revisions=[dict(target=ex.DEVICE, revision=7)]))
case("settings", "pending", dict(ex.READS["settings"], revision=8, applyState="PENDING",
                                 saved=dict(ex.SETTINGS, reportDays=45)))
case("settings", "rollback", dict(ex.READS["settings"], revision=9, applyState="ROLLED_BACK"))
case("device", "copied", dict(ex.READS["device"],
     saved=dict(ex.CONFIG, name="北门球机", identity=allocs[0]["identity"], network=allocs[0]["network"],
                channels=[dict(ex.CHANNEL_CONFIG, gbId=allocs[0]["channelCodes"][0])]),
     active=dict(ex.CONFIG, name="北门球机", identity=allocs[0]["identity"], network=allocs[0]["network"],
                 channels=[dict(ex.CHANNEL_CONFIG, gbId=allocs[0]["channelCodes"][0])]),
     status=dict(CASES["device"]["off"][1]["status"], name="北门球机", deviceId="D8"), revision=1, activeRevision=1))
case("operation", "failedStart", ex.operation("createDevice", "PARTIAL", "SAVED", [ex.DEVICE], deviceId="D7",
     stages=[ex.stage("SAVE"), ex.stage("START", "FAILED")],
     results=[dict(target=ex.DEVICE, state="PARTIAL", effect="SAVED")],
     issue=ex.issue("RESOURCE_CONFLICT", "设备已保存，启动时端口被占用", "START", True, "检查占用后仅重试 power")))
case("operation", "pending", ex.operation("configureDevice", effect="PENDING", targets=[ex.DEVICE],
     results=[dict(target=ex.DEVICE, state="SUCCEEDED", effect="PENDING")]))
case("operation", "attempt", {k: v for k, v in ex.operation("registration", state="RUNNING", effect="NONE",
     targets=[ref("BINDING", "B1", deviceId="D7")], stages=[ex.stage("REGISTER", "WAITING")]).items()
     if k != "finishedAt"})
case("play", "oldRun", dict(ex.failure(403, "play", "INSTANCE_MISMATCH", "原进程已退出，请重新选择实例"), runId="run2"), 403)
case("registration", "onvif", ex.failure(422, "registration", "ROLE_MISMATCH", "ONVIF 设备没有国标注册动作"), 422)
case("faults", "lost", ex.page(dict(ex.FAULT, faultId="F10", target=REQUESTS["injectFault"]["loss"]["target"],
     rule=REQUESTS["injectFault"]["loss"]["rule"], affected=[ref("SESSION", "M1")], remainingMs=0,
     state="RECOVERED", recoveredAt=ex.T1)))
case("operation", "loss", ex.operation("injectFault", targets=[ref("SESSION", "M1")], faultId="F10",
     results=[outcome(ref("FAULT", "F10", deviceId="D7"))]))


# AC-32, 67 and 73–76. A single 16-channel NVR with mixed sources in two scopes.
def nvr(scene_id, parent_id, nvr_id, serial, offset, session_id, *, copied=False):
    raw, status = [], []
    for i in range(1, 17):
        source = dict(type="IPC", ipcId=parent_id, access="DIRECT" if i == 1 else "ONVIF_RTSP") if i in (1, 12) else ex.SOURCE
        channel_id = f"C{i}"
        raw.append(dict(channelId=channel_id, name=f"通道{i}", enabled=True, source=source, capabilities=["EVENTS"]))
        state = dict(channelId=channel_id, source=source, online=i != 12, capabilities=["EVENTS"],
                     activeStreams=int(i == 11 and bool(session_id)), recording=False)
        if i == 12:
            state.update(sourceTarget=ref("DEVICE", parent_id, scene_id), issue=source_error,
                         sourceStages=CASES["channel"]["sourceFailed"][1]["sourceStages"])
        status.append(state)
    identity = dict(manufacturer="Demo", model="NVR-16", serial=serial, mac=f"02:00:00:00:04:0{offset}",
                    hardware="1", firmware="1", onvifUuid=f"00000000-0000-4000-8000-00000000040{offset}")
    config = dict(ex.CONFIG, kind="NVR", name=serial, identity=identity, channels=raw, protocols=["ONVIF"],
                  network=dict(mode="SHARED_IP", bindIp="127.0.0.1", soapPort=9200+offset, rtspPort=9500+offset),
                  uppers=[], groupIds=[])
    live = dict(ex.STATUS, sceneId=scene_id, deviceId=nvr_id, name=serial, kind="NVR", channels=status, gb="STOPPED",
                bindings=[], sessionIds=[session_id] if session_id else [])
    if copied:
        live.update(generation=0, power="OFF", onvif="STOPPED", uptimeMs=0, sessionIds=[],
                    channels=[dict(channelId=c["channelId"], source=c["source"], online=False,
                                   capabilities=c["capabilities"], activeStreams=0, recording=False)
                              for c in raw])
        return dict(saved=config, active=config, status=live, revision=1, activeRevision=1, applyState="ACTIVE")
    return dict(saved=config, active=config, status=live, **ex.REV)


case("device", "nvr", nvr("S1", "D7", "N1", "NVR-1", 1, "M11"))
case("device", "nvrCopy", nvr("S2", "D8", "N2", "NVR-2", 2, None, copied=True))
case("scene", "nvrCopy", dict(CASES["scene"]["copy"][1], deviceCount=2))
case("alarms", "channel2", ex.page(dict(ex.ALARM, channelId="C2", alarmId="A2")))
case("alarms", "channel11", ex.page(dict(ex.ALARM, channelId="C11", alarmId="A11")))
for count in (0, 2, 8, 9):
    case("workspace", f"size{count}", dict(ex.READS["workspace"], configured=count, running=max(0, count - 1),
         offline=min(count, 1), scene=dict(ex.SCENE, deviceCount=count), recentOperationIds=[], activeStreams=0))
case("workspace", "unavailable", ex.failure(503, "workspace", next_step="检查实例后重读，不能显示为空场景"), 503)
case("templates", "kinds", ex.page(CASES["template"]["custom"][1],
     dict(templateId="trackCustom", revision=1, builtIn=False, **REQUESTS["createTemplate"]["track"]),
     dict(templateId="faultCustom", revision=1, builtIn=False, **REQUESTS["createTemplate"]["fault"])))


# AC-05. Same physical NVR, two catalog projections and a logout on the first binding only.
dual_channels = [dict(ex.CHANNEL_CONFIG, channelId=f"C{i}", name=f"入口{i}", gbId=f"3402000000131000030{i}")
                 for i in (1, 2)]
grant_a = [dict(channelId="C1", gbId="34020000001310000401")]
grant_b = [dict(channelId=c["channelId"], gbId=c["gbId"]) for c in dual_channels]
upper_list = [dict(peerId="P1", version="2016", grants=grant_a),
              dict(peerId="P2", version="2016", grants=grant_b)]
request("configureDevice", "grants", dict(patch=dict(uppers=upper_list), apply="NOW"))
dual_config = dict(ex.CONFIG, name="双上级", kind="NVR", uppers=upper_list, channels=dual_channels,
                   identity=dict(ex.IDENTITY, model="NVR", serial="NVR-3", mac="02:00:00:00:03:03",
                                 gbId="34020000001180000303", onvifUuid="00000000-0000-4000-8000-000000000303"))
dual_bindings = [dict(ex.BIND, bindingId=f"B{i}", peerId=f"P{i}", gbId=dual_config["identity"]["gbId"],
                      sharedChannels=grants) for i, grants in enumerate((grant_a, grant_b), 1)]
dual_status = dict(ex.STATUS, deviceId="N3", kind="NVR", name="双上级", bindings=dual_bindings,
                   channels=[dict(ex.CHAN, channelId=c["channelId"], activeStreams=int(c["channelId"] == "C2"))
                             for c in dual_channels], sessionIds=["M5"])
case("device", "grants", dict(saved=dual_config, active=dual_config, status=dual_status, **ex.REV))
manual = {k: v for k, v in dual_bindings[0].items() if k not in ("expiresAt", "lastAckAt")}
case("device", "upperAOff", dict(saved=dual_config, active=dual_config, **ex.REV,
     status=dict(dual_status, bindings=[dict(manual, state="MANUAL_OFF", heartbeat="NONE"), dual_bindings[1]])))
for key, binding in zip(("upperA", "upperB"), dual_bindings):
    entries = [dict(target=ref("CHANNEL", grant["channelId"], deviceId="N3", peerId=binding["peerId"],
                              bindingId=binding["bindingId"]), name=dual_channels[i]["name"], online=True,
                    sharedCode=grant["gbId"]) for i, grant in enumerate(binding["sharedChannels"])]
    case("queryResult", key, dict(operationId="op-" + key, type="CATALOG", complete=True, total=len(entries),
                                  entries=entries))
case("session", "upperB", dict(ex.SESSION, sessionId="M5", operationId="op-playB", labId="L5", peerId="P2",
     bindingId="B2", target=ref("CHANNEL", "C2", deviceId="N3"), ssrc="0100000005",
     stages=[dict(stage, observer=p2) if "observer" in stage else stage for stage in ex.SUCCESS]))

# AC-10, AC-11. Imported coordinates work offline. Broadcast has no reverse path.
movement = dict(mode="ROUTE", speedMps=1, repeat="ONCE",
                points=[dict(ex.POINT, altitudeM=0), dict(longitude=121.3, latitude=30.95, altitudeM=0, dwellSeconds=0)])
tracked = dict(ex.CONFIG, track=movement)
case("device", "moving", dict(saved=tracked, active=tracked, **ex.REV,
     status=dict(ex.STATUS, position=movement["points"][0],
                 trajectory=dict(state="DWELLING", mode="ROUTE", pointIndex=0, remainingMs=3000, direction="FORWARD"))))
request("play", "broadcast", dict(media=dict(type="BROADCAST", audio="BUILTIN"), transport="UDP"))
case("session", "broadcast", dict(runId="run1", sessionId="M7", operationId="op-broadcast", sceneId="S1",
     generation=1, target=ex.CHANNEL, type="BROADCAST", source="PROTOCOL", state="ACTIVE", labId="L1",
     direction="PEER_TO_DEVICE", audio="BUILTIN", sender=dict(ex.COUNTERS, levelDbfs=-10),
     receiver=dict(ex.COUNTERS, levelDbfs=-10), receiverObservation="OBSERVED", protocol="GB28181",
     startedAt=ex.T, stages=[ex.stage("SIGNAL"), ex.stage("SEND"), ex.stage("FIRST_PACKET", observer=ex.DEVICE)]))

# AC-18. Imported rows form a separate branch from the generated batch and its identity preview.
inventory = ('rowId,name,templateId,groupId,startNow,overrides\n'
             'ipc,入口,ptz,,false,\n'
             'nvr,录像机,nvr-4,,false,"{""network"":{""mode"":""SHARED_IP"",""sipPort"":5064}}"\n').encode()
request("stageFile", "inventory", dict(purpose="INVENTORY", format="CSV", sha256=sha256(inventory).hexdigest(),
                                        contentBase64=b64encode(inventory).decode()))
case("operation", "inventory", ex.operation("stageFile", targets=[dict(kind="FILE", id="inventoryFile")],
     fileId="inventoryFile", results=[outcome(dict(kind="FILE", id="inventoryFile"))]))
case("retryItems", "failed", dict(ex.plan("retryItems"), planId="plan-failed",
     targets=[ref("TASK", "J0")], warnings=["仅重试原清单第 3 行 i2，不重复创建已成功的第 2 行"]))


# Keep additions separate from the original three review rounds.
register_peer_examples(case, request)
