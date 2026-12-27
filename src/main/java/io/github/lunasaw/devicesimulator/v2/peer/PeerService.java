package io.github.lunasaw.devicesimulator.v2.peer;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.devicesimulator.v2.adapter.DeviceProtocolGateway;
import io.github.lunasaw.devicesimulator.v2.adapter.LoopbackProtocolRegistry;
import io.github.lunasaw.devicesimulator.v2.adapter.PeerProtocolGateway;
import io.github.lunasaw.devicesimulator.v2.domain.DeviceService;
import io.github.lunasaw.devicesimulator.v2.domain.AuthorityChange;
import io.github.lunasaw.devicesimulator.v2.domain.SceneService;
import io.github.lunasaw.devicesimulator.v2.engine.OperationEngine;
import io.github.lunasaw.devicesimulator.v2.engine.PlanEngine;
import io.github.lunasaw.devicesimulator.v2.engine.RevisionGuard;
import io.github.lunasaw.devicesimulator.v2.http.StrictJson;
import io.github.lunasaw.devicesimulator.v2.http.V2Exception;
import io.github.lunasaw.devicesimulator.v2.runtime.*;
import io.github.lunasaw.devicesimulator.v2.store.V2FileStore;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;

/** Manages local/external peers (GB_UPPER, GB_LOWER, GB_DEVICE, ONVIF_CLIENT, ONVIF_DEVICE), discovery, registrations, and relations. */
public final class PeerService {
    static final class PeerRecord {
        final String sceneId;
        final String peerId;
        ObjectNode saved;
        ObjectNode active;
        String savedSecret;
        String activeSecret;
        ObjectNode running;
        // A rollback must restore the material that actually started this generation.
        private PeerProtocolGateway.Launch runningLaunch;
        ObjectNode issue;
        Integer lastAutoSipPort;
        long revision;
        long activeRevision;
        String applyState = "ACTIVE";
        long generation;
        String state;
        final Map<String, ObjectNode> bindingsByUpper = new LinkedHashMap<>();
        final Map<String, String> bindingIdByUpper = new LinkedHashMap<>();
        int discoveredCount;
        int visitedCount;

        PeerRecord(PeerRecord old) {
            this(old.sceneId, old.peerId, old.active);
            saved = old.saved.deepCopy();
            activeSecret = old.activeSecret;
            savedSecret = old.savedSecret;
            revision = old.revision;
            activeRevision = old.activeRevision;
            state = old.state;
            applyState = old.applyState;
            generation = old.generation;
            running = old.running;
            runningLaunch = old.runningLaunch;
            issue = old.issue;
            lastAutoSipPort = old.lastAutoSipPort;
            discoveredCount = old.discoveredCount;
            visitedCount = old.visitedCount;
            bindingIdByUpper.putAll(old.bindingIdByUpper);
            old.bindingsByUpper.forEach((key, value) -> bindingsByUpper.put(key, value.deepCopy()));
        }

        PeerRecord(String sceneId, String peerId, ObjectNode config) {
            this.sceneId = sceneId;
            this.peerId = peerId;
            this.saved = config.deepCopy();
            this.active = config.deepCopy();
            this.revision = 1L;
            this.activeRevision = 1L;
            this.state = "EXTERNAL".equals(config.path("source").asText()) ? "EXTERNAL" : "STOPPED";
        }
    }

    private final V2FileStore store;
    private final InstanceRuntime runtime;
    private final PlanEngine plans;
    private final SettingsService settings;
    private final DeploymentPolicy policy;
    private final PeerSecrets secrets;
    private final PeerConfiguration configuration;
    private volatile ObjectNode defaults;
    private final SceneService scenes;
    private final DeviceService devices;
    private volatile java.util.function.Consumer<AuthorityChange> authorityObserver = change -> {};

    public void setAuthorityObserver(java.util.function.Consumer<AuthorityChange> listener) {
        authorityObserver = listener;
    }
    private final ResourceRegistry ports;
    private final PeerProtocolGateway gateway;
    // Registration runs under DeviceService. Publish upper revisions by map replacement so the
    // adapter can read a single active config/secret pair without taking the PeerService monitor.
    private final Map<String, Map<String, PeerRecord>> byScene = orderedIndex();

    private static <T> Map<String, T> orderedIndex() {
        return Collections.synchronizedMap(new LinkedHashMap<>());
    }

    // Survives reloadFromDisk for the lifetime of this run. Old callbacks may outlive a restore.
    private final Map<String, Long> lastGenerations = new HashMap<>();
    private final AtomicLong peerSeq = new AtomicLong();
    private final AtomicLong bindSeq = new AtomicLong();

    public PeerService(V2FileStore store, InstanceRuntime runtime, PlanEngine plans, SettingsService settings,
                       DeploymentPolicy policy, SceneService scenes, DeviceService devices,
                       ResourceRegistry ports, PeerProtocolGateway gateway) {
        this.store = store;
        this.runtime = runtime;
        this.plans = plans;
        this.settings = settings;
        this.policy = policy;
        this.secrets = new PeerSecrets(store.stateDir());
        this.configuration = new PeerConfiguration(policy, ports, runtime.runId());
        this.scenes = scenes;
        this.devices = devices;
        this.ports = ports;
        this.gateway = gateway == null ? PeerProtocolGateway.defaultLocalGateway() : gateway;
        reloadFromDisk();
    }

    public synchronized void reloadFromDisk() {
        defaults = settings.activeSettings();
        byScene.clear();
        long max = 0;
        for (ObjectNode sc : scenes.listScenes(null, null, null)) {
            String sid = sc.path("sceneId").asText();
            Path pDir = store.resolve("scenes", sid, "peers");
            Map<String, PeerRecord> map = orderedIndex();
            if (Files.isDirectory(pDir)) {
                try (var files = Files.list(pDir)) {
                    for (Path f : files.filter(p -> p.getFileName().toString().endsWith(".json")).toList()) {
                        ObjectNode doc = store.readObject(f);
                        if (doc == null) continue;
                        String pid = doc.path("peerId").asText();
                        PeerRecord rec = new PeerRecord(sid, pid, (ObjectNode) doc.path("active"));
                        rec.saved = (ObjectNode) doc.path("saved").deepCopy();
                        rec.active = (ObjectNode) doc.path("active").deepCopy();
                        rec.activeSecret = doc.path("activeSecretId").asText(null);
                        rec.savedSecret = doc.path("savedSecretId").asText(null);
                        for (ObjectNode cfg : List.of(rec.saved, rec.active)) {
                            if (cfg.findValue("password") != null || cfg.has("clearPassword")) {
                                throw V2Exception.persistFailed("测试端持久配置包含不允许的口令输入");
                            }
                            PeerConfiguration.assignGbId(cfg, pid, null);
                        }
                        rec.revision = doc.path("revision").asLong(1L);
                        rec.activeRevision = doc.path("activeRevision").asLong(1L);
                        rec.applyState = doc.path("applyState").asText("ACTIVE");
                        syncLowerBindingsLocked(rec);
                        map.put(pid, rec);
                        if (pid.startsWith("P")) {
                            try { max = Math.max(max, Long.parseLong(pid.substring(1))); } catch (NumberFormatException ignored) {}
                        }
                    }
                } catch (IOException e) {
                    throw V2Exception.persistFailed("加载测试端配置失败: " + sid);
                }
            }
            byScene.put(sid, map);
        }
        peerSeq.accumulateAndGet(max, Math::max);
    }

    public synchronized int countPeers(String sceneId) {
        return byScene.getOrDefault(sceneId, Map.of()).size();
    }

    private PeerRecord requireRecord(String sceneId, String peerId) {
        scenes.requireExists(sceneId);
        PeerRecord rec = byScene.getOrDefault(sceneId, Map.of()).get(peerId);
        if (rec == null) throw V2Exception.notFound("场景 " + sceneId + " 中未找到测试端: " + peerId);
        return rec;
    }

    public ObjectNode getPeer(String sceneId, String peerId) {
        var snapshot = devices.deviceSnapshots(sceneId);
        synchronized (this) {
            return toPeerView(requireRecord(sceneId, peerId), snapshot);
        }
    }

    public List<ObjectNode> listPeers(String sceneId, String source, String role, String state, String search) {
        var snapshot = devices.deviceSnapshots(sceneId);
        synchronized (this) {
            return listPeersLocked(sceneId, source, role, state, search, snapshot);
        }
    }

    private List<ObjectNode> listPeersLocked(String sceneId, String source, String role, String state, String search,
                                              List<ObjectNode> snapshot) {
        List<ObjectNode> out = new ArrayList<>();
        for (PeerRecord rec : byScene.getOrDefault(sceneId, Map.of()).values()) {
            if (source != null && !source.equals(rec.active.path("source").asText())) continue;
            if (role != null && !role.equals(rec.active.path("role").asText())) continue;
            if (state != null && !state.equals(rec.state)) continue;
            if (search != null && !rec.active.path("name").asText().contains(search) && !rec.peerId.equals(search)) continue;
            out.add(toPeerView(rec, snapshot));
        }
        out.sort(Comparator.comparing(n -> n.path("status").path("peerId").asText()));
        return out;
    }

    public synchronized long generation(String sceneId, String peerId) {
        return requireRecord(sceneId, peerId).generation;
    }

    public synchronized void validateImport(JsonNode peers) {
        if (peers == null || peers.isMissingNode()) return;
        if (!peers.isArray()) throw V2Exception.invalidInput("场景测试端必须为数组", "/peers");
        for (JsonNode node : peers) {
            ObjectNode cfg = configuration.sanitized(configuration.checkImport(node), "P1", null, false);
            configuration.prepare("import", cfg, null, defaults);
        }
    }

    /** Lock-free read of a GB_UPPER peer's configured SIP transport for DeviceService validation. */
    public String sipTransport(String sceneId, String peerId) {
        Map<String, PeerRecord> sceneMap = byScene.get(sceneId);
        PeerRecord rec = sceneMap == null ? null : sceneMap.get(peerId);
        if (rec == null || !"GB_UPPER".equals(rec.active.path("role").asText())) return null;
        return "LOCAL".equals(rec.active.path("source").asText())
                ? rec.active.at("/network/transport").asText("UDP")
                : rec.active.path("transport").asText("UDP");
    }

