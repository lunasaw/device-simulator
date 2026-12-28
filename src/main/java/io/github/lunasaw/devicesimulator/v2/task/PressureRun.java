package io.github.lunasaw.devicesimulator.v2.task;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.devicesimulator.v2.adapter.DeviceProtocolGateway;
import io.github.lunasaw.devicesimulator.v2.adapter.MediaSessionGateway;
import io.github.lunasaw.devicesimulator.v2.adapter.V2AdapterBundle;
import io.github.lunasaw.devicesimulator.v2.domain.DeviceService;
import io.github.lunasaw.devicesimulator.v2.http.StrictJson;
import io.github.lunasaw.devicesimulator.v2.http.V2Exception;
import io.github.lunasaw.devicesimulator.v2.runtime.InstanceRuntime;

import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

import static io.github.lunasaw.devicesimulator.v2.http.StrictJson.obj;

/** One bounded, single-instance test-center run. Only the coordinator publishes task snapshots. */
final class PressureRun {
    record Input(ObjectNode item, String existingId, ObjectNode request, ObjectNode identity) {}
    record Snapshot(List<ObjectNode> items, ObjectNode metrics, String state, ObjectNode cleanup) {}

    private static final class Slot {
        final Input input;
        final ObjectNode item;
        final ObjectNode summary;
        String id;
        DeviceService.DeviceBaseline before;
        volatile DeviceService.PressureTarget target;
        volatile String state = "NOT_STARTED";
        volatile boolean registered;
        boolean connectedHere;
        long previousAcks, previousFailures;
        volatile long acks, misses;
        volatile long launchedAt;
        volatile long elapsedMs = -1;
        volatile int reconnects;
        volatile String session;
        volatile MediaSessionGateway.Observation media;
        volatile ObjectNode mediaRelease;
        final AtomicInteger inbound = new AtomicInteger();
        final AtomicInteger accepted = new AtomicInteger();
        final Map<String, Long> streams = new ConcurrentHashMap<>();
        boolean remoteStreamPending;

        Slot(Input input) {
            this.input = input;
            this.id = input.existingId();
            this.item = input.item();
            this.summary = item.deepCopy();
        }
    }

    private final DeviceService devices;
    private final InstanceRuntime runtime;
    private final V2AdapterBundle adapters;
    private final String scene, taskId, peer, protocol, action;
    private final LowerPressureSession lower;
    private final int limit, requested, rate, seconds, observationMs;
    private final boolean mock, passive;
    private final List<Slot> slots;
    private final Map<String, Slot> observed = new ConcurrentHashMap<>();
    private final Map<String, DeviceService.DeviceBaseline> baselines;
    private final Consumer<Snapshot> publish;
    private final AtomicInteger lowerRequests = new AtomicInteger();
    private final AtomicInteger lowerAccepted = new AtomicInteger();
    private final AtomicInteger peak = new AtomicInteger();
    private final AtomicInteger active = new AtomicInteger();
    private final AtomicLong lastLaunch = new AtomicLong();
    private volatile boolean windowClosed;
    private volatile boolean cancelled;
    private volatile boolean emergency;
    private long started;
    private int released;
    private final com.sun.management.OperatingSystemMXBean os =
            ManagementFactory.getPlatformMXBean(com.sun.management.OperatingSystemMXBean.class);

