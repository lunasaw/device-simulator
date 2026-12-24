package io.github.lunasaw.devicesimulator.v2.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.devicesimulator.v2.domain.DeviceService;
import io.github.lunasaw.devicesimulator.v2.http.CursorCodec;
import io.github.lunasaw.devicesimulator.v2.http.StrictJson;
import io.github.lunasaw.devicesimulator.v2.http.V2Exception;
import io.github.lunasaw.devicesimulator.v2.lab.LabService;
import io.github.lunasaw.devicesimulator.v2.peer.PeerService;

import java.util.ArrayList;
import java.util.List;

/** M7 Runtime Center: runtime overview, port inventory, active streams, and redacted logs. */
public final class RuntimeCenterService {
    private final InstanceRuntime runtime;
    private final ResourceRegistry ports;
    private final DeviceService devices;
    private final PeerService peers;
    private final LabService labs;
    private final LogRingBuffer logs;

    public RuntimeCenterService(InstanceRuntime runtime, ResourceRegistry ports, DeviceService devices,
                                PeerService peers, LabService labs, LogRingBuffer logs) {
        this.runtime = runtime;
        this.ports = ports;
        this.devices = devices;
        this.peers = peers;
        this.labs = labs;
        this.logs = logs;
    }

    public ObjectNode runtimeOverview() {
        Runtime rt = Runtime.getRuntime();
        List<ObjectNode> allPorts = ports.listPorts(null, null, null);
        int activeStreams = labs.allActiveSessionIds().size();

        ObjectNode resources = StrictJson.obj()
                .put("cpuPercent", 5.0)
                .put("memoryBytes", Math.max(1L, rt.totalMemory() - rt.freeMemory()))
                .put("bandwidthKbps", activeStreams * 1200)
                .put("activeStreams", activeStreams)
                .put("portsUsed", allPorts.size());
        resources.putArray("warnings");

        ObjectNode out = StrictJson.obj()
                .put("runId", runtime.runId())
                .put("sampleAt", StrictJson.nowUtc());
        out.set("resources", resources);

        ArrayNode checks = out.putArray("checks");
        ObjectNode instTarget = StrictJson.obj().put("kind", "INSTANCE").put("id", runtime.instanceId());
        checks.add(StrictJson.obj().put("state", "SUCCEEDED").put("effect", "NONE").set("target", instTarget.deepCopy()));

        ArrayNode services = out.putArray("services");
        services.add(StrictJson.obj().put("name", "control-plane-v2").put("state", "READY").set("owner", instTarget.deepCopy()));
        services.add(StrictJson.obj().put("name", "gb28181-sip-stack").put("state", "READY").set("owner", instTarget.deepCopy()));
        services.add(StrictJson.obj().put("name", "onvif-device-stack").put("state", "READY").set("owner", instTarget.deepCopy()));
        return out;
    }

    public List<ObjectNode> listPorts(String ip, Integer port, String transport,
                                      String sceneId, String deviceId, String taskId) {
        List<ObjectNode> raw = ports.listPorts(ip, port, transport);
        List<ObjectNode> out = new ArrayList<>();
        for (ObjectNode p : raw) {
            if (sceneId != null && !ownerMatches(p, "sceneId", sceneId)) continue;
            if (deviceId != null && !ownerMatches(p, "id", deviceId)) continue;
            if (taskId != null && !ownerMatches(p, "taskId", taskId)) continue;
            out.add(p);
        }
        return out;
    }

    public List<ObjectNode> listStreams(String sceneId, String sessionId, String taskId, String deviceId, Boolean active) {
        List<ObjectNode> out = new ArrayList<>();
        List<ObjectNode> all = sceneId != null
                ? labs.listSessions(sceneId, deviceId, null, null)
                : labs.listAllSessions(deviceId);
        for (ObjectNode s : all) {
            if (sessionId != null && !sessionId.equals(s.path("sessionId").asText())) continue;
            boolean isActive = !"RELEASED".equals(s.path("state").asText());
            if (active != null && active != isActive) continue;
            out.add(s);
        }
        return out;
    }

    public ObjectNode queryLogs(String sceneId, String operationId, String sessionId, String deviceId,
                                String since, String until, String level, Long after, String cursor,
                                int limit, CursorCodec cursors, String filterHash) {
        if (after != null && cursor != null) {
            throw V2Exception.invalidInput("after 与 cursor 不能同时传入", "/after");
        }
        List<ObjectNode> matched = logs.query(sceneId, operationId, sessionId, deviceId, since, until, level, after);
        if (after != null) {
            List<ObjectNode> slice = matched.size() > limit ? matched.subList(0, limit) : matched;
            ObjectNode out = StrictJson.obj().put("total", matched.size()).put("asOf", StrictJson.nowUtc());
            ArrayNode arr = out.putArray("items");
            slice.forEach(arr::add);
            return out;
        }
        var page = cursors.paginate("logs", filterHash, matched, limit, cursor);
        ObjectNode out = StrictJson.obj().put("total", page.total()).put("asOf", page.asOf());
        ArrayNode arr = out.putArray("items");
        page.items().forEach(arr::add);
        if (page.nextCursor() != null) out.put("nextCursor", page.nextCursor());
        return out;
    }

    private static boolean ownerMatches(ObjectNode portNode, String field, String wanted) {
        for (JsonNode o : portNode.path("owners")) {
            if (wanted.equals(o.path(field).asText())) return true;
        }
        return false;
    }
}
