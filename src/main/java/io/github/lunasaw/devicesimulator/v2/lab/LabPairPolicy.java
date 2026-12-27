package io.github.lunasaw.devicesimulator.v2.lab;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.devicesimulator.v2.adapter.ZlmMediaBridge;
import io.github.lunasaw.devicesimulator.v2.domain.DeviceService;
import io.github.lunasaw.devicesimulator.v2.http.StrictJson;
import io.github.lunasaw.devicesimulator.v2.http.V2Exception;
import io.github.lunasaw.devicesimulator.v2.peer.PeerService;
import io.github.lunasaw.devicesimulator.v2.runtime.DeploymentPolicy;
import io.github.lunasaw.devicesimulator.v2.runtime.InstanceRuntime;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** Read-only resolution. Viewing a pair grants no authority to issue a protocol request. */
final class LabPairPolicy {
    private final DeviceService devices;
    private final PeerService peers;
    private final InstanceRuntime runtime;
    private final DeploymentPolicy deploymentPolicy;

    LabPairPolicy(DeviceService devices, PeerService peers, InstanceRuntime runtime) {
        this(devices, peers, runtime, new DeploymentPolicy(runtime.deploymentProps()));
    }

    LabPairPolicy(DeviceService devices, PeerService peers, InstanceRuntime runtime, DeploymentPolicy deploymentPolicy) {
        this.devices = devices;
        this.peers = peers;
        this.runtime = runtime;
        this.deploymentPolicy = deploymentPolicy == null ? new DeploymentPolicy(runtime.deploymentProps()) : deploymentPolicy;
    }

    record MediaPlan(String mediaEngine, String sessionTransport, String tcpMode, String wireTransport) {}

    record Endpoint(ObjectNode target, ObjectNode document, String role, String source) {
        boolean device() { return "DEVICE".equals(target.path("kind").asText()); }
        boolean local() { return "LOCAL".equals(source); }
        String id() { return target.path("id").asText(); }
        JsonNode active() { return document.path("active"); }
        JsonNode status() { return document.path("status"); }
        long generation() { return status().path("generation").asLong(1); }
        void requireReady(boolean gb) {
            if (!local()) return;
            if (device()) {
                if (!"ON".equals(status().path("power").asText()) || !"UP".equals(status().path("network").asText())
                        || !"READY".equals(status().path(gb ? "gb" : "onvif").asText())) {
                    throw prerequisite("本地设备或所选协议服务尚未就绪");
                }
            } else if (!"READY".equals(status().path("state").asText())) {
                throw prerequisite("本地测试端尚未启动");
            }
        }
    }

    record Pair(String scene, ObjectNode spec, Endpoint controller, Endpoint managed, ObjectNode registration) {
        boolean gb() { return "GB28181".equals(protocol()); }
        String protocol() { return spec.path("protocol").asText(); }
        String channel() { return spec.path("channelId").asText(null); }
        boolean external() { return !controller.local() || !managed.local(); }
        long sessionGeneration() { return managed.local() ? managed.generation() : controller.generation(); }
    }

    record Route(Pair pair, String channel, String sharedCode, String profileToken, JsonNode binding) {
        ObjectNode channelTarget() {
            return StrictJson.obj().put("kind", "CHANNEL").put("sceneId", pair.scene()).put("id", channel)
                    .put(pair.managed().device() ? "deviceId" : "peerId", pair.managed().id());
        }
    }

    static V2Exception mismatch(String reason) {
        return V2Exception.unprocessable("ROLE_MISMATCH", reason, "请选择协议匹配的被管端和控制端");
    }

    static V2Exception prerequisite(String reason) {
        return V2Exception.unprocessable("PRECONDITION", reason, "检查运行状态、注册关系和通道选择");
    }

    static V2Exception unsupported(String reason) {
        return V2Exception.unprocessable("UNSUPPORTED", reason, "请按目标可用能力选择操作和传输");
    }

    static ObjectNode target(String scene, String kind, String id) {
        return StrictJson.obj().put("kind", kind).put("id", id).put("sceneId", scene);
    }

