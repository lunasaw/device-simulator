package io.github.lunasaw.devicesimulator.v2.domain;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.devicesimulator.v2.adapter.DeviceProtocolGateway;
import io.github.lunasaw.devicesimulator.v2.adapter.PeerProtocolGateway;
import io.github.lunasaw.devicesimulator.v2.engine.OperationEngine;
import io.github.lunasaw.devicesimulator.v2.engine.PlanEngine;
import io.github.lunasaw.devicesimulator.v2.engine.RevisionGuard;
import io.github.lunasaw.devicesimulator.v2.http.StrictJson;
import io.github.lunasaw.devicesimulator.v2.http.V2Exception;
import io.github.lunasaw.devicesimulator.v2.store.StagedFileStore;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;

/** Shared physical state: serialized PTZ queue, alarms & deliveries, WGS84 position/track, scoped faults, and archive segments. */
public final class PhysicalStateService {
    @FunctionalInterface
    public interface AlarmObserver {
        void onAlarm(String sceneId, String labId, String opId, String deviceId, String channelId,
                     String alarmId, String action, String type,
                     List<io.github.lunasaw.devicesimulator.v2.adapter.DeviceProtocolGateway.AlarmDeliveryEvidence> deliveries);
    }

    @FunctionalInterface
    public interface LowerAlarmForwarder {
        void forward(String sceneId, String labId, String opId, String deviceId, String channelId,
                     String alarmId, String type, ObjectNode alarm);
    }

    private static final Set<String> ALARM_DELIVERY_STATES =
            Set.of("PENDING", "SENT", "CONFIRMED", "UNCONFIRMED", "FAILED", "SKIPPED");

    private final DeviceService devices;
    private final StagedFileStore files;
    private final Clock clock;
    private final Map<String, Map<String, ObjectNode>> faultsByDevice = new LinkedHashMap<>();
    private final AtomicLong alarmSeq = new AtomicLong();
    private final AtomicLong faultSeq = new AtomicLong();
    private final AtomicLong segSeq = new AtomicLong();
    private volatile PlanEngine plans;
    private volatile AlarmObserver alarmObserver;
    private volatile LowerAlarmForwarder lowerAlarmForwarder;

    public PhysicalStateService(DeviceService devices, StagedFileStore files, Clock clock) {
        this.devices = devices;
        this.files = files;
        this.clock = clock == null ? Clock.systemUTC() : clock;
        this.devices.setFaultAndSessionHooks(this::findActivePowerLossFault, null);
    }

    public void setPlanEngine(PlanEngine plans) { this.plans = plans; }
    public void setAlarmObserver(AlarmObserver observer) { this.alarmObserver = observer; }
    public void setLowerAlarmForwarder(LowerAlarmForwarder forwarder) { this.lowerAlarmForwarder = forwarder; }

    public synchronized void clearAll() {
        faultsByDevice.clear();
    }

    public synchronized String findActivePowerLossFault(String sceneId, String deviceId) {
        Map<String, ObjectNode> map = faultsByDevice.get(sceneId + "/" + deviceId);
        if (map == null) return null;
        for (ObjectNode f : map.values()) {
            if ("ACTIVE".equals(f.path("state").asText()) && "POWER_LOSS".equals(f.path("rule").path("type").asText())) {
                return f.path("faultId").asText();
            }
        }
        return null;
    }

    public ObjectNode ptz(OperationEngine ops, String requestId, String fingerprint,
                          String sceneId, String deviceId, String channelId, ObjectNode body) {
        ObjectNode target = StrictJson.obj().put("kind", "CHANNEL").put("id", channelId).put("sceneId", sceneId).put("deviceId", deviceId);
        return ops.submit(requestId, fingerprint, "ptz", List.of(target), () -> {
            synchronized (devices) {
                DeviceService.DeviceRecord rec = devices.requireRecord(sceneId, deviceId);
                ObjectNode ch = rec.channels.get(channelId);
                if (ch == null) throw V2Exception.notFound("未找到通道: " + channelId);
                if (!ch.has("ptz")) throw V2Exception.unprocessable("UNSUPPORTED", "该通道不支持云台控制", "请选择具备 PTZ 能力的通道");
            }
        }, handle -> {
            applyPtzCommand(sceneId, deviceId, channelId, (ObjectNode) body.path("command"));
            ObjectNode res = StrictJson.obj().put("state", "SUCCEEDED").put("effect", "APPLIED");
            res.set("target", target.deepCopy());
            return OperationEngine.Outcome.succeeded("APPLIED", List.of(res), Map.of("deviceId", deviceId));
        });
    }

