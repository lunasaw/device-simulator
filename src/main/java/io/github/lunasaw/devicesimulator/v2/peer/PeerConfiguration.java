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

import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Function;

/** Shared validation for create, plan, activation, restart and settings-induced listener changes. */
final class PeerConfiguration {
    record Prepared(ObjectNode effective, PeerProtocolGateway.Launch launch, ResourceRegistry.AutoPort range) {}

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
        return prepare(sceneId, cfg, localPassword, defaults, id -> null);
    }

    Prepared prepare(String sceneId, ObjectNode cfg, String localPassword, ObjectNode defaults,
                     Function<String, ObjectNode> peerInScene) {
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
                String lowerTransport = net.path("transport").asText("UDP");
                boolean lowerExplicitTransport = cfg.path("network").has("transport");
                var seen = new java.util.HashSet<String>();
                for (JsonNode up : cfg.path("uppers")) {
                    if (!seen.add(up.path("peerId").asText())) throw V2Exception.invalidInput("上级绑定不可重复", "/uppers");
                    checkSupport(up);
                    if (lowerExplicitTransport && up.has("transport")
                            && !lowerTransport.equals(up.path("transport").asText())) {
                        throw V2Exception.unprocessable("UNSUPPORTED",
                                "下级网络传输与上级绑定传输不一致，不会静默降级", "请保持传输一致");
                    }
                    String bindTr = up.has("transport") ? up.path("transport").asText() : lowerTransport;
                    ObjectNode targetUpper = peerInScene == null ? null : peerInScene.apply(up.path("peerId").asText());
                    if (targetUpper != null && "GB_UPPER".equals(targetUpper.path("role").asText())) {
                        String upperTr = "LOCAL".equals(targetUpper.path("source").asText())
                                ? targetUpper.at("/network/transport").asText("UDP")
                                : targetUpper.path("transport").asText("UDP");
                        if (!bindTr.equals(upperTr)) {
                            throw V2Exception.unprocessable("UNSUPPORTED",
                                    "下级绑定传输 (" + bindTr + ") 与目标上级传输 (" + upperTr + ") 不匹配，不会静默降级",
                                    "请将下级与目标上级的 SIP 传输配置为一致");
                        }
                    }
                    if (up.has("credentialRef")) policy.requireCredential(up.path("credentialRef").asText(), "GB28181", "LOCAL");
                }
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