    static ObjectNode pair(String protocol, ObjectNode managed, ObjectNode controller, String channel) {
        ObjectNode result = StrictJson.obj().put("protocol", protocol);
        result.set("GB28181".equals(protocol) ? "initiator" : "responder", managed.deepCopy());
        result.set("GB28181".equals(protocol) ? "responder" : "initiator", controller.deepCopy());
        if (channel != null) result.put("channelId", channel);
        return result;
    }

    static ObjectNode controllerTarget(ObjectNode pair) {
        return (ObjectNode) pair.get("GB28181".equals(pair.path("protocol").asText()) ? "responder" : "initiator");
    }

    static ObjectNode managedTarget(ObjectNode pair) {
        return (ObjectNode) pair.get("GB28181".equals(pair.path("protocol").asText()) ? "initiator" : "responder");
    }

    private static void checkParent(String scene, JsonNode target, String protocol) {
        if (target == null || !target.isObject() || target.path("id").asText("").isBlank()) {
            throw mismatch("缺少明确的配对目标");
        }
        if (!scene.equals(target.path("sceneId").asText())) throw V2Exception.targetDenied("配对目标不属于当前场景");
        if (target.has("protocol") && !protocol.equals(target.path("protocol").asText())) throw mismatch("目标协议不匹配");
    }

    private static void checkGeneration(Endpoint endpoint) {
        if (endpoint.target().has("generation") && endpoint.target().path("generation").asLong() != endpoint.generation()) {
            throw V2Exception.expired("端点代次已变更，请从最新状态重新配对");
        }
    }

    private Endpoint endpoint(String scene, ObjectNode target, String protocol) {
        checkParent(scene, target, protocol);
        String id = target.path("id").asText();
        if ("DEVICE".equals(target.path("kind").asText())) {
            ObjectNode device = devices.deviceSnapshot(scene, id);
            for (JsonNode enabled : device.at("/active/protocols")) {
                if (protocol.equals(enabled.asText())) {
                    return new Endpoint(target, device, "GB28181".equals(protocol) ? "GB_DEVICE" : "ONVIF_DEVICE", "LOCAL");
                }
            }
            throw mismatch("该设备未启用所选协议");
        }
        if (!"PEER".equals(target.path("kind").asText())) throw mismatch("请选择设备或测试端");
        ObjectNode peer = peers.getPeer(scene, id);
        return new Endpoint(target, peer, peer.at("/active/role").asText(), peer.at("/active/source").asText());
    }

    static JsonNode deviceChannel(JsonNode device, String channelId) {
        JsonNode channel = byId(device.at("/status/channels"), "channelId", channelId);
        if (channel == null) throw V2Exception.notFound("当前设备未找到通道: " + channelId);
        return channel;
    }

    static String controllerRole(String protocol) {
        return switch (protocol) {
            case "GB28181" -> "GB_UPPER";
            case "ONVIF" -> "ONVIF_CLIENT";
            default -> throw mismatch("未知配对协议");
        };
    }

    private static void validateManaged(Endpoint managed, String protocol, String requestedRole) {
        boolean supported = "GB28181".equals(protocol)
                ? Set.of("GB_DEVICE", "GB_LOWER").contains(managed.role())
                : "ONVIF_DEVICE".equals(managed.role());
        if (!supported || (requestedRole != null && !requestedRole.equals(managed.role()))
                || (!managed.device() && managed.local() && !"GB_LOWER".equals(managed.role()))) {
            throw mismatch("设备或下级角色与协议方向不符");
        }
    }