    PressureRun(DeviceService devices, InstanceRuntime runtime, V2AdapterBundle adapters, String scene,
                String taskId, ObjectNode pressure, List<Input> inputs, LowerPressureSession lower, ObjectNode limits,
                Map<String, DeviceService.DeviceBaseline> baselines, Consumer<Snapshot> publish) {
        this.devices = devices;
        this.runtime = runtime;
        this.adapters = adapters;
        this.mock = adapters.mode() == V2AdapterBundle.Mode.MOCK;
        this.scene = scene;
        this.taskId = taskId;
        this.peer = pressure.path("peerId").asText();
        this.lower = lower;
        this.protocol = pressure.path("protocol").asText();
        var load = pressure.path("load");
        passive = "PASSIVE".equals(load.path("mode").asText());
        action = passive ? "PASSIVE_OBSERVE" : load.path("action").asText();
        requested = Math.max(1, load.path("concurrency").asInt(limits.path("maxConcurrent").asInt(10)));
        int cap = limits.path("maxConcurrent").asInt(10);
        if (mediaAction()) cap = Math.min(cap, limits.path("maxSessions").asInt(20));
        limit = Math.max(1, Math.min(Math.min(requested, cap), Math.max(1, inputs.size())));
        rate = Math.max(1, load.path("ratePerSecond").asInt(limit));
        seconds = load.path("durationSeconds").asInt(1);
        observationMs = limits.path("observationMs").asInt(3000);
        slots = inputs.stream().map(Slot::new).toList();
        this.baselines = baselines;
        this.publish = publish;
    }

    void stop(boolean immediate) {
        emergency |= immediate;
        cancelled = true;
    }

    private Slot current(String id, long generation) {
        var slot = observed.get(id);
        if (slot == null) return null;
        if (lower != null) return generation == lower.target.generation() ? slot : null;
        return slot.target != null && slot.target.generation() == generation ? slot : null;
    }

    void stream(String id, long generation, String from, String key, long bytes, long elapsedMs) {
        Slot slot = current(id, generation);
        if (slot == null || key == null) return;
        if (bytes < 0) slot.streams.remove(key);
        else if (elapsedMs < 0) {
            if ("ONVIF".equals(protocol) ? from == null : peer.equals(from)) slot.streams.putIfAbsent(key, 0L);
        } else if (elapsedMs > 0) slot.streams.replace(key, bytes * 8 / elapsedMs);
    }

    void incoming(String id, long generation, String from, boolean ok, String channelId, boolean catalog) {
        var slot = current(id, generation);
        if (!passive || windowClosed || slot == null || !("ONVIF".equals(protocol) ? from == null : peer.equals(from))) return;
        if (lower != null) {
            // A whole-catalog request covers every selected, granted source but is only one wire request.
            lowerRequests.incrementAndGet();
            if (ok) lowerAccepted.incrementAndGet();
            for (Slot source : slots) {
                if (channelId == null ? catalog : channelId.equals(lower.target.channels().get(source.id))) {
                    credit(source, ok);
                }
            }
        } else credit(slot, ok);
    }

    private static void credit(Slot slot, boolean ok) {
        slot.inbound.incrementAndGet();
        if (ok) slot.accepted.incrementAndGet();
    }

    private boolean mediaAction() { return "LIVE".equals(action) || "STOP".equals(action); }

    Snapshot execute(Runnable beforeCleanup) {
        try {
            return runWindow(beforeCleanup);
        } finally {
            // Cover failures during sampling or publication, including before the terminal sample.
            if (!cleanupStarted) releaseAll();
        }
    }

    private boolean cleanupStarted;

