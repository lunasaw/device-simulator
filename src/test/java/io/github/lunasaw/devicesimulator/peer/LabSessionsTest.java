package io.github.lunasaw.devicesimulator.peer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import java.io.IOException;
import java.time.Duration;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

class LabSessionsTest {
    @Test
    void evidenceReportsTheResolvedSipProxyVersion() throws IOException {
        Properties sdk = new Properties();
        try (var input = getClass().getResourceAsStream("/META-INF/maven/io.github.lunasaw/sip-common/pom.properties")) {
            sdk.load(input);
        }
        LabSessions sessions = new LabSessions(Duration.ofSeconds(3), () -> 0L);
        assertEquals("Sip-Proxy " + sdk.getProperty("version"), sessions.evidence().get("stack"));
    }

    @Test
    void observesRegistrationHeartbeatExpirationAndUnregisterIndependently() {
        AtomicLong clock = new AtomicLong();
        LabSessions sessions = new LabSessions(Duration.ofSeconds(3), clock::get);
        String one = "34020000001320000001";
        String two = "34020000001320000002";
        sessions.register(one, "127.0.0.1", 21001, "UDP", 10);
        sessions.register(one, "127.0.0.1", 21001, "UDP", 10);
        sessions.register(two, "127.0.0.1", 21002, "UDP", 2);
        assertEquals(0L, sessions.evidence().get("online"));
        assertEquals(3L, sessions.evidence().get("registerAccepted"));
        assertEquals(2L, sessions.evidence().get("registeredUnique"));
        assertEquals(false, sessions.heartbeat(one, "127.0.0.1", 21002, "UDP"));
        assertEquals(true, sessions.heartbeat(one, "127.0.0.1", 21001, "UDP"));
        assertEquals(true, sessions.heartbeat(two, "127.0.0.1", 21002, "UDP"));
        assertEquals(2L, sessions.evidence().get("online"));
        assertEquals(sessions.evidence().get("registeredIdsSha256"), sessions.evidence().get("onlineIdsSha256"));
        clock.addAndGet(Duration.ofSeconds(2).toNanos());
        assertEquals(1L, sessions.evidence().get("expired"));
        assertNotEquals(sessions.evidence().get("registeredIdsSha256"), sessions.evidence().get("onlineIdsSha256"));
        clock.addAndGet(Duration.ofSeconds(1).toNanos());
        assertEquals(0L, sessions.evidence().get("online"));
        assertEquals(1L, sessions.evidence().get("activeRegistrations"));
        sessions.unregister(one);
        assertEquals(1L, sessions.evidence().get("unregisterAccepted"));
        assertEquals(0L, sessions.evidence().get("activeRegistrations"));
    }
}