    Pair resolve(String scene, ObjectNode spec) {
        String protocol = spec.path("protocol").asText();
        String role = controllerRole(protocol);
        ObjectNode controlTarget = controllerTarget(spec);
        ObjectNode subject = managedTarget(spec);
        checkParent(scene, controlTarget, protocol);
        checkParent(scene, subject, protocol);
        if (!"PEER".equals(controlTarget.path("kind").asText())) throw mismatch("控制端必须是上级或客户端");
        Endpoint controller = endpoint(scene, controlTarget, protocol);
        if (!role.equals(controller.role())) throw mismatch("控制端角色与协议方向不符");
        checkGeneration(controller);
        String requestedRole = spec.path("managedRole").asText(null);
        String requestedLease = spec.path("leaseId").asText(null);
        if ("PEER".equals(subject.path("kind").asText()) && !peers.hasPeer(scene, subject.path("id").asText())) {
            return resolveDynamic(scene, spec, protocol, controller, subject, requestedRole, requestedLease);
        }
        Endpoint managed = endpoint(scene, subject, protocol);
        checkGeneration(managed);
        validateManaged(managed, protocol, requestedRole);
        if (!controller.local() && !managed.local()) throw mismatch("模拟器不能代替两个外部端点建立会话");
        ObjectNode registration = null;
        if ("GB28181".equals(protocol) && !managed.local()) {
            if (managed.active().has("upperPeerId") && !controller.id().equals(managed.active().path("upperPeerId").asText())) {
                throw V2Exception.targetDenied("被动外部档案仅绑定于指定本地上级");
            }
            registration = registration(scene, controller, managed, requestedLease);
        } else if (spec.has("leaseId")) {
            throw mismatch("该配对不使用外部注册租约");
        }
        if ("GB28181".equals(protocol) && spec.has("profileToken")) throw mismatch("国标配对不支持 ONVIF Profile");
        return new Pair(scene, spec, controller, managed, registration);
    }

    /** Resolves an unsaved DYNAMIC_EXTERNAL temporary PEER target directly against its owning local GB_UPPER. */
    private Pair resolveDynamic(String scene, ObjectNode spec, String protocol, Endpoint controller,
                                ObjectNode subject, String requestedRole, String requestedLease) {
        String id = subject.path("id").asText();
        boolean looksDynamic = id.startsWith("dyn-") || requestedLease != null || requestedRole != null;
        if (!"GB28181".equals(protocol)) {
            if (looksDynamic) throw mismatch("动态外部国标注册仅支持 GB28181 协议");
            throw V2Exception.notFound("场景 " + scene + " 中未找到测试端: " + id);
        }
        if (!controller.local()) {
            if (looksDynamic) throw mismatch("模拟器不能代替两个外部端点建立会话");
            throw V2Exception.notFound("场景 " + scene + " 中未找到测试端: " + id);
        }
        if (spec.has("profileToken")) throw mismatch("国标配对不支持 ONVIF Profile");
        if (subject.has("generation") && subject.path("generation").asLong(-1) != controller.generation()) {
            throw V2Exception.expired("动态注册所属上级代次已变更，请重新选择目标");
        }
        List<ObjectNode> rows = peers.registrations(scene, controller.id());
        ObjectNode matched = null;
        boolean sawInactiveMatch = false;
        for (ObjectNode row : rows) {
            if (!controller.id().equals(row.path("upperPeerId").asText())
                    || !runtime.runId().equals(row.path("runId").asText())
                    || row.path("upperGeneration").asLong(-1) != controller.generation()
                    || !scene.equals(row.at("/target/sceneId").asText())
                    || !"PEER".equals(row.at("/target/kind").asText())
                    || !row.hasNonNull("leaseId")) continue;
            String rowLease = row.path("leaseId").asText();
            boolean idMatches = id.equals(row.at("/target/id").asText())
                    || peers.matchesDynamicTarget(scene, controller.id(), id, rowLease);
            if (!idMatches) continue;
            if (requestedLease != null && !requestedLease.equals(rowLease)) {
                sawInactiveMatch = true;
                continue;
            }
            if (!"REGISTERED".equals(row.at("/state/state").asText())) {
                sawInactiveMatch = true;
                continue;
            }
            if (subject.has("bindingId") && !subject.path("bindingId").asText().equals(row.at("/state/bindingId").asText())) {
                sawInactiveMatch = true;
                continue;
            }
            if (matched != null) throw prerequisite("多个动态注册租约匹配，请明确指定 leaseId");
            matched = row.deepCopy();
        }
        if (matched == null) {
            if (peers.findOtherUpperOwningDynamic(scene, controller.id(), id, requestedLease) != null) {
                throw V2Exception.targetDenied("动态注册租约仅属于原注册上级，不可切换到另一上级复用");
            }
            if (sawInactiveMatch || looksDynamic) {
                throw V2Exception.expired("动态注册租约不存在、已过期、已注销或所属上级已停止");
            }
            throw V2Exception.notFound("场景 " + scene + " 中未找到测试端: " + id);
        }
        if (!"READY".equals(controller.status().path("state").asText())) {
            throw V2Exception.expired("所属本地上级已停止，动态租约已失效");
        }
        String resolvedRole = matched.path("resolvedRole").asText(null);
        if (resolvedRole == null || resolvedRole.isBlank()) {
            if (requestedRole == null || requestedRole.isBlank()) {
                throw prerequisite("动态注册角色待确认，请显式提交 pair.managedRole（GB_DEVICE 或 GB_LOWER）");
            }
            if (!Set.of("GB_DEVICE", "GB_LOWER").contains(requestedRole)) {
                throw mismatch("动态外部注册角色仅支持 GB_DEVICE 或 GB_LOWER");
            }
            resolvedRole = requestedRole;
        } else if (requestedRole != null && !requestedRole.equals(resolvedRole)) {
            throw mismatch("注册角色与提交的 managedRole 不一致");
        }
        ObjectNode syntheticDoc = StrictJson.obj();
        syntheticDoc.putObject("active").put("source", "EXTERNAL").put("role", resolvedRole)
                .put("gbId", matched.path("deviceGbId").asText())
                .put("transport", matched.path("transport").asText("UDP"))
                .put("upperPeerId", controller.id());
        syntheticDoc.putObject("status").put("peerId", id).put("sceneId", scene)
                .put("source", "EXTERNAL").put("role", resolvedRole).put("state", "EXTERNAL")
                .put("generation", controller.generation());
        Endpoint managed = new Endpoint(subject, syntheticDoc, resolvedRole, "EXTERNAL");
        return new Pair(scene, spec, controller, managed, matched);
    }

