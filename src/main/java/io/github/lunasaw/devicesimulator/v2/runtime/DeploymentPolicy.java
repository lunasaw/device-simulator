package io.github.lunasaw.devicesimulator.v2.runtime;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.devicesimulator.v2.Ipv4Literal;
import io.github.lunasaw.devicesimulator.v2.http.StrictJson;
import io.github.lunasaw.devicesimulator.v2.http.V2Exception;

import java.io.IOException;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/** Deployment-level credential aliases (never returning raw secrets), approved endpoints, and network allowlist. */
public final class DeploymentPolicy {
    private final Map<String, ObjectNode> credentials = new LinkedHashMap<>();
    private final Map<String, String> credentialFiles = new HashMap<>();
    private final Map<String, String> credentialUsernames = new HashMap<>();
    private final Map<String, Boolean> credentialDigestAuth = new HashMap<>();
    private final Set<String> builtIns = new HashSet<>();
    private final Map<String, ObjectNode> endpoints = new ConcurrentHashMap<>();
    private final Map<String, String> endpointCredentials = new HashMap<>();
    private final Map<String, Integer> endpointDiscoveryPorts = new HashMap<>();
    private final boolean allowPrivate;
    private final ListenerRange listenerRange;
    private final ListenerRange rtpRange;
    private final Boolean allowOpenRegistration;
    private final boolean allowNoAuth;
    private final Map<String, Set<String>> registrationLists = new HashMap<>();
    private final String updatedAt = StrictJson.nowUtc();

