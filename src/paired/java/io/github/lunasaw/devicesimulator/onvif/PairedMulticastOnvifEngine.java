package io.github.lunasaw.devicesimulator.onvif;

import io.github.lunasaw.devicesimulator.core.ProtocolEngine;
import io.github.lunasaw.onvif.client.OnvifClient;
import io.github.lunasaw.onvif.server.OnvifServer;

import java.io.IOException;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/**
 * Fixed, authenticated one-camera multicast fixture in the locked-down Linux
 * Compose namespace. The grouped scale engine remains unicast and loopback-only.
 */
public final class PairedMulticastOnvifEngine implements ProtocolEngine {
    static final String APP_IP = "172.28.197.2";
    static final String CLIENT_IP = "172.28.197.3";
    static final String NAMESPACE = "internal-multicast-fixture";
    static final int SOAP_PORT = 18082;
    private static final int DISCOVERY_PORT = 3702;
    private final URI main;
    private final URI sub;
    private final OnvifClient.Credentials credentials;
    private final OnvifClient client = new OnvifClient(Duration.ofSeconds(2));
    private OnvifServer camera;
    private OnvifServer.Identity identity;
    private String id;
    private boolean closed;

    public PairedMulticastOnvifEngine(URI main, URI sub, String namespace, int capacity,
            OnvifClient.Credentials credentials) throws IOException {
        if (capacity != 1 || !NAMESPACE.equals(namespace) || credentials == null)
            throw new IllegalArgumentException("Isolated multicast requires the fixed lab namespace, one camera and credentials");
        this.main = requireFixtureSource(main);
        this.sub = requireFixtureSource(sub);
        this.credentials = credentials;
        requireIsolatedInterface(APP_IP);
    }

    @Override public synchronized CompletableFuture<Boolean> start(String device) {
        if (closed || device == null || !device.matches("[A-Za-z0-9_.-]{1,80}")) return completed(false);
        if (camera != null) return completed(device.equals(id));
        try {
            var uuid = UUID.nameUUIDFromBytes(("voglander-device-simulator:onvif:v1:" + NAMESPACE + ":" + device)
                .getBytes(StandardCharsets.UTF_8));
            identity = new OnvifServer.Identity(uuid, "VDS-" + uuid);
            var config = new OnvifServer.Config(APP_IP, SOAP_PORT, DISCOVERY_PORT, main, sub, device,
                credentials.username(), credentials.password(), true);
            camera = OnvifServer.start(config, identity, event -> {
                if (event.contains("\"event\":\"discovery\"") || event.contains("\"event\":\"error\""))
                    System.out.println("ONVIF_MULTICAST_SDK " + event);
            });
            id = device;
            if (identityMatches()) return completed(true);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        } catch (IOException ex) {
            // No independent protocol response, so never count the device online.
        }
        releaseCamera();
        return completed(false);
    }

    @Override public synchronized CompletableFuture<Boolean> tick(String device) {
        if (closed || camera == null || !id.equals(device)) return completed(false);
        try {
            return completed(identityMatches());
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return completed(false);
        } catch (IOException ex) {
            return completed(false);
        }
    }

    @Override public synchronized CompletableFuture<Boolean> stop(String device) {
        if (camera != null && id.equals(device)) releaseCamera();
        return completed(!closed);
    }

    @Override public synchronized void close() {
        closed = true;
        releaseCamera();
    }

    private boolean identityMatches() throws IOException, InterruptedException {
        var info = client.deviceInformation(camera.endpoint(), credentials);
        return id.equals(info.model()) && identity.serialNumber().equals(info.serial());
    }

    private void releaseCamera() {
        if (camera != null) camera.close();
        camera = null;
        identity = null;
        id = null;
    }

    private static CompletableFuture<Boolean> completed(boolean ok) {
        return CompletableFuture.completedFuture(ok);
    }

    private static URI requireFixtureSource(URI uri) {
        if (uri == null || !"rtsp".equals(uri.getScheme()) || !APP_IP.equals(uri.getHost())
                || uri.getPort() != 8854 || uri.getRawUserInfo() != null || uri.getRawFragment() != null
                || uri.getRawQuery() != null || !("/not-published-main".equals(uri.getRawPath())
                    || "/not-published-sub".equals(uri.getRawPath())))
            throw new IllegalArgumentException("Multicast fixture only advertises its fixed, unpublished test URI paths");
        return uri;
    }

    /** Refuses any general bind address, host/default route or extra active interface. */
    static Inet4Address requireIsolatedInterface(String roleIp) throws IOException {
        if (!APP_IP.equals(roleIp) && !CLIENT_IP.equals(roleIp))
            throw new IllegalArgumentException("Multicast fixture role address is fixed");
        var ip = (Inet4Address) InetAddress.getByName(roleIp);
        var matching = NetworkInterface.getByInetAddress(ip);
        if (matching == null || !matching.isUp() || matching.isLoopback() || !matching.supportsMulticast())
            throw new IOException("Expected the fixed Linux multicast-capable bridge interface");
        int nonLoopback = 0;
        for (var iface : NetworkInterface.networkInterfaces().toList()) {
            if (!iface.isUp() || iface.isLoopback()) continue;
            nonLoopback++;
            if (!matching.equals(iface)) throw new IOException("Multicast fixture rejects extra connected interfaces");
            for (var address : iface.inetAddresses().toList()) {
                if (address instanceof Inet4Address && !ip.equals(address))
                    throw new IOException("Multicast fixture rejects secondary IPv4 bindings");
                if (address instanceof Inet6Address && !address.isLinkLocalAddress())
                    throw new IOException("Multicast fixture rejects routed IPv6");
            }
        }
        if (nonLoopback != 1 || matching.getInterfaceAddresses().stream()
                .noneMatch(address -> ip.equals(address.getAddress()) && address.getNetworkPrefixLength() == 28))
            throw new IOException("Multicast fixture expects exactly one active isolated /28 interface");
        try (var rows = Files.lines(Path.of("/proc/net/route"))) {
            var routes = rows.skip(1).filter(row -> !row.isBlank()).toList();
            if (!permitsOnlyConnectedRoute(routes, matching.getName()))
                throw new IOException("Multicast fixture rejects routes outside its directly attached private /28");
        }
        return ip;
    }

    // /proc/net/route exports IPv4 values in little-endian hex on the tested Linux image.
    static boolean permitsOnlyConnectedRoute(java.util.List<String> rows, String nic) {
        if (rows.size() != 1) return false;
        String[] route = rows.get(0).strip().split("\\s+");
        return route.length >= 8 && nic.equals(route[0]) && "00C51CAC".equalsIgnoreCase(route[1])
            && "00000000".equalsIgnoreCase(route[2]) && "0001".equalsIgnoreCase(route[3])
            && "F0FFFFFF".equalsIgnoreCase(route[7]);
    }
}