    record Quick(Endpoint subject, Pair selected, String channel) {
        ObjectNode managed() { return subject.target(); }
        String controllerId() { return selected == null ? null : selected.controller().id(); }
    }

    Quick quick(String scene, ObjectNode body) {
        return quick(scene, body.path("protocol").asText(), body.path("role").asText(), body.path("target"));
    }

    Quick quick(String scene, String protocol, String role, JsonNode target) {
        if (!controllerRole(protocol).equals(role)) throw mismatch("快速配对需要匹配的本地上级或客户端");
        checkParent(scene, target, protocol);
        String channel = target.path("channelId").asText(null);
        ObjectNode subject = (ObjectNode) target.deepCopy();
        if ("CHANNEL".equals(target.path("kind").asText())) {
            if (target.has("deviceId") == target.has("peerId")) throw mismatch("通道缺少唯一所属对象");
            if (channel != null && !channel.equals(target.path("id").asText())) throw mismatch("通道标识冲突");
            channel = target.path("id").asText();
            subject = target.has("deviceId") ? target(scene, "DEVICE", target.path("deviceId").asText())
                    : target(scene, "PEER", target.path("peerId").asText());
            if (target.has("generation")) subject.set("generation", target.get("generation"));
        }
        subject.remove("channelId");
        Endpoint managed = endpoint(scene, subject, protocol);
        validateManaged(managed, protocol, null);
        checkGeneration(managed);
        if (channel != null && managed.device()) deviceChannel(managed.document(), channel);
        var controllers = peers.listPeers(scene, "LOCAL", role, null, null);
        if (controllers.size() > 1) throw V2Exception.of(409, "AMBIGUOUS", "存在多个可选控制端", "VALIDATE",
                false, "显式选择控制端后打开实验室");
        if (controllers.isEmpty()) return new Quick(managed, null, channel);
        String id = controllers.get(0).at("/status/peerId").asText();
        Pair selected = resolve(scene, pair(protocol, subject, target(scene, "PEER", id), channel));
        return new Quick(managed, selected, channel);
    }

