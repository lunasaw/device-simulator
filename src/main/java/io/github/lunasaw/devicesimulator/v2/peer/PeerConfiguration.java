package io.github.lunasaw.devicesimulator.v2.peer;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.devicesimulator.v2.adapter.LoopbackProtocolRegistry;
import io.github.lunasaw.devicesimulator.v2.adapter.PeerProtocolGateway;
import io.github.lunasaw.devicesimulator.v2.http.OpenApiCatalog;
import io.github.lunasaw.devicesimulator.v2.http.OpenApiSchemaValidator;
import io.github.lunasaw.devicesimulator.v2.http.V2Exception;
import io.github.lunasaw.devicesimulator.v2.runtime.DeploymentPolicy;
import io.github.lunasaw.devicesimulator.v2.runtime.ResourceRegistry;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Pattern;

/** Shared validation for create, plan, activation, restart and settings-induced listener changes. */
public final class PeerConfiguration {
    private static final Pattern SIMPLE_CHANNEL_NUM = Pattern.compile("^[A-Za-z]?([0-9]{1,4})$");

    record Prepared(ObjectNode effective, PeerProtocolGateway.Launch launch, ResourceRegistry.AutoPort range) {}

    public record LowerSharedChannel(String channelId, String sourceDeviceId, String sourceChannelId, String sharedCode) {}

    private final OpenApiCatalog catalog = OpenApiCatalog.load();
    private final OpenApiSchemaValidator validator = new OpenApiSchemaValidator(catalog);
    private final DeploymentPolicy policy;
    private final ResourceRegistry ports;
    private final String runId;

    PeerConfiguration(DeploymentPolicy policy, ResourceRegistry ports, String runId) {
        this.policy = policy;
        this.ports = ports;
        this.runId = runId;
    }

    ObjectNode checkImport(JsonNode input) {
        // Scene imports carry an old ID, callers may already have resolved the envelope.
        if (input.has("config")) {
            validator.validateOrThrow(catalog.schema("DS2SceneDocument").at("/properties/peers/items"), input);
            input = input.get("config");
        } else {
            validator.validateOrThrow(catalog.schema("DS2ImportedPeer"), input);
        }
        return (ObjectNode) input;
    }

    /** A single compatibility path for the pre-rc.4 internal, inert loopback test target. */
    private static boolean legacyEndpoint(ObjectNode cfg) {
        JsonNode endpoint = cfg.path("endpoint");
        return "EXTERNAL".equals(cfg.path("source").asText()) && cfg.size() == 4 && cfg.has("name")
                && endpoint.size() == 2 && "127.0.0.1".equals(endpoint.path("host").asText())
                && endpoint.path("port").isInt() && endpoint.path("port").asInt() > 0 && endpoint.path("port").asInt() <= 65535;
    }

    ObjectNode sanitized(ObjectNode input, String peerId, ObjectNode previous, boolean direct) {
        String role = input.path("role").asText();
        String source = input.path("source").asText();
        boolean local = "LOCAL".equals(source);
        boolean valid = local ? Set.of("GB_UPPER", "GB_LOWER", "ONVIF_CLIENT").contains(role)
                : "EXTERNAL".equals(source) && Set.of("GB_UPPER", "GB_LOWER", "GB_DEVICE", "ONVIF_CLIENT", "ONVIF_DEVICE").contains(role);
        if (!valid) throw V2Exception.unprocessable("ROLE_MISMATCH", "测试端来源与角色不匹配", "本地设备请从设备管理创建");
        if (previous != null && (!previous.path("source").asText().equals(source) || !previous.path("role").asText().equals(role))) {
            throw V2Exception.invalidInput("测试端不可更换 source 或 role", "/config/role");
        }
        if (direct && legacyEndpoint(input)) return input.deepCopy();
        if (input.path("name").asText("").isBlank()) throw V2Exception.invalidInput("测试端名称不能为空白", "/name");
        validator.validateOrThrow(catalog.schema(previous == null ? "DS2PeerCreate" : "DS2PeerUpdate"), input);
        ObjectNode cfg = input.deepCopy();
        cfg.remove("password");
        cfg.remove("clearPassword");
        cfg.remove("registrationRef");
        if (local && role.startsWith("GB_")) {
            assignGbId(cfg, peerId, previous);
            // A cleared, copied or lost rc.4 secret must never turn into a legacy default.
            boolean explicit = input.has("password") || input.has("clearPassword")
                    || (cfg.has("credentialRef") && !policy.isLegacyGbCredential(cfg.path("credentialRef").asText()))
                    || (previous != null && !legacySecurity(previous));
            if (explicit) {
                if ("GB_UPPER".equals(role) && !cfg.has("authMode")) cfg.put("authMode", "DIGEST");
                if ("GB_LOWER".equals(role) && !cfg.has("realm")) cfg.put("realm", defaultRealm(cfg));
            } else if (previous != null && previous.path("gbId").equals(cfg.path("gbId"))
                    && previous.path("credentialRef").equals(cfg.path("credentialRef"))) {
                retainLegacyDefaults(previous, cfg);
            }
        }
        return cfg;
    }

