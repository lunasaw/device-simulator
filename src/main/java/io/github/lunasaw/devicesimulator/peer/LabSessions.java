package io.github.lunasaw.devicesimulator.peer;

import io.github.lunasaw.sip.common.entity.ToDevice;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.function.LongSupplier;

/** The peer's observations only; no simulator-side counters are consulted. */
final class LabSessions {
    private static final String STACK = "Sip-Proxy " + sipVersion();

    private static String sipVersion() {
        try (var input = ToDevice.class.getResourceAsStream("/META-INF/maven/io.github.lunasaw/sip-common/pom.properties")) {
            if (input == null) return "unknown";
            Properties sdk = new Properties();
            sdk.load(input);
            String version = sdk.getProperty("version", "").strip();
            return version.isEmpty() ? "unknown" : version;
        } catch (IOException | IllegalArgumentException | SecurityException e) {
            // Missing or malformed build metadata must not prevent session tracking.
            return "unknown";
        }
    }

    private record Session(String host, int port, String transport, long registerAt, long registerNanos,
                           boolean hasHeartbeat, long heartbeatAt) {
        boolean sameEndpoint(String ip, int sourcePort, String protocol) {
            return host.equals(ip) && port == sourcePort && transport.equalsIgnoreCase(protocol);
        }
    }

    private final long heartbeatTimeoutNanos;
    private final LongSupplier clock;
    private final Map<String, Session> sessions = new HashMap<>();
    private final Set<String> registered = new HashSet<>();
    private final Set<String> heartbeatSeen = new HashSet<>();
    private final Set<String> unregistered = new HashSet<>();
    private long challenges, authFailures, registerAccepted, heartbeatAccepted, unregisterAccepted, expired;

    LabSessions(Duration heartbeatTimeout, LongSupplier clock) {
        heartbeatTimeoutNanos = heartbeatTimeout.toNanos();
        this.clock = clock;
    }

    synchronized void challenge() { challenges++; }
    synchronized void authFailure() { authFailures++; }

    synchronized void register(String id, String host, int port, String transport, int expiresSeconds) {
        long now = clock.getAsLong();
        Session previous = activeSession(id, now);
        boolean keepHeartbeat = previous != null && previous.hasHeartbeat &&
                previous.sameEndpoint(host, port, transport);
        sessions.put(id, new Session(host, port, transport, now, Duration.ofSeconds(expiresSeconds).toNanos(),
                keepHeartbeat, keepHeartbeat ? previous.heartbeatAt : 0));
        registered.add(id);
        registerAccepted++;
    }

    synchronized boolean matchesEndpoint(String id, String host, int port, String transport) {
        Session session = activeSession(id, clock.getAsLong());
        return session != null && session.sameEndpoint(host, port, transport);
    }

    synchronized boolean heartbeat(String id, String host, int port, String transport) {
        long now = clock.getAsLong();
        Session session = activeSession(id, now);
        if (session == null || !session.sameEndpoint(host, port, transport)) return false;
        sessions.put(id, new Session(session.host, session.port, session.transport, session.registerAt,
                session.registerNanos, true, now));
        heartbeatSeen.add(id);
        heartbeatAccepted++;
        return true;
    }

    synchronized void unregister(String id) {
        if (activeSession(id, clock.getAsLong()) != null) {
            sessions.remove(id);
            unregistered.add(id);
            unregisterAccepted++;
        }
    }

    synchronized ToDevice lookup(String id) {
        Session session = activeSession(id, clock.getAsLong());
        return session == null ? null : ToDevice.getInstance(id, session.host, session.port, session.transport);
    }

    private Session activeSession(String id, long now) {
        Session session = sessions.get(id);
        if (session != null && now - session.registerAt >= session.registerNanos) {
            sessions.remove(id);
            expired++;
            return null;
        }
        return session;
    }

    synchronized Map<String, Object> evidence() {
        long now = clock.getAsLong();
        int before = sessions.size();
        sessions.values().removeIf(s -> now - s.registerAt >= s.registerNanos);
        expired += before - sessions.size();
        Set<String> online = new HashSet<>();
        sessions.forEach((id, session) -> {
            if (session.hasHeartbeat && now - session.heartbeatAt < heartbeatTimeoutNanos) online.add(id);
        });
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("protocol", "GB28181");
        result.put("stack", STACK);
        result.put("challenges", challenges);
        result.put("authFailures", authFailures);
        result.put("registerAccepted", registerAccepted);
        result.put("registeredUnique", (long) registered.size());
        result.put("activeRegistrations", (long) sessions.size());
        result.put("online", (long) online.size());
        result.put("heartbeatAccepted", heartbeatAccepted);
        result.put("heartbeatUnique", (long) heartbeatSeen.size());
        result.put("unregisterAccepted", unregisterAccepted);
        result.put("unregisteredUnique", (long) unregistered.size());
        result.put("expired", expired);
        result.put("onlineIdsSha256", digest(online));
        result.put("registeredIdsSha256", digest(registered));
        return result;
    }

    private static String digest(Set<String> ids) {
        final MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
        ids.stream().sorted().forEach(id -> digest.update((id + "\n").getBytes(StandardCharsets.UTF_8)));
        return HexFormat.of().formatHex(digest.digest());
    }
}
