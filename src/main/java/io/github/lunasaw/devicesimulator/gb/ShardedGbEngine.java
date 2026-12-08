package io.github.lunasaw.devicesimulator.gb;

import io.github.lunasaw.devicesimulator.core.ProtocolEngine;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiFunction;
import java.util.function.IntFunction;

/**
 * Routes synthetic device IDs to an ordered, fixed set of local SIP targets.
 * Startup, heartbeat and unregistration always route to the same peer;
 * a failed operation is never retried on another peer.
 */
public final class ShardedGbEngine implements ProtocolEngine {
    static final int MAX_SHARDS = 8;
    private static final String LOOPBACK = "127.0.0.1";
    private final List<ProtocolEngine> shards;
    private final AtomicBoolean closed = new AtomicBoolean();

    public ShardedGbEngine(List<Integer> ports) {
        this(ports, port -> new GbEngine(LOOPBACK, port));
    }

    ShardedGbEngine(List<Integer> ports, IntFunction<ProtocolEngine> factory) {
        if (ports == null || ports.isEmpty() || ports.size() > MAX_SHARDS) {
            throw new IllegalArgumentException("Configure 1 to " + MAX_SHARDS + " loopback SIP ports");
        }
        var snapshot = new ArrayList<>(ports);
        var distinct = new HashSet<Integer>();
        for (var port : snapshot) {
            if (port == null || port < 1024 || port > 65535 || !distinct.add(port)) {
                throw new IllegalArgumentException("Loopback SIP ports must be distinct and within 1024..65535");
            }
        }
        var initialized = new ArrayList<ProtocolEngine>();
        try {
            for (int port : snapshot) initialized.add(Objects.requireNonNull(factory.apply(port)));
        } catch (RuntimeException | LinkageError error) {
            closeAll(initialized, error);
            throw error;
        }
        shards = List.copyOf(initialized);
    }

    @Override public CompletableFuture<Boolean> start(String id) {
        return route(id, ProtocolEngine::start);
    }

    @Override public CompletableFuture<Boolean> tick(String id) {
        return route(id, ProtocolEngine::tick);
    }

    @Override public CompletableFuture<Boolean> stop(String id) {
        return route(id, ProtocolEngine::stop);
    }

    private CompletableFuture<Boolean> route(String id,
            BiFunction<ProtocolEngine, String, CompletableFuture<Boolean>> operation) {
        if (closed.get() || id == null || id.length() != 20) return CompletableFuture.completedFuture(false);
        int suffix = 0;
        for (int i = 0; i < id.length(); i++) {
            int digit = id.charAt(i) - '0';
            if (digit < 0 || digit > 9) return CompletableFuture.completedFuture(false);
            if (i >= 13) suffix = suffix * 10 + digit;
        }
        return operation.apply(shards.get(suffix % shards.size()), id);
    }

    @Override public void close() {
        if (!closed.compareAndSet(false, true)) return;
        var failure = closeAll(shards, null);
        if (failure instanceof RuntimeException runtime) throw runtime;
        if (failure instanceof LinkageError linkage) throw linkage;
    }

    private static Throwable closeAll(List<ProtocolEngine> engines, Throwable firstFailure) {
        for (int i = engines.size() - 1; i >= 0; i--) {
            try {
                engines.get(i).close();
            } catch (RuntimeException | LinkageError failure) {
                if (firstFailure == null) firstFailure = failure;
                else if (firstFailure != failure) firstFailure.addSuppressed(failure);
            }
        }
        return firstFailure;
    }
}
