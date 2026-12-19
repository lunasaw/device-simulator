package io.github.lunasaw.devicesimulator.onvif;

import io.github.lunasaw.onvif.server.OnvifServer;
import io.github.lunasaw.onvif.server.OnvifServerGroup;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.devicesimulator.core.DevicePort;
import io.github.lunasaw.onvif.client.OnvifClient;

import java.time.Duration;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;

/** Provider adapter for extended device features. Last camera closes its shared transport. */
public final class ExtendedStartup implements OnvifBinding.ExtendedFactory {
    private record Key(String namespace, int httpPort) {}
    private static final class Shared {
        final OnvifServerGroup group;
        int count;

        Shared(int port) throws IOException {
            group = new OnvifServerGroup(port, 32, 8);
        }
    }
    private static final Map<Key, Shared> GROUPS = new HashMap<>();

    private static final OnvifClient WSSE = new OnvifClient(Duration.ofSeconds(3));
    private static final OnvifClient DIGEST = new OnvifClient(Duration.ofSeconds(3),true);
    private SharedControls controls;
    private DevicePort boot;
    private java.util.List<String> configuredScopes;
    private OnvifServer active;

    private java.util.List<String> scopes() {
        var current=new java.util.ArrayList<>(configuredScopes);
        String name=boot.snapshot().required("name").asText();
        String encoded=java.net.URLEncoder.encode(name, StandardCharsets.UTF_8).replace("+","%20");
        if (current.size()<16 && encoded.length()<=160 && !encoded.equals(".") && !encoded.equals(".."))
            current.add("onvif://www.onvif.org/name/"+encoded);
        return current;
    }

    @Override public OnvifClient.DeviceInfo identity(OnvifServer server, OnvifOptions options)
            throws IOException, InterruptedException {
        return (options.httpDigest ? DIGEST : WSSE).deviceInformation(server.localEndpoint(),options.auth);
    }

    @Override public void changed(String kind, String channelId) {
        if ("basic".equals(kind)) active.updateScopes(scopes());
        controls.changed(kind,channelId);
    }

    @Override public void contribute(OnvifServer server, ObjectNode result) {
        result.put("subscriptions",server.subscriptionCount()).put("droppedEvents",server.droppedCount());
    }

    @Override public OnvifBinding.Listener start(OnvifServer.Config config, OnvifOptions options, DevicePort device,
            String first, Consumer<String> events) throws IOException {
        var snapshot=device.snapshot();
        String deviceId=snapshot.required("deviceId").asText(), serial=snapshot.required("serial").asText();
        String namespace=options.namespace;
        var uuid = identity(namespace, deviceId);
        var identity = new OnvifServer.Identity(uuid, serial);
        String epr = "urn:uuid:" + uuid;
        boot=device;
        configuredScopes=options.scopes;
        controls=new SharedControls(device,first);
        var camera=new SharedCamera(device,first,uuid);
        var extensions=new OnvifServer.Extensions(controls,controls,options.recordings ? new SharedRecordings(device) : null,
            options.main == null ? camera : null,camera,options.publishedOrigin,scopes(),options.announce,options.httpDigest);
        if (!options.shared) {
            var server = OnvifServer.start(config, identity, events, extensions);
            active=server;
            return new OnvifBinding.Listener(server, epr, serial, server::close);
        }
        var key = new Key(namespace, options.httpPort);
        synchronized (GROUPS) {
            var current = GROUPS.get(key);
            if (current == null) {
                current = new Shared(options.httpPort);
                GROUPS.put(key, current);
            }
            final Shared holder = current;
            holder.count++;
            try {
                var server = holder.group.start(config, identity, events, extensions);
                active=server;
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

    static UUID identity(String namespace, String deviceId) {
        String seed = "voglander-device-simulator:onvif:v1:" + namespace + ":" + deviceId;
        return UUID.nameUUIDFromBytes(seed.getBytes(StandardCharsets.UTF_8));
    }

    private static void release(Key key, Shared holder) {
        synchronized (GROUPS) {
            if (--holder.count == 0 && GROUPS.remove(key, holder)) holder.group.close();
        }
    }
}