    public DeploymentPolicy(Properties props) {
        this.allowPrivate = Boolean.parseBoolean(props.getProperty("v2.allowPrivate", "false"));
        this.listenerRange = ListenerRange.parse(props.getProperty("v2.listenPortRange"));
        this.rtpRange = ListenerRange.parse(props.getProperty("v2.rtpPortRange"));
        if (rtpRange != null && rtpRange.firstEven() >= rtpRange.last()) {
            throw new IllegalArgumentException("v2.rtpPortRange must contain an even RTP port and its RTCP neighbour");
        }
        String open = props.getProperty("v2.allowOpenRegistration");
        this.allowOpenRegistration = open == null ? null : Boolean.parseBoolean(open);
        this.allowNoAuth = Boolean.parseBoolean(props.getProperty("v2.allowNoAuth", "false"));
        for (String key : props.stringPropertyNames()) {
            if (!key.startsWith("v2.allowlist.")) continue;
            Set<String> ids = new LinkedHashSet<>();
            for (String part : props.getProperty(key).split(",", -1)) {
                String id = part.strip();
                if (!id.matches("[0-9]{20}")) {
                    ids.clear();
                    break;
                }
                ids.add(id);
            }
            if (!ids.isEmpty()) registrationLists.put(key.substring("v2.allowlist.".length()), Set.copyOf(ids));
        }
        // Always include built-in local lab credential aliases
        addCredential("gb-local-default", "本地测试上级默认凭据", "GB28181", "LOCAL", true, null);
        addCredential("onvif-local-default", "本地 ONVIF 默认凭据", "ONVIF", "LOCAL", true, null);

        builtIns.addAll(credentials.keySet());

        // Parse gb.<alias>.* deployment entries
        Set<String> explicitCredentials = extractAliases(props, "v2.credential.");
        Set<String> gbAliases = extractAliases(props, "gb.");
        for (String alias : gbAliases) {
            String p = "gb." + alias + ".";
            String host = props.getProperty(p + "host", "127.0.0.1");
            String port = props.getProperty(p + "port", "5060");
            String pwFile = props.getProperty(p + "passwordFile");
            String credRef = "gb-" + alias;
            addCredential(credRef, "国标目标凭据 (" + alias + ")", "GB28181", "EXTERNAL", true, pwFile);

            ObjectNode ep = StrictJson.obj()
                    .put("targetRef", alias)
                    .put("alias", props.getProperty(p + "alias", alias))
                    .put("role", props.getProperty(p + "role", "GB_UPPER"))
                    .put("address", host + ":" + port)
                    .put("credentialReady", true);
            ep.putArray("credentialRefs").add(credRef);
            if (pwFile != null || explicitCredentials.contains(credRef)) endpointCredentials.put(alias, credRef);
            String diagUrl = props.getProperty(p + "diagnosticViewUrl");
            if (diagUrl != null && !diagUrl.isBlank()) {
                ep.put("diagnosticViewUrl", diagUrl.strip());
                ep.put("embedSupport", props.getProperty(p + "embedSupport", "SUPPORTED"));
            } else {
                ep.put("embedSupport", props.getProperty(p + "embedSupport", "UNSUPPORTED"));
            }
            endpoints.put(alias, ep);
        }

        // Parse onvif.<alias>.* deployment entries
        Set<String> onvifAliases = extractAliases(props, "onvif.");
        for (String alias : onvifAliases) {
            String p = "onvif." + alias + ".";
            String host = props.getProperty(p + "host", props.getProperty(p + "bind", "127.0.0.1"));
            String port = props.getProperty(p + "httpPort", "8080");
            String scheme = props.getProperty(p + "scheme", "http").toLowerCase(Locale.ROOT);
            String path = props.getProperty(p + "path", "/onvif/device_service");
            String pwFile = props.getProperty(p + "passwordFile");
            String credRef = "onvif-" + alias;
            addCredential(credRef, "ONVIF 目标凭据 (" + alias + ")", "ONVIF", "EXTERNAL", true, pwFile);
            String user = props.getProperty(p + "username");
            if (user != null && !user.isBlank()) credentialUsernames.put(credRef, user.strip());
            if (props.containsKey(p + "digestAuth")) {
                credentialDigestAuth.put(credRef, Boolean.parseBoolean(props.getProperty(p + "digestAuth")));
            }

            ObjectNode ep = StrictJson.obj()
                    .put("targetRef", alias)
                    .put("alias", props.getProperty(p + "alias", alias))
                    .put("role", "ONVIF_DEVICE")
                    .put("address", scheme + "://" + host + ":" + port + path)
                    .put("credentialReady", true);
            ep.putArray("credentialRefs").add(credRef);
            if (pwFile != null || explicitCredentials.contains(credRef)) endpointCredentials.put(alias, credRef);
            parseDiscoveryPort(props.getProperty(p + "discoveryPort"), alias);
            endpoints.put(alias, ep);
        }

        // Parse explicit v2.credential.<ref>.* and v2.endpoint.<ref>.* entries
        for (String ref : explicitCredentials) {
            String p = "v2.credential." + ref + ".";
            String pwFile = props.getProperty(p + "passwordFile");
            boolean ready = Boolean.parseBoolean(props.getProperty(p + "ready", "true"));
            addCredential(ref, props.getProperty(p + "alias", ref),
                    props.getProperty(p + "protocol", "ANY"),
                    props.getProperty(p + "scope", "EXTERNAL"), ready, pwFile);
            String user = props.getProperty(p + "username");
            if (user != null && !user.isBlank()) credentialUsernames.put(ref, user.strip());
            if (props.containsKey(p + "digestAuth")) {
                credentialDigestAuth.put(ref, Boolean.parseBoolean(props.getProperty(p + "digestAuth")));
            }
        }
        for (String ref : extractAliases(props, "v2.endpoint.")) {
            String p = "v2.endpoint." + ref + ".";
            ObjectNode ep = StrictJson.obj()
                    .put("targetRef", ref)
                    .put("alias", props.getProperty(p + "alias", ref))
                    .put("role", props.getProperty(p + "role", "GB_UPPER"))
                    .put("address", props.getProperty(p + "address", "127.0.0.1:5060"))
                    .put("credentialReady", Boolean.parseBoolean(props.getProperty(p + "credentialReady", "true")));
            String cRef = props.getProperty(p + "credentialRef");
            endpointCredentials.remove(ref);
            if (cRef != null && !cRef.isBlank()) {
                ep.putArray("credentialRefs").add(cRef);
                endpointCredentials.put(ref, cRef);
            }
            parseDiscoveryPort(props.getProperty(p + "discoveryPort"), ref);
            String diagUrl = props.getProperty(p + "diagnosticViewUrl");
            if (diagUrl != null && !diagUrl.isBlank()) ep.put("diagnosticViewUrl", diagUrl.strip());
            if (props.containsKey(p + "embedSupport")) ep.put("embedSupport", props.getProperty(p + "embedSupport"));
            endpoints.put(ref, ep);
        }
    }