    private ObjectNode registration(String scene, Endpoint controller, Endpoint managed, String lease) {
        List<ObjectNode> rows = peers.registrations(scene, controller.id());
        ObjectNode match = null;
        for (ObjectNode row : rows) {
            if (!controller.id().equals(row.path("upperPeerId").asText())
                    || !runtime.runId().equals(row.path("runId").asText())
                    || row.path("upperGeneration").asLong(-1) != controller.generation()
                    || !scene.equals(row.at("/target/sceneId").asText())
                    || !"PEER".equals(row.at("/target/kind").asText())
                    || !managed.id().equals(row.at("/target/id").asText())
                    || !row.hasNonNull("leaseId") || !row.at("/state/state").asText().equals("REGISTERED")
                    || (lease != null && !lease.equals(row.path("leaseId").asText()))) continue;
            if (row.has("resolvedRole") && !managed.role().equals(row.path("resolvedRole").asText())) {
                throw mismatch("注册角色与已选引用不符");
            }
            if (managed.active().has("gbId") && !managed.active().path("gbId").equals(row.path("deviceGbId"))) {
                throw V2Exception.targetDenied("注册与档案编号冲突");
            }
            if (match != null) throw prerequisite("多个注册关系匹配，需明确租约");
            match = row.deepCopy();
        }
        if (match == null && lease != null) throw V2Exception.expired("注册租约无效或已变更");
        return match;
    }

    Route authorize(Pair pair, String action, JsonNode body) {
        if (!pair.controller().local()) throw mismatch("外部平台或客户端需自行发起操作，本地仅可观测");
        if ("remoteDevice".equals(action) && !pair.managed().device()) throw mismatch("远控仅可面向本实例设备");
        String query = "query".equals(action) ? body.path("type").asText() : "";
        boolean channelRequired = Set.of("play", "remotePtz", "playbackControl").contains(action)
                || Set.of("RECORDINGS", "PTZ_STATUS", "PRESETS", "STREAM_URI", "SNAPSHOT_URI").contains(query);
        if (channelRequired && (pair.channel() == null || pair.channel().isBlank())) {
            throw prerequisite("此操作需要明确选择通道");
        }
        if (pair.gb() && Set.of("SERVICES", "CAPABILITIES", "PROFILES", "STREAM_URI", "SNAPSHOT_URI", "EVENTS").contains(query)
                || !pair.gb() && "CATALOG".equals(query)) throw unsupported("查询类型与协议不匹配");
        pair.controller().requireReady(pair.gb());
        pair.managed().requireReady(pair.gb());
        Route route = pair.gb() ? gbRoute(pair) : onvifRoute(pair, body, channelRequired);
        if (channelRequired && pair.managed().device()) {
            JsonNode channel = deviceChannel(pair.managed().document(), route.channel());
            if (!channel.path("online").asBoolean()) throw prerequisite("目标通道当前离线");
            if ("remotePtz".equals(action) && !channel.has("ptz")) throw unsupported("所选通道不支持云台");
        }
        if ("play".equals(action)) {
            if (!Set.of("LIVE", "REPLAY", "DOWNLOAD").contains(body.at("/media/type").asText("LIVE"))) {
                throw unsupported("当前媒体引擎仅支持直播、回放和下载");
            }
            resolveMediaPlan(pair.gb(), body);
        }
        return route;
    }