    /** Editing a projected legacy peer with KEEP echoes defaults that were absent on disk. */
    private static void retainLegacyDefaults(ObjectNode previous, ObjectNode cfg) {
        var projected = previous.deepCopy();
        applyGbDefaults(projected);
        var security = List.of("realm", "authMode", "registrationPolicy");
        if (!security.stream().allMatch(key -> projected.path(key).equals(cfg.path(key)))) return;
        cfg.remove(security);
        if (!previous.has("responsePolicy") && projected.path("responsePolicy").equals(cfg.path("responsePolicy"))) {
            cfg.remove("responsePolicy");
        }
        for (String key : List.of("uppers", "sharedSources")) {
            if (!previous.has(key) && cfg.path(key).isArray() && cfg.path(key).isEmpty()) cfg.remove(key);
        }
        if (!previous.has("network") && cfg.path("network").size() == 1
                && "SHARED_IP".equals(cfg.at("/network/mode").asText())) cfg.remove("network");
    }

    static void assignGbId(ObjectNode cfg, String peerId, ObjectNode previous) {
        if (cfg.has("gbId") || !"LOCAL".equals(cfg.path("source").asText()) || !cfg.path("role").asText().startsWith("GB_")) return;
        if (previous != null && previous.has("gbId")) {
            cfg.put("gbId", previous.path("gbId").asText());
        } else {
            String prefix = "GB_UPPER".equals(cfg.path("role").asText()) ? "3402000000200" : "3402000000201";
            cfg.put("gbId", String.format(Locale.ROOT, "%s%07d", prefix, Long.parseLong(peerId.substring(1))));
        }
    }

    Prepared prepare(String sceneId, ObjectNode cfg, String localPassword, ObjectNode defaults) {
        return prepare(sceneId, null, cfg, localPassword, defaults, id -> null, null);
    }

    Prepared prepare(String sceneId, ObjectNode cfg, String localPassword, ObjectNode defaults,
                     Function<String, ObjectNode> peerInScene) {
        return prepare(sceneId, null, cfg, localPassword, defaults, peerInScene, null);
    }

