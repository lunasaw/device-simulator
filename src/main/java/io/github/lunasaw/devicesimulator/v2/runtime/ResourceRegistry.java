package io.github.lunasaw.devicesimulator.v2.runtime;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.devicesimulator.v2.http.StrictJson;
import io.github.lunasaw.devicesimulator.v2.http.V2Exception;

import java.util.*;

/** Network port & listener ledger supporting SHARED_IP, DEDICATED_IP, and ref-counted SHARED_LISTENER. */
public final class ResourceRegistry {
    private record Key(String ip, int port, String transport) {}

    private static final class Entry {
        final String ip;
        final int port;
        final String transport;
        final String purpose;
        final boolean shared;
        final String listenerId;
        final Map<String, ObjectNode> owners = new LinkedHashMap<>();
        String state = "RESERVED";

        Entry(String ip, int port, String transport, String purpose, boolean shared, String listenerId) {
            this.ip = ip;
            this.port = port;
            this.transport = transport;
            this.purpose = purpose;
            this.shared = shared;
            this.listenerId = listenerId;
        }
    }

    private final SettingsService settings;
    private final DeploymentPolicy policy;
    private final Map<Key, Entry> entries = new LinkedHashMap<>();
    private int nextAutoPort = 5060;

    public ResourceRegistry(SettingsService settings, DeploymentPolicy policy) {
        this.settings = settings;
        this.policy = policy;
    }

    public synchronized int reserve(String ip, Integer requestedPort, String transport, String purpose,
                                    boolean shared, String listenerId, ObjectNode owner) {
        String bindIp = (ip == null || ip.isBlank()) ? "127.0.0.1" : ip;
        policy.validateBindAddress(bindIp, "/network/bindIp");
        String ownerId = owner.path("id").asText();
        int port = requestedPort != null ? requestedPort : allocateAutoPort(bindIp, transport);

        Key key = new Key(bindIp, port, transport);
        Entry existing = entries.get(key);
        Entry other = overlappingAddress(bindIp, port, transport, null);
        if (other != null) throw conflictError(other);
        if (existing != null) {
            if (existing.owners.containsKey(ownerId)) return port;
            if (shared && existing.shared && Objects.equals(existing.listenerId, listenerId)
                    && Objects.equals(existing.purpose, purpose)) {
                existing.owners.put(ownerId, owner.deepCopy());
                return port;
            }
            throw conflictError(existing);
        }
        Entry created = new Entry(bindIp, port, transport, purpose, shared, listenerId);
        created.owners.put(ownerId, owner.deepCopy());
        entries.put(key, created);
        return port;
    }

    public synchronized void validateNetworkConfig(ObjectNode network, String modeField) {
        if (network == null) return;
        String mode = network.path("mode").asText("SHARED_IP");
        String bindIp = network.path("bindIp").asText("").strip();
        if ("DEDICATED_IP".equals(mode)) {
            if (bindIp.isBlank()) {
                throw V2Exception.targetDenied("DEDICATED_IP 必须指定本机绑定地址");
            }
            policy.validateBindAddress(bindIp, modeField + "/bindIp");
        } else if ("SHARED_LISTENER".equals(mode)) {
            if (network.path("listenerId").asText("").isBlank()) {
                throw V2Exception.invalidInput("SHARED_LISTENER 必须指定 listenerId", modeField + "/listenerId");
            }
            if (!bindIp.isBlank()) policy.validateBindAddress(bindIp, modeField + "/bindIp");
        } else if (!bindIp.isBlank()) {
            policy.validateBindAddress(bindIp, modeField + "/bindIp");
        }
        if (network.has("advertisedIp")) {
            policy.resolveAdvertisedIp(bindIp.isBlank() ? "127.0.0.1" : bindIp, network);
        }
    }

