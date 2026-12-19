package io.github.lunasaw.devicesimulator.core;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Instant;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/** Test-side access to the real package-private state machines without starting a device. */
public final class GbControlHead {
    private final CameraHead head;
    private final LongSupplier clock;

    public GbControlHead(ObjectNode channel, LongSupplier clock) {
        this.clock = clock;
        head = new CameraHead(channel, clock);
    }

    public void command(ObjectNode args, Consumer<ObjectNode> save) { head.command(args, save); }
    public ObjectNode snapshot() { head.tick(clock.getAsLong()); return head.snapshot(); }

    public static ObjectNode basic(ObjectNode snapshot, ObjectNode updates) {
        Inputs.fields(updates, Devices.BASIC);
        return Devices.normalize(snapshot.deepCopy().setAll(updates));
    }

    public static Supplier<ObjectNode> route(String path, LongSupplier clock, Instant origin) {
        var track = new Track(Inputs.obj().put("ref", "route"), ref -> path, clock, origin);
        return track::sample;
    }
}
