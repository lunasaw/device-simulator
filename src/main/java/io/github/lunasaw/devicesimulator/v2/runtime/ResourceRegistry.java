package io.github.lunasaw.devicesimulator.v2.runtime;

import com.fasterxml.jackson.databind.JsonNode;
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
        final AutoPort allocation;
        final String listenerId;
        final Map<String, ObjectNode> owners = new LinkedHashMap<>();
        String state = "RESERVED";

        Entry(String ip, int port, String transport, String purpose, boolean shared, String listenerId, AutoPort allocation) {
            this.ip = ip;
            this.port = port;
            this.transport = transport;
            this.purpose = purpose;
            this.shared = shared;
            this.allocation = allocation;
            this.listenerId = listenerId;
        }
    }

    private final SettingsService settings;
    private final DeploymentPolicy policy;
    private final Map<Key, Entry> entries = new LinkedHashMap<>();
    private int nextAutoPort = 5060;
    // A hot rebind does I/O outside this monitor. Until it commits, keep the old ports
    // unavailable to other owners so the previous listener can be restored on failure.
    private final Map<String, Change> pending = new LinkedHashMap<>();

    public final class Change implements AutoCloseable {
        private final String ownerId;
        private Map<Key, Entry> held;
        private boolean restored;
        private final Set<Key> rejected = new HashSet<>();

        private Change(String ownerId) {
            this.ownerId = ownerId;
            this.held = snapshot();
        }

        private Map<Key, Entry> snapshot() {
            Map<Key, Entry> snapshot = new LinkedHashMap<>();
            entries.forEach((key, entry) -> {
                if (entry.owners.containsKey(ownerId)) {
                    Entry copy = new Entry(entry.ip, entry.port, entry.transport, entry.purpose,
                            entry.shared, entry.listenerId, entry.allocation);
                    copy.state = entry.state;
                    copy.owners.put(ownerId, entry.owners.get(ownerId));
                    snapshot.put(key, copy);
                }
            });
            return snapshot;
        }

        /** Publish the old ports before restarting the previous listeners. Keep the failed
         * candidate protected until the gateway has finished undoing the swap. */
        public void restore() {
            synchronized (ResourceRegistry.this) {
                if (pending.get(ownerId) != this || restored) return;
                Map<Key, Entry> candidate = snapshot();
                restoreHeld();
                held = candidate;
                restored = true;
            }
        }

        private void restoreHeld() {
            releaseOwner(ownerId);
            held.forEach((key, entry) ->
                    entries.computeIfAbsent(key, ignored -> entry).owners.put(ownerId, entry.owners.get(ownerId)));
        }

        /** Skip host-level bind conflicts without dropping any other staged or rollback reservation. */
        public int retryAutomatic(String ip, int port, String transport) {
            if (ip == null || ip.isBlank()) ip = "127.0.0.1";
            synchronized (ResourceRegistry.this) {
                Key key = new Key(ip, port, transport);
                Entry current = entries.get(key);
                if (pending.get(ownerId) != this || restored || current == null || current.owners.size() != 1
                        || current.allocation == null || !current.owners.containsKey(ownerId)) {
                    throw new IllegalStateException("Expected an exclusive automatic reservation");
                }
                // Each candidate can be attempted at most once in this change, including the previous preference.
                rejected.add(key);
                // The old socket is still ours. It can satisfy this exact listener if it is
                // in range. Keep its rollback reservation visible to every other caller.
                Entry reusable = held.values().stream().filter(old -> old.ip.equals(key.ip)
                        && old.transport.equals(transport) && old.purpose.equals(current.purpose)
                        && old.shared == current.shared && Objects.equals(old.listenerId, current.listenerId))
                        .findFirst().orElse(null);
                int next = allocateAutoPort(ip, transport, current.allocation, rejected, reusable);
                Entry replacement = new Entry(ip, next, transport, current.purpose, current.shared,
                        current.listenerId, current.allocation);
                replacement.owners.put(ownerId, current.owners.get(ownerId));
                entries.remove(key);
                entries.put(new Key(ip, next, transport), replacement);
                return next;
            }
        }

        public void commit() {
            synchronized (ResourceRegistry.this) {
                pending.remove(ownerId, this);
            }
        }

        @Override public void close() {
            synchronized (ResourceRegistry.this) {
                if (!pending.remove(ownerId, this)) return;
                if (!restored) restoreHeld();
            }
        }
    }

    /** Stage only ledger operations. Callers commit after the listener and persistence succeed. */
    public Change replace(String ownerId, Runnable reserveNew) {
        return stage(ownerId, reserveNew, true);
    }

    /** Start additional protocols without reassigning those already running. */
    public Change extend(String ownerId, Runnable reserveNew) {
        return stage(ownerId, reserveNew, false);
    }

    private synchronized Change stage(String ownerId, Runnable reserveNew, boolean replace) {
        if (pending.containsKey(ownerId)) throw new IllegalStateException("端口更新进行中");
        Change change = new Change(ownerId);
        if (replace) releaseOwner(ownerId);
        try {
            reserveNew.run();
            pending.put(ownerId, change);
            return change;
        } catch (RuntimeException error) {
            pending.put(ownerId, change);
            change.close();
            throw error;
        }
    }

    public synchronized void previewReplacement(String ownerId, Runnable reserveNew) {
        int before = nextAutoPort;
        try (Change ignored = replace(ownerId, reserveNew)) {
            // The same allocation and conflict rules apply to plan and execution.
        } finally {
            nextAutoPort = before;
        }
    }

    private Entry reservedForRollback(String ip, int port, String transport) {
        for (Change change : pending.values()) {
            for (var prior : change.held.entrySet()) {
                Key key = prior.getKey();
                if (key.port == port && key.transport.equals(transport)
                        && (key.ip.equals(ip) || key.ip.equals("0.0.0.0") || ip.equals("0.0.0.0"))) {
                    return prior.getValue();
                }
            }
        }
        return null;
    }

    public ResourceRegistry(SettingsService settings, DeploymentPolicy policy) {
        this.settings = settings;
        this.policy = policy;
    }

    /** Capture the allocation policy before taking the registry lock. Settings updates
     * check peer conflicts in the opposite direction (settings -> registry). */
    public record AutoPort(int first, int last, Integer previous) {
        public AutoPort(JsonNode settings, Integer previous) {
            this(settings.path("portFirst").asInt(5000), settings.path("portLast").asInt(19000), previous);
        }
    }

    public int reserve(String ip, Integer requestedPort, String transport, String purpose,
                       boolean shared, String listenerId, ObjectNode owner) {
        AutoPort auto = requestedPort == null ? new AutoPort(settings.activeSettings(), null) : null;
        return reserve(ip, requestedPort, transport, purpose, shared, listenerId, owner, auto);
    }

    public synchronized int reserve(String ip, Integer requestedPort, String transport, String purpose,
                                    boolean shared, String listenerId, ObjectNode owner, AutoPort auto) {
        String bindIp = (ip == null || ip.isBlank()) ? "127.0.0.1" : ip;
        policy.validateBindAddress(bindIp, "/network/bindIp");
        String ownerId = owner.path("id").asText();
        // Only the ONVIF HTTP group multiplexes automatic listeners. Its discovery
        // and RTSP ports are independent, as are the gateway's per-device SIP sockets.
        if (requestedPort == null && shared && "ONVIF_SOAP".equals(purpose)) {
            for (Entry e : entries.values()) {
                if (e.shared && e.allocation != null && e.ip.equals(bindIp) && e.transport.equals(transport)
                        && e.purpose.equals(purpose) && Objects.equals(e.listenerId, listenerId)) {
                    requestedPort = e.port;
                    break;
                }
            }
        }
        int port = requestedPort != null ? requestedPort : allocateAutoPort(bindIp, transport, auto, Set.of(), null);
        if (policy.listenerRange() != null) policy.listenerRange().require(port);

        Entry held = reservedForRollback(bindIp, port, transport);
        if (held != null) throw conflictError(held);
        Key key = new Key(bindIp, port, transport);
        Entry existing = entries.get(key);
        Entry other = overlappingAddress(bindIp, port, transport, null);
        if (other != null) throw conflictError(other);
        if (existing != null) {
            if (existing.owners.containsKey(ownerId)) {
                if (!Objects.equals(existing.purpose, purpose)) throw conflictError(existing);
                return port;
            }
            if (shared && existing.shared && Objects.equals(existing.listenerId, listenerId)
                    && Objects.equals(existing.purpose, purpose)) {
                existing.owners.put(ownerId, owner.deepCopy());
                return port;
            }
            throw conflictError(existing);
        }
        Entry created = new Entry(bindIp, port, transport, purpose, shared, listenerId, requestedPort == null ? auto : null);
        created.owners.put(ownerId, owner.deepCopy());
        entries.put(key, created);
        return port;
    }

    /** soapPort is the public DS2 name. Accept the old name only for stored internal configurations. */
    public static Integer soapPort(JsonNode network) {
        if (network.has("soapPort")) return network.path("soapPort").asInt();
        return network.has("onvifPort") ? network.path("onvifPort").asInt() : null;
    }

    public boolean sameEndpoints(JsonNode previous, JsonNode next) {
        String bind = previous.path("bindIp").asText("127.0.0.1").strip();
        return bind.equals(next.path("bindIp").asText("127.0.0.1").strip())
                && policy.resolveAdvertisedIp(bind, previous).equals(policy.resolveAdvertisedIp(bind, next));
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
        Entry held = reservedForRollback(bindIp, port, transport);
        if (held != null && !held.owners.containsKey(ignoreOwnerId)) return Optional.of(toPortNode(held));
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
        releaseOwner(ownerId, null);
    }

    public synchronized void releaseOwner(String ownerId, String purpose) {
        Iterator<Map.Entry<Key, Entry>> it = entries.entrySet().iterator();
        while (it.hasNext()) {
            Entry e = it.next().getValue();
            if (purpose != null && !purpose.equals(e.purpose)) continue;
            e.owners.remove(ownerId);
            if (e.owners.isEmpty()) it.remove();
        }
    }

    public synchronized void clearAll() {
        entries.clear();
        pending.clear();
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

    private boolean available(String ip, int port, String transport, Set<Key> rejected, Entry reusable) {
        Key key = new Key(ip, port, transport);
        Entry held = reservedForRollback(ip, port, transport);
        return !rejected.contains(key) && !entries.containsKey(key)
                && overlappingAddress(ip, port, transport, null) == null
                && (held == null || held == reusable);
    }

    private int allocateAutoPort(String ip, String transport, AutoPort auto, Set<Key> rejected, Entry reusable) {
        int first = auto.first(), last = auto.last();
        var bounds = policy.listenerRange();
        if (bounds != null) {
            first = Math.max(first, bounds.first());
            last = Math.min(last, bounds.last());
            if (first > last) throw V2Exception.invalidInput("自动端口池与部署监听范围不相交", "/config/portFirst");
        }
        Integer previous = auto.previous();
        if (previous != null && previous >= first && previous <= last && available(ip, previous, transport, rejected, reusable)) {
            return previous;
        }
        int span = Math.max(1, last - first + 1);
        for (int i = 0; i < span; i++) {
            int candidate = first + Math.floorMod(nextAutoPort - first + i, span);
            if (available(ip, candidate, transport, rejected, reusable)) {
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
        // Staging a replacement can temporarily remove and re-add a shared owner.
        e.owners.entrySet().stream().sorted(Map.Entry.comparingByKey())
                .forEach(owner -> owners.add(owner.getValue().deepCopy()));
        return n;
    }
}