    private Snapshot runWindow(Runnable beforeCleanup) {
        started = System.nanoTime();
        var pool = Executors.newFixedThreadPool(limit, r -> {
            Thread thread = new Thread(r, "ds-pressure-" + taskId);
            thread.setDaemon(true);
            return thread;
        });
        var completed = new ExecutorCompletionService<Void>(pool);
        int next = 0, inFlight = 0;
        boolean interrupted = false;
        try {
            long deadline = started + TimeUnit.SECONDS.toNanos(seconds);
            long sample = started;
            long spacing = mock ? 0 : TimeUnit.SECONDS.toNanos(1) / rate;
            while (!cancelled) {
                long now = System.nanoTime();
                if (!mock && now >= deadline) break;
                while (completed.poll() != null) inFlight--;
                if (next < slots.size() && inFlight < limit && (next == 0 || now >= lastLaunch.get() + spacing)) {
                    Slot s = slots.get(next++);
                    s.state = "RUNNING";
                    s.launchedAt = now;
                    lastLaunch.set(now);
                    completed.submit(() -> {
                        if (cancelled) s.state = "NOT_STARTED";
                        else perform(s);
                        return null;
                    });
                    inFlight++;
                    continue;
                }
                if (now >= sample) {
                    publish.accept(snapshot("RUNNING", null));
                    sample = now + TimeUnit.SECONDS.toNanos(1);
                }
                if (inFlight == 0 && next == slots.size() && (mock || lower == null && slots.stream().noneMatch(s -> s.target != null))) break;
                long wait = TimeUnit.MILLISECONDS.toNanos(40);
                if (inFlight < limit && next < slots.size()) wait = Math.min(wait, lastLaunch.get() + spacing - now);
                if (completed.poll(Math.max(1, wait), TimeUnit.NANOSECONDS) != null) inFlight--;
            }
        } catch (InterruptedException e) {
            interrupted = true;
            stop(true);
        } finally {
            // Do not tear down a socket while its request is still completing. All wire calls have finite timeouts.
            pool.shutdown();
            while (!pool.isTerminated()) {
                try { pool.awaitTermination(100, TimeUnit.MILLISECONDS); }
                catch (InterruptedException e) { interrupted = true; stop(true); }
            }
        }
        windowClosed = true;
        for (Slot s : slots) {
            if (passive && "UNCONFIRMED".equals(s.state) && s.inbound.get() > 0) {
                s.state = s.inbound.get() == s.accepted.get() ? "PASSED" : "FAILED";
            }
            if (s.target != null) {
                try {
                    var snapshot = devices.deviceStateSnapshot(scene, s.id);
                    s.item.set("device", snapshot);
                    traffic(s);
                    if (s.registered && !mock && "PASSED".equals(s.state) && !online(s)) {
                        fail(s, "UNREACHABLE", "稳态窗口结束时注册已失效");
                    }
                } catch (RuntimeException ex) { recordFailure(s, ex); }
            }
        }
        var last = snapshot("CLEANING", null);
        ObjectNode cleanup;
        try {
            publish.accept(last);
            drainInboundStreams();
            beforeCleanup.run();
        } finally {
            cleanup = releaseAll();
            if (interrupted) Thread.currentThread().interrupt();
        }
        var counts = counts();
        String terminal = cancelled ? "CANCELLED"
                : counts.path("failed").asInt() > 0 || counts.path("notStarted").asInt() > 0
                    ? (counts.path("passed").asInt() > 0 ? "PARTIAL" : "FAILED")
                : counts.path("unconfirmed").asInt() > 0
                    ? (counts.path("passed").asInt() > 0 ? "PARTIAL" : "UNCONFIRMED")
                : "SUCCEEDED";
        var metrics = last.metrics().deepCopy().put("released", released)
                .put("cleanupPending", cleanup.path("remaining").size());
        metrics.set("counts", counts);
        return new Snapshot(items(), metrics, terminal, cleanup);
    }

