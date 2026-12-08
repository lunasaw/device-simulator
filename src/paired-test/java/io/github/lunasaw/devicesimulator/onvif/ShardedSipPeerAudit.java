package io.github.lunasaw.devicesimulator.onvif;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.TimeUnit;

/** Independent receiver evidence from dedicated loopback SIP peers, not coordinator totals. */
final class ShardedSipPeerAudit {
    static final List<Integer> DEFAULT_SIP = List.of(15060, 15061, 15062, 15063);
    static final List<Integer> DEFAULT_EVIDENCE = List.of(18081, 18082, 18083, 18084);
    static final String EMPTY_SHA256 = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855";
    record Expected(int shard, int sipPort, int evidencePort, int count, String idsSha256) {}
    record Observed(int shard, int devices, long heartbeats) {}
    private final List<Expected> expected;
    private final List<Integer> sipPorts;
    private final ObjectMapper json = new ObjectMapper();
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();

    ShardedSipPeerAudit(int devices, List<Integer> sip, List<Integer> evidence) throws Exception {
        sipPorts = List.copyOf(sip);
        expected = plan(devices, sipPorts, evidence);
    }

    List<Integer> sipPorts() { return sipPorts; }

    static List<Expected> plan(int devices, List<Integer> sip, List<Integer> evidence) throws Exception {
        if (devices < 1 || devices > 20000 || sip.isEmpty() || sip.size() > 8 || evidence.size() != sip.size())
            throw new IllegalArgumentException("Expect 1..20000 GB devices and 1..8 paired SIP/evidence ports");
        var unique = new HashSet<Integer>();
        for (var ports : List.of(sip, evidence))
            for (int port : ports)
                if (port < 1024 || port > 65535 || !unique.add(port))
                    throw new IllegalArgumentException("Provide distinct TCP/UDP loopback fixture ports in 1024..65535");
        var expected = new ArrayList<Expected>();
        for (int shard = 0; shard < sip.size(); shard++) {
            var sha = MessageDigest.getInstance("SHA-256");
            int found = 0;
            for (int id = shard == 0 ? sip.size() : shard; id <= devices; id += sip.size()) {
                String digits = Integer.toString(id);
                String full = "3402000000132" + "0".repeat(7 - digits.length()) + digits + "\n";
                sha.update(full.getBytes(StandardCharsets.US_ASCII));
                found++;
            }
            expected.add(new Expected(shard, sip.get(shard), evidence.get(shard), found, HexFormat.of().formatHex(sha.digest())));
        }
        return List.copyOf(expected);
    }

    void requireEmptyPeers() throws Exception {
        for (Expected e : expected) {
            JsonNode reply = read(e);
            for (String field : List.of("challenges", "registeredUnique", "registerAccepted", "activeRegistrations",
                    "online", "heartbeatUnique", "heartbeatAccepted", "unregisteredUnique", "unregisterAccepted",
                    "authFailures", "expired")) exact(e, reply, field, 0);
            hash(e, reply, "registeredIdsSha256", EMPTY_SHA256);
            hash(e, reply, "onlineIdsSha256", EMPTY_SHA256);
        }
    }

    List<Observed> steady() throws Exception {
        var observed = new ArrayList<Observed>();
        for (Expected e : expected) {
            JsonNode reply = read(e);
            exact(e, reply, "registeredUnique", e.count);
            exact(e, reply, "activeRegistrations", e.count);
            exact(e, reply, "online", e.count);
            exact(e, reply, "heartbeatUnique", e.count);
            exact(e, reply, "unregisteredUnique", 0);
            exact(e, reply, "authFailures", 0);
            exact(e, reply, "expired", 0);
            hash(e, reply, "onlineIdsSha256", e.idsSha256);
            hash(e, reply, "registeredIdsSha256", e.idsSha256);
            observed.add(new Observed(e.shard, e.count, count(e, reply, "heartbeatAccepted")));
        }
        return List.copyOf(observed);
    }

    List<Observed> released(List<Observed> initial) throws Exception {
        var observed = List.<Observed>of();
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
        Exception last = null;
        do {
            try {
                observed = releaseOnce(initial);
                return observed;
            } catch (IllegalStateException e) {
                last = e;
                Thread.sleep(100);
            }
        } while (System.nanoTime() < until);
        throw new IllegalStateException("Peer release evidence did not settle", last);
    }

    private List<Observed> releaseOnce(List<Observed> initial) throws Exception {
        var observed = new ArrayList<Observed>();
        for (Expected e : expected) {
            JsonNode reply = read(e);
            exact(e, reply, "registeredUnique", e.count);
            exact(e, reply, "unregisteredUnique", e.count);
            exact(e, reply, "unregisterAccepted", e.count);
            exact(e, reply, "activeRegistrations", 0);
            exact(e, reply, "online", 0);
            exact(e, reply, "authFailures", 0);
            exact(e, reply, "expired", 0);
            hash(e, reply, "registeredIdsSha256", e.idsSha256);
            hash(e, reply, "onlineIdsSha256", EMPTY_SHA256);
            long heartbeats = count(e, reply, "heartbeatAccepted");
            if (heartbeats - initial.get(e.shard).heartbeats < e.count)
                throw new IllegalStateException("No full-fleet-equivalent fresh heartbeat increment on shard " + e.shard);
            observed.add(new Observed(e.shard, e.count, heartbeats));
        }
        return List.copyOf(observed);
    }

    private JsonNode read(Expected e) throws Exception {
        var uri = URI.create("http://127.0.0.1:" + e.evidencePort + "/api/evidence");
        var req = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(3)).build();
        var response = http.send(req, HttpResponse.BodyHandlers.ofInputStream());
        final JsonNode record;
        try (var stream = response.body()) {
            var body = stream.readNBytes(16385);
            if (response.statusCode() != 200 || body.length > 16384)
                throw new IllegalStateException("Invalid independent SIP evidence HTTP response on shard " + e.shard);
            record = json.readTree(body);
        }
        if (!record.path("protocol").asText().equals("GB28181") || !record.path("stack").asText().startsWith("Sip-Proxy "))
            throw new IllegalStateException("Not a Sip-Proxy GB28181 evidence peer on shard " + e.shard);
        return record;
    }

    private static long count(Expected e, JsonNode record, String field) {
        if (!record.path(field).isIntegralNumber() || !record.path(field).canConvertToLong())
            throw new IllegalStateException("Missing peer counter " + field + " on shard " + e.shard);
        return record.path(field).asLong();
    }

    private static void exact(Expected e, JsonNode record, String field, long value) {
        long actual = count(e, record, field);
        if (actual != value)
            throw new IllegalStateException("Shard " + e.shard + " " + field + ": expected " + value + ", saw " + actual);
    }

    private static void hash(Expected e, JsonNode record, String field, String digest) {
        if (!record.path(field).asText().equals(digest))
            throw new IllegalStateException("Shard " + e.shard + " " + field + " differs from exact namespace");
    }
}