    public void applyPtzCommand(String sceneId, String deviceId, String channelId, ObjectNode cmd) {
        synchronized (devices) {
            DeviceService.DeviceRecord rec = devices.requireRecord(sceneId, deviceId);
            ObjectNode ch = rec.channels.get(channelId);
            if (ch == null) throw V2Exception.notFound("未找到通道: " + channelId);
            if (!ch.has("ptz")) throw V2Exception.unprocessable("UNSUPPORTED", "该通道不支持云台控制", "检查通道能力");
            ObjectNode ptz = (ObjectNode) ch.get("ptz");
            ObjectNode pose = (ObjectNode) ptz.get("pose");
            ArrayNode presets = (ArrayNode) ptz.get("presets");
            String action = cmd.path("action").asText();
            switch (action) {
                case "MOVE" -> {
                    double pan = cmd.path("pan").asDouble();
                    double tilt = cmd.path("tilt").asDouble();
                    double zoom = cmd.path("zoom").asDouble();
                    double nextPan = clamp(pose.path("panDeg").asDouble() + pan * 10.0, 0.0, 360.0);
                    double nextTilt = clamp(pose.path("tiltDeg").asDouble() + tilt * 10.0, -90.0, 90.0);
                    double nextZoom = clamp(pose.path("zoom").asDouble() + zoom * 0.5, 1.0, 40.0);
                    pose.put("panDeg", nextPan).put("tiltDeg", nextTilt).put("zoom", nextZoom);
                    String horizontal = pan > 0 ? "RIGHT" : pan < 0 ? "LEFT" : "";
                    String vertical = tilt > 0 ? "UP" : tilt < 0 ? "DOWN" : "";
                    String direction = vertical.isEmpty() ? horizontal
                            : horizontal.isEmpty() ? vertical : vertical + "_" + horizontal;
                    if (direction.isEmpty()) direction = zoom > 0 ? "ZOOM_IN" : zoom < 0 ? "ZOOM_OUT" : "STOP";
                    ptz.put("moving", !"STOP".equals(direction)).put("direction", direction)
                            .put("speed", Math.max(Math.abs(zoom), Math.max(Math.abs(pan), Math.abs(tilt))));
                }
                case "STOP" -> ptz.put("moving", false).put("direction", "STOP").put("speed", 0.0);
                case "GOTO" -> {
                    JsonNode np = cmd.path("pose");
                    pose.put("panDeg", np.path("panDeg").asDouble())
                            .put("tiltDeg", np.path("tiltDeg").asDouble())
                            .put("zoom", np.path("zoom").asDouble());
                    ptz.put("moving", false).put("direction", "STOP").put("speed", 0.0);
                }
                case "SAVE_PRESET" -> {
                    String pid = cmd.path("presetId").asText();
                    String pname = cmd.path("name").asText();
                    for (int i = presets.size() - 1; i >= 0; i--) {
                        if (pid.equals(presets.get(i).path("presetId").asText())) presets.remove(i);
                    }
                    ObjectNode p = StrictJson.obj().put("presetId", pid).put("name", pname);
                    p.set("pose", pose.deepCopy());
                    presets.add(p);
                }
                case "CALL_PRESET" -> {
                    String pid = cmd.path("presetId").asText();
                    JsonNode found = null;
                    for (JsonNode p : presets) if (pid.equals(p.path("presetId").asText())) { found = p; break; }
                    if (found == null) throw V2Exception.notFound("未找到预置位: " + pid);
                    ptz.set("pose", found.path("pose").deepCopy());
                    ptz.put("moving", false).put("direction", "STOP").put("speed", 0.0);
                }
                case "DELETE_PRESET" -> {
                    String pid = cmd.path("presetId").asText();
                    boolean removed = false;
                    for (int i = presets.size() - 1; i >= 0; i--) {
                        if (pid.equals(presets.get(i).path("presetId").asText())) { presets.remove(i); removed = true; }
                    }
                    if (!removed) throw V2Exception.notFound("未找到预置位: " + pid);
                }
                case "CRUISE", "SCAN" -> ptz.put("moving", true).put("direction", action).put("speed", cmd.path("speed").asDouble(0.5));
                default -> throw V2Exception.invalidInput("不支持的 PTZ 动作: " + action, "/command/action");
            }
        }
    }

    public ObjectNode position(OperationEngine ops, String requestId, String fingerprint,
                               String sceneId, String deviceId, ObjectNode body) {
        ObjectNode target = StrictJson.obj().put("kind", "DEVICE").put("id", deviceId).put("sceneId", sceneId);
        return ops.submit(requestId, fingerprint, "position", List.of(target), () -> {
            synchronized (devices) { devices.requireRecord(sceneId, deviceId); }
        }, handle -> {
            synchronized (devices) {
                DeviceService.DeviceRecord rec = devices.requireRecord(sceneId, deviceId);
                rec.position = (ObjectNode) body.path("point").deepCopy();
                rec.trajectory = StrictJson.obj().put("state", "STOPPED").put("mode", "MANUAL").put("pointIndex", 0);
                ObjectNode res = StrictJson.obj().put("state", "SUCCEEDED").put("effect", "APPLIED");
                res.set("target", target.deepCopy());
                return OperationEngine.Outcome.succeeded("APPLIED", List.of(res), Map.of("deviceId", deviceId));
            }
        });
    }