    private void addCredential(String ref, String alias, String protocol, String scope, boolean ready, String passwordFile) {
        builtIns.remove(ref);
        credentialFiles.put(ref, passwordFile);
        credentials.put(ref, StrictJson.obj()
                .put("credentialRef", ref)
                .put("alias", alias)
                .put("protocol", protocol)
                .put("scope", scope)
                .put("ready", ready)
                .put("updatedAt", updatedAt));
    }

    private static Set<String> extractAliases(Properties props, String prefix) {
        Set<String> names = new TreeSet<>();
        for (String key : props.stringPropertyNames()) {
            if (key.startsWith(prefix)) {
                String rest = key.substring(prefix.length());
                int dot = rest.lastIndexOf('.');
                if (dot > 0) names.add(rest.substring(0, dot));
            }
        }
        return names;
    }

    public List<ObjectNode> listCredentials() {
        return credentials.keySet().stream().map(this::credential).toList();
    }

    public ObjectNode credential(String credentialRef) {
        ObjectNode c = credentials.get(credentialRef);
        return c == null ? null : c.deepCopy().put("ready", hasReadyCredential(credentialRef));
    }

    public boolean hasReadyCredential(String credentialRef) {
        ObjectNode c = credentials.get(credentialRef);
        if (c == null || !c.path("ready").asBoolean(false)) return false;
        if (builtIns.contains(credentialRef)) return true;
        return readCredentialFile(credentialRef) != null;
    }

    public boolean isLegacyGbCredential(String ref) {
        return "gb-local-default".equals(ref) && builtIns.contains(ref);
    }

    private boolean acceptsCredential(String ref, String protocol, String scope) {
        ObjectNode c = credentials.get(ref);
        return c != null && c.path("ready").asBoolean(false)
                && Set.of(protocol, "ANY").contains(c.path("protocol").asText())
                && Set.of(scope, "ANY").contains(c.path("scope").asText());
    }

    /** Resolve an explicit alias for this protocol and deployment scope, without fallback. */
    public String requireCredential(String ref, String protocol, String scope) {
        if (acceptsCredential(ref, protocol, scope)) {
            String value = readCredentialFile(ref);
            if (value != null) return value;
            if ("onvif-local-default".equals(ref) && builtIns.contains(ref)) return null;
        }
        throw V2Exception.unprocessable("MISSING_REFERENCE", "指定凭据不存在、失效或与对象不匹配", "确认协议、使用范围和部署凭据文件");
    }

    private void parseDiscoveryPort(String raw, String ref) {
        if (raw == null || raw.isBlank()) return;
        try {
            int p = Integer.parseInt(raw.strip());
            if (p >= 1 && p <= 65535) endpointDiscoveryPorts.put(ref, p);
        } catch (NumberFormatException ignored) {}
    }

    /** No alias means no supplied secret. A configured but unreadable alias is a hard failure. */
    public String externalGbCredential(String targetRef) {
        validateTargetRef(targetRef);
        String ref = endpointCredentials.get(targetRef);
        if (ref == null) return null;
        if (!endpoints.get(targetRef).path("credentialReady").asBoolean()) {
            throw V2Exception.unprocessable("MISSING_REFERENCE", "目标凭据未启用", "检查部署凭据状态");
        }
        return requireCredential(ref, "GB28181", "EXTERNAL");
    }