    /** Called from the device adapter. Only read immutable upper config fields from this revision. */
    public LoopbackProtocolRegistry.GbUpper resolveGbUpper(String sceneId, String peerId, String bindingRef) {
        PeerRecord rec = byScene.getOrDefault(sceneId, Map.of()).get(peerId);
        if (rec == null) throw V2Exception.targetDenied("设备所在场景没有此上级");
        if (!"GB_UPPER".equals(rec.active.path("role").asText())) {
            throw V2Exception.unprocessable("ROLE_MISMATCH", "注册目标不是国标上级", "选择同场景国标上级");
        }
        if ("LOCAL".equals(rec.active.path("source").asText())) {
            String transport = rec.active.at("/network/transport").asText("UDP");
            return new LoopbackProtocolRegistry.GbUpper(false, null, null, 0,
                    rec.active.path("gbId").asText(null), rec.active.path("realm").asText(null), null, transport);
        }
        String targetRef = rec.active.path("targetRef").asText(null);
        String directHost = null;
        int directPort = 0;
        if (targetRef == null) {
            JsonNode address = rec.active.path("address");
            if (!address.isObject()) return null;
            directHost = address.path("ip").asText("");
            directPort = address.path("port").asInt(-1);
            policy.validateGbAddress(directHost, directPort);
        }
        String secret = resolveExternalGbSecret(rec, bindingRef);
        if (secret == null || secret.isBlank()) {
            throw V2Exception.unprocessable("MISSING_REFERENCE", "缺少外部上级凭据", "设置口令或有效的国标凭据别名");
        }
        String gbId = rec.active.path("gbId").asText(null);
        String realm = rec.active.path("realm").asText(null);
        if (realm == null && gbId != null && gbId.matches("[0-9]{20}")) realm = gbId.substring(0, 10);
        String transport = rec.active.path("transport").asText("UDP");
        return new LoopbackProtocolRegistry.GbUpper(true, targetRef, directHost, directPort, gbId, realm, secret, transport);
    }

    public record LowerAlarmDelivery(
            String lowerPeerId,
            String lowerChannelId,
            String sourceDeviceId,
            String sourceChannelId,
            DeviceProtocolGateway.AlarmDeliveryEvidence evidence
    ) {}