    public ObjectNode trackControl(OperationEngine ops, String requestId, String fingerprint,
                                   String sceneId, String deviceId, ObjectNode body) {
        ObjectNode target = StrictJson.obj().put("kind", "DEVICE").put("id", deviceId).put("sceneId", sceneId);
        return ops.submit(requestId, fingerprint, "track", List.of(target), () -> {
            synchronized (devices) {
                DeviceService.DeviceRecord rec = devices.requireRecord(sceneId, deviceId);
                if (!rec.active.has("track")) throw V2Exception.unprocessable("PRECONDITION", "设备未配置移动轨迹", "请先配置或导入轨迹");
            }
        }, handle -> {
            synchronized (devices) {
                DeviceService.DeviceRecord rec = devices.requireRecord(sceneId, deviceId);
                String action = body.path("action").asText();
                JsonNode pts = rec.active.path("track").path("points");
                String mode = rec.active.path("track").path("mode").asText("FIXED");
                if (rec.trajectory == null) {
                    rec.trajectory = StrictJson.obj().put("state", "STOPPED").put("mode", mode).put("pointIndex", 0);
                } else {
                    rec.trajectory.put("mode", mode);
                }
                switch (action) {
                    case "START" -> {
                        int nextIdx = Math.min(rec.trajectory.path("pointIndex").asInt(0) + (pts.size() > 1 ? 1 : 0), Math.max(0, pts.size() - 1));
                        rec.trajectory.put("state", "MOVING").put("pointIndex", nextIdx);
                        if (pts.size() > nextIdx) rec.position = (ObjectNode) pts.get(nextIdx).deepCopy();
                    }
                    case "PAUSE" -> rec.trajectory.put("state", "PAUSED");
                    case "STOP" -> {
                        rec.trajectory.put("state", "STOPPED").put("pointIndex", 0);
                        if (pts.size() > 0) rec.position = (ObjectNode) pts.get(0).deepCopy();
                    }
                    default -> throw V2Exception.invalidInput("无效轨迹动作: " + action, "/action");
                }
                ObjectNode res = StrictJson.obj().put("state", "SUCCEEDED").put("effect", "APPLIED");
                res.set("target", target.deepCopy());
                return OperationEngine.Outcome.succeeded("APPLIED", List.of(res), Map.of("deviceId", deviceId));
            }
        });
    }

    public ObjectNode previewImportTrack(String sceneId, String deviceId, Long ifMatch, ObjectNode body, String bodyFp) {
        synchronized (devices) {
            DeviceService.DeviceRecord rec = devices.requireRecord(sceneId, deviceId);
            RevisionGuard.requireMatch(ifMatch, rec.revision, StrictJson::arr);
            parseTrackFile(body.path("fileId").asText());
            ObjectNode target = StrictJson.obj().put("kind", "DEVICE").put("id", deviceId).put("sceneId", sceneId);
            ObjectNode rev = StrictJson.obj().put("revision", rec.revision);
            rev.set("target", target.deepCopy());
            return plans.create("importTrack", bodyFp, "imptrack:" + sceneId + ":" + deviceId + ":" + rec.revision + ":" + body.path("fileId").asText(),
                    true, false, false, List.of(target), List.of(), StrictJson.arr(), List.of(), List.of(),
                    List.of(), List.of(rev), "IMMEDIATE", false, null);
        }
    }

    public ObjectNode executeImportTrack(OperationEngine ops, String requestId, String fingerprint,
                                         String sceneId, String deviceId, Long ifMatch, String planId, ObjectNode body) {
        ObjectNode target = StrictJson.obj().put("kind", "DEVICE").put("id", deviceId).put("sceneId", sceneId);
        return ops.submit(requestId, fingerprint, "importTrack", List.of(target), () -> {
            synchronized (devices) {
                DeviceService.DeviceRecord rec = devices.requireRecord(sceneId, deviceId);
                RevisionGuard.requireMatch(ifMatch, rec.revision, StrictJson::arr);
                plans.verify(planId, "importTrack", fingerprint,
                        "imptrack:" + sceneId + ":" + deviceId + ":" + rec.revision + ":" + body.path("fileId").asText(), false);
                parseTrackFile(body.path("fileId").asText());
            }
        }, handle -> {
            ObjectNode track = parseTrackFile(body.path("fileId").asText());
            synchronized (devices) {
                DeviceService.DeviceRecord rec = devices.requireRecord(sceneId, deviceId);
                rec.saved.set("track", track.deepCopy());
                rec.active.set("track", track.deepCopy());
                rec.revision++;
                rec.activeRevision = rec.revision;
                rec.position = (ObjectNode) track.path("points").get(0).deepCopy();
                rec.trajectory = StrictJson.obj().put("state", "STOPPED")
                        .put("mode", track.path("mode").asText("FIXED"))
                        .put("pointIndex", 0);
                devices.persistDeviceLocked(rec);
                ObjectNode res = StrictJson.obj().put("state", "SUCCEEDED").put("effect", "APPLIED");
                res.set("target", target.deepCopy());
                return OperationEngine.Outcome.succeeded("APPLIED", List.of(res), Map.of("deviceId", deviceId));
            }
        });
    }