    public synchronized Optional<ObjectNode> findConflict(String ip, int port, String transport,
                                                          boolean shared, String listenerId, String ignoreOwnerId) {
        String bindIp = ip == null || ip.isBlank() ? "127.0.0.1" : ip;
        Entry other = overlappingAddress(bindIp, port, transport, ignoreOwnerId);
        if (other != null) return Optional.of(toPortNode(other));
        Entry e = entries.get(new Key(bindIp, port, transport));
        if (e == null) return Optional.empty();
        if (e.owners.size() == 1 && e.owners.containsKey(ignoreOwnerId)) return Optional.empty();
        if (shared && e.shared && Objects.equals(e.listenerId, listenerId)) return Optional.empty();
        return Optional.of(toPortNode(e));
    }

    public synchronized void markState(String ip, int port, String transport, String state) {
        Entry e = entries.get(new Key(ip, port, transport));
        if (e != null) e.state = state;
    }

    public synchronized void releaseOwner(String ownerId) {
        Iterator<Map.Entry<Key, Entry>> it = entries.entrySet().iterator();
        while (it.hasNext()) {
            Entry e = it.next().getValue();
            e.owners.remove(ownerId);
            if (e.owners.isEmpty()) it.remove();
        }
    }

    public synchronized void clearAll() {
        entries.clear();
    }

    public synchronized List<ObjectNode> listPorts(String ipFilter, Integer portFilter, String transportFilter) {
        List<ObjectNode> out = new ArrayList<>();
        for (Entry e : entries.values()) {
            if (ipFilter != null && !ipFilter.equals(e.ip)) continue;
            if (portFilter != null && portFilter != e.port) continue;
            if (transportFilter != null && !transportFilter.equals(e.transport)) continue;
            out.add(toPortNode(e));
        }
        out.sort(Comparator.comparing((ObjectNode n) -> n.path("ip").asText())
                .thenComparingInt(n -> n.path("port").asInt())
                .thenComparing(n -> n.path("transport").asText()));
        return out;
    }

    /** A wildcard conflicts with any specific address, regardless of reservation order. */
    private Entry overlappingAddress(String ip, int port, String transport, String ignoreOwnerId) {
        if (!"0.0.0.0".equals(ip)) {
            Entry any = entries.get(new Key("0.0.0.0", port, transport));
            return any != null && (any.owners.size() != 1 || !any.owners.containsKey(ignoreOwnerId)) ? any : null;
        }
        for (Entry e : entries.values()) {
            if (e.ip.equals(ip) || e.port != port || !e.transport.equals(transport)) continue;
            if (e.owners.size() == 1 && e.owners.containsKey(ignoreOwnerId)) continue;
            return e;
        }
        return null;
    }

    private int allocateAutoPort(String ip, String transport) {
        ObjectNode active = settings.activeSettings();
        int first = active.path("portFirst").asInt(5000);
        int last = active.path("portLast").asInt(19000);
        int span = Math.max(1, last - first + 1);
        for (int i = 0; i < span; i++) {
            int candidate = first + Math.floorMod(nextAutoPort - first + i, span);
            if (!entries.containsKey(new Key(ip, candidate, transport))
                    && overlappingAddress(ip, candidate, transport, null) == null) {
                nextAutoPort = candidate + 1;
                return candidate;
            }
        }
        throw V2Exception.limitReached("端口区间 [" + first + "," + last + "] 已无可用端口");
    }

    private static V2Exception conflictError(Entry existing) {
        ObjectNode firstOwner = existing.owners.values().iterator().next();
        return V2Exception.resourceConflict(
                "端口冲突 " + existing.ip + ":" + existing.port + "/" + existing.transport + " (" + existing.purpose + ")",
                "/network/port", firstOwner);
    }

    private static ObjectNode toPortNode(Entry e) {
        ObjectNode n = StrictJson.obj()
                .put("ip", e.ip)
                .put("port", e.port)
                .put("transport", e.transport)
                .put("shared", e.shared)
                .put("purpose", e.purpose)
                .put("state", e.state);
        ArrayNode owners = n.putArray("owners");
        e.owners.values().forEach(o -> owners.add(o.deepCopy()));
        return n;
    }
}
