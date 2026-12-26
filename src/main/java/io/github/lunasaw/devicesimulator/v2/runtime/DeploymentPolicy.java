package io.github.lunasaw.devicesimulator.v2.runtime;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.devicesimulator.v2.http.StrictJson;
import io.github.lunasaw.devicesimulator.v2.http.V2Exception;

import java.net.InetAddress;
import java.net.NetworkInterface;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/** Deployment-level credential aliases (never returning raw secrets), approved endpoints, and network allowlist. */
public final class DeploymentPolicy {
    private final Map<String, ObjectNode> credentials = new LinkedHashMap<>();
    private final Map<String, ObjectNode> endpoints = new ConcurrentHashMap<>();
    private final boolean allowPrivate;
    private final String updatedAt = StrictJson.nowUtc();

    public DeploymentPolicy(Properties props) {
        this.allowPrivate = Boolean.parseBoolean(props.getProperty("v2.allowPrivate", "true"));
        // Always include built-in local lab credential aliases
        addCredential("gb-local-default", "本地测试上级默认凭据", "GB28181", "LOCAL", true);
        addCredential("onvif-local-default", "本地 ONVIF 默认凭据", "ONVIF", "LOCAL", true);

        // Parse gb.<alias>.* deployment entries
        Set<String> gbAliases = extractAliases(props, "gb.");
        for (String alias : gbAliases) {
            String p = "gb." + alias + ".";
            String host = props.getProperty(p + "host", "127.0.0.1");
            String port = props.getProperty(p + "port", "5060");
            String pwFile = props.getProperty(p + "passwordFile");
            boolean ready = pwFile == null || Files.isRegularFile(Path.of(pwFile));
            String credRef = "gb-" + alias;
            addCredential(credRef, "国标目标凭据 (" + alias + ")", "GB28181", "EXTERNAL", ready);

            ObjectNode ep = StrictJson.obj()
                    .put("targetRef", alias)
                    .put("alias", props.getProperty(p + "alias", alias))
                    .put("role", props.getProperty(p + "role", "GB_UPPER"))
                    .put("address", host + ":" + port)
                    .put("credentialReady", ready);
            ep.putArray("credentialRefs").add(credRef);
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
            String pwFile = props.getProperty(p + "passwordFile");
            boolean ready = pwFile == null || Files.isRegularFile(Path.of(pwFile));
            String credRef = "onvif-" + alias;
            addCredential(credRef, "ONVIF 目标凭据 (" + alias + ")", "ONVIF", "EXTERNAL", ready);

            ObjectNode ep = StrictJson.obj()
                    .put("targetRef", alias)
                    .put("alias", props.getProperty(p + "alias", alias))
                    .put("role", "ONVIF_DEVICE")
                    .put("address", "http://" + host + ":" + port + "/onvif/device_service")
                    .put("credentialReady", ready);
            ep.putArray("credentialRefs").add(credRef);
            endpoints.put(alias, ep);
        }

        // Parse explicit v2.credential.<ref>.* and v2.endpoint.<ref>.* entries
        for (String ref : extractAliases(props, "v2.credential.")) {
            String p = "v2.credential." + ref + ".";
            String pwFile = props.getProperty(p + "passwordFile");
            boolean ready = Boolean.parseBoolean(props.getProperty(p + "ready",
                    Boolean.toString(pwFile == null || Files.isRegularFile(Path.of(pwFile)))));
            addCredential(ref, props.getProperty(p + "alias", ref),
                    props.getProperty(p + "protocol", "ANY"),
                    props.getProperty(p + "scope", "EXTERNAL"), ready);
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
            if (cRef != null && !cRef.isBlank()) ep.putArray("credentialRefs").add(cRef);
            String diagUrl = props.getProperty(p + "diagnosticViewUrl");
            if (diagUrl != null && !diagUrl.isBlank()) ep.put("diagnosticViewUrl", diagUrl.strip());
            if (props.containsKey(p + "embedSupport")) ep.put("embedSupport", props.getProperty(p + "embedSupport"));
            endpoints.put(ref, ep);
        }
    }