    private ObjectNode parseTrackFile(String fileId) {
        var meta = files.metaStaged(fileId);
        byte[] raw = files.readStaged(fileId, "TRACK");
        if ("JSON".equals(meta.format())) {
            return StrictJson.parseRequestObject(raw, StagedFileStore.MAX_DECODED_BYTES);
        }
        String text = StrictJson.decodeUtf8Strict(raw).replaceFirst("^\uFEFF", "");
        String[] lines = text.split("\\r?\\n");
        if (lines.length < 2 || !"longitude,latitude,altitudeM,dwellSeconds".equals(lines[0].strip())) {
            throw V2Exception.invalidInput("轨迹 CSV 表头必须为 longitude,latitude,altitudeM,dwellSeconds", "/fileId");
        }
        ObjectNode track = StrictJson.obj().put("mode", "ROUTE").put("speedMps", 1.0).put("repeat", "ONCE");
        ArrayNode pts = track.putArray("points");
        for (int i = 1; i < lines.length; i++) {
            if (lines[i].isBlank()) continue;
            String[] cols = lines[i].split(",", -1);
            if (cols.length != 4) throw V2Exception.invalidInput("CSV 第 " + (i + 1) + " 行列数错误", "row:" + (i + 1));
            double lon = Double.parseDouble(cols[0].strip());
            double lat = Double.parseDouble(cols[1].strip());
            if (lon < -180 || lon > 180 || lat < -90 || lat > 90) {
                throw V2Exception.invalidInput("CSV 第 " + (i + 1) + " 行经纬度越界", "row:" + (i + 1));
            }
            ObjectNode p = StrictJson.obj().put("longitude", lon).put("latitude", lat);
            if (!cols[2].isBlank()) p.put("altitudeM", Double.parseDouble(cols[2].strip()));
            p.put("dwellSeconds", cols[3].isBlank() ? 0 : Integer.parseInt(cols[3].strip()));
            pts.add(p);
        }
        if (pts.size() < 2) throw V2Exception.invalidInput("路线轨迹至少需要 2 个坐标点", "/fileId");
        return track;
    }

    public List<ObjectNode> listAlarms(String sceneId, String deviceId, String channelId) {
        var alarms = alarmHistory(sceneId, deviceId, channelId);
        // DS2Alarm exposes the last state change only. Keep event time internal to GB history.
        alarms.forEach(item -> item.remove("triggeredAt"));
        return alarms;
    }

    private void clearAlarm(ObjectNode alarm) {
        if (!alarm.has("triggeredAt") && alarm.has("changedAt")) alarm.set("triggeredAt", alarm.get("changedAt"));
        alarm.put("state", "CLEARED").put("changedAt", StrictJson.formatUtc(clock.instant()));
    }

    public List<ObjectNode> alarmHistory(String sceneId, String deviceId, String channelId) {
        synchronized (devices) {
            DeviceService.DeviceRecord rec = devices.requireRecord(sceneId, deviceId);
            if (!rec.channels.containsKey(channelId)) throw V2Exception.notFound("未找到通道: " + channelId);
            return rec.alarmsByChannel.getOrDefault(channelId, List.of()).stream().map(ObjectNode::deepCopy).toList();
        }
    }

