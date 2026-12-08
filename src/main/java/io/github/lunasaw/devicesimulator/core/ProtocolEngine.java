package io.github.lunasaw.devicesimulator.core;

import java.util.concurrent.CompletableFuture;

/** An operation completes only with actual protocol evidence for this device. */
public interface ProtocolEngine extends AutoCloseable {
    default int capacity() { return Integer.MAX_VALUE; }
    CompletableFuture<Boolean> start(String deviceId);
    CompletableFuture<Boolean> tick(String deviceId);
    CompletableFuture<Boolean> stop(String deviceId);
    @Override void close();
}