    public String externalOnvifCredentialRef(String targetRef) {
        validateTargetRef(targetRef);
        return endpointCredentials.get(targetRef);
    }

    public String externalOnvifCredential(String targetRef) {
        validateTargetRef(targetRef);
        String ref = endpointCredentials.get(targetRef);
        if (ref == null) return null;
        if (!endpoints.get(targetRef).path("credentialReady").asBoolean()) {
            throw V2Exception.unprocessable("MISSING_REFERENCE", "目标凭据未启用", "检查部署凭据状态");
        }
        return requireCredential(ref, "ONVIF", "EXTERNAL");
    }

    public String onvifUsername(String credentialRef) {
        if (credentialRef == null || credentialRef.isBlank()) return "admin";
        return credentialUsernames.getOrDefault(credentialRef, "admin");
    }

    public boolean onvifDigestAuth(String credentialRef) {
        if (credentialRef == null || credentialRef.isBlank()) return false;
        return credentialDigestAuth.getOrDefault(credentialRef, false);
    }

    public Integer endpointDiscoveryPort(String targetRef) {
        return targetRef == null ? null : endpointDiscoveryPorts.get(targetRef);
    }

    /** OPEN never grants anonymous access. An empty result here always means authorized OPEN. */
    public Set<String> registrationIds(ObjectNode cfg, boolean loopback) {
        if ("ALLOWLIST".equals(cfg.path("registrationPolicy").asText())) {
            Set<String> ids = registrationLists.get(cfg.path("allowlistRef").asText());
            if (ids == null) throw V2Exception.unprocessable("MISSING_REFERENCE",
                    "上级准入清单不存在、为空或包含无效编码", "配置有效的 v2.allowlist 清单");
            return ids;
        }
        if (!(allowOpenRegistration == null ? loopback : allowOpenRegistration)) {
            throw V2Exception.targetDenied("部署未授权此监听地址开放注册");
        }
        return Set.of();
    }

    public void requireNoAuthAllowed() {
        if (!allowNoAuth) throw V2Exception.targetDenied("部署未授权免鉴权注册");
    }