    Prepared prepare(String sceneId, String peerId, ObjectNode cfg, String localPassword, ObjectNode defaults,
                     Function<String, ObjectNode> peerInScene, Function<String, ObjectNode> deviceInScene) {
        ObjectNode effective = cfg.deepCopy();
        String role = cfg.path("role").asText();
        String source = cfg.path("source").asText();
        boolean gb = role.startsWith("GB_");
        boolean local = "LOCAL".equals(source);
        boolean upper = local && "GB_UPPER".equals(role);
        boolean loopback = true;
        Set<String> allowed = Set.of();
        if (!local) validateExternal(cfg, peerInScene);
        if (gb) checkSupport(cfg);
        if (local && gb) {
            ObjectNode net = effective.has("network") ? (ObjectNode) effective.get("network") : effective.putObject("network");
            if (!net.has("mode")) net.put("mode", "SHARED_IP");
            if (!net.has("transport")) net.put("transport", "UDP");
            if (!net.has("bindIp")) {
                net.put("bindIp", defaults.at("/network/bindIp").asText("127.0.0.1"));
                if (!net.has("advertisedIp") && defaults.path("network").has("advertisedIp")) {
                    net.put("advertisedIp", defaults.at("/network/advertisedIp").asText());
                }
            }
            ports.validateNetworkConfig(net, "/network");
            if ("SHARED_LISTENER".equals(net.path("mode").asText())) {
                throw V2Exception.unprocessable("UNSUPPORTED", "当前国标测试端不支持共享信令监听", "请使用独立端口");
            }
            String bind = net.path("bindIp").asText();
            String advertised = policy.resolveAdvertisedIp(bind, net);
            net.put("advertisedIp", advertised);
            loopback = bind.startsWith("127.") && advertised.startsWith("127.");
            if (!effective.has("version")) effective.put("version", defaults.path("gbVersion").asText("2016"));
            checkSupport(effective);
            applyGbDefaults(effective);
            if (upper) {
                allowed = policy.registrationIds(effective, loopback);
            } else {
                validateLowerCascade(peerId, cfg, effective, peerInScene, deviceInScene);
            }
        }

        String ref = cfg.path("credentialRef").asText(null);
        String secret = localPassword;
        if (upper && "NONE".equals(effective.path("authMode").asText())) {
            policy.requireNoAuthAllowed();
            if (secret != null || ref != null) throw V2Exception.invalidInput("免鉴权与口令或凭据别名互斥", "/authMode");
        } else {
            boolean legacy = local && gb && loopback && legacySecurity(cfg);
            if (ref != null && !(legacy && policy.isLegacyGbCredential(ref))) {
                String aliasSecret = policy.requireCredential(ref, gb ? "GB28181" : "ONVIF", source);
                if (secret == null && gb) secret = aliasSecret;
            }
            if (!local && gb && cfg.has("targetRef") && (secret == null || "GB_UPPER".equals(role))) {
                // A configured target credential must still be valid when a local password takes precedence.
                String endpointSecret = policy.externalGbCredential(cfg.path("targetRef").asText());
                if (secret == null) secret = endpointSecret;
            }
            if (local && gb && secret == null) {
                if (!legacy) {
                    throw V2Exception.unprocessable("MISSING_REFERENCE", "国标凭据缺失", "提供口令或有效的部署凭据别名");
                }
                secret = LoopbackProtocolRegistry.DEFAULT_LOCAL_GB_PASSWORD;
            }
        }
        return new Prepared(effective, new PeerProtocolGateway.Launch(sceneId, runId, secret, allowed),
                new ResourceRegistry.AutoPort(defaults, null));
    }