    private void perform(Slot s) {
        long begin = System.nanoTime();
        peak.accumulateAndGet(active.incrementAndGet(), Math::max);
        try {
            if (s.item.has("issue")) { s.state = "FAILED"; return; }
            if (lower != null) {
                s.item.set("target", obj().put("kind", "DEVICE").put("sceneId", scene).put("id", s.id));
                s.item.set("device", devices.deviceStateSnapshot(scene, s.id));
                observed.putIfAbsent(lower.target.peerId(), s);
                lower.open(action, () -> cancelled);
                if (passive || cancelled) s.state = "UNCONFIRMED";
                else if ("REGISTER".equals(action) || "RECONNECT".equals(action)) s.state = "PASSED";
                else finishSignal(s, lower.report(action, s.id));
                return;
            }
            if (s.id == null) {
                s.id = devices.createTemporary(scene, s.input.request(), s.input.identity());
            } else {
                s.before = baselines.get(s.id);
                s.item.set("before", devices.deviceStateSnapshot(scene, s.id));
            }
            s.item.set("target", obj().put("kind", "DEVICE").put("sceneId", scene).put("id", s.id));
            boolean gb = "GB28181".equals(protocol);
            String selected = gb ? peer : null;
            if (mock && s.before != null && !s.before.bindingStates().containsKey(peer)) selected = null;
            s.target = devices.preparePressure(scene, s.id, selected, protocol, s.before);
            observed.put(s.id, s);
            if (selected != null) {
                boolean hasLease = "REGISTERED".equals(s.target.binding().path("state").asText());
                var existing = bindingTraffic(s);
                s.previousAcks = existing.heartbeatAcks();
                s.previousFailures = existing.heartbeatFailures();
                if (!hasLease || "REGISTER".equals(action)) {
                    s.connectedHere = !hasLease;
                    if (!register(s, true)) return;
                }
                s.registered = true;
                // REGISTER 200 can precede the platform's async admission. Wait for the first
                // acknowledged keepalive before sending a business request on a new binding.
                if (!hasLease && !mock && !passive && !"REGISTER".equals(action) && !awaitHeartbeat(s, s.previousAcks)) {
                    if (cancelled) s.state = "UNCONFIRMED";
                    else fail(s, "TIMEOUT", "新绑定未收到首个心跳应答");
                    return;
                }
                // A fresh catalog is newer than the first REGISTER. Renew the same lease so that
                // the receiver can bind that catalog to an authenticated session before one alarm.
                if (!hasLease && !mock && "ALARM".equals(action)) {
                    if (cancelled) { s.state = "UNCONFIRMED"; return; }
                    long admitted = bindingTraffic(s).heartbeatAcks();
                    if (!register(s, true)) return;
                    if (!awaitHeartbeat(s, admitted)) {
                        if (cancelled) s.state = "UNCONFIRMED";
                        else fail(s, "TIMEOUT", "报警前续注册未收到心跳应答");
                        return;
                    }
                }
            }
            if (passive || emergency) { s.state = "UNCONFIRMED"; return; }
            switch (action) {
                case "REGISTER" -> s.state = "PASSED";
                case "RECONNECT" -> {
                    if (!devices.activeSessionsForDevice(scene, s.id).isEmpty()) {
                        fail(s, "PRECONDITION", "设备已有媒体会话，跳过断线操作"); return;
                    }
                    traffic(s);
                    if (!register(s, false)) return;
                    s.registered = false;
                    // The transport is closed on an acknowledged logout. Allow a new connection
                    // with the same fixed source port after the remote end processes the FIN.
                    if (!mock) {
                        try { Thread.sleep(500); }
                        catch (InterruptedException ex) { Thread.currentThread().interrupt(); }
                    }
                    if (cancelled && s.connectedHere) { s.state = "UNCONFIRMED"; return; }
                    long before = bindingTraffic(s).heartbeatAcks();
                    if (!register(s, true)) return;
                    if (!mock && !awaitHeartbeat(s, before)) { fail(s, "TIMEOUT", "重连后未收到新心跳"); return; }
                    s.registered = true;
                    s.reconnects++;
                    s.state = "PASSED";
                }
                case "HEARTBEAT", "POSITION" -> {
                    Integer status = adapters.deviceGateway().sendDeviceReport(s.id, bindingId(s), s.target.generation(), action);
                    finishSignal(s, status);
                }
                case "ALARM" -> {
                    var grant = s.target.binding().at("/sharedChannels/0");
                    var results = adapters.deviceGateway().deliverAlarmDetailed(scene, s.id, grant.path("channelId").asText(),
                            obj().put("type", "MOTION").put("priority", "2").put("state", "ACTIVE"), List.of(s.target.binding()));
                    finishSignal(s, results == null || results.isEmpty() ? null : results.get(0).sipStatus());
                }
                case "QUERY", "ACCESS" -> {
                    if (query(s, "ACCESS".equals(action) ? "PROFILES" : "DEVICE_INFO")) s.state = "PASSED";
                }
                case "LIVE", "STOP" -> {
                    if (!"ONVIF".equals(protocol) || query(s, "PROFILES")) play(s);
                }
                default -> fail(s, "UNSUPPORTED", "不支持的负载方向");
            }
        } catch (RuntimeException error) { recordFailure(s, error); }
        finally {
            s.elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - begin);
            active.decrementAndGet();
        }
    }

    private boolean awaitHeartbeat(Slot s, long acknowledged) {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Math.max(3000, observationMs));
        while (!cancelled && System.nanoTime() < deadline) {
            if (bindingTraffic(s).heartbeatAcks() > acknowledged) return true;
            try { Thread.sleep(15); }
            catch (InterruptedException ex) { Thread.currentThread().interrupt(); return false; }
        }
        return false;
    }

    private String bindingId(Slot s) { return s.target.binding().path("bindingId").asText(); }

    private boolean register(Slot s, boolean on) {
        var ev = devices.pressureRegister(scene, s.target, on);
        if (ev.issue() != null) {
            s.item.set("issue", ev.issue().deepCopy());
            s.state = "FAILED";
            return false;
        }
        if (!mock && (ev.sipStatus() == null || ev.sipStatus() / 100 != 2)) {
            finishSignal(s, ev.sipStatus());
            return false;
        }
        if (on && !"REGISTERED".equals(ev.state())) {
            fail(s, "UNREACHABLE", "所选上级未确认注册");
            return false;
        }
        s.target.binding().put("state", ev.state()).put("heartbeat", ev.heartbeat());
        return true;
    }

    private void finishSignal(Slot s, Integer code) {
        if (code == null) {
            s.state = "UNCONFIRMED";
            s.item.set("issue", issue("TIMEOUT", "未获得信令回执，请核对设备状态和链路"));
        } else if (code / 100 == 2) s.state = "PASSED";
        else fail(s, "PEER_REJECTED", "对端返回 SIP " + code);
    }

    private DeviceProtocolGateway.BindingTraffic bindingTraffic(Slot s) {
        return adapters.deviceGateway().bindingTraffic(s.id, bindingId(s), s.target.generation());
    }

    private boolean online(Slot s) {
        return s.target != null && s.target.binding() != null && bindingTraffic(s).registered();
    }

    private void traffic(Slot s) {
        if (s.target == null || s.target.binding() == null) return;
        var t = bindingTraffic(s);
        s.acks = Math.max(s.acks, t.heartbeatAcks() - s.previousAcks);
        s.misses = Math.max(s.misses, t.heartbeatFailures() - s.previousFailures);
    }

    private boolean query(Slot s, String type) {
        var response = adapters.peerGateway().queryPeerDetailed(scene, peer, s.id, null, null, null, protocol,
                type, obj().put("type", type));
        if (response != null && response.complete() && response.issue() == null && !response.entries().isEmpty()) {
            return true;
        }
        if (response != null && response.issue() != null) {
            s.item.set("issue", response.issue().deepCopy());
            s.state = "FAILED";
        } else fail(s, "UNREACHABLE", "未收到完整查询结果");
        return false;
    }

    private void play(Slot s) {
        var binding = s.target.binding();
        var channel = binding == null
                ? devices.deviceStateSnapshot(scene, s.id).at("/channels/0") : binding.at("/sharedChannels/0");
        String ch = channel.path("channelId").asText();
        if (ch.isBlank()) { fail(s, "PRECONDITION", "缺少可用通道"); return; }
        var media = obj().put("type", "LIVE").put("stream", "MAIN");
        s.session = taskId + "-" + s.item.path("itemId").asText();
        var gateway = adapters.mediaGateway();
        try {
            var obs = gateway.startSession(new MediaSessionGateway.SessionContext(scene, taskId, s.session,
                    protocol, s.id, ch, peer, "GB28181".equals(protocol) ? "UDP" : "RTSP_TCP", media, observationMs,
                    true, binding == null ? null : binding.path("gbId").asText(), channel.path("gbId").asText(null),
                    null, null, null, runtime.instanceId(), runtime.runId(), s.target.generation()));
            s.media = obs;
            var stages = s.item.putArray("stages");
            obs.stages().forEach(stages::add);
            if (obs.cleanup() != null) s.mediaRelease = obs.cleanup();
            if (obs.issue() != null) s.item.set("issue", obs.issue().deepCopy());
            if ("FAILED".equals(obs.sessionState()) || "INTERRUPTED".equals(obs.sessionState())) {
                s.state = "FAILED";
                return;
            }
            if (obs.receiver() == null || obs.receiver().path("packets").asLong() == 0) {
                s.state = "UNCONFIRMED";
                return;
            }
            if ("LIVE".equals(action)) {
                long hold = TimeUnit.SECONDS.toNanos(seconds) / ((slots.size() + limit - 1) / limit);
                long until = Math.min(started + TimeUnit.SECONDS.toNanos(seconds), System.nanoTime() + hold);
                while (!cancelled && System.nanoTime() < until) {
                    try { Thread.sleep(30); }
                    catch (InterruptedException ex) { Thread.currentThread().interrupt(); break; }
                }
            }
            s.state = "PASSED";
        } finally {
            if (s.mediaRelease == null) s.mediaRelease = gateway.stopSession(s.session, false);
            gateway.drainSessionWireSteps(s.session);
            if (s.mediaRelease == null || !"RELEASED".equals(s.mediaRelease.path("local").asText())
                    || !Set.of("NOT_NEEDED","CONFIRMED").contains(s.mediaRelease.path("remote").asText())) {
                if ("PASSED".equals(s.state)) s.state = "UNCONFIRMED";
            }
        }
    }

    private static ObjectNode issue(String code, String message) {
        return V2Exception.of(422, code, message, "REQUEST", true, "核对设备、目标和任务明细").toIssueNode();
    }

    private static void fail(Slot s, String code, String message) {
        s.item.set("issue", issue(code, message));
        s.state = "FAILED";
    }

    private static void recordFailure(Slot s, RuntimeException ex) {
        if (ex instanceof V2Exception ve) s.item.set("issue", ve.toIssueNode());
        else s.item.set("issue", issue("INTERNAL", "压测执行失败: " + ex.getClass().getSimpleName()));
        s.state = "FAILED";
    }

    private boolean ownsStream(Slot s) {
        return !s.streams.isEmpty() && (s.connectedHere || s.input.existingId() == null
                || s.before != null && !"ON".equals(s.before.power()));
    }

    private void drainInboundStreams() {
        // A viewer with zero references may wait for the platform's next 60 s
        // close sweep. Let BYE/TEARDOWN finish before retiring the TCP endpoint.
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(65);
        long next = System.nanoTime() + TimeUnit.SECONDS.toNanos(1);
        while (!emergency && slots.stream().anyMatch(this::ownsStream) && System.nanoTime() < deadline) {
            if (System.nanoTime() >= next) {
                publish.accept(snapshot("CLEANING", null));
                next += TimeUnit.SECONDS.toNanos(1);
            }
            try { Thread.sleep(50); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); break; }
        }
        for (Slot s : slots) s.remoteStreamPending = ownsStream(s);
    }

    private ObjectNode releaseAll() {
        cleanupStarted = true;
        boolean restoreFailure = false, localFailure = false, restored = false;
        String remote = "NOT_NEEDED";
        var result = obj();
        var remaining = result.putArray("remaining");
        if (lower != null) remote = lower.release();
        for (var s : slots) {
            if (lower != null) {
                if (!"NOT_STARTED".equals(s.state)) {
                    released++;
                    s.item.putObject("cleanup").put("local", "RELEASED").put("restored", "NOT_NEEDED")
                            .put("remote", remote).putArray("remaining");
                }
                continue;
            }
            if (s.id == null || s.input.existingId() != null && s.before == null) continue;
            boolean temp = s.input.existingId() == null;
            String remoteState = s.mediaRelease != null ? s.mediaRelease.path("remote").asText("NOT_NEEDED") : "NOT_NEEDED";
            if (s.connectedHere && s.target != null && s.target.binding() != null) {
                try {
                    var ev = devices.pressureRegister(scene, s.target, false);
                    remoteState = ev.sipStatus() == null ? "UNCONFIRMED"
                            : ev.sipStatus() / 100 == 2 ? "CONFIRMED" : "REJECTED";
                } catch (RuntimeException ex) { remoteState = "UNCONFIRMED"; }
            }
            if (s.remoteStreamPending) remoteState = "UNCONFIRMED";
            if ("NOT_NEEDED".equals(remote) || "REJECTED".equals(remoteState)
                    || "UNCONFIRMED".equals(remoteState) && !"REJECTED".equals(remote)) remote = remoteState;
            boolean ok;
            try {
                if (temp) { devices.deleteDeviceDirectly(scene, s.id); ok = true; }
                else {
                    restored = true;
                    ok = devices.restoreBaseline(scene, s.before, false);
                    s.item.set("after", devices.deviceStateSnapshot(scene, s.id));
                }
            } catch (RuntimeException ex) { ok = false; }
            boolean releasedMedia = s.session == null || s.mediaRelease != null
                    && Set.of("RELEASED", "NOT_NEEDED").contains(s.mediaRelease.path("local").asText());
            var cleanup = s.item.putObject("cleanup")
                    .put("local", (temp && !ok) || !releasedMedia ? "FAILED" : "RELEASED")
                    .put("remote", remoteState).put("restored", temp ? "NOT_NEEDED" : ok ? "RESTORED" : "FAILED");
            var pending = cleanup.putArray("remaining");
            if (ok && releasedMedia) released++;
            else {
                localFailure |= temp || !releasedMedia;
                restoreFailure |= !temp && !ok;
                var rem = obj().put("state", "FAILED").put("effect", "NONE").put("itemId", s.item.path("itemId").asText());
                rem.set("target", s.item.path("target").deepCopy());
                rem.set("issue", V2Exception.of(409, "RESTORE_FAILED", "设备状态已变化或资源未完全释放",
                        "RESTORE", true, "核对任务明细及并发修改").toIssueNode());
                pending.add(rem);
                remaining.add(rem.deepCopy());
            }
        }
        observed.clear();
        return result.put("local", localFailure ? "FAILED" : "RELEASED").put("remote", remote)
                .put("restored", restoreFailure ? "FAILED" : restored ? "RESTORED" : "NOT_NEEDED");
    }

    private List<ObjectNode> items() {
        List<ObjectNode> items = new ArrayList<>();
        for (var s : slots) {
            String state = s.state;
            // In-flight jobs mutate their private item. Only read it after its completion was published.
            ObjectNode it = ("RUNNING".equals(state) ? s.summary : s.item).deepCopy();
            it.put("state", state);
            if (it.has("target") && !Set.of("NOT_STARTED", "RUNNING").contains(state)) {
                String outcome = "PASSED".equals(state) ? "SUCCEEDED" : state;
                var result = it.putObject("result").put("state", outcome).put("effect", "PASSED".equals(state) ? "APPLIED" : "NONE");
                result.set("target", it.path("target").deepCopy());
                if (!it.has("stages") && s.elapsedMs >= 0) it.putArray("stages").addObject()
                        .put("phase", switch (action) {
                            case "HEARTBEAT", "REGISTER" -> action;
                            case "ALARM", "POSITION" -> "NOTIFY";
                            default -> "REQUEST";
                        }).put("state", outcome).put("elapsedMs", s.elapsedMs);
            }
            items.add(it);
        }
        return items;
    }

    private ObjectNode counts() {
        int pass = 0, fail = 0, other = 0, running = 0, pending = 0;
        for (Slot s : slots) {
            switch (s.state) {
                case "PASSED" -> pass++;
                case "FAILED" -> fail++;
                case "UNCONFIRMED" -> other++;
                case "RUNNING" -> running++;
                default -> pending++;
            }
        }
        return obj().put("planned", slots.size()).put("executed", pass + fail + other)
                .put("passed", pass).put("failed", fail).put("unconfirmed", other)
                .put("notStarted", pending).put("inProgress", running).put("skipped", 0);
    }

    private Snapshot snapshot(String state, ObjectNode cleanup) {
        ObjectNode counts = counts();
        int passed = counts.path("passed").asInt(), failed = counts.path("failed").asInt();
        int attempts = slots.size() - counts.path("notStarted").asInt();
        int registered = 0, online = 0, reconnects = 0, ports = 0, packets = 0, frames = 0, streams = 0;
        long acks = 0, missed = 0, kbps = 0;
        int requests = 0, accepted = 0;
        for (Slot s : slots) {
            if (s.registered) registered++;
            if (online(s)) online++;
            traffic(s);
            acks += s.acks;
            missed += s.misses;
            reconnects += s.reconnects;
            if (s.target != null) ports += s.target.portCount();
            requests += s.inbound.get();
            accepted += s.accepted.get();
            if (passive) {
                streams += s.streams.size();
                for (long value : s.streams.values()) kbps += value;
            }
            var obs = s.media;
            if (obs == null) continue;
            var rx = obs.receiver();
            if (rx != null && rx.path("packets").asLong() > 0) packets++;
            if (rx != null && rx.path("decodedFrames").asLong() > 0) frames++;
            if (s.mediaRelease == null && "ACTIVE".equals(obs.sessionState())) {
                streams++;
                if (rx != null) kbps += rx.path("kbps").asLong();
            }
        }
        int activeRequests = attempts;
        int activeAccepted = passed;
        if (lower != null) {
            requests = lowerRequests.get();
            accepted = lowerAccepted.get();
            var usage = lower.traffic();
            registered = lower.registered() ? 1 : 0;
            online = usage.registered() ? 1 : 0;
            acks = usage.heartbeatAcks();
            missed = usage.heartbeatFailures();
            reconnects = lower.reconnected() ? 1 : 0;
            ports = 1;
            if ("REGISTER".equals(action) || "RECONNECT".equals(action)) {
                activeRequests = lower.attempted() ? 1 : 0;
                activeAccepted = passed > 0 ? 1 : 0;
            }
        }
        long cutoff = System.nanoTime() - TimeUnit.SECONDS.toNanos(1);
        long starts = slots.stream().filter(s -> s.launchedAt > cutoff && !"NOT_STARTED".equals(s.state)).count();
        var m = obj().put("sampleAt", java.time.Instant.now().toString()).put("attempts", attempts)
                .put("attemptedPerSecond", starts).put("registered", registered)
                .put("online", online).put("heartbeatAcks", acks).put("reconnects", reconnects)
                .put("requests", passive ? requests : activeRequests).put("accepted", passive ? accepted : activeAccepted)
                .put("concurrency", peak.get()).put("requestConcurrency", active.get()).put("requestedConcurrency", requested)
                .put("receiverObservation", mediaAction() && packets > 0 ? packets == attempts ? "OBSERVED" : "PARTIAL" : "UNAVAILABLE")
                .put("cleanupPending", 0);
        m.set("counts", counts);
        if (passed + failed > 0) m.put("successRate", passed / (double) (passed + failed));
        if (mediaAction() && packets > 0) {
            m.put("receiverSamples", packets).put("firstPackets", packets);
            if (frames > 0) m.put("firstFrames", frames);
        }
        long[] times = slots.stream().mapToLong(s -> s.elapsedMs).filter(ms -> ms >= 0).sorted().toArray();
        if (!passive && times.length > 0) {
            for (int p : List.of(50, 95, 99)) m.put("p" + p + "Ms", times[(p * times.length + 99) / 100 - 1]);
        }
        double cpu = os == null ? -1 : os.getProcessCpuLoad();
        Runtime rt = Runtime.getRuntime();
        var resources = m.putObject("resources").put("cpuPercent", Math.max(0, cpu) * 100)
                .put("memoryBytes", rt.totalMemory() - rt.freeMemory()).put("bandwidthKbps", kbps)
                .put("activeStreams", streams).put("portsUsed", ports);
        var notes = resources.putArray("warnings");
        if (cpu < 0) notes.add(issue("UNSUPPORTED", "CPU 暂无观测"));
        if (mock) notes.add(issue("UNSUPPORTED", "隔离模拟适配器，未测量真实平台"));
        if (missed > 0) notes.add(issue("TIMEOUT", "未确认心跳 " + missed));
        if (requested > limit && limit < slots.size()) notes.add(issue("PRECONDITION", "实际并发上限 " + limit));
        return new Snapshot(items(), m, state, cleanup);
    }
}
