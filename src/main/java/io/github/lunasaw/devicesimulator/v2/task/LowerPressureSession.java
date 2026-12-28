package io.github.lunasaw.devicesimulator.v2.task;

import io.github.lunasaw.devicesimulator.v2.adapter.DeviceProtocolGateway;
import io.github.lunasaw.devicesimulator.v2.adapter.PeerProtocolGateway;
import io.github.lunasaw.devicesimulator.v2.http.V2Exception;
import io.github.lunasaw.devicesimulator.v2.peer.PeerService;

import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static io.github.lunasaw.devicesimulator.v2.http.StrictJson.obj;

/** One lower binding shared by its authorized sources. A cascade is one registration, not N cameras. */
final class LowerPressureSession {
    private final PeerService peers;
    private final PeerProtocolGateway gateway;
    final PeerService.LowerPressureTarget target;
    private final boolean original;
    private final DeviceProtocolGateway.BindingTraffic before;
    private volatile boolean attempted, registered, reconnected;
    private RuntimeException failure;

    LowerPressureSession(PeerService peers, PeerProtocolGateway gateway, PeerService.LowerPressureTarget target) {
        this.peers = peers;
        this.gateway = gateway;
        this.target = target;
        this.original = "REGISTERED".equals(target.binding().path("state").asText());
        this.before = read();
    }

    private DeviceProtocolGateway.BindingTraffic read() {
        return gateway.lowerTraffic(target.peerId(), target.bindingId(), target.generation());
    }

    DeviceProtocolGateway.BindingTraffic traffic() {
        var t = read();
        return new DeviceProtocolGateway.BindingTraffic(registered && t.registered(),
                Math.max(0, t.heartbeatAcks() - before.heartbeatAcks()),
                Math.max(0, t.heartbeatFailures() - before.heartbeatFailures()));
    }

    private void register(boolean on) {
        var reply = peers.pressureLowerRegistration(target, on);
        if (reply == null || reply.issue() != null || !(on ? "REGISTERED" : "MANUAL_OFF").equals(reply.state())) {
            throw V2Exception.unprocessable("UNREACHABLE", on ? "下级注册未确认" : "下级注销未确认", "核对上级和下级绑定");
        }
        registered = on;
    }

    synchronized void open(String action, BooleanSupplier cancelled) {
        if (failure != null) throw failure;
        if (attempted) return;
        peers.checkLowerPressure(target);
        if ("RECONNECT".equals(action) && gateway.lowerBusy(target.peerId(), target.bindingId(), target.generation())) {
            throw V2Exception.unprocessable("PRECONDITION", "所选下级存在媒体会话或订阅", "请选择空闲绑定或其他动作");
        }
        attempted = true;
        try {
            registered = original;
            if (!original || "REGISTER".equals(action)) register(true);
            if ("RECONNECT".equals(action) && !cancelled.getAsBoolean()) {
                register(false);
                try { Thread.sleep(500); }
                catch (InterruptedException ex) { Thread.currentThread().interrupt(); }
                register(true);
                reconnected = true;
            }
            if (!cancelled.getAsBoolean() && (!original || reconnected) && !"REGISTER".equals(action)) {
                awaitHeartbeat(0, cancelled);
                // All shared channels use the same post-admission lease. Renew only once.
                if ("ALARM".equals(action) && !cancelled.getAsBoolean()) {
                    long admitted = traffic().heartbeatAcks();
                    register(true);
                    awaitHeartbeat(admitted, cancelled);
                }
            }
        } catch (RuntimeException ex) {
            failure = ex;
            throw ex;
        }
    }

    private void awaitHeartbeat(long previous, BooleanSupplier cancelled) {
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
        while (!cancelled.getAsBoolean() && System.nanoTime() < until && traffic().heartbeatAcks() <= previous) {
            try { Thread.sleep(20); }
            catch (InterruptedException ex) { Thread.currentThread().interrupt(); break; }
        }
        if (!cancelled.getAsBoolean() && traffic().heartbeatAcks() <= previous) {
            throw V2Exception.unprocessable("TIMEOUT", "下级心跳未应答", "检查所选上级");
        }
    }

    Integer report(String action, String deviceId) {
        peers.checkLowerPressure(target);
        String channel = target.channels().get(deviceId);
        if (channel == null) throw V2Exception.unprocessable("PRECONDITION", "源设备未授权", "核对下级共享目录");
        if ("ALARM".equals(action)) {
            var result = gateway.deliverLowerAlarm(target.sceneId(), target.peerId(), channel,
                    obj().put("type", "MOTION").put("state", "ACTIVE"), List.of(target.binding()));
            return result == null || result.isEmpty() ? null : result.get(0).sipStatus();
        }
        return gateway.sendLowerReport(target.peerId(), target.bindingId(), target.generation(), action, channel);
    }

    boolean attempted() { return attempted; }
    boolean registered() { return registered; }
    boolean reconnected() { return reconnected; }

    String release() {
        if (!attempted || original && registered) return "NOT_NEEDED";
        try {
            register(original);
            return "CONFIRMED";
        } catch (RuntimeException ex) { return "UNCONFIRMED"; }
    }
}