    public ObjectNode alarm(OperationEngine ops, String requestId, String fingerprint,
                            String sceneId, String deviceId, String channelId, ObjectNode body) {
        ObjectNode target = StrictJson.obj().put("kind", "CHANNEL").put("id", channelId).put("sceneId", sceneId).put("deviceId", deviceId);
        return ops.submit(requestId, fingerprint, "alarm", List.of(target), () -> {
            synchronized (devices) {
                DeviceService.DeviceRecord rec = devices.requireRecord(sceneId, deviceId);
                if (!rec.channels.containsKey(channelId)) throw V2Exception.notFound("未找到通道: " + channelId);
                if ("CLEAR".equals(body.path("action").asText())) {
                    String aid = body.path("alarmId").asText();
                    boolean found = rec.alarmsByChannel.getOrDefault(channelId, List.of()).stream()
                            .anyMatch(a -> aid.equals(a.path("alarmId").asText()));
                    if (!found) throw V2Exception.notFound("该通道未找到已触发的报警: " + aid);
                }
            }
        }, handle -> {
            String alarmId;
            String action = body.path("action").asText();
            String alarmType = body.path("type").asText("");
            String labId = body.hasNonNull("labId") ? body.path("labId").asText(null) : null;
            ObjectNode triggeredAlarm = null;
            List<DeviceProtocolGateway.AlarmDeliveryEvidence> deliveryEvidence = new ArrayList<>();
            synchronized (devices) {
                DeviceService.DeviceRecord rec = devices.requireRecord(sceneId, deviceId);
                List<ObjectNode> list = rec.alarmsByChannel.computeIfAbsent(channelId, k -> new ArrayList<>());
                if ("TRIGGER".equals(action)) {
                    alarmId = "AL" + alarmSeq.incrementAndGet();
                    ObjectNode al = StrictJson.obj()
                            .put("alarmId", alarmId)
                            .put("channelId", channelId)
                            .put("type", alarmType)
                            .put("state", "ACTIVE")
                            .put("changedAt", StrictJson.formatUtc(clock.instant()));
                    ArrayNode delivs = al.putArray("deliveries");
                    Map<String, ObjectNode> eligibleByPeer = eligibleAlarmBindingsLocked(rec, sceneId, deviceId, channelId);
                    var detailed = devices.deviceGateway().deliverAlarmDetailed(
                            sceneId, deviceId, channelId, al.deepCopy(), copySnapshots(eligibleByPeer.values()));
                    if (detailed != null) {
                        Set<String> seenPeers = new HashSet<>();
                        for (var ev : detailed) {
                            if (ev == null) continue;
                            String peerId = ev.peerId();
                            ObjectNode expected = peerId == null ? null : eligibleByPeer.get(peerId);
                            if (expected == null
                                    || ev.bindingId() == null
                                    || !ev.bindingId().equals(expected.path("bindingId").asText())
                                    || !"GB28181".equals(ev.protocol())
                                    || ev.state() == null
                                    || !ALARM_DELIVERY_STATES.contains(ev.state())
                                    || (ev.sentAt() != null && !isValidUtcTimestamp(ev.sentAt()))
                                    || !seenPeers.add(peerId)) {
                                continue;
                            }
                            ObjectNode d = StrictJson.obj()
                                    .put("protocol", ev.protocol())
                                    .put("state", ev.state());
                            if (ev.sentAt() != null) d.put("sentAt", ev.sentAt());
                            d.set("target", StrictJson.obj().put("kind", "PEER").put("id", peerId).put("sceneId", sceneId));
                            delivs.add(d);
                            deliveryEvidence.add(ev);
                        }
                    } else {
                        List<ObjectNode> gwDeliveries = devices.deviceGateway().deliverAlarm(
                                sceneId, deviceId, channelId, al.deepCopy(), copySnapshots(eligibleByPeer.values()));
                        if (gwDeliveries != null) {
                            Set<String> seenPeers = new HashSet<>();
                            for (ObjectNode raw : gwDeliveries) {
                                if (raw == null) continue;
                                JsonNode tgt = raw.path("target");
                                String peerId = tgt.path("id").asText("");
                                ObjectNode expected = eligibleByPeer.get(peerId);
                                String protocol = raw.path("protocol").asText("");
                                String state = raw.path("state").asText("");
                                JsonNode sentAtNode = raw.get("sentAt");
                                String sentAt = sentAtNode == null ? null : (sentAtNode.isTextual() ? sentAtNode.asText() : "");
                                if (!tgt.isObject()
                                        || !"PEER".equals(tgt.path("kind").asText(""))
                                        || !sceneId.equals(tgt.path("sceneId").asText(""))
                                        || expected == null
                                        || (tgt.has("bindingId") && !expected.path("bindingId").asText().equals(tgt.path("bindingId").asText("")))
                                        || !"GB28181".equals(protocol)
                                        || !ALARM_DELIVERY_STATES.contains(state)
                                        || (sentAtNode != null && !isValidUtcTimestamp(sentAt))
                                        || !seenPeers.add(peerId)) {
                                    continue;
                                }
                                ObjectNode d = StrictJson.obj()
                                        .put("protocol", protocol)
                                        .put("state", state);
                                if (sentAt != null) d.put("sentAt", sentAt);
                                d.set("target", StrictJson.obj().put("kind", "PEER").put("id", peerId).put("sceneId", sceneId));
                                delivs.add(d);
                                deliveryEvidence.add(new DeviceProtocolGateway.AlarmDeliveryEvidence(
                                        peerId, expected.path("bindingId").asText(""), protocol,
                                        state, null, 0L, null, sentAt));
                            }
                        }
                    }
                    list.add(al);
                    triggeredAlarm = al.deepCopy();
                } else {
                    alarmId = body.path("alarmId").asText();
                    for (ObjectNode al : list) {
                        if (alarmId.equals(al.path("alarmId").asText())) {
                            if (alarmType.isBlank()) alarmType = al.path("type").asText("ALARM");
                            clearAlarm(al);
                        }
                    }
                    devices.deviceGateway().onPhysicalChange(deviceId, "alarm", channelId,
                            StrictJson.obj().put("alarmId", alarmId).put("state", "CLEARED"));
                }
                AlarmObserver obs = this.alarmObserver;
                if (obs != null) {
                    String type = alarmType;
                    var observed = List.copyOf(deliveryEvidence);
                    ops.afterWork(() -> obs.onAlarm(sceneId, labId, handle.operationId(), deviceId, channelId,
                            alarmId, action, type, observed));
                }
            }
            LowerAlarmForwarder fwd = this.lowerAlarmForwarder;
            if (triggeredAlarm != null && fwd != null) {
                fwd.forward(sceneId, labId, handle.operationId(), deviceId, channelId, alarmId, alarmType, triggeredAlarm);
            }
            ObjectNode res = StrictJson.obj().put("state", "SUCCEEDED").put("effect", "APPLIED");
            res.set("target", StrictJson.obj().put("kind", "ALARM").put("id", alarmId)
                    .put("sceneId", sceneId).put("deviceId", deviceId).put("channelId", channelId));
            return OperationEngine.Outcome.succeeded("APPLIED", List.of(res), Map.of("alarmId", alarmId, "deviceId", deviceId));
        });
    }

