package io.github.lunasaw.devicesimulator.onvif;

import io.github.lunasaw.onvif.server.OnvifServer;
import io.github.lunasaw.onvif.server.OnvifServerGroup;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;

/** Explicitly selected b204db9 adapter. Last camera closes its shared transport. */
public final class PairedStartup implements OnvifBinding.PairedFactory {
    private record Key(String namespace, int httpPort) {}
    private static final class Shared {
        final OnvifServerGroup group;
        int count;

        Shared(int port) throws IOException {
            group = new OnvifServerGroup(port, PairedOnvifEngine.MAX_PAIRED_CAMERAS, 8);
        }
    }
    private static final Map<Key, Shared> GROUPS = new HashMap<>();

    @Override public OnvifBinding.Listener start(OnvifServer.Config config, String namespace, String deviceId,
            String serial, boolean shared, int httpPort, Consumer<String> events) throws IOException {
        String seed = "voglander-device-simulator:onvif:v1:" + namespace + ":" + deviceId;
        var uuid = UUID.nameUUIDFromBytes(seed.getBytes(StandardCharsets.UTF_8));
        var identity = new OnvifServer.Identity(uuid, serial);
        String epr = "urn:uuid:" + uuid;
        if (!shared) {
            var server = OnvifServer.start(config, identity, events);
            return new OnvifBinding.Listener(server, epr, serial, server::close);
        }
        var key = new Key(namespace, httpPort);
        synchronized (GROUPS) {
            var current = GROUPS.get(key);
            if (current == null) {
                current = new Shared(httpPort);
                GROUPS.put(key, current);
            }
            final Shared holder = current;
            holder.count++;
            try {
                var server = holder.group.start(config, identity, events);
                return new OnvifBinding.Listener(server, epr, serial, () -> {
                    try {
                        server.close();
                    } finally {
                        release(key, holder);
                    }
                });
            } catch (IOException | RuntimeException ex) {
                release(key, holder);
                throw ex;
            }
        }
    }

    private static void release(Key key, Shared holder) {
        synchronized (GROUPS) {
            if (--holder.count == 0 && GROUPS.remove(key, holder)) holder.group.close();
        }
    }
}