    MediaPlan resolveMediaPlan(boolean gb, JsonNode body) {
        String propEngine = runtime.deploymentProps().getProperty("v2.media.engine", "builtin").strip();
        boolean propBuiltin = "builtin".equalsIgnoreCase(propEngine);
        boolean propZlm = "zlm".equalsIgnoreCase(propEngine);
        if (!propBuiltin && !propZlm) {
            throw unsupported("不支持的部署媒体引擎配置");
        }
        String reqEngine = body != null && body.hasNonNull("mediaEngine") ? body.path("mediaEngine").asText("").strip() : "";
        String effectiveEngine;
        if (!reqEngine.isEmpty()) {
            effectiveEngine = reqEngine.toUpperCase(Locale.ROOT);
            if (!"BUILTIN".equals(effectiveEngine) && !"ZLM".equals(effectiveEngine)) {
                throw unsupported("不支持的媒体引擎: " + reqEngine);
            }
        } else if (!gb) {
            effectiveEngine = "BUILTIN";
        } else {
            effectiveEngine = propZlm ? "ZLM" : "BUILTIN";
        }

        String rawTransport = body != null && body.hasNonNull("transport")
                ? body.path("transport").asText() : (gb ? "UDP" : "RTSP_TCP");
        String rawTcpMode = body != null && body.hasNonNull("tcpMode") ? body.path("tcpMode").asText() : null;

        if (!gb) {
            if (!"BUILTIN".equals(effectiveEngine) || rawTcpMode != null
                    || !Set.of("RTSP_TCP", "RTSP_UDP").contains(rawTransport)) {
                throw unsupported("当前 ONVIF 引擎不支持所选媒体引擎或传输，不会切换协议重试");
            }
            return new MediaPlan("BUILTIN", rawTransport, null, rawTransport);
        }

        if ("ZLM".equals(effectiveEngine)) {
            if (!propZlm) {
                throw unsupported("当前实例未启用 ZLM 媒体引擎（v2.media.engine=builtin），不会回退到内置引擎");
            }
            ZlmMediaBridge.resolveConfig(deploymentPolicy, runtime.deploymentProps());
            if ("UDP".equals(rawTransport)) {
                if (rawTcpMode != null) throw unsupported("UDP 传输不支持指定 tcpMode");
                return new MediaPlan("ZLM", "UDP", null, "UDP");
            }
            if ("TCP_PASSIVE".equals(rawTransport)) {
                if (rawTcpMode != null && !"TCP_PASSIVE".equals(rawTcpMode)) {
                    throw unsupported("transport 与 tcpMode 方向冲突");
                }
                return new MediaPlan("ZLM", "TCP", "TCP_PASSIVE", "TCP_PASSIVE");
            }
            if ("TCP_ACTIVE".equals(rawTransport)) {
                if (rawTcpMode != null && !"TCP_ACTIVE".equals(rawTcpMode)) {
                    throw unsupported("transport 与 tcpMode 方向冲突");
                }
                return new MediaPlan("ZLM", "TCP", "TCP_ACTIVE", "TCP_ACTIVE");
            }
            if ("TCP".equals(rawTransport)) {
                if (!"TCP_PASSIVE".equals(rawTcpMode) && !"TCP_ACTIVE".equals(rawTcpMode)) {
                    throw unsupported("请选择 TCP_PASSIVE 或 TCP_ACTIVE，拒绝方向不明的 TCP");
                }
                return new MediaPlan("ZLM", "TCP", rawTcpMode, rawTcpMode);
            }
            throw unsupported("ZLM 引擎不支持所选传输，不会切换协议重试");
        }

        // BUILTIN GB28181: strictly UDP only, no tcpMode
        if (rawTcpMode != null || !"UDP".equals(rawTransport)) {
            throw unsupported("当前内置引擎不支持所选传输，不会切换协议重试");
        }
        return new MediaPlan("BUILTIN", "UDP", null, "UDP");
    }

    private static String checkSipTransportValue(String value) {
        if (!Set.of("UDP", "TCP").contains(value)) {
            throw unsupported("不支持的 SIP 传输协议: " + value);
        }
        return value;
    }