    // Never cache file contents or assume readiness persists between preview and execution.
    private String readCredentialFile(String ref) {
        String file = credentialFiles.get(ref);
        if (file == null || file.isBlank()) return null;
        try {
            Path path = Path.of(file);
            if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) return null;
            try (var input = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
                byte[] bytes = input.readNBytes(4097);
                try {
                    if (bytes.length > 4096) return null;
                    // A single UTF-8 line. Only its terminator is formatting, spaces belong to the secret.
                    String value = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
                    if (value.endsWith("\r\n")) value = value.substring(0, value.length() - 2);
                    else if (value.endsWith("\n") || value.endsWith("\r")) value = value.substring(0, value.length() - 1);
                    if (value.isBlank() || value.indexOf('\0') >= 0 || value.indexOf('\r') >= 0 || value.indexOf('\n') >= 0) {
                        return null;
                    }
                    return value;
                } finally {
                    Arrays.fill(bytes, (byte) 0);
                }
            }
        } catch (IOException | RuntimeException unavailable) {
            return null;
        }
    }

    private final Map<String, ObjectNode> discoveredEndpoints = new ConcurrentHashMap<>();

    public List<ObjectNode> listEndpoints() {
        Map<String, ObjectNode> merged = new LinkedHashMap<>(endpoints);
        discoveredEndpoints.forEach(merged::putIfAbsent);
        return merged.values().stream()
                .sorted(Comparator.comparing(n -> n.path("targetRef").asText()))
                .map(this::endpointView).toList();
    }

    public ObjectNode endpoint(String targetRef) {
        ObjectNode ep = endpoints.get(targetRef);
        return ep == null ? null : endpointView(ep);
    }

    private ObjectNode endpointView(ObjectNode ep) {
        ObjectNode view = ep.deepCopy();
        if (view.has("diagnosticViewUrl") && !publicHttpUrl(view.path("diagnosticViewUrl").asText())) {
            view.remove("diagnosticViewUrl");
            view.put("embedSupport", "UNSUPPORTED");
        }
        String address = view.path("address").asText("");
        if (!address.matches("[A-Za-z0-9.-]+:[0-9]{1,5}") && !publicHttpUrl(address)) {
            view.put("address", "REDACTED");
        }
        if (!view.path("credentialRefs").isEmpty()) {
            boolean usable = false;
            String protocol = view.path("role").asText().startsWith("GB_") ? "GB28181" : "ONVIF";
            for (var ref : view.path("credentialRefs")) {
                if (acceptsCredential(ref.asText(), protocol, "EXTERNAL") && hasReadyCredential(ref.asText())) {
                    usable = true;
                    break;
                }
            }
            view.put("credentialReady", view.path("credentialReady").asBoolean(true) && usable);
        }
        return view;
    }

    private static boolean publicHttpUrl(String address) {
        try {
            URI url = URI.create(address);
            return ("http".equals(url.getScheme()) || "https".equals(url.getScheme()))
                    && url.getHost() != null && url.getRawUserInfo() == null
                    && url.getRawQuery() == null && url.getRawFragment() == null
                    && url.getRawPath().matches("[/A-Za-z0-9._~-]*");
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }

    public void registerDiscoveredEndpoint(ObjectNode endpoint) {
        String ref = endpoint.path("targetRef").asText();
        discoveredEndpoints.put(ref, endpoint.deepCopy());
    }

    public void validateTargetRef(String targetRef) {
        ObjectNode endpoint = endpoints.get(targetRef);
        if (endpoint == null) throw V2Exception.targetDenied("目标不在部署允许范围内");
        String address = endpoint.path("address").asText();
        boolean socket = address.matches("[A-Za-z0-9.-]+:[0-9]{1,5}");
        if (socket || publicHttpUrl(address)) {
            try {
                URI uri = URI.create(socket ? "sip://" + address : address);
                int port = uri.getPort();
                if (isHostAllowed(uri.getHost()) && ((!socket && port == -1) || (port >= 1 && port <= 65535))) return;
            } catch (IllegalArgumentException malformed) {
                // Never echo a deployment address in an error.
            }
        }
        throw V2Exception.targetDenied("目标别名的网络地址或端口未获部署授权");
    }

    public void validateOnvifAddress(String host, int port, String scheme, String path) {
        if (!Ipv4Literal.matches(host)) {
            throw V2Exception.invalidInput("ONVIF 地址必须为合法 IPv4", "/address/ip");
        }
        if (port < 1 || port > 65535) {
            throw V2Exception.invalidInput("ONVIF 端口超出范围", "/address/port");
        }
        if (!"HTTP".equals(scheme) && !"HTTPS".equals(scheme)) {
            throw V2Exception.invalidInput("ONVIF 协议必须为 HTTP 或 HTTPS", "/address/scheme");
        }
        if (path != null && !path.isEmpty()) {
            if (!path.startsWith("/") || path.contains("..") || !path.matches("^/[A-Za-z0-9._/-]{1,128}$")) {
                throw V2Exception.invalidInput("ONVIF 服务路径不合法或包含路径穿越", "/address/path");
            }
        }
        if (!isHostAllowed(host)) {
            throw V2Exception.targetDenied("地址不在部署允许访问范围内: " + host);
        }
    }

    public void validateGbAddress(String ip, int port) {
        if (!Ipv4Literal.matches(ip)) {
            throw V2Exception.invalidInput("国标地址必须为合法 IPv4", "/address/ip");
        }
        if (port < 1 || port > 65535) {
            throw V2Exception.invalidInput("国标端口超出范围", "/address/port");
        }
        if (!isHostAllowed(ip)) {
            throw new V2Exception(403, "TARGET_DENIED", "国标直连地址未获部署授权", "AUTH",
                    false, "核对部署允许访问范围（禁止 0.0.0.0 及未获准地址）", "NONE",
                    "/address/ip", null, null, null, null, null);
        }
    }

    /**
     * Validates optional ZLM engine deployment properties (v2.zlm.apiUrl / secret / mediaIp).
     * Missing or syntactically invalid settings fail 422 UNSUPPORTED; unauthorized hosts, 0.0.0.0,
     * or credentials embedded in apiUrl fail 403 TARGET_DENIED. Never echoes secret values.
     */
    public URI validateZlmDeployment(String apiUrl, String secret, String mediaIp) {
        if (apiUrl == null || apiUrl.isBlank()) {
            throw V2Exception.unprocessable("UNSUPPORTED", "未配置 ZLM API 地址 (v2.zlm.apiUrl)", "在部署配置中设置获准的 v2.zlm.apiUrl");
        }
        if (secret == null || secret.isBlank()) {
            throw V2Exception.unprocessable("UNSUPPORTED", "未配置 ZLM 密钥 (v2.zlm.secret)", "在部署配置中设置受保护的 v2.zlm.secret");
        }
        if (mediaIp == null || mediaIp.isBlank()) {
            throw V2Exception.unprocessable("UNSUPPORTED", "未配置 ZLM 媒体通告地址 (v2.zlm.mediaIp)", "在部署配置中设置获准的 v2.zlm.mediaIp");
        }
        URI parsed;
        try {
            parsed = URI.create(apiUrl.strip());
        } catch (IllegalArgumentException bad) {
            throw V2Exception.unprocessable("UNSUPPORTED", "ZLM API 地址格式无效", "核对 v2.zlm.apiUrl");
        }
        String scheme = parsed.getScheme();
        if (scheme == null || (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme))
                || parsed.getHost() == null || parsed.getHost().isBlank()) {
            throw V2Exception.unprocessable("UNSUPPORTED", "ZLM API 地址必须为合法 HTTP/HTTPS URL", "核对 v2.zlm.apiUrl");
        }
        if (parsed.getRawUserInfo() != null) {
            throw V2Exception.targetDenied("ZLM API 地址禁止包含凭据");
        }
        if (parsed.getRawQuery() != null || parsed.getRawFragment() != null) {
            throw V2Exception.targetDenied("ZLM API 地址禁止包含查询参数或片段");
        }
        String rawPath = parsed.getRawPath();
        if (rawPath != null && (rawPath.contains("..") || !rawPath.matches("[/A-Za-z0-9._~-]*"))) {
            throw V2Exception.targetDenied("ZLM API 路径不合法");
        }
        int port = parsed.getPort();
        if (port != -1 && (port < 1 || port > 65535)) {
            throw V2Exception.unprocessable("UNSUPPORTED", "ZLM API 端口超出范围", "核对 v2.zlm.apiUrl");
        }
        if (!isHostAllowed(parsed.getHost())) {
            throw V2Exception.targetDenied("ZLM API 主机未获部署授权");
        }
        String cleanMediaIp = mediaIp.strip();
        if ("0.0.0.0".equals(cleanMediaIp) || !Ipv4Literal.matches(cleanMediaIp) || !isHostAllowed(cleanMediaIp)) {
            throw V2Exception.targetDenied("ZLM 媒体通告地址 (v2.zlm.mediaIp) 未获部署授权或为通配地址");
        }
        return parsed;
    }

    /** Bounds local device/peer listeners only. An upper's destination port is independent. */
    public record ListenerRange(int first, int last) {
        public ListenerRange {
            if (first < 1 || first >= last || last > 65535) throw new IllegalArgumentException("Invalid listener port range");
        }

        static ListenerRange parse(String range) {
            if (range == null) return null;
            String[] parts = range.strip().split("-", -1);
            if (parts.length != 2) throw new IllegalArgumentException("Expected listener port range min-max");
            return new ListenerRange(Integer.parseInt(parts[0]), Integer.parseInt(parts[1]));
        }

        public int firstEven() { return first + first % 2; }

        public void require(int port) {
            if (port < first || port > last) {
                throw V2Exception.invalidInput("本机监听端口须在 " + first + "-" + last + " 范围内", "/network/port");
            }
        }
    }

    public ListenerRange listenerRange() { return listenerRange; }
    public ListenerRange rtpRange() { return rtpRange; }

    public boolean isHostAllowed(String ip) {
        // Only canonical dotted IPv4. Never use DNS to decide whether a target is local.
        if (!Ipv4Literal.matches(ip)) return false;
        if (ip.startsWith("127.")) return true;
        if (!allowPrivate || "0.0.0.0".equals(ip)) return false;
        try {
            InetAddress addr = InetAddress.getByName(ip);
            return addr.isLoopbackAddress() || addr.isSiteLocalAddress();
        } catch (Exception e) {
            return false;
        }
    }

    /** Wildcard 0.0.0.0 is opt-in listener-only (requires v2.allowPrivate=true); never allowed as an outbound target. */
    public boolean isBindAddressAllowed(String ip) {
        if (!Ipv4Literal.matches(ip)) return false;
        if ("127.0.0.1".equals(ip) || ip.startsWith("127.")) return true;
        if (!allowPrivate) return false;
        if ("0.0.0.0".equals(ip)) return true;
        try {
            InetAddress addr = InetAddress.getByName(ip);
            return addr.isLoopbackAddress() || (addr.isSiteLocalAddress() && isLocalInterfaceIp(ip));
        } catch (Exception e) {
            return false;
        }
    }

    public void validateBindAddress(String ip, String field) {
        if (ip == null || ip.isBlank()) return;
        if (!Ipv4Literal.matches(ip)) {
            throw V2Exception.invalidInput("绑定地址必须为合法 IPv4: " + ip, field);
        }
        if ("127.0.0.1".equals(ip) || ip.startsWith("127.")) return;
        if (!allowPrivate) {
            throw V2Exception.targetDenied("非回环绑定地址需要部署启用 v2.allowPrivate=true: " + ip);
        }
        if ("0.0.0.0".equals(ip)) return;
        try {
            InetAddress addr = InetAddress.getByName(ip);
            if (!addr.isSiteLocalAddress()) {
                throw V2Exception.targetDenied("绑定地址仅允许回环或本机私网地址: " + ip);
            }
        } catch (V2Exception ex) {
            throw ex;
        } catch (Exception e) {
            throw V2Exception.invalidInput("绑定地址解析失败: " + ip, field);
        }
        if (!isLocalInterfaceIp(ip)) {
            throw V2Exception.targetDenied("绑定地址不属于本机网卡接口: " + ip);
        }
    }

    public String resolveAdvertisedIp(String bindIp, com.fasterxml.jackson.databind.JsonNode network) {
        String adv = network == null ? "" : network.path("advertisedIp").asText("").strip();
        if (!adv.isBlank()) {
            if (!Ipv4Literal.matches(adv) || "0.0.0.0".equals(adv)) {
                throw V2Exception.invalidInput("advertisedIp 必须为非通配的合法 IPv4: " + adv, "/network/advertisedIp");
            }
            if (!isHostAllowed(adv)) {
                throw V2Exception.targetDenied("通告地址不在部署允许的范围内");
            }
            return adv;
        }
        String effectiveBind = (bindIp == null || bindIp.isBlank()) ? "127.0.0.1" : bindIp.strip();
        validateBindAddress(effectiveBind, "/network/bindIp");
        return "0.0.0.0".equals(effectiveBind) ? "127.0.0.1" : effectiveBind;
    }

    public boolean isLocalInterfaceIp(String ip) {
        if ("127.0.0.1".equals(ip)) return true;
        try {
            InetAddress target = InetAddress.getByName(ip);
            var ifaces = NetworkInterface.getNetworkInterfaces();
            while (ifaces != null && ifaces.hasMoreElements()) {
                var addrs = ifaces.nextElement().getInetAddresses();
                while (addrs.hasMoreElements()) {
                    if (addrs.nextElement().equals(target)) return true;
                }
            }
        } catch (Exception ignored) {}
        return false;
    }
}
