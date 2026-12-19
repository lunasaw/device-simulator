package io.github.lunasaw.devicesimulator.core;

import com.fasterxml.jackson.databind.node.ObjectNode;

/** One protocol binding, scoped to one boot. */
public interface Binding extends AutoCloseable {
    ObjectNode snapshot();
    default void changed(String kind, String channelId) {}
    default void powerLoss() { close(); }
    default void register() { throw new UnsupportedOperationException(); }
    default void unregister() { throw new UnsupportedOperationException(); }
    default void pauseHeartbeat(boolean paused) { throw new UnsupportedOperationException(); }
    @Override void close();
}