    public synchronized boolean isFaultActiveByDeviceId(String deviceId, String channelId, String faultType) {
        for (var entry : faultsByDevice.entrySet()) {
            if (!entry.getKey().endsWith("/" + deviceId)) continue;
            for (ObjectNode f : entry.getValue().values()) {
                if (!"ACTIVE".equals(f.path("state").asText())) continue;
                if (!faultType.equals(f.path("rule").path("type").asText())) continue;
                JsonNode ft = f.path("target");
                if (channelId == null || !ft.has("channelId") || channelId.equals(ft.path("channelId").asText())) {
                    return true;
                }
            }
        }
        return false;
    }

    public synchronized List<ObjectNode> listFaults(String sceneId, String deviceId) {
        devices.requireRecord(sceneId, deviceId);
        return faultsByDevice.getOrDefault(sceneId + "/" + deviceId, Map.of()).values().stream()
                .map(ObjectNode::deepCopy).toList();
    }

    public ObjectNode previewInjectFault(String sceneId, String deviceId, ObjectNode body, String bodyFp) {
        synchronized (devices) { devices.requireRecord(sceneId, deviceId); }
        ObjectNode target = StrictJson.obj().put("kind", "DEVICE").put("id", deviceId).put("sceneId", sceneId);
        PlanEngine pe = this.plans;
        if (pe == null) {
            return StrictJson.obj().put("planId", "plan-fault-local").put("executable", true);
        }
        return pe.create("injectFault", bodyFp, "fault:" + sceneId + ":" + deviceId + ":" + bodyFp,
                true, false, false, List.of(target), List.of(), StrictJson.arr(), List.of(), List.of(),
                List.of(), List.of(), "IMMEDIATE", false, null);
    }

    public ObjectNode executeInjectFault(OperationEngine ops, String requestId, String fingerprint,
                                         String sceneId, String deviceId, String planId, ObjectNode body) {
        ObjectNode target = StrictJson.obj().put("kind", "DEVICE").put("id", deviceId).put("sceneId", sceneId);
        return ops.submit(requestId, fingerprint, "injectFault", List.of(target), () -> {
            synchronized (devices) { devices.requireRecord(sceneId, deviceId); }
            if (plans != null) {
                plans.verify(planId, "injectFault", fingerprint, "fault:" + sceneId + ":" + deviceId + ":" + PlanEngine.resolveBodyFp(fingerprint), false);
            }
        }, handle -> {
            synchronized (this) {
                String faultId = "FL" + faultSeq.incrementAndGet();
                JsonNode fTarget = body.path("target");
                JsonNode fRule = body.path("rule");
                String fType = fRule.path("type").asText();
                ObjectNode fault = StrictJson.obj()
                        .put("faultId", faultId)
                        .put("deviceId", deviceId)
                        .put("state", "ACTIVE")
                        .put("startedAt", StrictJson.formatUtc(clock.instant()));
                fault.set("target", fTarget.deepCopy());
                fault.set("rule", fRule.deepCopy());
                ArrayNode aff = fault.putArray("affected");
                aff.add(target.deepCopy());
                if (fRule.has("durationSeconds")) {
                    fault.put("remainingMs", fRule.path("durationSeconds").asLong() * 1000L);
                }
                faultsByDevice.computeIfAbsent(sceneId + "/" + deviceId, k -> new LinkedHashMap<>()).put(faultId, fault);
                synchronized (devices) {
                    DeviceService.DeviceRecord rec = devices.requireRecord(sceneId, deviceId);
                    rec.activeFaultIds.add(faultId);
                    switch (fType) {
                        case "POWER_LOSS" -> devices.setPowerAndNetwork(sceneId, deviceId, "LOST", null);
                        case "NETWORK_LOSS" -> devices.setPowerAndNetwork(sceneId, deviceId, null, "DOWN");
                        case "STORAGE_ERROR" -> devices.setStorageHealth(sceneId, deviceId, "ERROR");
                        case "HEARTBEAT_PAUSE" -> {
                            if (fTarget.has("bindingId")) {
                                devices.setBindingHeartbeat(sceneId, deviceId, fTarget.path("bindingId").asText(), "PAUSED");
                            }
                        }
                        default -> {}
                    }
                    String fCh = fTarget.has("channelId") ? fTarget.path("channelId").asText() : null;
                    devices.deviceGateway().onPhysicalChange(deviceId, "fault", fCh,
                            StrictJson.obj().put("type", fType).put("active", true));
                }
                ObjectNode res = StrictJson.obj().put("state", "SUCCEEDED").put("effect", "APPLIED");
                res.set("target", StrictJson.obj().put("kind", "FAULT").put("id", faultId).put("sceneId", sceneId).put("deviceId", deviceId));
                return OperationEngine.Outcome.succeeded("APPLIED", List.of(res), Map.of("faultId", faultId, "deviceId", deviceId));
            }
        });
    }