    private void addCredential(String ref, String alias, String protocol, String scope, boolean ready) {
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
                int dot = rest.indexOf('.');
                if (dot > 0) names.add(rest.substring(0, dot));
            }
        }
        return names;
    }

    public List<ObjectNode> listCredentials() {
        return credentials.values().stream().map(ObjectNode::deepCopy).toList();
    }

    public ObjectNode credential(String credentialRef) {
        ObjectNode c = credentials.get(credentialRef);
        return c == null ? null : c.deepCopy();
    }

    public boolean hasReadyCredential(String credentialRef) {
        ObjectNode c = credentials.get(credentialRef);
        return c != null && c.path("ready").asBoolean(false);
    }

    private final Map<String, ObjectNode> discoveredEndpoints = new LinkedHashMap<>();

    public List<ObjectNode> listEndpoints() {
        Map<String, ObjectNode> merged = new LinkedHashMap<>(endpoints);
        discoveredEndpoints.forEach(merged::putIfAbsent);
        return merged.values().stream()
                .sorted(Comparator.comparing(n -> n.path("targetRef").asText()))
                .map(ObjectNode::deepCopy).toList();
    }

    public ObjectNode endpoint(String targetRef) {
        ObjectNode ep = endpoints.get(targetRef);
        return ep == null ? null : ep.deepCopy();
    }

    public void registerDiscoveredEndpoint(ObjectNode endpoint) {
        String ref = endpoint.path("targetRef").asText();
        discoveredEndpoints.put(ref, endpoint.deepCopy());
    }

    public void validateTargetRef(String targetRef) {
        if (!endpoints.containsKey(targetRef)) {
            throw V2Exception.targetDenied("目标不在部署允许范围内: " + targetRef);
        }
    }

    private static final String IPV4_REGEX = "^((25[0-5]|2[0-4][0-9]|[01]?[0-9]?[0-9])\\.){3}(25[0-5]|2[0-4][0-9]|[01]?[0-9]?[0-9])$";

    public void validateGbAddress(String ip, int port, String transport) {
        if (ip == null || !ip.matches(IPV4_REGEX)) {
            throw V2Exception.invalidInput("国标地址必须为合法 IPv4: " + ip, "/address/ip");
        }
        if (port < 1 || port > 65535) {
            throw V2Exception.invalidInput("国标端口超出范围: " + port, "/address/port");
        }
        if (transport != null && !transport.isBlank()
                && !"UDP".equals(transport) && !"TCP".equals(transport)) {
            throw V2Exception.invalidInput("国标传输协议必须为 UDP 或 TCP: " + transport, "/address/transport");
        }
    }

    public void validateOnvifAddress(String host, int port, String scheme, String path) {
        if (host == null || !host.matches(IPV4_REGEX)) {
            throw V2Exception.invalidInput("ONVIF 地址必须为合法 IPv4", "/address/host");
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

    public boolean isHostAllowed(String ip) {
        if ("127.0.0.1".equals(ip) || ip.startsWith("127.")) return true;
        if (!allowPrivate || "0.0.0.0".equals(ip)) return false;
        try {
            InetAddress addr = InetAddress.getByName(ip);
            return addr.isLoopbackAddress() || addr.isSiteLocalAddress();
        } catch (Exception e) {
            return false;
        }
    }

    /** Wildcard 0.0.0.0 is listener-only (requires v2.allowPrivate=true, enabled by default); never allowed as an outbound target. */
    public boolean isBindAddressAllowed(String ip) {
        if (ip == null || ip.isBlank() || !ip.matches(IPV4_REGEX)) return false;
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
        if (!ip.matches(IPV4_REGEX)) {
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
            if (!adv.matches(IPV4_REGEX) || "0.0.0.0".equals(adv)) {
                throw V2Exception.invalidInput("advertisedIp 必须为非通配的合法 IPv4: " + adv, "/network/advertisedIp");
            }
            return adv;
        }
        String effectiveBind = (bindIp == null || bindIp.isBlank()) ? "127.0.0.1" : bindIp.strip();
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
