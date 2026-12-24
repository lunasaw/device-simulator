package io.github.lunasaw.devicesimulator.v2.http;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/** Local-only security checks, opaque pagination cursors, and request/response context types. */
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