    static String resolveSipTransport(Pair pair) {
        String controllerTr = checkSipTransportValue(pair.controller().local()
                ? pair.controller().active().at("/network/transport").asText("UDP")
                : pair.controller().active().path("transport").asText("UDP"));
        if (pair.managed().local()) {
            JsonNode net = pair.managed().active().path("network");
            boolean netHas = net.has("transport");
            String netTr = checkSipTransportValue(net.path("transport").asText("UDP"));
            JsonNode upper = byId(pair.managed().active().path("uppers"), "peerId", pair.controller().id());
            String managedTr;
            if (upper != null) {
                boolean bindHas = upper.has("transport");
                String bindTr = checkSipTransportValue(upper.path("transport").asText(netTr));
                if (netHas && bindHas && !netTr.equals(bindTr)) {
                    throw unsupported("设备或下级监听传输与上级绑定传输不一致，不会静默降级");
                }
                managedTr = bindHas ? bindTr : netTr;
            } else {
                managedTr = netTr;
            }
            if (!controllerTr.equals(managedTr)) {
                throw unsupported("双方 SIP 传输不匹配（" + managedTr + " vs " + controllerTr + "），不会静默降级");
            }
            JsonNode statusBinding = byId(pair.managed().status().path("bindings"), "peerId", pair.controller().id());
            if (statusBinding != null && statusBinding.has("transport")
                    && !controllerTr.equals(statusBinding.path("transport").asText())) {
                throw unsupported("当前绑定生效传输与所选 SIP 传输不匹配，请重新注册");
            }
        } else {
            String managedTr = checkSipTransportValue(pair.managed().active().path("transport").asText("UDP"));
            if (!controllerTr.equals(managedTr)) {
                throw unsupported("外部端点与本地上级 SIP 传输不匹配，不会静默降级");
            }
        }
        if (pair.registration() != null) {
            String regTr = checkSipTransportValue(pair.registration().path("transport").asText("UDP"));
            String stateTr = checkSipTransportValue(pair.registration().at("/state/transport").asText(regTr));
            if (!controllerTr.equals(regTr) || !controllerTr.equals(stateTr)) {
                throw unsupported("注册租约 SIP 传输与当前端点不匹配");
            }
        }
        return controllerTr;
    }

    private Route gbRoute(Pair pair) {
        String sipTransport = resolveSipTransport(pair);
        if (!pair.managed().local()) {
            if (pair.registration() == null) throw prerequisite("该上级没有目标的有效注册租约");
            return catalogueRoute(pair);
        }
        String upper = pair.controller().id();
        JsonNode binding = byId(pair.managed().status().path("bindings"), "peerId", upper);
        JsonNode config = byId(pair.managed().active().path("uppers"), "peerId", upper);
        if (binding == null || config == null || !"REGISTERED".equals(binding.path("state").asText())
                || binding.path("generation").asLong(-1) != pair.managed().generation()
                || (binding.has("upperGeneration") && binding.path("upperGeneration").asLong() != pair.controller().generation())) {
            throw prerequisite("设备或下级未有效注册到所选上级");
        }
        if (peers.peerGateway().authoritativeRegistrations()) {
            String id = binding.path("bindingId").asText();
            binding = peers.registrations(pair.scene(), upper).stream()
                    .filter(row -> pair.managed().id().equals(row.at("/target/id").asText()))
                    .filter(row -> id.equals(row.at("/state/bindingId").asText()))
                    .filter(row -> row.hasNonNull("leaseId") && "REGISTERED".equals(row.at("/state/state").asText()))
                    .filter(row -> sipTransport.equals(row.path("transport").asText(sipTransport)))
                    .map(row -> row.path("state")).findFirst()
                    .orElseThrow(() -> prerequisite("本代上级未确认此绑定的有效租约"));
        }
        if (pair.channel() == null) return new Route(pair, null, null, null, binding);
        if (pair.managed().device()) {
            List<ObjectNode> channels = devices.grantedChannelsForPeer(pair.scene(), pair.managed().id(), upper);
            for (ObjectNode row : channels) {
                if (pair.channel().equals(row.path("channelId").asText()) || pair.channel().equals(row.path("gbId").asText())) {
                    return new Route(pair, row.path("channelId").asText(), row.path("gbId").asText(), null, binding);
                }
            }
            if (byId(pair.managed().active().path("channels"), "channelId", pair.channel()) != null) {
                throw V2Exception.notShared("当前上级无权访问所选设备通道");
            }
            throw prerequisite("设备通道缺少本次授权下的编码映射");
        }
        JsonNode mapped = byId(binding.path("sharedChannels"), "channelId", pair.channel());
        if (mapped == null) mapped = byId(binding.path("sharedChannels"), "gbId", pair.channel());
        if (mapped != null) {
            String channel = mapped.path("channelId").asText();
            JsonNode source = byId(pair.managed().active().path("sharedSources"), "channelId", channel);
            if (source == null) throw prerequisite("下级没有该本地通道映射");
            String code = mapped.path("gbId").asText(null);
            if (code == null || !code.matches("[0-9]{20}")) throw prerequisite("下级通道未分配有效共享编码");
            return new Route(pair, channel, code, null, binding);
        }
        // Not in this upper's sharedChannels: distinguish 403 NOT_SHARED from 422 PRECONDITION.
        if (byId(pair.managed().active().path("sharedSources"), "channelId", pair.channel()) != null
                || byId(pair.managed().active().path("sharedSources"), "gbId", pair.channel()) != null) {
            throw V2Exception.notShared("当前上级无权访问所选下级通道");
        }
        for (JsonNode otherUp : pair.managed().active().path("uppers")) {
            if (byId(otherUp.path("grants"), "gbId", pair.channel()) != null) {
                throw V2Exception.notShared("当前上级无权访问所选下级通道");
            }
        }
        throw prerequisite("下级没有该本地通道映射");
    }

