"""DS2 rc.4 synthetic branches. Each selector denotes a single immutable observation."""
import examples as ex


def register(case, request):
    def peer(key, **values):
        return dict(kind="PEER", id=key, sceneId="S1", **values)

    lease = dict(leaseId="lease3", upperGeneration=3, runId="run1")
    temp = peer("temp3", generation=3)
    upper = dict(ex.POLICY, realm="3402000000", authMode="DIGEST", registrationPolicy="ALLOWLIST",
                 allowlistRef="office")
    local = dict(ip="127.0.0.1", port=5060)
    request("createPeer", "protectedUpper", upper)
    request("createPeer", "anonymousUpper", dict(ex.POLICY, authMode="NONE", registrationPolicy="OPEN"))
    request("configurePeer", "clearPassword", dict(config=dict(upper, clearPassword=True, credentialRef="owner"),
                                                    apply="LATER"))
    request("createPeer", "directGb", dict(name="外部上级", role="GB_UPPER", source="EXTERNAL",
                                            gbId=upper["gbId"], address=dict(local, port=5061), transport="TCP"))
    request("createPeer", "twoUppers", dict(name="本地下级", role="GB_LOWER", source="LOCAL", realm="3402000000",
            sharedSources=[dict(deviceId="D7", sourceChannelId="C1", channelId="hall", gbId=ex.CODE)],
            uppers=[dict(peerId="P1", grants=[dict(channelId="hall", gbId="34020000001310000009")]),
                    dict(peerId="P2", grants=[])]))
    request("createPeer", "externalOnvif", dict(name="外部 IPC", role="ONVIF_DEVICE", source="EXTERNAL",
            address=dict(ip="127.0.0.1", port=8080, scheme="HTTP", path="/onvif/device_service"), profiles=["S"]))
    request("createPeer", "saveLease", dict(name="接入设备", role="GB_DEVICE", source="EXTERNAL", upperPeerId="P1",
            gbId=ex.IDENTITY["gbId"], registrationRef=dict(target=temp, **lease)))
    ready = dict(upper, passwordConfigured=True, credentialReady=True)
    pending = dict(upper, credentialRef="owner", passwordConfigured=False, credentialReady=True)
    status = dict(ex.PEER_STATE, listenAddress=local, advertisedAddress=local, transport="UDP", generation=3,
                  passwordConfigured=True, credentialReady=True, registeredCount=1, channelCount=1,
                  lastHeartbeatAt=ex.T, lastInteractionAt=ex.T1, alarmCount=2)
    case("peer", "pendingCredential", dict(active=ready, saved=pending, status=status,
         revision=3, activeRevision=2, applyState="PENDING"))
    case("peers", "upper", ex.page(status))

    # The lease is a temporary target, never a sixth role or a persistent device.
    address = dict(ip="127.0.0.1", port=5064)
    registration = dict(target=temp, state=dict(ex.BIND, bindingId="B3", generation=3, sharedChannels=[],
                        leaseId="lease3", transport="UDP"), authenticated=False, channelCount=0,
                        upperPeerId="P1", deviceGbId=ex.IDENTITY["gbId"], remoteAddress=address,
                        transport="UDP", expiresAt=ex.END, lastHeartbeatAt=ex.T, alarmCount=2,
                        origin="DYNAMIC_EXTERNAL", **lease)
    case("registrations", "unresolved", ex.page(registration))
    entry = dict(target=dict(kind="CHANNEL", sceneId="S1", peerId="P7", id="hall", channelId="hall"),
                 name="入口", sharedCode=ex.CODE, online=True)
    saved = dict(registration, target=peer("P7"), resolvedRole="GB_DEVICE", origin="EXTERNAL_PEER",
                 channelCount=1, catalogComplete=True, catalogChannels=[entry])
    case("registrations", "saved", ex.page(saved))
    case("registrations", "expiredLease", ex.page(dict(saved, state=dict(saved["state"], state="EXPIRED",
         heartbeat="STALE", expiresAt=ex.T1), expiresAt=ex.T1, catalogComplete=False, catalogChannels=[], channelCount=0)))

    for key, managed, controller in (("C1", ex.DEVICE, ex.PEER), ("C2", ex.DEVICE, peer("P2")),
                                     ("C3", temp, ex.PEER), ("C4", peer("Lower"), ex.PEER),
                                     ("C5", peer("Lower"), peer("P2")), ("C6", peer("RemoteLower"), ex.PEER),
                                     ("C7a", ex.DEVICE, peer("Client")), ("C7b", peer("Camera"), peer("Client")),
                                     ("C8", ex.DEVICE, peer("Vms"))):
        onvif = key in ("C7a", "C7b", "C8")
        pair = dict(protocol="ONVIF" if onvif else "GB28181",
                    initiator=controller if onvif else managed, responder=managed if onvif else controller)
        if key == "C3":
            pair.update(managedRole="GB_DEVICE", leaseId="lease3")
        elif key == "C7b":
            pair.update(channelId="video", profileToken="hall-main")
        view = dict(ex.LAB, pair=pair, labId="lab-" + key, viewId="view-" + key, sessionIds=[],
                    externalView="UNSELECTED" if key in ("C2", "C5", "C8") else "NOT_APPLICABLE")
        if key == "C3":
            view.update(**lease, origin="DYNAMIC_EXTERNAL", resolvedRole="GB_DEVICE", bindingId="B3")
        request("openLab", key, dict(pair=pair, viewId=view["viewId"]))
        case("labView", key, view)
    partial = ex.issue("TIMEOUT", "仅收到第一批目录", "BUSINESS", True, "按当前租约重新查询，不能混入迟到批次")
    case("queryResult", "missingBatch", dict(operationId="op-partial", type="CATALOG", complete=False, total=2,
                                            entries=[entry], issue=partial, leaseId="lease3", upperGeneration=3))
    case("queryResult", "confirmedEmpty", dict(operationId="op-zero", type="CATALOG", complete=True, total=0,
                                              entries=[], leaseId="lease3", upperGeneration=3))
    session = {key: value for key, value in ex.SESSION.items() if key not in ("labId", "receiver")}
    inbound = dict(session, sessionId="in-1", operationId="op-in-1", peerId="P2", bindingId="B2",
                   initiatedBy="EXTERNAL_INBOUND", mediaEngine="BUILTIN", receiverObservation="UNAVAILABLE",
                   stages=ex.UNKNOWN)
    operation = ex.operation("inboundInvite", operationId=inbound["operationId"], requestId="in-req-1",
                             sessionId=inbound["sessionId"], initiatedBy=inbound["initiatedBy"],
                             mediaEngine="BUILTIN", state="UNCONFIRMED", stages=ex.UNKNOWN)
    case("session", "inbound", inbound)
    case("operation", "inbound", operation)
    case("byRequest", "inbound", operation)
    for label, mode in (("tcpPassive", "TCP_PASSIVE"), ("tcpActive", "TCP_ACTIVE")):
        request("play", label, dict(media=dict(type="LIVE"), mediaEngine="ZLM", transport=mode))
        case("session", label, dict(ex.SESSION, sessionId=label, operationId="op-" + label, transport="TCP",
             tcpMode=mode, mediaEngine="ZLM", receiver=ex.COUNTERS, initiatedBy="LOCAL_CONTROLLER",
             stages=ex.SUCCESS[:3] + [ex.stage("DECODE", "UNCONFIRMED"), ex.stage("PRESENT", "UNCONFIRMED")]))
    demux = dict(runId="run1", sceneId="S1", generation=1, sessionId="M1", operationId="op-play",
                 actor=ex.CHANNEL, recipient=ex.PEER, observation="CONFIRMED", protocol="RTP", at=ex.T1,
                 elapsedMs=92, evidenceId="E82", seq=82, message="PS elementary stream", checkpoint="DEMUX",
                 fields=[dict(key="codec", value="H264"), dict(key="completeAccessUnits", value="1")])
    decode = {key: value for key, value in demux.items() if key != "checkpoint"}
    decode.update(elapsedMs=112, evidenceId="E83", seq=83, message="decoded frame", phase="DECODE",
                  decoder="fixture-decoder", fields=[dict(key="decodedFrames", value="1")])
    case("timeline", "decoder", dict(ex.READS["timeline"], items=[demux, decode], lastSeq=83, nextAfter=83))
    case("preview", "releasedReader", dict(previewId="V8", viewId="V1", labId="L1", state="RELEASED",
         source=dict(source="RECEIVER", sessionId="M1"), expiresAt=ex.T1))
    for action, key, code, reason, status in (
            ("openLab", "role", "ROLE_MISMATCH", "配对方向或协议角色不匹配", 422),
            ("openLab", "staleLease", "EXPIRED", "旧代租约已失效", 410),
            ("query", "externalControl", "ROLE_MISMATCH", "外部主控仅支持被动观测", 422),
            ("remotePtz", "noShare", "NOT_SHARED", "该上级未获此通道权限", 403),
            ("play", "noChannel", "PRECONDITION", "请选择已授权的有效通道", 422),
            ("play", "ambiguousTcp", "UNSUPPORTED", "请选择 TCP_PASSIVE 或 TCP_ACTIVE", 422),
            ("createPeer", "addressDenied", "TARGET_DENIED", "此地址未获部署授权", 403)):
        case(action, key, ex.failure(status, action, code, reason), status)