    public ObjectNode recoverFault(OperationEngine ops, String requestId, String fingerprint,
                                   String sceneId, String deviceId, String faultId) {
        ObjectNode target = StrictJson.obj().put("kind", "FAULT").put("id", faultId).put("sceneId", sceneId).put("deviceId", deviceId);
        return ops.submit(requestId, fingerprint, "recoverFault", List.of(target), () -> {
            synchronized (this) {
                Map<String, ObjectNode> map = faultsByDevice.get(sceneId + "/" + deviceId);
                if (map == null || !map.containsKey(faultId)) throw V2Exception.notFound("未找到故障记录: " + faultId);
            }
        }, handle -> {
            synchronized (this) {
                ObjectNode fault = faultsByDevice.get(sceneId + "/" + deviceId).get(faultId);
                fault.put("state", "RECOVERED").put("recoveredAt", StrictJson.formatUtc(clock.instant()));
                fault.remove("remainingMs");
                String fType = fault.path("rule").path("type").asText();
                synchronized (devices) {
                    DeviceService.DeviceRecord rec = devices.requireRecord(sceneId, deviceId);
                    rec.activeFaultIds.remove(faultId);
                    if ("POWER_LOSS".equals(fType)) devices.setPowerAndNetwork(sceneId, deviceId, "OFF", null);
                    else if ("NETWORK_LOSS".equals(fType)) devices.setPowerAndNetwork(sceneId, deviceId, null, "UP");
                    else if ("STORAGE_ERROR".equals(fType)) devices.setStorageHealth(sceneId, deviceId, "HEALTHY");
                    else if ("HEARTBEAT_PAUSE".equals(fType) && fault.path("target").has("bindingId")) {
                        devices.setBindingHeartbeat(sceneId, deviceId, fault.path("target").path("bindingId").asText(), "FRESH");
                    }
                    String fCh = fault.path("target").has("channelId") ? fault.path("target").path("channelId").asText() : null;
                    devices.deviceGateway().onPhysicalChange(deviceId, "fault", fCh,
                            StrictJson.obj().put("type", fType).put("active", false));
                }
                ObjectNode res = StrictJson.obj().put("state", "SUCCEEDED").put("effect", "APPLIED");
                res.set("target", target.deepCopy());
                return OperationEngine.Outcome.succeeded("APPLIED", List.of(res), Map.of("faultId", faultId, "deviceId", deviceId));
            }
        });
    }

    /** Compute merged archive windows minus gaps intersected with [from, to). */
    public boolean record(String sceneId, String deviceId, String channelId, boolean start) {
        synchronized (devices) {
            DeviceService.DeviceRecord rec = devices.requireRecord(sceneId, deviceId);
            ObjectNode channel = rec.channels.get(channelId);
            if (channel == null) return false;
            if (!start) {
                rec.finishRecording(channelId, clock.instant());
                return true;
            }
            JsonNode archive = rec.active.path("archive");
            if (!channel.path("online").asBoolean() || !archive.path("enabled").asBoolean()
                    || !"HEALTHY".equals(archive.path("health").asText("HEALTHY"))) return false;
            rec.recordingStarts.putIfAbsent(channelId, clock.instant());
            channel.put("recording", true);
            return true;
        }
    }

    /** A reset acknowledges the selected active alarms, preserving queryable history. */
    public void resetAlarms(String sceneId, String deviceId, String channelId, Set<String> alarmIds) {
        synchronized (devices) {
            var rec = devices.requireRecord(sceneId, deviceId);
            for (var alarm : rec.alarmsByChannel.getOrDefault(channelId, List.of())) {
                String id = alarm.path("alarmId").asText();
                if (!alarmIds.contains(id) || !"ACTIVE".equals(alarm.path("state").asText())) continue;
                clearAlarm(alarm);
                devices.deviceGateway().onPhysicalChange(deviceId, "alarm", channelId,
                        StrictJson.obj().put("alarmId", id).put("state", "CLEARED"));
            }
        }
    }

