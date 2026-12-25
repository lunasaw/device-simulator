package io.github.lunasaw.devicesimulator.web;

import com.sun.net.httpserver.HttpExchange;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;

/**
 * Serves the compiled Vben SPA bundle (packaged at classpath {@code /web/} or dev fallback {@code web/dist/})
 * with same-origin {@code PAGE_ACCESS} and {@code ENTRY_MODE} bootstrap injection and strict security headers.
 */
public final class WebAppAssets {
    public static final String SPA_CSP =
            "default-src 'self'; script-src 'self'; style-src 'self' 'unsafe-inline'; "
                    + "img-src 'self' data: blob:; media-src 'self' blob:; font-src 'self' data:; "
                    + "connect-src 'self'; frame-ancestors 'none'; base-uri 'self'; form-action 'self'";

    private static final Map<String, String> MIME_TYPES = Map.ofEntries(
            Map.entry(".html", "text/html; charset=utf-8"),
            Map.entry(".js", "text/javascript; charset=utf-8"),
            Map.entry(".mjs", "text/javascript; charset=utf-8"),
            Map.entry(".css", "text/css; charset=utf-8"),
            Map.entry(".json", "application/json; charset=utf-8"),
            Map.entry(".svg", "image/svg+xml"),
            Map.entry(".png", "image/png"),
            Map.entry(".jpg", "image/jpeg"),
            Map.entry(".jpeg", "image/jpeg"),
            Map.entry(".ico", "image/x-icon"),
            Map.entry(".woff2", "font/woff2"),
            Map.entry(".woff", "font/woff"));

    private static final Set<String> API_PREFIXES = Set.of("/sim/", "/api/", "/manual/api/");

    private static final String FALLBACK_HTML =
            "<!doctype html><html lang=\"zh-CN\"><head><meta charset=\"UTF-8\">"
                    + "<meta name=\"instance\" content=\"PAGE_ACCESS\">"
                    + "<meta name=\"ds-page-token\" content=\"PAGE_ACCESS\">"
                    + "<meta name=\"ds-entry-mode\" content=\"ENTRY_MODE\">"
                    + "<title>Device Simulator</title></head>"
                    + "<body><div id=\"app\">Device Simulator Vben frontend assets not built yet. "
                    + "Run <code>pnpm --dir web build</code> and repackage.</div></body></html>";

    private WebAppAssets() {}

    /**
     * Attempts to serve a GET request for the Vben SPA or one of its static assets.
     *
     * @return {@code true} if the response was written; {@code false} if the path belongs to an API route.
     */
    public static boolean tryServe(HttpExchange exchange, String rawPath, String pageToken, String entryMode)
            throws IOException {
        if (!"GET".equals(exchange.getRequestMethod()) || rawPath == null) {
            return false;
        }
        for (String prefix : API_PREFIXES) {
            if (rawPath.startsWith(prefix)) {
                return false;
            }
        }
        if (rawPath.contains("..") || rawPath.contains("\\") || rawPath.indexOf('\0') >= 0) {
            return false;
        }

        String normalized = rawPath.isEmpty() || "/".equals(rawPath) ? "/index.html" : rawPath;
        boolean isAsset = normalized.startsWith("/assets/") || hasKnownExtension(normalized);

        if (isAsset && !"/index.html".equals(normalized)) {
            byte[] assetBytes = loadAsset(normalized);
            if (assetBytes == null) {
                return false;
            }
            var headers = exchange.getResponseHeaders();
            headers.set("Content-Type", contentTypeFor(normalized));
            headers.set("X-Content-Type-Options", "nosniff");
            headers.set("Cache-Control", normalized.startsWith("/assets/") ? "public, max-age=31536000, immutable" : "no-store");
            exchange.sendResponseHeaders(200, assetBytes.length);
            exchange.getResponseBody().write(assetBytes);
            return true;
        }

        // SPA HTML entry & history fallback for client routes (/workbench, /devices, /lab, etc.)
        byte[] rawHtml = loadAsset("/index.html");
        String html = rawHtml != null ? new String(rawHtml, StandardCharsets.UTF_8) : FALLBACK_HTML;
        String safeToken = pageToken == null ? "" : pageToken;
        String safeMode = (entryMode == null || entryMode.isBlank()) ? "v2" : entryMode;
        byte[] body = html.replace("PAGE_ACCESS", safeToken)
                .replace("ENTRY_MODE", safeMode)
                .getBytes(StandardCharsets.UTF_8);

        var headers = exchange.getResponseHeaders();
        headers.set("Content-Type", "text/html; charset=utf-8");
        headers.set("Cache-Control", "no-store");
        headers.set("X-Content-Type-Options", "nosniff");
        headers.set("Content-Security-Policy", SPA_CSP);
        exchange.sendResponseHeaders(200, body.length);
        exchange.getResponseBody().write(body);
        return true;
    }

    static byte[] loadAsset(String normalizedPath) throws IOException {
        if (normalizedPath == null || !normalizedPath.startsWith("/") || normalizedPath.contains("..")) {
            return null;
        }
        String resourcePath = "/web" + normalizedPath;
        try (InputStream stream = WebAppAssets.class.getResourceAsStream(resourcePath)) {
            if (stream != null) {
                return stream.readAllBytes();
            }
        }
        Path devDist = Path.of("web", "dist").toAbsolutePath().normalize();
        Path candidate = devDist.resolve(normalizedPath.substring(1)).normalize();
        if (candidate.startsWith(devDist) && Files.isRegularFile(candidate)) {
            return Files.readAllBytes(candidate);
        }
        return null;
    }

    private static boolean hasKnownExtension(String path) {
        int dot = path.lastIndexOf('.');
        int slash = path.lastIndexOf('/');
        if (dot <= slash || dot < 0) return false;
        return MIME_TYPES.containsKey(path.substring(dot).toLowerCase());
    }

    private static String contentTypeFor(String path) {
        int dot = path.lastIndexOf('.');
        if (dot < 0) return "application/octet-stream";
        return MIME_TYPES.getOrDefault(path.substring(dot).toLowerCase(), "application/octet-stream");
    }
}