    private void validateLowerCascade(String peerId, ObjectNode rawCfg, ObjectNode effective,
                                      Function<String, ObjectNode> peerInScene,
                                      Function<String, ObjectNode> deviceInScene) {
        String lowerTransport = effective.path("network").path("transport").asText("UDP");
        boolean lowerExplicitTransport = rawCfg.path("network").has("transport");
        String lowerGbId = effective.path("gbId").asText("");
        if (!lowerGbId.matches("[0-9]{20}")) {
            throw V2Exception.invalidInput("下级国标编码必须为 20 位数字", "/gbId");
        }
        Map<String, JsonNode> sourcesByChannel = new LinkedHashMap<>();
        Set<String> seenSourcePairs = new HashSet<>();
        Set<String> seenExplicitSourceGb = new HashSet<>();
        for (JsonNode ss : effective.path("sharedSources")) {
            String chId = ss.path("channelId").asText("").strip();
            String devId = ss.path("deviceId").asText("").strip();
            String srcChId = ss.path("sourceChannelId").asText("").strip();
            if (chId.isBlank() || devId.isBlank() || srcChId.isBlank()) {
                throw V2Exception.invalidInput("sharedSources 必须提供有效的 channelId、deviceId 和 sourceChannelId", "/sharedSources");
            }
            if (sourcesByChannel.putIfAbsent(chId, ss) != null) {
                throw V2Exception.invalidInput("sharedSources 中下级 channelId 不可重复: " + chId, "/sharedSources");
            }
            if (!seenSourcePairs.add(devId + "\0" + srcChId)) {
                throw V2Exception.invalidInput("sharedSources 不可重复映射同一源设备通道: " + devId + "/" + srcChId, "/sharedSources");
            }
            if (ss.has("gbId")) {
                String gb = ss.path("gbId").asText("");
                if (!gb.matches("[0-9]{20}")) {
                    throw V2Exception.invalidInput("sharedSources 对外共享编码必须为 20 位数字", "/sharedSources");
                }
                if (!seenExplicitSourceGb.add(gb)) {
                    throw V2Exception.invalidInput("sharedSources 中对外共享编码不可重复: " + gb, "/sharedSources");
                }
            }
            if (deviceInScene != null) {
                ObjectNode dev = deviceInScene.apply(devId);
                if (dev == null) {
                    throw V2Exception.unprocessable("MISSING_REFERENCE",
                            "共享源设备不存在于当前场景: " + devId, "请选择同场景存在的源设备");
                }
                boolean foundChannel = false;
                for (JsonNode ch : dev.at("/active/channels")) {
                    if (srcChId.equals(ch.path("channelId").asText())) {
                        foundChannel = true;
                        break;
                    }
                }
                if (!foundChannel) {
                    throw V2Exception.unprocessable("MISSING_REFERENCE",
                            "共享源通道不存在于设备 " + devId + ": " + srcChId, "请选择源设备已配置的通道");
                }
            }
        }

        Set<String> seenUppers = new HashSet<>();
        for (JsonNode up : effective.path("uppers")) {
            String upPeerId = up.path("peerId").asText("");
            if (upPeerId.isBlank() || !seenUppers.add(upPeerId)) {
                throw V2Exception.invalidInput("上级绑定不可重复", "/uppers");
            }
            checkSupport(up);
            if (lowerExplicitTransport && up.has("transport")
                    && !lowerTransport.equals(up.path("transport").asText())) {
                throw V2Exception.unprocessable("UNSUPPORTED",
                        "下级网络传输与上级绑定传输不一致，不会静默降级", "请保持传输一致");
            }
            ObjectNode upCfg = peerInScene == null ? null : peerInScene.apply(upPeerId);
            if (upCfg != null && !"GB_UPPER".equals(upCfg.path("role").asText())) {
                throw V2Exception.unprocessable("ROLE_MISMATCH",
                        "下级绑定的目标不是国标上级: " + upPeerId, "请选择同场景 GB_UPPER 测试端");
            }
            String bindTr = up.has("transport") ? up.path("transport").asText() : lowerTransport;
            if (upCfg != null && "GB_UPPER".equals(upCfg.path("role").asText())) {
                String upperTr = "LOCAL".equals(upCfg.path("source").asText())
                        ? upCfg.at("/network/transport").asText("UDP")
                        : upCfg.path("transport").asText("UDP");
                if (!bindTr.equals(upperTr)) {
                    throw V2Exception.unprocessable("UNSUPPORTED",
                            "下级绑定传输 (" + bindTr + ") 与目标上级传输 (" + upperTr + ") 不匹配，不会静默降级",
                            "请将下级与目标上级的 SIP 传输配置为一致");
                }
            }
            String credScope = upCfg != null && "EXTERNAL".equals(upCfg.path("source").asText()) ? "EXTERNAL" : "LOCAL";
            if (up.has("credentialRef")) {
                policy.requireCredential(up.path("credentialRef").asText(), "GB28181", credScope);
            }
            String bindingGbId = up.path("gbId").asText(lowerGbId);
            if (!bindingGbId.matches("[0-9]{20}")) {
                throw V2Exception.invalidInput("上级绑定国标编码必须为 20 位数字", "/uppers");
            }
            Set<String> seenGrantChannels = new HashSet<>();
            if (up.has("grants")) {
                for (JsonNode grant : up.path("grants")) {
                    String gCh = grant.path("channelId").asText("").strip();
                    if (gCh.isBlank() || !seenGrantChannels.add(gCh)) {
                        throw V2Exception.invalidInput("同一上级授权内通道不可重复: " + gCh, "/uppers");
                    }
                    if (!sourcesByChannel.containsKey(gCh)) {
                        throw V2Exception.unprocessable("MISSING_REFERENCE",
                                "上级授权引用了未在 sharedSources 中声明的通道: " + gCh,
                                "请先在 sharedSources 中映射该通道");
                    }
                    if (grant.has("gbId") && !grant.path("gbId").asText("").matches("[0-9]{20}")) {
                        throw V2Exception.invalidInput("上级授权对外共享编码必须为 20 位数字", "/uppers");
                    }
                }
            }
            List<LowerSharedChannel> resolved = resolveLowerSharedChannels(effective.path("gbId").asText(), effective, up, peerId);
            Set<String> seenCodes = new HashSet<>();
            for (LowerSharedChannel entry : resolved) {
                String code = entry.sharedCode();
                if (!code.matches("[0-9]{20}")) {
                    throw V2Exception.invalidInput("对外共享编码必须为 20 位数字: " + code, "/uppers");
                }
                if (code.equals(bindingGbId)) {
                    throw V2Exception.invalidInput("对外共享编码不能与下级绑定国标编码相同: " + code, "/uppers");
                }
                if (!seenCodes.add(code)) {
                    throw V2Exception.invalidInput("同一上级绑定内对外共享编码不可重复: " + code, "/uppers");
                }
            }
        }
    }