    public List<ObjectNode> segments(String sceneId, String deviceId, String channelId, String fromStr, String toStr) {
        Instant reqStart = Instant.parse(fromStr);
        Instant reqEnd = Instant.parse(toStr);
        if (!reqStart.isBefore(reqEnd)) {
            throw V2Exception.invalidInput("查询时间窗开始必须严格早于结束", "/from");
        }
        JsonNode archive;
        List<long[]> windows = new ArrayList<>();
        synchronized (devices) {
            DeviceService.DeviceRecord rec = devices.requireRecord(sceneId, deviceId);
            if (!rec.channels.containsKey(channelId)) throw V2Exception.notFound("未找到通道: " + channelId);
            archive = rec.active.path("archive").deepCopy();
            for (var clip : rec.recordings.getOrDefault(channelId, List.of())) {
                windows.add(new long[]{clip.start().toEpochMilli(), clip.end().toEpochMilli()});
            }
            Instant start = rec.recordingStarts.get(channelId);
            if (start != null) windows.add(new long[]{start.toEpochMilli(), clock.millis()});
        }
        if (!archive.path("enabled").asBoolean(false)) return List.of();

        for (JsonNode w : archive.path("windows")) {
            long s = Instant.parse(w.path("start").asText()).toEpochMilli();
            long e = Instant.parse(w.path("end").asText()).toEpochMilli();
            if (s < e) windows.add(new long[]{s, e});
        }
        windows.sort(Comparator.comparingLong(a -> a[0]));
        List<long[]> merged = new ArrayList<>();
        for (long[] w : windows) {
            if (merged.isEmpty() || merged.get(merged.size() - 1)[1] < w[0]) merged.add(w);
            else merged.get(merged.size() - 1)[1] = Math.max(merged.get(merged.size() - 1)[1], w[1]);
        }

        // Subtract gaps
        List<long[]> available = merged;
        for (JsonNode g : archive.path("gaps")) {
            long gs = Instant.parse(g.path("start").asText()).toEpochMilli();
            long ge = Instant.parse(g.path("end").asText()).toEpochMilli();
            List<long[]> next = new ArrayList<>();
            for (long[] seg : available) {
                if (ge <= seg[0] || gs >= seg[1]) next.add(seg);
                else {
                    if (seg[0] < gs) next.add(new long[]{seg[0], gs});
                    if (ge < seg[1]) next.add(new long[]{ge, seg[1]});
                }
            }
            available = next;
        }

        long qStart = reqStart.toEpochMilli(), qEnd = reqEnd.toEpochMilli();
        List<ObjectNode> out = new ArrayList<>();
        for (long[] seg : available) {
            long s = Math.max(seg[0], qStart);
            long e = Math.min(seg[1], qEnd);
            if (s < e) {
                long secs = Math.max(1, (e - s) / 1000);
                ObjectNode item = StrictJson.obj()
                        .put("segmentId", "SEG-" + segSeq.incrementAndGet())
                        .put("channelId", channelId)
                        .put("simulated", true)
                        .put("bytes", secs * 128_000L);
                item.set("window", StrictJson.obj()
                        .put("start", StrictJson.formatUtc(Instant.ofEpochMilli(s)))
                        .put("end", StrictJson.formatUtc(Instant.ofEpochMilli(e))));
                out.add(item);
            }
        }
        return out;
    }

    private Map<String, ObjectNode> eligibleAlarmBindingsLocked(DeviceService.DeviceRecord rec,
                                                                String sceneId, String deviceId, String channelId) {
        Map<String, ObjectNode> eligible = new LinkedHashMap<>();
        if (!"READY".equals(rec.gbState)) return eligible;
        for (ObjectNode b : rec.bindingsByPeer.values()) {
            String peerId = b.path("peerId").asText("");
            String bindingId = b.path("bindingId").asText("");
            if (peerId.isBlank() || bindingId.isBlank()) continue;
            if (!"REGISTERED".equals(b.path("state").asText())) continue;
            if (b.path("generation").asLong(-1L) != rec.generation) continue;
            if (!devices.isChannelGrantedToPeer(sceneId, deviceId, peerId, channelId)) continue;
            var grant = PeerProtocolGateway.ChannelGrant.resolve(
                    devices.grantedChannelsForPeer(sceneId, deviceId, peerId),
                    b.path("gbId").asText(""), channelId, null);
            if (grant == null) continue;
            eligible.put(peerId, b.deepCopy());
        }
        return eligible;
    }

    private static List<ObjectNode> copySnapshots(Collection<ObjectNode> snapshots) {
        if (snapshots.isEmpty()) return List.of();
        List<ObjectNode> copy = new ArrayList<>(snapshots.size());
        for (ObjectNode n : snapshots) copy.add(n.deepCopy());
        return copy;
    }

    private static boolean isValidUtcTimestamp(String value) {
        if (value == null || value.isBlank() || !value.endsWith("Z")) return false;
        try {
            Instant.parse(value);
            return true;
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    private static double clamp(double v, double lo, double hi) {
        return Math.max(lo, Math.min(hi, v));
    }
}
