package io.github.lunasaw.devicesimulator.v2.http;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import java.net.InetSocketAddress;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

final class LanConsoleOriginTest {
    private static final int PORT = 19090;
    private static final String HOST = "192.168.3.10:19090";
    private final SecurityGuard guard = new SecurityGuard("run", "instance", "page", true);

    @Test
    void baselineRequiresTheSameLanPageProof() {
        var handler = new V2HttpHandler(null, null, "run", "instance", "page", true);
        var r = request();
        assertTrue(handler.acceptsLanPageRequest(r, PORT));
        r.getRequestHeaders().remove("X-DS-Token");
        assertFalse(handler.acceptsLanPageRequest(r, PORT));
        r.getRequestHeaders().set("X-DS-Token", "page");
        r.getRequestHeaders().set("Origin", "http://192.168.3.40:19090");
        assertFalse(handler.acceptsLanPageRequest(r, PORT));
    }

    private HttpExchange request() {
        var request = mock(HttpExchange.class);
        when(request.getLocalAddress()).thenReturn(new InetSocketAddress("192.168.3.10", PORT));
        when(request.getRemoteAddress()).thenReturn(new InetSocketAddress("192.168.3.20", 59100));
        var headers = new Headers();
        headers.set("Host", HOST);
        headers.set("Referer", "http://" + HOST + "/lab");
        headers.set("X-DS-Token", "page");
        when(request.getRequestHeaders()).thenReturn(headers);
        return request;
    }

    @Test
    void onlyExplicitLanListenerAcceptsSameOriginPageRequests() {
        var r = request();
        assertThrows(V2Exception.class, () -> guard.checkLocalOriginAndAuth(r, PORT));
        assertDoesNotThrow(() -> guard.checkLanOriginAndAuth(r, PORT));
        r.getRequestHeaders().remove("Referer");
        assertThrows(V2Exception.class, () -> guard.checkLanOriginAndAuth(r, PORT));
        r.getRequestHeaders().set("Origin", "http://" + HOST);
        assertDoesNotThrow(() -> guard.checkLanOriginAndAuth(r, PORT));
        r.getRequestHeaders().remove("X-DS-Token");
        assertThrows(V2Exception.class, () -> guard.checkLanOriginAndAuth(r, PORT));
    }

    @Test
    void rejectsWrongOriginHostAndNonPrivateSource() {
        for (String header : new String[]{"Host", "Origin", "Referer", "Sec-Fetch-Site"}) {
            var r = request();
            r.getRequestHeaders().set(header, "cross-site");
            assertFalse(SecurityGuard.lanPageAllowed(r, PORT));
            assertThrows(V2Exception.class, () -> guard.checkLanOriginAndAuth(r, PORT));
        }
        var remote = request();
        when(remote.getRemoteAddress()).thenReturn(new InetSocketAddress("203.0.113.20", 59101));
        assertFalse(SecurityGuard.lanPageAllowed(remote, PORT));
        assertThrows(V2Exception.class, () -> guard.checkLanOriginAndAuth(remote, PORT));
    }
}
