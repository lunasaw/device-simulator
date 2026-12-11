package io.github.lunasaw.devicesimulator.core;

import java.util.concurrent.CompletableFuture;

/** An operation completes only with actual protocol evidence for this device. */
public interface ProtocolEngine extends AutoCloseable {
    CompletableFuture<Boolean> start(String deviceId);
    CompletableFuture<Boolean> tick(String deviceId);
    CompletableFuture<Boolean> stop(String deviceId);
    @Override void close();
}