    /** Deterministic 20-digit shared channel code derived solely from (lowerKey, channelId), independent of array order. */
    public static String stableLowerSharedCode(String lowerKey, String channelId) {
        long peerNum = 0;
        if (lowerKey != null && lowerKey.length() > 1 && lowerKey.substring(1).matches("[0-9]+")) {
            peerNum = Long.parseLong(lowerKey.substring(1)) % 200L;
        } else if (lowerKey != null && !lowerKey.isBlank()) {
            peerNum = Math.floorMod(lowerKey.hashCode(), 200);
        }
        if (channelId != null) {
            var m = SIMPLE_CHANNEL_NUM.matcher(channelId);
            if (m.matches()) {
                long chNum = Long.parseLong(m.group(1));
                if (chNum >= 1 && chNum <= 9999) {
                    return String.format(Locale.ROOT, "3402000000131%03d%04d", peerNum, chNum);
                }
            }
        }
        String hash = io.github.lunasaw.devicesimulator.v2.http.StrictJson.sha256Hex(
                (lowerKey == null ? "" : lowerKey) + "\0" + (channelId == null ? "" : channelId));
        long suffix = (Long.parseUnsignedLong(hash.substring(0, 12), 16) % 8_000_000L) + 2_000_000L;
        return String.format(Locale.ROOT, "3402000000131%07d", suffix);
    }

    /**
     * Resolves per-upper accessible shared channels for a LOCAL GB_LOWER:
     * omitted grants -> inherit all sharedSources; explicit grants: [] -> zero channels;
     * code priority: grant.gbId > sharedSources[].gbId > stable local 20-digit shared code.
     */
    public static List<LowerSharedChannel> resolveLowerSharedChannels(String lowerPeerId, JsonNode lowerConfig, JsonNode upperEntry) {
        return resolveLowerSharedChannels(lowerPeerId, lowerConfig, upperEntry, lowerPeerId);
    }

