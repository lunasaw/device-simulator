package io.github.lunasaw.devicesimulator.core;

import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class ProtocolCapacityTest {
    @Test void deniesExcessBeforeAllocatingOrSending() {
        ProtocolEngine onvif = new ProtocolEngine() {
            public int capacity() { return 1; }
            public CompletableFuture<Boolean> start(String id) { throw new AssertionError("unexpected wire work"); }
            public CompletableFuture<Boolean> tick(String id) { throw new AssertionError("unexpected wire work"); }
            public CompletableFuture<Boolean> stop(String id) { throw new AssertionError("unexpected wire work"); }
            public void close() {}
        };
        try (var c = new Coordinator(20000, null, onvif)) {
            var error=assertThrows(IllegalArgumentException.class, () -> c.initialize(0,2,100,10));
            assertEquals("PROTOCOL_CAPACITY_EXCEEDED",error.getMessage());
            assertEquals("IDLE",c.snapshot().state());
            assertEquals(0,c.snapshot().allocated());
        }
    }
}
