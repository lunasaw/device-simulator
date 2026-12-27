package io.github.lunasaw.devicesimulator.v2.lab;

import io.github.lunasaw.devicesimulator.v2.domain.AuthorityChange;
import io.github.lunasaw.devicesimulator.v2.engine.OperationEngine;
import io.github.lunasaw.devicesimulator.v2.http.V2Exception;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

/**
 * Pin the participants before an adapter call. A concurrent revoke can invalidate a pending call,
 * but transport cleanup is never performed under the device or peer monitor.
 */
final class ProtocolOwnership {
    record Scope(String scene, String protocol, String managed, String controller, String channel, String lease,
                 String binding, long managedGeneration, long controllerGeneration, String sharedCode) {
        static Scope of(LabPairPolicy.Route route) {
            var pair = route.pair();
            var state = route.binding();
            String lease = pair.registration() == null ? null : pair.registration().path("leaseId").asText(null);
            return new Scope(pair.scene(), pair.protocol(), pair.managed().id(), pair.controller().id(), route.channel(),
                    state == null ? lease : state.path("leaseId").asText(lease),
                    state == null ? null : state.path("bindingId").asText(null),
                    pair.managed().generation(), pair.controller().generation(), route.sharedCode());
        }

        boolean matches(AuthorityChange change) {
            return scene.equals(change.scene())
                    && (change.protocol() == null || protocol.equals(change.protocol()))
                    && (change.managed() == null || managed.equals(change.managed()))
                    && (change.controller() == null || controller.equals(change.controller()))
                    && (change.channel() == null || change.channel().equals(channel))
                    && (change.peer() == null || change.peer().equals(managed) || change.peer().equals(controller))
                    && (change.lease() == null || change.lease().equals(lease));
        }
    }

    private static final class Claim {
        final Scope scope;
        volatile boolean revoked;

        Claim(Scope scope) { this.scope = scope; }
    }

    private final Map<String, Claim> claimed = new ConcurrentHashMap<>();

    void begin(String id, Scope scope) {
        if (claimed.putIfAbsent(id, new Claim(scope)) != null) throw new IllegalStateException("duplicate resource id");
    }

    void check(String id) {
        Claim claim = claimed.get(id);
        if (claim == null || claim.revoked) throw V2Exception.expired("会话对应的授权已撤回");
    }

    void check(String id, LabPairPolicy.Route current) {
        Claim claim = claimed.get(id);
        if (claim == null || claim.revoked || !claim.scope.equals(Scope.of(current))) {
            throw V2Exception.expired("协议身份、通道或租约已变更");
        }
    }

    boolean outstanding(String scene) {
        return claimed.values().stream().anyMatch(claim -> claim.scope.scene().equals(scene));
    }

    void revoke(AuthorityChange change, OperationEngine operations, Consumer<String> retire) {
        claimed.forEach((id, claim) -> {
            if (claim.scope.matches(change)) {
                claim.revoked = true;
                operations.afterWork(() -> {
                    if (claimed.get(id) == claim) retire.accept(id);
                });
            }
        });
    }

    void end(String id) { claimed.remove(id); }
    void clear() { claimed.clear(); }
}