    private static List<LowerSharedChannel> resolveLowerSharedChannels(String fallbackKey, JsonNode lowerConfig,
                                                                       JsonNode upperEntry, String preferredKey) {
        if (lowerConfig == null || upperEntry == null || !upperEntry.isObject()) return List.of();
        String key = (preferredKey != null && !preferredKey.isBlank()) ? preferredKey : fallbackKey;
        Map<String, JsonNode> sourcesByChannel = new LinkedHashMap<>();
        for (JsonNode ss : lowerConfig.path("sharedSources")) {
            String chId = ss.path("channelId").asText("");
            if (!chId.isBlank()) sourcesByChannel.putIfAbsent(chId, ss);
        }
        if (sourcesByChannel.isEmpty()) return List.of();

        List<LowerSharedChannel> out = new ArrayList<>();
        if (!upperEntry.has("grants")) {
            for (var entry : sourcesByChannel.entrySet()) {
                JsonNode ss = entry.getValue();
                String chId = entry.getKey();
                String code = ss.hasNonNull("gbId") && !ss.path("gbId").asText().isBlank()
                        ? ss.path("gbId").asText()
                        : stableLowerSharedCode(key, chId);
                out.add(new LowerSharedChannel(chId, ss.path("deviceId").asText(), ss.path("sourceChannelId").asText(), code));
            }
            return out;
        }
        for (JsonNode grant : upperEntry.path("grants")) {
            String chId = grant.path("channelId").asText("");
            JsonNode ss = sourcesByChannel.get(chId);
            if (ss == null) continue;
            String code;
            if (grant.hasNonNull("gbId") && !grant.path("gbId").asText().isBlank()) {
                code = grant.path("gbId").asText();
            } else if (ss.hasNonNull("gbId") && !ss.path("gbId").asText().isBlank()) {
                code = ss.path("gbId").asText();
            } else {
                code = stableLowerSharedCode(key, chId);
            }
            out.add(new LowerSharedChannel(chId, ss.path("deviceId").asText(), ss.path("sourceChannelId").asText(), code));
        }
        return out;
    }

    private static boolean legacySecurity(ObjectNode cfg) {
        return !cfg.has("authMode") && !cfg.has("registrationPolicy") && !cfg.has("realm");
    }

    private static String defaultRealm(ObjectNode cfg) {
        String id = cfg.path("gbId").asText();
        if (!id.matches("[0-9]{20}")) throw V2Exception.invalidInput("国标编码必须为 20 位数字", "/gbId");
        return id.substring(0, 10);
    }

    static void applyGbDefaults(ObjectNode cfg) {
        if (!cfg.has("realm")) cfg.put("realm", defaultRealm(cfg));
        if (!cfg.has("responsePolicy")) cfg.put("responsePolicy", "STANDARD");
        if ("GB_UPPER".equals(cfg.path("role").asText())) {
            if (!cfg.has("registrationPolicy")) cfg.put("registrationPolicy", "OPEN");
            if (!cfg.has("authMode")) cfg.put("authMode", "DIGEST");
        }
    }