    /**
     * Resolves an external ONVIF_DEVICE peer's authorized SOAP endpoint and protected credentials.
     * Re-checks DeploymentPolicy on every call and never exposes secrets to JSON projections or logs.
     */
    public LoopbackProtocolRegistry.ExternalOnvif resolveExternalOnvif(String sceneId, String peerId) {
        if (sceneId == null || peerId == null) return null;
        PeerRecord rec = byScene.getOrDefault(sceneId, Map.of()).get(peerId);
        if (rec == null) return null;
        ObjectNode active = rec.active;
        if (!"EXTERNAL".equals(active.path("source").asText())
                || !"ONVIF_DEVICE".equals(active.path("role").asText())) {
            return null;
        }
        java.net.URI soapUri;
        java.net.InetSocketAddress discoveryAddress = null;
        String targetRef = active.path("targetRef").asText(null);
        if (targetRef != null && !targetRef.isBlank()) {
            policy.validateTargetRef(targetRef);
            ObjectNode ep = policy.endpoint(targetRef);
            if (ep == null || !"ONVIF_DEVICE".equals(ep.path("role").asText())) {
                throw V2Exception.unprocessable("ROLE_MISMATCH", "外部角色与部署目标不匹配", "选择 ONVIF_DEVICE 目标别名");
            }
            String addr = ep.path("address").asText("");
            if ("REDACTED".equals(addr) || addr.isBlank()) {
                throw V2Exception.targetDenied("部署目标 ONVIF 地址不可用");
            }
            try {
                soapUri = java.net.URI.create(addr);
            } catch (IllegalArgumentException ex) {
                throw V2Exception.targetDenied("部署目标 ONVIF 地址格式非法");
            }
            String scheme = soapUri.getScheme();
            if ((!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme))
                    || soapUri.getHost() == null || !policy.isHostAllowed(soapUri.getHost())
                    || soapUri.getRawUserInfo() != null || soapUri.getRawQuery() != null
                    || soapUri.getRawFragment() != null
                    || (soapUri.getRawPath() != null && soapUri.getRawPath().contains(".."))) {
                throw V2Exception.targetDenied("目标别名的 ONVIF 地址未获部署授权");
            }
            Integer discPort = policy.endpointDiscoveryPort(targetRef);
            if (discPort != null) {
                discoveryAddress = new java.net.InetSocketAddress(soapUri.getHost(), discPort);
            }
        } else if (active.has("address") && active.path("address").isObject()) {
            JsonNode a = active.path("address");
            String ip = a.path("ip").asText("");
            int port = a.path("port").asInt(-1);
            String scheme = a.path("scheme").asText("");
            String path = a.path("path").asText("");
            if (path.isBlank()) path = "/onvif/device_service";
            policy.validateOnvifAddress(ip, port, scheme, path);
            soapUri = java.net.URI.create(scheme.toLowerCase(Locale.ROOT) + "://" + ip + ":" + port + path);
        } else {
            return null;
        }
        String username = null;
        String password = null;
        boolean digestAuth = false;
        if (active.has("credentialRef")) {
            String credRef = active.path("credentialRef").asText();
            password = policy.requireCredential(credRef, "ONVIF", "EXTERNAL");
            username = policy.onvifUsername(credRef);
            digestAuth = policy.onvifDigestAuth(credRef);
        } else if (targetRef != null && !targetRef.isBlank()) {
            String boundRef = policy.externalOnvifCredentialRef(targetRef);
            if (boundRef != null) {
                password = policy.externalOnvifCredential(targetRef);
                username = policy.onvifUsername(boundRef);
                digestAuth = policy.onvifDigestAuth(boundRef);
            }
        }
        return new LoopbackProtocolRegistry.ExternalOnvif(
                sceneId, peerId, rec.activeRevision, soapUri, discoveryAddress, username, password, digestAuth);
    }

    public synchronized boolean hasPeer(String sceneId, String peerId) {
        return byScene.getOrDefault(sceneId, Map.of()).containsKey(peerId);
    }

    public synchronized String findSceneIdForPeer(String peerId) {
        if (peerId == null) return null;
        for (var e : byScene.entrySet()) {
            if (e.getValue().containsKey(peerId)) return e.getKey();
        }
        return null;
    }

    private Map<String, ObjectNode> deviceSnapshotMap(String sceneId) {
        Map<String, ObjectNode> map = new LinkedHashMap<>();
        for (ObjectNode dev : devices.deviceSnapshots(sceneId)) {
            map.put(dev.at("/status/deviceId").asText(), dev);
        }
        return map;
    }

    /** Verifies whether an open lab holding a temporary dynamic peer ID still maps to an active lease on this upper. */
    public synchronized boolean matchesDynamicTarget(String sceneId, String upperPeerId, String tempTargetId, String leaseId) {
        PeerRecord upper = byScene.getOrDefault(sceneId, Map.of()).get(upperPeerId);
        if (upper == null || !"LOCAL".equals(upper.active.path("source").asText())
                || !"GB_UPPER".equals(upper.active.path("role").asText())
                || !"READY".equals(upper.state) || upper.generation < 1) {
            return false;
        }
        for (ObjectNode wire : gateway.registrations(upperPeerId, upper.generation)) {
            if (!upperPeerId.equals(wire.path("upperPeerId").asText())
                    || !sceneId.equals(wire.at("/target/sceneId").asText())
                    || !runtime.runId().equals(wire.path("runId").asText())
                    || wire.path("upperGeneration").asLong(-1) != upper.generation) continue;
            if (!"REGISTERED".equals(wire.at("/state/state").asText())) continue;
            if (tempTargetId.equals(wire.at("/target/id").asText())
                    && (leaseId == null || leaseId.equals(wire.path("leaseId").asText()))) {
                return true;
            }
        }
        return false;
    }

    /** Returns another local GB_UPPER in the same scene owning the referenced dynamic target or lease, if any. */
    public synchronized String findOtherUpperOwningDynamic(String sceneId, String excludeUpperId,
                                                           String tempTargetId, String leaseId) {
        for (PeerRecord candidate : byScene.getOrDefault(sceneId, Map.of()).values()) {
            if (candidate.peerId.equals(excludeUpperId) || candidate.generation < 1
                    || !"LOCAL".equals(candidate.active.path("source").asText())
                    || !"GB_UPPER".equals(candidate.active.path("role").asText())) continue;
            for (ObjectNode wire : gateway.registrations(candidate.peerId, candidate.generation)) {
                if (!candidate.peerId.equals(wire.path("upperPeerId").asText())
                        || !sceneId.equals(wire.at("/target/sceneId").asText())
                        || !runtime.runId().equals(wire.path("runId").asText())
                        || wire.path("upperGeneration").asLong(-1) != candidate.generation) continue;
                if (tempTargetId.equals(wire.at("/target/id").asText())
                        || (leaseId != null && leaseId.equals(wire.path("leaseId").asText()))) {
                    return candidate.peerId;
                }
            }
        }
        return null;
    }

    private ObjectNode peerConfigInScene(String sceneId, String peerId) {
        PeerRecord rec = byScene.getOrDefault(sceneId, Map.of()).get(peerId);
        return rec == null ? null : rec.active;
    }

    /** Validates registrationRef against the live upper generation and resolves idempotent save / conflict. */
    private String resolveRegistrationSaveLocked(String sceneId, ObjectNode input) {
        if (!input.has("registrationRef")) return null;
        JsonNode ref = input.path("registrationRef");
        if (!ref.isObject()) throw V2Exception.invalidInput("registrationRef 必须为对象", "/registrationRef");
        String refRunId = ref.path("runId").asText("");
        if (!runtime.runId().equals(refRunId)) {
            throw V2Exception.expired("注册引用不属于当前运行实例，请刷新注册列表后重试");
        }
        JsonNode refTarget = ref.path("target");
        if (!"PEER".equals(refTarget.path("kind").asText())) {
            throw V2Exception.invalidInput("registrationRef.target.kind 必须为 PEER", "/registrationRef/target/kind");
        }
        if (!sceneId.equals(refTarget.path("sceneId").asText())) {
            throw V2Exception.targetDenied("注册引用不属于当前场景");
        }
        String upperPeerId = input.path("upperPeerId").asText("");
        PeerRecord upper = byScene.getOrDefault(sceneId, Map.of()).get(upperPeerId);
        if (upper == null) {
            throw V2Exception.unprocessable("MISSING_REFERENCE", "注册引用指向的本地上级不存在于当前场景: " + upperPeerId,
                    "请先确认同场景本地 GB_UPPER");
        }
        if (!"LOCAL".equals(upper.active.path("source").asText()) || !"GB_UPPER".equals(upper.active.path("role").asText())) {
            throw V2Exception.unprocessable("ROLE_MISMATCH", "注册引用的 upperPeerId 必须为本地 GB_UPPER", "请选择所属本地国标上级");
        }
        long refGen = ref.path("upperGeneration").asLong(-1);
        if (!"READY".equals(upper.state) || upper.generation < 1 || upper.generation != refGen) {
            throw V2Exception.expired("所属本地上级已停止或代次已变更，注册租约已失效");
        }
        if (refTarget.has("generation") && refTarget.path("generation").asLong(-1) != upper.generation) {
            throw V2Exception.expired("注册引用的目标代次与当前上级代次不一致");
        }
        String refLeaseId = ref.path("leaseId").asText("");
        ObjectNode matchedWire = null;
        for (ObjectNode wire : gateway.registrations(upperPeerId, upper.generation)) {
            if (!upperPeerId.equals(wire.path("upperPeerId").asText())
                    || !sceneId.equals(wire.at("/target/sceneId").asText())
                    || !runtime.runId().equals(wire.path("runId").asText())
                    || wire.path("upperGeneration").asLong(-1) != upper.generation
                    || !refLeaseId.equals(wire.path("leaseId").asText())) continue;
            matchedWire = wire;
            break;
        }
        if (matchedWire == null || !"REGISTERED".equals(matchedWire.at("/state/state").asText())) {
            throw V2Exception.expired("注册租约不存在、已过期或已注销，不能保存为活跃引用");
        }
        if (!input.path("gbId").asText("").equals(matchedWire.path("deviceGbId").asText())) {
            throw V2Exception.targetDenied("注册租约的国标编码与保存请求的 gbId 不一致");
        }
        if (!input.path("transport").asText("UDP").equals(matchedWire.path("transport").asText("UDP"))) {
            throw V2Exception.unprocessable("ROLE_MISMATCH", "保存请求的传输协议与注册租约不一致", "核对 transport 后重试");
        }
        if (refTarget.has("bindingId") && !refTarget.path("bindingId").asText().equals(matchedWire.at("/state/bindingId").asText())) {
            throw V2Exception.expired("注册引用的绑定标识已失效");
        }
        String requestedTargetId = refTarget.path("id").asText("");
        String rawTempId = matchedWire.at("/target/id").asText("");
        List<PeerRecord> existing = RegistrationIndex.matchingExternalPeers(
                matchedWire, upperPeerId, byScene.getOrDefault(sceneId, Map.of()).values(), policy::endpoint);
        boolean matchesTargetId = rawTempId.equals(requestedTargetId)
                || (existing.size() == 1 && existing.get(0).peerId.equals(requestedTargetId));
        if (!matchesTargetId) {
            throw V2Exception.expired("注册引用的目标标识与当前活跃租约不符");
        }
        if (existing.size() > 1) {
            throw V2Exception.conflict("RESOURCE_CONFLICT", "当前场景存在多个匹配该注册的外部档案，无法自动关联",
                    "请先清理重复外部档案后再保存");
        }
        if (existing.size() == 1) {
            PeerRecord match = existing.get(0);
            String requestedRole = input.path("role").asText();
            if (!requestedRole.equals(match.active.path("role").asText())) {
                throw V2Exception.unprocessable("ROLE_MISMATCH",
                        "已存在匹配该注册的外部档案（" + match.peerId + "），但角色冲突",
                        "请核对已有档案角色或先调整冲突档案");
            }
            return match.peerId;
        }
        return "";
    }

    /** Only for the protocol adapter. Never include this value in a JSON projection. */
    public synchronized String resolveExternalGbSecret(String peerId) {
        for (var map : byScene.values()) {
            PeerRecord rec = map.get(peerId);
            if (rec != null) return resolveExternalGbSecret(rec, null);
        }
        throw V2Exception.notFound("未找到目标测试端");
    }

    private String resolveExternalGbSecret(PeerRecord rec, String bindingRef) {
        if (!"EXTERNAL".equals(rec.active.path("source").asText()) || !rec.active.path("role").asText().startsWith("GB_")) {
            throw V2Exception.targetDenied("目标不是外部国标测试端");
        }
        String binding = bindingRef == null ? null : policy.requireCredential(bindingRef, "GB28181", "EXTERNAL");
        String secret = prepared(rec, rec.active, rec.activeSecret, defaults).launch().secret();
        return rec.activeSecret == null && binding != null ? binding : secret;
    }

    public String createPeerDirectly(String sceneId, ObjectNode cfg, boolean startNow) {
        Map<String, ObjectNode> deviceMap = deviceSnapshotMap(sceneId);
        synchronized (this) {
            return createLocked(sceneId, cfg, startNow, true, deviceMap);
        }
    }

    private String createLocked(String sceneId, ObjectNode input, boolean startNow, boolean direct,
                                Map<String, ObjectNode> deviceMap) {
        scenes.requireExists(sceneId);
        String id = "P" + (peerSeq.get() + 1);
        ObjectNode cfg = configuration.sanitized(input, id, null, direct);
        String password = input.path("password").asText(null);
        var prepared = configuration.prepare(sceneId, id, cfg, password, defaults,
                pid -> peerConfigInScene(sceneId, pid), deviceMap == null ? null : deviceMap::get);
        PeerRecord rec = new PeerRecord(sceneId, id, cfg);
        if (password != null) rec.activeSecret = rec.savedSecret = secrets.save(sceneId, id, password);
        try {
            syncLowerBindingsLocked(rec);
            if (startNow && "LOCAL".equals(cfg.path("source").asText())) {
                switchRuntimeLocked(rec, rec, prepared, () -> persistPeerLocked(rec));
            } else {
                persistPeerLocked(rec);
            }
        } catch (RuntimeException failure) {
            secrets.retire(rec.activeSecret);
            throw failure;
        }
        peerSeq.incrementAndGet();
        byScene.computeIfAbsent(sceneId, key -> orderedIndex()).put(id, rec);
        return id;
    }

    public ObjectNode createPeer(OperationEngine ops, String requestId, String fingerprint,
                                 String sceneId, ObjectNode body) {
        ObjectNode input = body.deepCopy();
        ObjectNode target = peerTarget(sceneId, "new");
        return ops.submit(requestId, fingerprint, "createPeer", List.of(target), () -> {
            Map<String, ObjectNode> deviceMap = deviceSnapshotMap(sceneId);
            synchronized (this) {
                scenes.requireExists(sceneId);
                String nextId = "P" + (peerSeq.get() + 1);
                var cfg = configuration.sanitized(input, nextId, null, false);
                configuration.prepare(sceneId, nextId, cfg, input.path("password").asText(null), defaults,
                        pid -> peerConfigInScene(sceneId, pid), deviceMap::get);
                resolveRegistrationSaveLocked(sceneId, input);
            }
        }, handle -> {
            Map<String, ObjectNode> deviceMap = deviceSnapshotMap(sceneId);
            synchronized (this) {
                String existingId = resolveRegistrationSaveLocked(sceneId, input);
                if (existingId != null && !existingId.isBlank()) {
                    return success(peerTarget(sceneId, existingId), "SAVED");
                }
                String id = createLocked(sceneId, input, false, false, deviceMap);
                runtime.bumpInstanceRevision();
                return success(peerTarget(sceneId, id), "SAVED");
            }
        });
    }

    private static ObjectNode peerTarget(String sceneId, String peerId) {
        return StrictJson.obj().put("kind", "PEER").put("id", peerId).put("sceneId", sceneId);
    }

    private static OperationEngine.Outcome success(ObjectNode target, String effect) {
        ObjectNode result = StrictJson.obj().put("state", "SUCCEEDED").put("effect", effect);
        result.set("target", target.deepCopy());
        return OperationEngine.Outcome.succeeded(effect, List.of(result),
                Map.of("peerId", target.path("id").asText(), "sceneId", target.path("sceneId").asText()));
    }

    private record Update(ObjectNode config, String existingSecret, boolean replacePassword,
                          boolean pending, boolean discard, PeerConfiguration.Prepared runtime) {}

    private PeerConfiguration.Prepared prepared(PeerRecord rec, ObjectNode cfg, String secretId, ObjectNode settings) {
        return prepared(rec, cfg, secretId, settings, null);
    }

    private PeerConfiguration.Prepared prepared(PeerRecord rec, ObjectNode cfg, String secretId, ObjectNode settings,
                                                Map<String, ObjectNode> deviceMap) {
        return configuration.prepare(rec.sceneId, rec.peerId, cfg, secrets.load(rec.sceneId, rec.peerId, secretId), settings,
                pid -> peerConfigInScene(rec.sceneId, pid), deviceMap == null ? null : deviceMap::get);
    }

    private Update update(PeerRecord rec, ObjectNode body, boolean resolve, Map<String, ObjectNode> deviceMap) {
        if (resolve) {
            if (!"PENDING".equals(rec.applyState)) {
                throw V2Exception.unprocessable("PRECONDITION", "没有待生效配置", "请先保存待生效的版本");
            }
            if ("DISCARD".equals(body.path("action").asText())) {
                return new Update(rec.active, rec.activeSecret, false, false, true, null);
            }
            if (!"APPLY".equals(body.path("action").asText())) throw V2Exception.invalidInput("无效处理动作", "/action");
            return new Update(rec.saved, rec.savedSecret, false, false, false,
                    prepared(rec, rec.saved, rec.savedSecret, defaults, deviceMap));
        }
        if (!(body.path("config") instanceof ObjectNode raw)) throw V2Exception.invalidInput("缺少配置", "/config");
        ObjectNode cfg = configuration.sanitized(raw, rec.peerId, rec.saved, false);
        String ref = raw.has("clearPassword") || raw.has("password") ? null : rec.savedSecret;
        String password = raw.has("password") ? raw.path("password").asText() : secrets.load(rec.sceneId, rec.peerId, ref);
        var prepared = configuration.prepare(rec.sceneId, rec.peerId, cfg, password, defaults,
                pid -> peerConfigInScene(rec.sceneId, pid), deviceMap == null ? null : deviceMap::get);
        return new Update(cfg, ref, raw.has("password"), "LATER".equals(body.path("apply").asText()), false, prepared);
    }

    private static ArrayNode diff(ObjectNode from, ObjectNode to, boolean credentialChanged) {
        ArrayNode changes = RevisionGuard.diff(from, to);
        if (credentialChanged) changes.addObject().put("path", "/passwordConfigured").put("after", "凭据已变更");
        return changes;
    }

    private static ArrayNode pendingChanges(PeerRecord rec) {
        return diff(rec.active, rec.saved, !Objects.equals(rec.activeSecret, rec.savedSecret));
    }

    private static String impact(PeerRecord rec, ObjectNode body) {
        // APPLY may advance only the active revision while a listener is stopped.
        return rec.sceneId + ":" + rec.peerId + ":" + rec.revision + ":" + rec.activeRevision + ":" + rec.applyState
                + ":" + rec.generation + ":" + rec.state + ":" + StrictJson.sha256Hex(StrictJson.canonical(body));
    }

    private static void checkRevision(PeerRecord rec, Long ifMatch, ObjectNode body, boolean resolve) {
        if (resolve) RevisionGuard.requireHeaderBodyRevisionMatch(ifMatch, body.path("revision").asLong(-1));
        RevisionGuard.requireMatch(ifMatch, rec.revision, () -> pendingChanges(rec));
    }

    public ObjectNode previewConfigure(String sceneId, String peerId, Long ifMatch, ObjectNode body, String bodyFp) {
        Map<String, ObjectNode> deviceMap = deviceSnapshotMap(sceneId);
        synchronized (this) {
            return previewUpdate(requireRecord(sceneId, peerId), ifMatch, body, bodyFp, false, deviceMap);
        }
    }

    public ObjectNode previewApply(String sceneId, String peerId, Long ifMatch, ObjectNode body, String bodyFp) {
        Map<String, ObjectNode> deviceMap = deviceSnapshotMap(sceneId);
        synchronized (this) {
            return previewUpdate(requireRecord(sceneId, peerId), ifMatch, body, bodyFp, true, deviceMap);
        }
    }

    private ObjectNode previewUpdate(PeerRecord rec, Long ifMatch, ObjectNode body, String bodyFp, boolean resolve,
                                     Map<String, ObjectNode> deviceMap) {
        checkRevision(rec, ifMatch, body, resolve);
        Update change = update(rec, body, resolve, deviceMap);
        boolean restart = needsRestart(rec, change);
        if (restart) previewPort(rec, change.runtime);
        ObjectNode target = peerTarget(rec.sceneId, rec.peerId);
        ObjectNode rev = StrictJson.obj().put("revision", rec.revision);
        rev.set("target", target.deepCopy());
        ArrayNode changes = resolve && !change.discard ? pendingChanges(rec)
                : diff(rec.saved, change.config, change.replacePassword || !Objects.equals(rec.savedSecret, change.existingSecret));
        return plans.create(resolve ? "applyPeer" : "configurePeer", bodyFp, impact(rec, body),
                true, restart, false, List.of(target), List.of(), changes, List.of(), List.of(),
                List.of(), List.of(rev), change.pending ? "DEFERRED" : "IMMEDIATE", false, null);
    }

    public ObjectNode executeConfigure(OperationEngine ops, String requestId, String fingerprint,
                                       String sceneId, String peerId, Long ifMatch, String planId, ObjectNode body) {
        return executeUpdate(ops, requestId, fingerprint, sceneId, peerId, ifMatch, planId, body.deepCopy(), false);
    }

    public ObjectNode executeApply(OperationEngine ops, String requestId, String fingerprint,
                                   String sceneId, String peerId, Long ifMatch, String planId, ObjectNode body) {
        return executeUpdate(ops, requestId, fingerprint, sceneId, peerId, ifMatch, planId, body.deepCopy(), true);
    }

    private ObjectNode executeUpdate(OperationEngine ops, String requestId, String fingerprint, String sceneId,
                                     String peerId, Long ifMatch, String planId, ObjectNode body, boolean resolve) {
        ObjectNode target = peerTarget(sceneId, peerId);
        String action = resolve ? "applyPeer" : "configurePeer";
        String bodyFp = PlanEngine.resolveBodyFp(fingerprint);
        Runnable validate = () -> {
            Map<String, ObjectNode> deviceMap = deviceSnapshotMap(sceneId);
            synchronized (this) {
                PeerRecord rec = requireRecord(sceneId, peerId);
                checkRevision(rec, ifMatch, body, resolve);
                plans.verify(planId, action, bodyFp, impact(rec, body), false);
                Update change = update(rec, body, resolve, deviceMap);
                if (needsRestart(rec, change)) previewPort(rec, change.runtime);
            }
        };
        return ops.submit(requestId, fingerprint, action, List.of(target), validate, handle -> {
            Map<String, ObjectNode> deviceMap = deviceSnapshotMap(sceneId);
            synchronized (this) {
                PeerRecord rec = requireRecord(sceneId, peerId);
                checkRevision(rec, ifMatch, body, resolve);
                plans.verify(planId, action, bodyFp, impact(rec, body), false);
                Update change = update(rec, body, resolve, deviceMap);
                if (needsRestart(rec, change)) previewPort(rec, change.runtime);
                return applyUpdate(rec, change, target, resolve);
            }
        });
    }

    private static boolean needsRestart(PeerRecord rec, Update change) {
        if (!"READY".equals(rec.state) || change.pending || change.discard) return false;
        if (change.replacePassword || !Objects.equals(rec.activeSecret, change.existingSecret)) return true;
        ObjectNode before = rec.active.deepCopy();
        ObjectNode after = change.config.deepCopy();
        before.remove(List.of("name", "autoStart"));
        after.remove(List.of("name", "autoStart"));
        if ("LOCAL".equals(rec.active.path("source").asText()) && "GB_LOWER".equals(rec.active.path("role").asText())) {
            before.remove(List.of("uppers", "sharedSources"));
            after.remove(List.of("uppers", "sharedSources"));
        }
        return !before.equals(after);
    }

    private static boolean needsLowerHotUpdate(PeerRecord rec, Update change) {
        if (!"READY".equals(rec.state) || change.pending || change.discard) return false;
        if (!"LOCAL".equals(rec.active.path("source").asText()) || !"GB_LOWER".equals(rec.active.path("role").asText())) {
            return false;
        }
        return !rec.active.path("uppers").equals(change.config.path("uppers"))
                || !rec.active.path("sharedSources").equals(change.config.path("sharedSources"))
                || !rec.active.path("name").equals(change.config.path("name"));
    }

    private OperationEngine.Outcome applyUpdate(PeerRecord rec, Update change, ObjectNode target, boolean resolve) {
        PeerRecord next = new PeerRecord(rec);
        Map<String, ObjectNode> previousBindings = new LinkedHashMap<>();
        rec.bindingsByUpper.forEach((k, v) -> previousBindings.put(k, v.deepCopy()));
        next.revision += resolve && !change.discard ? 0 : 1;
        next.saved = change.config.deepCopy();
        next.savedSecret = change.replacePassword
                ? secrets.save(rec.sceneId, rec.peerId, change.runtime.launch().secret()) : change.existingSecret;
        next.applyState = change.pending ? "PENDING" : "ACTIVE";
        boolean restart = needsRestart(rec, change);
        boolean lowerHotUpdate = !restart && needsLowerHotUpdate(rec, change);
        try {
            if (!change.pending) {
                next.active = next.saved.deepCopy();
                next.activeRevision = next.revision;
                next.activeSecret = next.savedSecret;
                if (lowerHotUpdate && next.running != null) {
                    ObjectNode updatedRunning = next.running.deepCopy();
                    updatedRunning.put("name", next.active.path("name").asText());
                    if (next.active.has("autoStart")) updatedRunning.put("autoStart", next.active.path("autoStart").asBoolean());
                    if (next.active.has("uppers")) updatedRunning.set("uppers", next.active.path("uppers").deepCopy());
                    else updatedRunning.remove("uppers");
                    if (next.active.has("sharedSources")) updatedRunning.set("sharedSources", next.active.path("sharedSources").deepCopy());
                    else updatedRunning.remove("sharedSources");
                    next.running = updatedRunning;
                }
                syncLowerBindingsLocked(next, rec.active);
            }
            if (restart) switchRuntimeLocked(rec, next, change.runtime, () -> persistPeerLocked(next));
            else if (lowerHotUpdate) {
                persistPeerLocked(next);
                gateway.updateLowerConfig(next.peerId, next.running.deepCopy(), next.generation, next.runningLaunch);
            } else persistPeerLocked(next);
        } catch (RuntimeException failure) {
            if (change.replacePassword) secrets.retire(next.savedSecret);
            if (!restart || failure instanceof V2Exception v && "PERSIST_FAILED".equals(v.code)) throw failure;
            if (failure instanceof V2Exception v && "RESTORE_FAILED".equals(v.code)) {
                return failedRestore(target, v);
            }
            PeerRecord rollback = new PeerRecord(rec);
            rollback.saved = rec.active.deepCopy();
            rollback.savedSecret = rec.activeSecret;
            rollback.revision = next.revision + 1;
            rollback.activeRevision = rollback.revision;
            rollback.applyState = "ROLLED_BACK";
            persistPeerLocked(rollback);
            publish(rec, rollback);
            ObjectNode issue = V2Exception.of(200, "APPLY_FAILED", "应用测试端配置失败，保留原有效配置",
                    "APPLY", true, "检查监听、部署授权和测试端状态").toIssueNode();
            ObjectNode res = StrictJson.obj().put("state", "FAILED").put("effect", "ROLLED_BACK");
            res.set("target", target.deepCopy());
            res.set("issue", issue.deepCopy());
            return OperationEngine.Outcome.of("FAILED", "ROLLED_BACK", List.of(res), List.of(), issue, null, Map.of());
        }
        publish(rec, next);
        if (!change.pending && !restart && "GB_LOWER".equals(next.active.path("role").asText())) {
            previousBindings.forEach((upperId, before) -> {
                AuthorityChange.compare(
                        next.sceneId, next.peerId, before, next.bindingsByUpper.get(upperId), authorityObserver);
                // Also revoke per-channel authority when a sharedSource remaps sourceDeviceId/sourceChannelId
                // under the same (channelId, gbId) on a still-registered binding.
                if ("REGISTERED".equals(before.path("state").asText())
                        && next.bindingsByUpper.containsKey(upperId)
                        && "REGISTERED".equals(next.bindingsByUpper.get(upperId).path("state").asText())) {
                    JsonNode prevUp = findUpperEntry(rec.active, upperId);
                    JsonNode nextUp = findUpperEntry(next.active, upperId);
                    if (prevUp != null && nextUp != null) {
                        var oldGrants = PeerConfiguration.resolveLowerSharedChannels(rec.peerId, rec.active, prevUp);
                        var newGrants = PeerConfiguration.resolveLowerSharedChannels(next.peerId, next.active, nextUp);
                        for (var og : oldGrants) {
                            boolean sameCodeRetained = newGrants.stream()
                                    .anyMatch(ng -> ng.channelId().equals(og.channelId()) && ng.sharedCode().equals(og.sharedCode()));
                            boolean exactRetained = newGrants.stream().anyMatch(ng -> ng.equals(og));
                            if (sameCodeRetained && !exactRetained) {
                                authorityObserver.accept(new AuthorityChange(
                                        next.sceneId, "GB28181", next.peerId, upperId, og.channelId(), null, null));
                            }
                        }
                    }
                }
            });
        }
        if (!change.pending && "EXTERNAL".equals(next.active.path("source").asText())) {
            authorityObserver.accept(AuthorityChange.peer(rec.sceneId, rec.peerId));
        }
        return success(target, change.pending ? "PENDING" : "APPLIED");
    }

    private static OperationEngine.Outcome failedRestore(ObjectNode target, V2Exception failure) {
        ObjectNode issue = failure.toIssueNode();
        ObjectNode result = StrictJson.obj().put("state", "FAILED").put("effect", "PARTIAL")
                .put("before", "READY").put("after", "FAILED");
        result.set("target", target.deepCopy());
        result.set("issue", issue.deepCopy());
        ObjectNode cleanup = StrictJson.obj().put("local", "RELEASED").put("remote", "NOT_NEEDED")
                .put("restored", "FAILED");
        cleanup.putArray("remaining").add(result.deepCopy());
        return OperationEngine.Outcome.of("FAILED", "PARTIAL", List.of(result), List.of(), issue, cleanup, Map.of());
    }

    private void publish(PeerRecord previous, PeerRecord next) {
        byScene.get(next.sceneId).put(next.peerId, next);
        retireUnused(previous, next);
        runtime.bumpInstanceRevision();
    }

    private void retireUnused(PeerRecord previous, PeerRecord next) {
        Set<String> unused = new HashSet<>(Arrays.asList(previous.savedSecret, previous.activeSecret));
        if (next != null) {
            unused.remove(next.savedSecret);
            unused.remove(next.activeSecret);
        }
        unused.forEach(secrets::retire);
    }

    public ObjectNode peerPower(OperationEngine ops, String requestId, String fingerprint,
                                String sceneId, String peerId, String action) {
        ObjectNode target = peerTarget(sceneId, peerId);
        return ops.submit(requestId, fingerprint, "peerPower", List.of(target), () -> {
            synchronized (this) {
                PeerRecord rec = requireRecord(sceneId, peerId);
                if (!"LOCAL".equals(rec.active.path("source").asText())) {
                    throw V2Exception.unprocessable("ROLE_MISMATCH", "外部目标不支持本地启停", "仅本地测试端可执行 peerPower");
                }
                if (!Set.of("START", "STOP", "RESTART").contains(action)) throw V2Exception.invalidInput("错误的启停动作", "/action");
                if (!"STOP".equals(action)) previewPort(rec, prepared(rec, rec.active, rec.activeSecret, defaults));
            }
        }, handle -> {
            synchronized (this) {
                PeerRecord rec = requireRecord(sceneId, peerId);
                if ("STOP".equals(action)) stopPeerLocked(rec);
                else if ("START".equals(action) || !"READY".equals(rec.state)) startPeerLocked(rec);
                else {
                    try {
                        switchRuntimeLocked(rec, rec, prepared(rec, rec.active, rec.activeSecret, defaults), () -> {});
                    } catch (V2Exception failure) {
                        if ("RESTORE_FAILED".equals(failure.code)) return failedRestore(target, failure);
                        throw failure;
                    }
                }
                return success(target, "APPLIED");
            }
        });
    }

    /** A cascade has one SIP identity and only the sources explicitly granted to this upper. */
    public record LowerPressureTarget(String sceneId, String peerId, long revision, long generation, ObjectNode binding,
                                      ObjectNode upper, Map<String, String> channels) {
        public String bindingId() { return binding.path("bindingId").asText(); }
    }

    public synchronized LowerPressureTarget lowerPressureTarget(String scene, String id, String upperId, List<String> devices) {
        PeerRecord rec = requireRecord(scene, id);
        requireLowerReady(rec);
        ObjectNode binding = rec.bindingsByUpper.get(upperId);
        JsonNode upper = findUpperEntry(rec.active, upperId);
        if (!"GB_LOWER".equals(rec.active.path("role").asText()) || !"LOCAL".equals(rec.active.path("source").asText())
                || binding == null || upper == null || "MANUAL_OFF".equals(binding.path("state").asText())
                || "PAUSED".equals(binding.path("heartbeat").asText())) {
            throw V2Exception.unprocessable("PRECONDITION", "下级未绑定目标上级，或绑定已手动停用", "检查本地下级的上级绑定");
        }
        Map<String, String> grants = new LinkedHashMap<>();
        for (var grant : PeerConfiguration.resolveLowerSharedChannels(id, rec.active, upper)) {
            grants.putIfAbsent(grant.sourceDeviceId(), grant.channelId());
        }
        if (devices.isEmpty() || !grants.keySet().containsAll(devices)) {
            throw V2Exception.unprocessable("PRECONDITION", "所选设备未全部映射并授权至此上级", "选择下级共享范围内的已有设备");
        }
        return new LowerPressureTarget(scene, id, rec.revision, rec.generation, binding.deepCopy(),
                (ObjectNode) upper.deepCopy(), Map.copyOf(grants));
    }

    public synchronized void checkLowerPressure(LowerPressureTarget target) {
        PeerRecord rec = requireRecord(target.sceneId(), target.peerId());
        requireLowerReady(rec);
        ObjectNode current = rec.bindingsByUpper.get(target.upper().path("peerId").asText());
        if (rec.revision != target.revision() || rec.generation != target.generation() || current == null
                || !target.bindingId().equals(current.path("bindingId").asText())
                || "MANUAL_OFF".equals(current.path("state").asText()) || "PAUSED".equals(current.path("heartbeat").asText())) {
            throw V2Exception.unprocessable("PRECONDITION", "压测期间下级绑定已被修改", "核对下级状态与授权");
        }
    }

    public synchronized DeviceProtocolGateway.RegistrationResult pressureLowerRegistration(
            LowerPressureTarget target, boolean register) {
        checkLowerPressure(target);
        var rec = requireRecord(target.sceneId(), target.peerId());
        var current = findLowerBindingLocked(rec, target.bindingId());
        var result = register
                ? gateway.registerLowerBinding(rec.peerId, target.bindingId(), target.upper(), rec.generation)
                : gateway.releaseLowerBinding(rec.peerId, target.bindingId(), rec.generation);
        if (register && result != null) {
            current.put("state", result.state()).put("heartbeat", result.heartbeat());
            if (result.issue() != null) current.set("issue", result.issue().deepCopy());
            else {
                current.remove("issue");
                current.put("lastAckAt", StrictJson.nowUtc());
            }
        } else {
            current.put("state", "IDLE").put("heartbeat", "NONE");
            current.remove(List.of("issue", "lastAckAt"));
        }
        return result;
    }

    public ObjectNode lowerRegistration(OperationEngine ops, String requestId, String fingerprint,
                                        String sceneId, String peerId, String bindingId, ObjectNode body) {
        ObjectNode target = StrictJson.obj().put("kind", "BINDING").put("id", bindingId).put("sceneId", sceneId).put("peerId", peerId);
        return ops.submit(requestId, fingerprint, "lowerRegistration", List.of(target), () -> {
            synchronized (this) {
                PeerRecord rec = requireRecord(sceneId, peerId);
                if (!"LOCAL".equals(rec.active.path("source").asText()) || !"GB_LOWER".equals(rec.active.path("role").asText())) {
                    throw V2Exception.unprocessable("ROLE_MISMATCH", "仅本地模拟下级支持 lowerRegistration", "请选择本地 GB_LOWER");
                }
                requireLowerReady(rec);
                findLowerBindingLocked(rec, bindingId);
            }
        }, handle -> {
            synchronized (this) {
                PeerRecord rec = requireRecord(sceneId, peerId);
                requireLowerReady(rec);
                ObjectNode b = findLowerBindingLocked(rec, bindingId);
                String action = body.path("action").asText();
                switch (action) {
                    case "REGISTER", "RENEW" -> {
                        ObjectNode upperCfg = null;
                        String targetPeerId = b.path("peerId").asText();
                        for (JsonNode up : rec.active.path("uppers")) {
                            if (targetPeerId.equals(up.path("peerId").asText())) {
                                upperCfg = (ObjectNode) up;
                                break;
                            }
                        }
                        var reg = gateway.registerLowerBinding(peerId, bindingId, upperCfg, rec.generation);
                        b.put("state", reg.state()).put("heartbeat", reg.heartbeat());
                        if (reg.issue() == null && "REGISTERED".equals(reg.state())) {
                            b.put("lastAckAt", StrictJson.nowUtc());
                            b.remove("issue");
                        } else if (reg.issue() != null) {
                            b.set("issue", reg.issue().deepCopy());
                        } else {
                            b.remove("issue");
                        }
                    }
                    case "UNREGISTER" -> {
                        gateway.unregisterLowerBinding(peerId, bindingId, rec.generation);
                        b.put("state", "MANUAL_OFF").put("heartbeat", "NONE");
                    }
                    case "PAUSE_HEARTBEAT" -> {
                        gateway.setLowerHeartbeatPaused(peerId, bindingId, true, rec.generation);
                        b.put("heartbeat", "PAUSED");
                    }
                    case "RESUME_HEARTBEAT" -> {
                        gateway.setLowerHeartbeatPaused(peerId, bindingId, false, rec.generation);
                        b.put("heartbeat", "REGISTERED".equals(b.path("state").asText()) ? "FRESH" : "NONE");
                    }
                    default -> throw V2Exception.invalidInput("无效动作: " + action, "/action");
                }
                if (!"REGISTERED".equals(b.path("state").asText())) {
                    authorityObserver.accept(AuthorityChange.binding(sceneId, peerId, b.path("peerId").asText()));
                    if ("REGISTER".equals(action) || "RENEW".equals(action)) {
                        ObjectNode issue = b.get("issue") instanceof ObjectNode reported ? reported.deepCopy()
                                : V2Exception.of(200, "UNREACHABLE", "上级未确认下级注册", "REGISTER", true,
                                "检查上级准入和地址后重试").toIssueNode();
                        ObjectNode failed = StrictJson.obj().put("state", "FAILED").put("effect", "NONE");
                        failed.set("target", target.deepCopy());
                        return OperationEngine.Outcome.of("FAILED", "NONE", List.of(failed), List.of(), issue, null,
                                Map.of("peerId", peerId));
                    }
                }
                ObjectNode res = StrictJson.obj().put("state", "SUCCEEDED").put("effect", "APPLIED");
                res.set("target", target.deepCopy());
                return OperationEngine.Outcome.succeeded("APPLIED", List.of(res), Map.of("peerId", peerId));
            }
        });
    }

    private static boolean refersTo(JsonNode cfg, String peerId) {
        for (JsonNode upper : cfg.path("uppers")) {
            if (peerId.equals(upper.path("peerId").asText())) return true;
        }
        return false;
    }

    private List<ObjectNode> references(PeerRecord rec, List<ObjectNode> devices) {
        if (!"GB_UPPER".equals(rec.active.path("role").asText())) return List.of();
        List<ObjectNode> refs = new ArrayList<>();
        for (ObjectNode device : devices) {
            if (refersTo(device.path("saved"), rec.peerId) || refersTo(device.path("active"), rec.peerId)) {
                refs.add(StrictJson.obj().put("kind", "DEVICE").put("id", device.at("/status/deviceId").asText())
                        .put("sceneId", rec.sceneId));
            }
        }
        for (PeerRecord peer : byScene.getOrDefault(rec.sceneId, Map.of()).values()) {
            if (refersTo(peer.active, rec.peerId) || refersTo(peer.saved, rec.peerId)
                    || rec.peerId.equals(peer.active.path("upperPeerId").asText(null))
                    || rec.peerId.equals(peer.saved.path("upperPeerId").asText(null))) {
                refs.add(peerTarget(rec.sceneId, peer.peerId));
            }
        }
        refs.sort(Comparator.comparing(target -> target.path("id").asText()));
        return refs;
    }

    public ObjectNode previewDelete(String sceneId, String peerId, Long ifMatch, ObjectNode body, String bodyFp) {
        var deviceSnapshot = devices.deviceSnapshots(sceneId);
        synchronized (this) {
            PeerRecord rec = requireRecord(sceneId, peerId);
            RevisionGuard.requireMatch(ifMatch, rec.revision, StrictJson::arr);
            List<ObjectNode> refs = references(rec, deviceSnapshot);
            List<ObjectNode> issues = refs.stream().map(ref -> V2Exception.resourceConflict(
                    "请先解除设备或下级的上级引用", "/peerId", ref).toIssueNode()).toList();
            ObjectNode target = peerTarget(sceneId, peerId);
            ObjectNode rev = StrictJson.obj().put("revision", rec.revision);
            rev.set("target", target.deepCopy());
            return plans.create("deletePeer", bodyFp, impact(rec, body) + ":" + refs, issues.isEmpty(), false, true,
                    List.of(target), List.of(), StrictJson.arr(), issues, List.of(), List.of(), List.of(rev),
                    "IMMEDIATE", "READY".equals(rec.state), null);
        }
    }

    public ObjectNode executeDelete(OperationEngine ops, String requestId, String fingerprint,
                                    String sceneId, String peerId, Long ifMatch, String planId,
                                    boolean confirmed, ObjectNode body) {
        ObjectNode target = peerTarget(sceneId, peerId);
        ObjectNode request = body.deepCopy();
        String bodyFp = PlanEngine.resolveBodyFp(fingerprint);
        Runnable validate = () -> {
            var snapshot = devices.deviceSnapshots(sceneId);
            synchronized (this) {
                PeerRecord rec = requireRecord(sceneId, peerId);
                RevisionGuard.requireMatch(ifMatch, rec.revision, StrictJson::arr);
                var refs = references(rec, snapshot);
                plans.verify(planId, "deletePeer", bodyFp, impact(rec, request) + ":" + refs, confirmed);
                if (!"DELETE".equals(request.path("confirm").asText())) throw V2Exception.planRequired("删除测试端必须 confirm=DELETE");
                if (!refs.isEmpty()) throw V2Exception.resourceConflict("请先解除设备或下级的上级引用", "/peerId", refs.get(0));
            }
        };
        return ops.submit(requestId, fingerprint, "deletePeer", List.of(target), validate, handle -> {
            synchronized (devices) {
                synchronized (this) {
                    validate.run();
                    PeerRecord rec = requireRecord(sceneId, peerId);
                    boolean running = "READY".equals(rec.state);
                    if (running) stopPeerLocked(rec);
                    try {
                        store.deleteIfExists(peerFile(sceneId, peerId));
                    } catch (RuntimeException failure) {
                        if (running) startPeerLocked(rec);
                        throw failure;
                    }
                    byScene.get(sceneId).remove(peerId);
                    ports.releaseOwner(peerId);
                    retireUnused(rec, null);
                    if ("EXTERNAL".equals(rec.active.path("source").asText())) {
                        authorityObserver.accept(AuthorityChange.peer(sceneId, peerId));
                    }
                    runtime.bumpInstanceRevision();
                    return success(target, "APPLIED");
                }
            }
        });
    }

    /** Acquire device snapshots before peer state to avoid a device -> peer / peer -> device lock cycle. */
    public List<ObjectNode> registrations(String sceneId, String peerId) {
        var devicesNow = devices.deviceSnapshots(sceneId);
        synchronized (this) {
            return registrationRows(requireRecord(sceneId, peerId), devicesNow);
        }
    }

    private List<ObjectNode> registrationRows(PeerRecord rec, List<ObjectNode> snapshot) {
        return RegistrationIndex.rows(rec, snapshot, byScene.getOrDefault(rec.sceneId, Map.of()).values(),
                runtime.runId(), gateway, policy::endpoint);
    }

    public synchronized boolean accepts(PeerProtocolGateway.UpperEvent event) {
        if (!runtime.runId().equals(event.runId())) return false;
        PeerRecord rec = byScene.getOrDefault(event.sceneId(), Map.of()).get(event.upperPeerId());
        return rec != null && rec.generation == event.upperGeneration() && rec.generation > 0
                && "LOCAL".equals(rec.active.path("source").asText()) && "GB_UPPER".equals(rec.active.path("role").asText())
                && ("READY".equals(rec.state) || "EXPIRED".equals(event.method()));
    }

    public ObjectNode discover(OperationEngine ops, String requestId, String fingerprint,
                               String sceneId, String peerId, ObjectNode body) {
        ObjectNode target = StrictJson.obj().put("kind", "PEER").put("id", peerId).put("sceneId", sceneId);
        return ops.submit(requestId, fingerprint, "discover", List.of(target), () -> {
            synchronized (this) {
                PeerRecord rec = requireRecord(sceneId, peerId);
                if (!"LOCAL".equals(rec.active.path("source").asText())
                        || !"ONVIF_CLIENT".equals(rec.active.path("role").asText())
                        || !"READY".equals(rec.state)) {
                    throw V2Exception.unprocessable("PRECONDITION", "discover 仅限已就绪的本地 ONVIF_CLIENT", "先启动本地 ONVIF 客户端");
                }
                if (body.has("targetRef")) policy.validateTargetRef(body.path("targetRef").asText());
            }
        }, handle -> {
            String targetRef = body.path("targetRef").asText("loopback");
            int timeoutMs = body.path("timeoutMs").asInt(2000);
            List<ObjectNode> found = gateway.discoverOnvif(peerId, targetRef, timeoutMs);
            synchronized (this) {
                PeerRecord rec = requireRecord(sceneId, peerId);
                rec.discoveredCount += found.size();
            }
            for (ObjectNode ep : found) {
                ep.put("peerId", peerId).put("sceneId", sceneId);
                policy.registerDiscoveredEndpoint(ep);
            }
            ObjectNode res = StrictJson.obj().put("state", "SUCCEEDED").put("effect", "APPLIED");
            res.set("target", target.deepCopy());
            return OperationEngine.Outcome.succeeded("APPLIED", List.of(res), Map.of("peerId", peerId));
        });
    }

    public List<ObjectNode> relations(String sceneId, String deviceIdFilter, String channelIdFilter,
                                      String peerIdFilter, boolean includeCandidates) {
        var snapshot = devices.deviceSnapshots(sceneId);
        synchronized (this) {
            return RelationIndex.list(sceneId, snapshot, byScene.getOrDefault(sceneId, Map.of()),
                    peer -> registrationRows(peer, snapshot), deviceIdFilter, channelIdFilter, peerIdFilter, includeCandidates);
        }
    }

    /** Called once after wiring adapter bridges. A backup restore never opens listeners. */
    public synchronized void startConfiguredPeers() {
        for (var peers : byScene.values()) {
            for (PeerRecord rec : peers.values()) {
                if (!"LOCAL".equals(rec.active.path("source").asText()) || !rec.active.path("autoStart").asBoolean()) continue;
                try {
                    startPeerLocked(rec);
                } catch (V2Exception unavailable) {
                    // Individual failures are visible on status.issue. Start the remaining listeners.
                }
            }
        }
    }

    public synchronized void planScenePorts(String sceneId, SceneService.StartPorts preview) {
        for (PeerRecord rec : byScene.getOrDefault(sceneId, Map.of()).values()) {
            if (!"LOCAL".equals(rec.active.path("source").asText()) || "READY".equals(rec.state)) continue;
            var candidate = prepared(rec, rec.active, rec.activeSecret, defaults);
            if (isSipPeerRole(rec.active.path("role").asText())) {
                preview.add(rec.peerId, portReservation(rec, candidate.effective(), candidate.range()));
            }
        }
    }

    public void startScenePeers(String sceneId) {
        startScenePeers(sceneId, () -> {});
    }

    public void startScenePeers(String sceneId, Runnable startDevices) {
        record Started(String id, long generation) {}
        Deque<Started> started = new ArrayDeque<>();
        try {
            synchronized (this) {
                for (PeerRecord rec : byScene.getOrDefault(sceneId, Map.of()).values()) {
                    if (!"LOCAL".equals(rec.active.path("source").asText()) || "READY".equals(rec.state)) continue;
                    startPeerLocked(rec);
                    started.push(new Started(rec.peerId, rec.generation));
                }
            }
            // Device startup can call back into peers. Never hold the peer monitor across it.
            startDevices.run();
        } catch (RuntimeException failure) {
            synchronized (this) {
                for (var attempt : started) {
                    var rec = byScene.getOrDefault(sceneId, Map.of()).get(attempt.id());
                    if (rec == null || rec.generation != attempt.generation()) continue;
                    try {
                        stopPeerLocked(rec);
                    } catch (RuntimeException cleanupFailure) {
                        failure.addSuppressed(cleanupFailure);
                    }
                }
            }
            throw failure;
        }
    }

    public synchronized void stopScenePeers(String sceneId) {
        for (PeerRecord rec : byScene.getOrDefault(sceneId, Map.of()).values()) {
            if ("LOCAL".equals(rec.active.path("source").asText())) stopPeerLocked(rec);
        }
    }

    public synchronized void deleteScenePeers(String sceneId) {
        Map<String, PeerRecord> map = byScene.remove(sceneId);
        if (map != null) {
            for (PeerRecord rec : map.values()) {
                if ("LOCAL".equals(rec.active.path("source").asText())) stopPeerLocked(rec);
                ports.releaseOwner(rec.peerId);
                retireUnused(rec, null);
            }
        }
    }

    public synchronized Map<String, String> copyScenePeers(String srcSceneId, String dstSceneId) {
        Map<String, String> peerMap = new LinkedHashMap<>();
        for (PeerRecord src : byScene.getOrDefault(srcSceneId, Map.of()).values()) {
            String newId = "P" + peerSeq.incrementAndGet();
            peerMap.put(src.peerId, newId);
            ObjectNode cfg = src.saved.deepCopy();
            if ("LOCAL".equals(cfg.path("source").asText())) cfg.put("autoStart", false);
            PeerRecord copy = new PeerRecord(dstSceneId, newId, cfg);
            syncLowerBindingsLocked(copy);
            byScene.computeIfAbsent(dstSceneId, k -> orderedIndex()).put(newId, copy);
            persistPeerLocked(copy);
        }
        return peerMap;
    }

    public synchronized void remapLowerPeerReferences(String dstSceneId, Map<String, String> peerIdMap, Map<String, String> deviceIdMap) {
        for (PeerRecord rec : byScene.getOrDefault(dstSceneId, Map.of()).values()) {
            boolean changed = false;
            if ("EXTERNAL".equals(rec.saved.path("source").asText()) && rec.saved.has("upperPeerId") && peerIdMap != null) {
                String mapped = peerIdMap.get(rec.saved.path("upperPeerId").asText());
                if (mapped != null) {
                    rec.saved.put("upperPeerId", mapped);
                    changed = true;
                }
            }
            if ("GB_LOWER".equals(rec.saved.path("role").asText()) && "LOCAL".equals(rec.saved.path("source").asText())) {
                if (peerIdMap != null) {
                    for (JsonNode up : rec.saved.path("uppers")) {
                        String mapped = peerIdMap.get(up.path("peerId").asText());
                        if (mapped != null) { ((ObjectNode) up).put("peerId", mapped); changed = true; }
                    }
                }
                if (deviceIdMap != null) {
                    for (JsonNode ss : rec.saved.path("sharedSources")) {
                        String mapped = deviceIdMap.get(ss.path("deviceId").asText());
                        if (mapped != null) { ((ObjectNode) ss).put("deviceId", mapped); changed = true; }
                    }
                }
            }
            if (changed) {
                rec.active = rec.saved.deepCopy();
                syncLowerBindingsLocked(rec);
                persistPeerLocked(rec);
            }
        }
    }

    public List<ObjectNode> resolvePeers(String name, String sceneId) {
        record Snapshot(String sceneId, String peerId, String name, String role, String state) {}
        List<Snapshot> snaps = new ArrayList<>();
        synchronized (this) {
            for (var e : byScene.entrySet()) {
                if (sceneId != null && !sceneId.equals(e.getKey())) continue;
                for (PeerRecord rec : e.getValue().values()) {
                    String nm = rec.active.path("name").asText();
                    if (name != null && !nm.contains(name) && !rec.peerId.equals(name)) continue;
                    snaps.add(new Snapshot(rec.sceneId, rec.peerId, nm, rec.active.path("role").asText(), rec.state));
                }
            }
        }
        // Resolve scene names outside PeerService monitor to preserve strict lock ordering.
        Map<String, String> sceneNames = new HashMap<>();
        List<ObjectNode> out = new ArrayList<>();
        for (Snapshot s : snaps) {
            String scName = sceneNames.computeIfAbsent(s.sceneId(),
                    sid -> scenes.exists(sid) ? scenes.getScene(sid).path("name").asText() : sid);
            ObjectNode c = StrictJson.obj().put("name", s.name()).put("sceneName", scName)
                    .put("role", s.role()).put("state", s.state());
            c.set("target", StrictJson.obj().put("kind", "PEER").put("id", s.peerId()).put("sceneId", s.sceneId()));
            out.add(c);
        }
        return out;
    }

    public synchronized List<ObjectNode> allPeerTargets() {
        List<ObjectNode> out = new ArrayList<>();
        for (var e : byScene.entrySet()) {
            for (PeerRecord rec : e.getValue().values()) {
                out.add(StrictJson.obj().put("kind", "PEER").put("id", rec.peerId).put("sceneId", rec.sceneId));
            }
        }
        return out;
    }

    public PeerProtocolGateway peerGateway() {
        return gateway;
    }

    public synchronized ObjectNode peerActiveConfigById(String peerId) {
        for (var map : byScene.values()) {
            PeerRecord rec = map.get(peerId);
            if (rec != null) return rec.active.deepCopy();
        }
        return null;
    }

    public synchronized String externalDiagnosticUrl(String sceneId, String peerId) {
        PeerRecord rec = byScene.getOrDefault(sceneId, Map.of()).get(peerId);
        if (rec == null || !"EXTERNAL".equals(rec.active.path("source").asText())) return null;
        String ref = rec.active.path("targetRef").asText(null);
        if (ref == null) return null;
        ObjectNode ep = policy.endpoint(ref);
        return ep != null && ep.has("diagnosticViewUrl") ? ep.path("diagnosticViewUrl").asText() : null;
    }

    public synchronized void rebindInheritingPeers(ObjectNode nextSettings) {
        List<PeerRecord> changed = new ArrayList<>();
        for (var map : byScene.values()) {
            for (var rec : map.values()) {
                if (!"READY".equals(rec.state) || !isSipPeerRole(rec.active.path("role").asText())) continue;
                if (!inheritsChangedSettings(rec, nextSettings)) continue;
                var next = prepared(rec, rec.active, rec.activeSecret, nextSettings);
                previewPort(rec, next);
                changed.add(rec);
            }
        }
        record Rebound(PeerRecord peer, PeerConfiguration.Prepared prior, Integer priorAutoPort) {}
        List<Rebound> applied = new ArrayList<>();
        try {
            for (var rec : changed) {
                var prior = new PeerConfiguration.Prepared(rec.running, rec.runningLaunch, new ResourceRegistry.AutoPort(defaults, null));
                var rebound = new Rebound(rec, prior, rec.lastAutoSipPort);
                switchRuntimeLocked(rec, rec, prepared(rec, rec.active, rec.activeSecret, nextSettings), () -> {});
                applied.add(rebound);
            }
            defaults = nextSettings.deepCopy();
        } catch (RuntimeException failure) {
            Collections.reverse(applied);
            for (var rebound : applied) {
                var rec = rebound.peer();
                try {
                    rec.lastAutoSipPort = rebound.priorAutoPort();
                    switchRuntimeLocked(rec, rec, rebound.prior(), () -> {});
                } catch (RuntimeException rollbackFailure) {
                    stopPeerLocked(rec);
                    rec.state = "FAILED";
                }
            }
            throw failure;
        }
    }

    private static boolean inheritsChangedSettings(PeerRecord rec, ObjectNode settings) {
        JsonNode configured = rec.active.path("network");
        JsonNode running = rec.running.path("network");
        if (!rec.active.has("version") && !settings.path("gbVersion").asText("2016").equals(rec.running.path("version").asText())) {
            return true;
        }
        if (!configured.has("sipPort")) {
            int port = running.path("sipPort").asInt();
            var range = new ResourceRegistry.AutoPort(settings, null);
            if (port < range.first() || port > range.last()) return true;
        }
        if (configured.has("bindIp")) return false;
        JsonNode defaults = settings.path("network");
        String bind = defaults.path("bindIp").asText("127.0.0.1");
        if (!bind.equals(running.path("bindIp").asText())) return true;
        String advertised = defaults.path("advertisedIp").asText("0.0.0.0".equals(bind) ? "127.0.0.1" : bind);
        return !configured.has("advertisedIp") && !advertised.equals(running.path("advertisedIp").asText());
    }

    private void startPeerLocked(PeerRecord rec) {
        if ("READY".equals(rec.state)) return;
        try {
            switchRuntimeLocked(rec, rec, prepared(rec, rec.active, rec.activeSecret, defaults), () -> {});
        } catch (V2Exception unavailable) {
            rec.state = "FAILED";
            rec.issue = unavailable.toIssueNode();
            throw unavailable;
        }
    }

    private static boolean isSipPeerRole(String role) {
        return "GB_UPPER".equals(role) || "GB_LOWER".equals(role);
    }

    private void previewPort(PeerRecord rec, PeerConfiguration.Prepared candidate) {
        ObjectNode effective = candidate.effective().deepCopy();
        if (!isSipPeerRole(effective.path("role").asText())) return;
        ports.previewReplacement(rec.peerId, portReservation(rec, effective, candidate.range()));
    }

    private Runnable portReservation(PeerRecord rec, ObjectNode effective, ResourceRegistry.AutoPort range) {
        if (!isSipPeerRole(effective.path("role").asText())) return () -> {};
        ObjectNode net = (ObjectNode) effective.path("network");
        String ip = net.path("bindIp").asText();
        String transport = net.path("transport").asText("UDP");
        Integer requested = net.has("sipPort") ? net.path("sipPort").asInt() : null;
        var allocation = new ResourceRegistry.AutoPort(range.first(), range.last(), rec.lastAutoSipPort);
        var owner = peerTarget(rec.sceneId, rec.peerId);
        return () -> net.put("sipPort", ports.reserve(ip, requested, transport, "SIP_PEER", false, null, owner, allocation));
    }

    /**
     * Keep the old reservation protected throughout the listener switch and durable config write.
     * Restarting even the previous configuration consumes a new generation.
     */
    private void switchRuntimeLocked(PeerRecord previous, PeerRecord next, PeerConfiguration.Prepared candidate, Runnable persist) {
        boolean running = "READY".equals(previous.state);
        ObjectNode oldListener = previous.running;
        PeerProtocolGateway.Launch oldLaunch = previous.runningLaunch;
        ObjectNode effective = candidate.effective().deepCopy();
        boolean automatic = isSipPeerRole(effective.path("role").asText()) && !effective.path("network").has("sipPort");
        try (var change = ports.replace(previous.peerId, portReservation(previous, effective, candidate.range()))) {
            if (running) stopGateway(previous);
            try {
                launch(next, effective, candidate.launch(), automatic ? change : null);
                persist.run();
                change.commit();
                if (automatic) next.lastAutoSipPort = effective.at("/network/sipPort").asInt();
            } catch (RuntimeException failure) {
                previous.generation = next.generation;
                stopGateway(next);
                change.restore();
                if (running) {
                    try {
                        launch(previous, oldListener, oldLaunch, null);
                    } catch (RuntimeException rollbackFailure) {
                        stopGateway(previous);
                        ports.releaseOwner(previous.peerId);
                        previous.state = "FAILED";
                        syncLowerBindingsLocked(previous);
                        var unavailable = V2Exception.of(200, "RESTORE_FAILED", "新旧监听均未能启动，测试端已停止",
                                "RESTORE", true, "核对监听和凭据后用 peerPower START 重试");
                        previous.issue = unavailable.toIssueNode();
                        throw unavailable;
                    }
                }
                throw failure;
            }
        }
    }

    private void launch(PeerRecord rec, ObjectNode effective, PeerProtocolGateway.Launch launch,
                        ResourceRegistry.Change automatic) {
        String role = effective.path("role").asText();
        ObjectNode network = isSipPeerRole(role) ? (ObjectNode) effective.path("network") : null;
        String transport = network == null ? "UDP" : network.path("transport").asText("UDP");
        while (true) {
            rec.generation = lastGenerations.merge(rec.peerId, 1L, Long::sum);
            try {
                gateway.startPeer(rec.peerId, role, effective.deepCopy(), rec.generation, launch);
                if (network != null) {
                    int port = network.path("sipPort").asInt();
                    Integer reported = gateway.boundSipPort(rec.peerId);
                    if (reported != null && reported != port) throw new IllegalStateException("监听端口与预留不符");
                    if (reported != null) ports.markState(network.path("bindIp").asText(), port, transport, "LISTENING");
                }
                break;
            } catch (RuntimeException failure) {
                if (network == null || !isBusyPort(failure, network.path("sipPort").asInt())) {
                    throw V2Exception.of(200, "APPLY_FAILED", "测试端启动失败", "APPLY", true, "检查协议监听、凭据和部署授权");
                }
                String ip = network.path("bindIp").asText();
                int port = network.path("sipPort").asInt();
                if (automatic == null) {
                    throw V2Exception.resourceConflict("测试端监听端口冲突 " + ip + ":" + port + "/" + transport + " (SIP_PEER)",
                            "/network/sipPort", peerTarget(rec.sceneId, rec.peerId));
                }
                stopGateway(rec);
                network.put("sipPort", automatic.retryAutomatic(ip, port, transport));
            }
        }
        rec.running = effective.deepCopy();
        rec.runningLaunch = launch;
        rec.state = "READY";
        rec.issue = null;
        syncLowerBindingsLocked(rec);
    }

    private static boolean isBusyPort(RuntimeException failure, int assigned) {
        if (failure.getSuppressed().length != 0) return false;
        if (failure instanceof DeviceProtocolGateway.ListenerPortInUse busy) {
            return "sipPort".equals(busy.field) && assigned == busy.port;
        }
        // The original peer gateway wraps a UDP bind failure directly.
        return failure instanceof IllegalStateException && failure.getCause() instanceof java.net.BindException bind
                && "Address already in use".equals(bind.getMessage());
    }

    private void stopGateway(PeerRecord rec) {
        try {
            gateway.stopPeer(rec.peerId, rec.active.path("role").asText(), rec.generation);
        } catch (RuntimeException failure) {
            throw V2Exception.of(200, "RELEASE_PENDING", "测试端停止失败", "RELEASE", true, "检查资源占用并重试");
        }
        rec.running = null;
        rec.runningLaunch = null;
        rec.issue = null;
        rec.state = "STOPPED";
        authorityObserver.accept(AuthorityChange.peer(rec.sceneId, rec.peerId));
    }

    private void stopPeerLocked(PeerRecord rec) {
        if ("STOPPED".equals(rec.state)) return;
        stopGateway(rec);
        ports.releaseOwner(rec.peerId);
        syncLowerBindingsLocked(rec);
    }

    private void syncLowerBindingsLocked(PeerRecord rec) {
        syncLowerBindingsLocked(rec, null);
    }

    private void syncLowerBindingsLocked(PeerRecord rec, ObjectNode previousActive) {
        if (!"GB_LOWER".equals(rec.active.path("role").asText())) return;
        Map<String, ObjectNode> ordered = new LinkedHashMap<>();
        for (JsonNode up : rec.active.path("uppers")) {
            String pid = up.path("peerId").asText();
            String bid = rec.bindingIdByUpper.computeIfAbsent(pid, k -> "LB" + bindSeq.incrementAndGet());
            ObjectNode b = rec.bindingsByUpper.get(pid);
            if (b == null) {
                b = StrictJson.obj().put("bindingId", bid).put("peerId", pid);
            }
            String identity = up.path("gbId").asText(rec.active.path("gbId").asText());
            boolean credChanged = false;
            boolean transportChanged = false;
            if (previousActive != null) {
                JsonNode prevUp = findUpperEntry(previousActive, pid);
                if (prevUp != null) {
                    if (!Objects.equals(prevUp.path("credentialRef").asText(null),
                            up.path("credentialRef").asText(null))) {
                        credChanged = true;
                    }
                    String prevTr = prevUp.path("transport").asText(previousActive.at("/network/transport").asText("UDP"));
                    String currTr = up.path("transport").asText(rec.active.at("/network/transport").asText("UDP"));
                    if (!Objects.equals(prevTr, currTr)) {
                        transportChanged = true;
                    }
                }
            }
            boolean identityChanged = b.has("gbId") && !identity.equals(b.path("gbId").asText());
            if (!"READY".equals(rec.state) || b.path("generation").asLong(-1) != rec.generation) {
                b.put("state", "IDLE").put("heartbeat", "NONE");
                b.remove(List.of("issue", "lastAckAt", "leaseId", "expiresAt", "lastHeartbeatAt", "upperGeneration"));
            } else if (identityChanged || credChanged || transportChanged) {
                if (!"MANUAL_OFF".equals(b.path("state").asText())) b.put("state", "IDLE");
                b.put("heartbeat", "NONE");
                b.remove(List.of("issue", "lastAckAt", "leaseId", "expiresAt", "lastHeartbeatAt", "upperGeneration"));
            }
            b.put("generation", rec.generation);
            b.put("gbId", identity);
            ArrayNode shared = b.putArray("sharedChannels");
            for (PeerConfiguration.LowerSharedChannel sc : PeerConfiguration.resolveLowerSharedChannels(rec.peerId, rec.active, up)) {
                shared.addObject().put("channelId", sc.channelId()).put("gbId", sc.sharedCode());
            }
            ordered.put(pid, b);
        }
        rec.bindingsByUpper.clear();
        rec.bindingsByUpper.putAll(ordered);
        rec.bindingIdByUpper.keySet().retainAll(ordered.keySet());
    }

    private static JsonNode findUpperEntry(JsonNode cfg, String upperPeerId) {
        for (JsonNode up : cfg.path("uppers")) {
            if (upperPeerId.equals(up.path("peerId").asText())) return up;
        }
        return null;
    }

    /** Forwards a source device channel alarm through all matching ready LOCAL GB_LOWER peers in the scene. */
    public List<LowerAlarmDelivery> forwardLowerAlarm(String sceneId, String sourceDeviceId,
                                                      String sourceChannelId, ObjectNode alarm) {
        record Dispatch(String lowerPeerId, String lowerChannelId, List<ObjectNode> bindings) {}
        List<Dispatch> dispatches = new ArrayList<>();
        synchronized (this) {
            for (PeerRecord rec : byScene.getOrDefault(sceneId, Map.of()).values()) {
                if (!"LOCAL".equals(rec.active.path("source").asText())
                        || !"GB_LOWER".equals(rec.active.path("role").asText())
                        || !"READY".equals(rec.state) || rec.generation < 1) continue;
                String lowerChannelId = null;
                for (JsonNode ss : rec.active.path("sharedSources")) {
                    if (sourceDeviceId.equals(ss.path("deviceId").asText())
                            && sourceChannelId.equals(ss.path("sourceChannelId").asText())) {
                        lowerChannelId = ss.path("channelId").asText();
                        break;
                    }
                }
                if (lowerChannelId == null) continue;
                List<ObjectNode> eligible = new ArrayList<>();
                for (ObjectNode b : rec.bindingsByUpper.values()) {
                    if (!"REGISTERED".equals(b.path("state").asText())
                            || b.path("generation").asLong(-1L) != rec.generation) continue;
                    boolean granted = false;
                    for (JsonNode sc : b.path("sharedChannels")) {
                        if (lowerChannelId.equals(sc.path("channelId").asText())
                                && sc.path("gbId").asText("").matches("[0-9]{20}")) {
                            granted = true;
                            break;
                        }
                    }
                    if (granted) eligible.add(b.deepCopy());
                }
                if (!eligible.isEmpty()) dispatches.add(new Dispatch(rec.peerId, lowerChannelId, eligible));
            }
        }
        if (dispatches.isEmpty()) return List.of();
        List<LowerAlarmDelivery> out = new ArrayList<>();
        for (Dispatch d : dispatches) {
            List<DeviceProtocolGateway.AlarmDeliveryEvidence> evs = gateway.deliverLowerAlarm(
                    sceneId, d.lowerPeerId(), d.lowerChannelId(), alarm.deepCopy(), d.bindings());
            if (evs != null) {
                for (var ev : evs) {
                    if (ev != null) {
                        out.add(new LowerAlarmDelivery(d.lowerPeerId(), d.lowerChannelId(),
                                sourceDeviceId, sourceChannelId, ev));
                    }
                }
            }
        }
        return out;
    }

    private static void requireLowerReady(PeerRecord rec) {
        if (!"READY".equals(rec.state)) {
            throw V2Exception.unprocessable("PRECONDITION", "下级未就绪", "先启动本地国标下级");
        }
    }

    private static ObjectNode findLowerBindingLocked(PeerRecord rec, String bindingId) {
        for (ObjectNode b : rec.bindingsByUpper.values()) {
            if (bindingId.equals(b.path("bindingId").asText())) return b;
        }
        throw V2Exception.notFound("模拟下级未找到绑定: " + bindingId);
    }

    private boolean credentialReady(PeerRecord rec, ObjectNode cfg, String secretId) {
        try {
            var launch = prepared(rec, cfg, secretId, defaults).launch();
            if (launch.secret() != null || cfg.has("credentialRef")) return true;
            if (cfg.has("targetRef") && !cfg.path("role").asText().startsWith("GB_")) {
                ObjectNode endpoint = policy.endpoint(cfg.path("targetRef").asText());
                return endpoint != null && endpoint.path("credentialReady").asBoolean();
            }
            return false;
        } catch (V2Exception unavailable) {
            return false;
        }
    }

    private ObjectNode configView(PeerRecord rec, ObjectNode cfg, String secretId) {
        ObjectNode out = cfg.deepCopy();
        if (cfg.path("role").asText().startsWith("GB_")) {
            if ("LOCAL".equals(cfg.path("source").asText())) PeerConfiguration.applyGbDefaults(out);
            out.put("passwordConfigured", secretId != null);
            out.put("credentialReady", credentialReady(rec, cfg, secretId));
        }
        return out;
    }

    private ObjectNode toPeerView(PeerRecord rec, List<ObjectNode> snapshot) {
        ObjectNode out = StrictJson.obj();
        out.set("saved", configView(rec, rec.saved, rec.savedSecret));
        ObjectNode active = configView(rec, rec.active, rec.activeSecret);
        out.set("active", active);
        out.put("revision", rec.revision);
        out.put("activeRevision", rec.activeRevision);
        out.put("applyState", rec.applyState);

        String role = rec.active.path("role").asText();
        String source = rec.active.path("source").asText();
        ObjectNode st = StrictJson.obj()
                .put("peerId", rec.peerId)
                .put("sceneId", rec.sceneId)
                .put("name", rec.active.path("name").asText())
                .put("source", source)
                .put("role", role)
                .put("state", rec.state)
                .put("generation", rec.generation);
        if (rec.issue != null) st.set("issue", rec.issue.deepCopy());
        if (active.has("passwordConfigured")) {
            st.put("passwordConfigured", active.path("passwordConfigured").asBoolean());
            st.put("credentialReady", active.path("credentialReady").asBoolean());
        } else {
            st.put("credentialReady", credentialReady(rec, rec.active, rec.activeSecret));
        }
        if (rec.running != null && isSipPeerRole(role)) {
            JsonNode net = rec.running.path("network");
            st.put("transport", net.path("transport").asText());
            st.putObject("listenAddress").put("ip", net.path("bindIp").asText()).put("port", net.path("sipPort").asInt());
            st.putObject("advertisedAddress").put("ip", net.path("advertisedIp").asText()).put("port", net.path("sipPort").asInt());
        }
        if ("GB_UPPER".equals(role) && "LOCAL".equals(source)) {
            RegistrationIndex.projectStatus(st, registrationRows(rec, snapshot));
        }
        ArrayNode associations = st.putArray("associations");
        references(rec, snapshot).forEach(associations::add);
        if ("GB_LOWER".equals(role)) {
            ArrayNode bArr = st.putArray("bindings");
            rec.bindingsByUpper.values().forEach(b -> bArr.add(b.deepCopy()));
        } else if ("ONVIF_CLIENT".equals(role)) {
            st.put("discoveredCount", rec.discoveredCount).put("visitedCount", rec.visitedCount);
        }
        out.set("status", st);
        return out;
    }

    private Path peerFile(String sceneId, String peerId) {
        return store.resolve("scenes", sceneId, "peers", peerId + ".json");
    }

    private void persistPeerLocked(PeerRecord rec) {
        ObjectNode doc = StrictJson.obj()
                .put("peerId", rec.peerId)
                .put("sceneId", rec.sceneId)
                .put("revision", rec.revision)
                .put("activeRevision", rec.activeRevision)
                .put("applyState", rec.applyState);
        if (rec.savedSecret != null) doc.put("savedSecretId", rec.savedSecret);
        if (rec.activeSecret != null) doc.put("activeSecretId", rec.activeSecret);
        doc.set("saved", rec.saved);
        doc.set("active", rec.active);
        store.writeAtomic(peerFile(rec.sceneId, rec.peerId), doc);
    }
}