    private Route catalogueRoute(Pair pair) {
        JsonNode binding = pair.registration().path("state");
        if (pair.channel() == null) return new Route(pair, null, null, null, binding);
        Route match = null;
        for (JsonNode entry : pair.registration().path("catalogChannels")) {
            if (!owns(pair, entry.path("target"))) continue;
            String id = entry.at("/target/id").asText();
            String code = entry.path("sharedCode").asText();
            if (!id.equals(pair.channel()) && !code.equals(pair.channel())) continue;
            if (!code.matches("[0-9]{20}") || match != null) throw prerequisite("通道缺少唯一的共享编码");
            match = new Route(pair, id, code, null, binding);
        }
        if (match == null) {
            if (pair.registration().path("catalogComplete").asBoolean()) throw V2Exception.notShared("当前目录不含该通道");
            throw prerequisite("请先查询目录并选择已返回的通道");
        }
        return match;
    }

    private Route onvifRoute(Pair pair, JsonNode body, boolean required) {
        if (!pair.managed().device()) {
            // Re-verify external ONVIF_DEVICE deployment authorization before any protocol action.
            if (peers.resolveExternalOnvif(pair.scene(), pair.managed().id()) == null) {
                throw V2Exception.targetDenied("外部 ONVIF 设备地址未获部署授权或已失效");
            }
        }
        String requested = body.at("/media/profileToken").asText(body.path("profileToken").asText(null));
        String selected = pair.spec().path("profileToken").asText(null);
        if (requested != null && selected != null && !selected.equals(requested)) {
            throw V2Exception.targetDenied("请求 Profile 与已选 Profile 不匹配");
        }
        String token = requested == null ? selected : requested;
        if (!required && token == null) return new Route(pair, pair.channel(), null, null, null);
        if (pair.channel() == null) throw prerequisite("请选择 Profile 对应的明确通道");
        List<String> matches = new ArrayList<>();
        for (ObjectNode row : peers.peerGateway().onvifProfiles(pair.scene(), pair.controller().id(), pair.managed().id())) {
            if (!owns(pair, row.path("target")) || !pair.channel().equals(row.at("/target/id").asText())) continue;
            String profile = row.path("profileToken").asText("");
            if (!profile.isBlank() && (token == null || token.equals(profile))) matches.add(profile);
        }
        if (matches.size() != 1) throw prerequisite("请先为该设备选择已确认且唯一的 Profile");
        return new Route(pair, pair.channel(), null, matches.get(0), null);
    }

    private static boolean owns(Pair pair, JsonNode target) {
        if (!"CHANNEL".equals(target.path("kind").asText()) || !pair.scene().equals(target.path("sceneId").asText())) {
            return false;
        }
        String owner = target.path(pair.managed().device() ? "deviceId" : "peerId").asText();
        if (pair.managed().id().equals(owner)) return true;
        return !pair.managed().device() && pair.registration() != null
                && pair.registration().at("/target/id").asText("").equals(owner);
    }

    private static JsonNode byId(JsonNode rows, String field, String id) {
        JsonNode match = null;
        for (JsonNode row : rows) {
            if (id.equals(row.path(field).asText(null))) {
                if (match != null) throw prerequisite("该目标有多个冲突的匹配项");
                match = row;
            }
        }
        return match;
    }
}
