package io.github.lunasaw.devicesimulator.v2.http;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/** Origin, page/instance credentials and run identity for the console. */
public final class SecurityGuard {
    private final String runId;
    private final byte[] tokenBytes;
    private final String pageToken;
    private final boolean web;

    public SecurityGuard(String runId, String token, String pageToken, boolean web) {
        this.runId = runId;
        this.tokenBytes = token.getBytes(StandardCharsets.UTF_8);
        this.pageToken = pageToken;
        this.web = web;
    }

    public void checkLocalOriginAndAuth(HttpExchange exchange, int port) {
        Headers h = exchange.getRequestHeaders();
        String expectedHost = "127.0.0.1:" + port;
        String host = h.getFirst("Host");
        String origin = h.getFirst("Origin");
        String fetchSite = h.getFirst("Sec-Fetch-Site");
        if (!exchange.getRemoteAddress().getAddress().isLoopbackAddress()
                || !expectedHost.equals(host)
                || (origin != null && !("http://" + expectedHost).equals(origin))
                || "cross-site".equals(fetchSite)) {
            throw V2Exception.originDenied("拒绝非本机或跨站请求");
        }
        String supplied = h.getFirst("X-DS-Token");
        byte[] suppliedBytes = supplied == null ? null : supplied.getBytes(StandardCharsets.UTF_8);
        boolean sameSite = web && "same-origin".equals(fetchSite) && pageToken != null && suppliedBytes != null
                && MessageDigest.isEqual(suppliedBytes, pageToken.getBytes(StandardCharsets.UTF_8));
        if (!sameSite && (suppliedBytes == null || !MessageDigest.isEqual(suppliedBytes, tokenBytes))) {
            throw V2Exception.originDenied("缺少或无效的本机实例凭据 X-DS-Token");
        }
    }

    /** Only used by the separately bound private IPv4 console, never the CLI or native load runner. */
    public static boolean lanPageAllowed(HttpExchange exchange, int port) {
        var local = exchange.getLocalAddress().getAddress();
        var remote = exchange.getRemoteAddress().getAddress();
        if (!(local instanceof java.net.Inet4Address) || !local.isSiteLocalAddress()
                || !(remote instanceof java.net.Inet4Address) || !remote.isSiteLocalAddress()) return false;
        String host = local.getHostAddress() + ":" + port;
        String base = "http://" + host;
        Headers h = exchange.getRequestHeaders();
        String origin = h.getFirst("Origin");
        String referrer = h.getFirst("Referer");
        String site = h.getFirst("Sec-Fetch-Site");
        return host.equals(h.getFirst("Host")) && (origin == null || base.equals(origin))
                && (referrer == null || referrer.startsWith(base + "/"))
                && (site == null || "same-origin".equals(site) || "none".equals(site));
    }

    void checkLanOriginAndAuth(HttpExchange exchange, int port) {
        Headers h = exchange.getRequestHeaders();
        // Private plain-HTTP origins can omit Fetch Metadata. Require matching Origin or Referer then.
        String site = h.getFirst("Sec-Fetch-Site");
        boolean sameOrigin = "same-origin".equals(site)
                || (site == null && (h.getFirst("Origin") != null || h.getFirst("Referer") != null));
        String supplied = h.getFirst("X-DS-Token");
        if (!web || !lanPageAllowed(exchange, port) || !sameOrigin
                || pageToken == null || pageToken.isBlank() || supplied == null
                || !MessageDigest.isEqual(supplied.getBytes(StandardCharsets.UTF_8), pageToken.getBytes(StandardCharsets.UTF_8))) {
            throw V2Exception.originDenied("内网控制台需要同源页面和有效的页面凭据");
        }
    }

    public void checkRunId(HttpExchange exchange, boolean required) {
        String suppliedRun = exchange.getRequestHeaders().getFirst("X-DS-Run");
        if (!required) {
            if (suppliedRun != null && !suppliedRun.isEmpty() && !runId.equals(suppliedRun)) {
                throw V2Exception.instanceMismatch("请求运行代与当前实例进程不匹配");
            }
            return;
        }
        if (suppliedRun == null || !runId.equals(suppliedRun)) {
            throw V2Exception.instanceMismatch("缺少或过期的进程运行代 X-DS-Run");
        }
    }
}