    private void validateExternal(ObjectNode cfg, Function<String, ObjectNode> peerInScene) {
        String role = cfg.path("role").asText();
        boolean gb = role.startsWith("GB_");
        if (gb) {
            boolean hasRef = cfg.has("targetRef");
            boolean hasAddr = cfg.has("address");
            boolean hasPassive = cfg.has("upperPeerId");
            int branches = (hasRef ? 1 : 0) + (hasAddr ? 1 : 0) + (hasPassive ? 1 : 0);
            if (branches == 0 && legacyEndpoint(cfg)) return;
            if (branches != 1) {
                throw V2Exception.invalidInput("外部国标目标在 targetRef、address、被动身份三分支中必须且仅选其一", "/address");
            }
            if (cfg.has("gbId") && !cfg.path("gbId").asText("").matches("[0-9]{20}")) {
                throw V2Exception.invalidInput("国标编码必须为 20 位数字", "/gbId");
            }
            if (cfg.has("realm")) {
                String realm = cfg.path("realm").asText("");
                if (realm.isBlank() || realm.length() > 64
                        || realm.chars().anyMatch(c -> Character.isISOControl(c) || c == '"' || c == '\\')) {
                    throw V2Exception.invalidInput("国标域不能包含控制字符或引号", "/realm");
                }
            }
            if (hasRef) {
                String ref = cfg.path("targetRef").asText();
                policy.validateTargetRef(ref);
                ObjectNode ep = policy.endpoint(ref);
                if (!role.equals(ep.path("role").asText())) {
                    throw V2Exception.unprocessable("ROLE_MISMATCH", "外部角色与部署目标不匹配", "选择对应角色的目标别名");
                }
                if ("REDACTED".equals(ep.path("address").asText())) throw V2Exception.targetDenied("部署目标地址不可用");
            } else if (hasAddr) {
                JsonNode a = cfg.path("address");
                policy.validateGbAddress(a.path("ip").asText(""), a.path("port").asInt(-1));
            } else {
                if (!"GB_DEVICE".equals(role) && !"GB_LOWER".equals(role)) {
                    throw V2Exception.unprocessable("ROLE_MISMATCH", "仅被动外部 GB_DEVICE 或 GB_LOWER 支持 upperPeerId",
                            "外部 GB_UPPER 请使用 targetRef 或直连 address");
                }
                if (!cfg.has("gbId")) {
                    throw V2Exception.invalidInput("被动外部国标目标必须提供 20 位 gbId", "/gbId");
                }
                String upperPeerId = cfg.path("upperPeerId").asText("");
                ObjectNode upperCfg = peerInScene == null ? null : peerInScene.apply(upperPeerId);
                if (upperCfg == null) {
                    throw V2Exception.unprocessable("MISSING_REFERENCE",
                            "被动外部目标指向的本地上级不存在于当前场景: " + upperPeerId,
                            "请先在同场景创建本地 GB_UPPER");
                }
                if (!"LOCAL".equals(upperCfg.path("source").asText()) || !"GB_UPPER".equals(upperCfg.path("role").asText())) {
                    throw V2Exception.unprocessable("ROLE_MISMATCH",
                            "被动外部目标的 upperPeerId 必须指向同场景本地 GB_UPPER",
                            "请选择同场景本地国标上级");
                }
            }
            return;
        }
        if (cfg.has("targetRef")) {
            String ref = cfg.path("targetRef").asText();
            policy.validateTargetRef(ref);
            ObjectNode ep = policy.endpoint(ref);
            if (!role.equals(ep.path("role").asText())) {
                throw V2Exception.unprocessable("ROLE_MISMATCH", "外部角色与部署目标不匹配", "选择对应角色的目标别名");
            }
            if ("REDACTED".equals(ep.path("address").asText())) throw V2Exception.targetDenied("部署目标地址不可用");
        } else if ("ONVIF_DEVICE".equals(role) && cfg.has("address")) {
            JsonNode a = cfg.path("address");
            policy.validateOnvifAddress(a.path("ip").asText(), a.path("port").asInt(), a.path("scheme").asText(),
                    a.path("path").asText("/onvif/device_service"));
        } else if (!legacyEndpoint(cfg)) {
            throw V2Exception.invalidInput("外部 ONVIF 目标缺少有效别名或地址", "/targetRef");
        }
    }

    private static void checkSupport(JsonNode cfg) {
        if ("2011".equals(cfg.path("version").asText())) {
            throw V2Exception.unprocessable("UNSUPPORTED", "当前未验证国标 2011", "请选择 2016 或 2022");
        }
        String tr = cfg.path("transport").asText("UDP");
        String netTr = cfg.at("/network/transport").asText("UDP");
        if (!Set.of("UDP", "TCP").contains(tr) || !Set.of("UDP", "TCP").contains(netTr)) {
            throw V2Exception.unprocessable("UNSUPPORTED", "不支持的 SIP 传输协议", "请选择 UDP 或 TCP");
        }
    }
}
