package io.github.lunasaw.devicesimulator.onvif;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.lunasaw.onvif.client.Discovery;
import io.github.lunasaw.onvif.client.OnvifClient;

import java.io.IOException;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/** Independent, Linux-only proof client sharing the actual PairedMain container's loopback network. */
public final class PairedComposeConsoleProbe {
    private static final String LOOPBACK = "127.0.0.1";
    private static final String CONSOLE = "http://" + LOOPBACK + ":18090";
    private static final Duration REQUEST = Duration.ofSeconds(3);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(REQUEST).build();

    public static void main(String[] args) throws Exception {
        if (args.length != 0) throw new IllegalArgumentException("This probe allows only its fixed isolated Compose fixture");
        var interfaces = NetworkInterface.networkInterfaces().toList();
        check(!interfaces.isEmpty() && interfaces.stream().allMatch(PairedComposeConsoleProbe::isLoopback),
            "proof sidecar must share an otherwise network-less namespace");
        check(udpPorts().isEmpty(), "fresh namespace has no pre-existing loopback UDP listener");
        await("IDLE");
        post("/api/init?gb=0&onvif=2&rate=20&steady=12");
        await("READY");
        post("/api/start");
        JsonNode active = await("STEADY");
        check(active.path("gb").asInt() == 0 && active.path("onvif").asInt() == 2
            && active.path("registered").asInt() == 2 && active.path("observed").asInt() == 2
            && active.path("failed").asInt() == 0, "actual paired image saw both cameras");
        var ports = udpPorts();
        check(ports.size() == 2, "actual paired service bound exactly two UDP camera endpoints");
        var expected = Set.of("34020000001310000001", "34020000001310000002");
        var models = new HashSet<String>();
        var serials = new HashSet<String>();
        var eprs = new HashSet<String>();
        var xaddrs = new ArrayList<URI>();
        var discovery = new Discovery();
        var client = new OnvifClient(REQUEST);
        for (int port : ports) {
            var replies = discovery.unicast(new InetSocketAddress(LOOPBACK, port), Duration.ofMillis(400));
            check(replies.size() == 1, "exactly one UDP ProbeMatch per distinct camera");
            var camera = replies.get(0);
            var actual = camera.deviceService();
            check("http".equals(actual.getScheme()) && LOOPBACK.equals(actual.getHost()) && actual.getPort() > 0,
                "only the known container-local SOAP host is allowed");
            xaddrs.add(actual);
            var info = client.deviceInformation(actual, null);
            var stable = UUID.nameUUIDFromBytes(("voglander-device-simulator:onvif:v1:isolated-compose-onvif:" + info.model())
                .getBytes(StandardCharsets.UTF_8));
            check(expected.contains(info.model()) && models.add(info.model()), "exact distinct SOAP model");
            check(info.serial().equals("VDS-" + stable) && serials.add(info.serial()), "exact unique SOAP serial");
            check(camera.endpointId().equals("urn:uuid:" + stable) && eprs.add(camera.endpointId()), "exact unique WS-Discovery EPR");
            check(!client.deviceUtcTime(actual).isBlank(), "independent wire SOAP clock");
            var media = client.open(actual, null);
            check(media.resolve("main", null).equals(URI.create("rtsp://127.0.0.1:8854/synthetic-main"))
                && media.resolve("sub", null).equals(URI.create("rtsp://127.0.0.1:8854/synthetic-sub")),
                "both exact advertised Media1 stream URIs");
        }
        check(xaddrs.stream().distinct().count() == 2 && xaddrs.stream().map(URI::getPort).distinct().count() == 1,
            "shared SOAP listener, distinct camera paths");
        var released = await("DESTROYED");
        check(active.path("runId").asText().equals(released.path("runId").asText())
            && released.path("released").asInt() == 2 && released.path("allocated").asInt() == 0
            && released.path("failed").asInt() == 0 && released.path("remoteUnconfirmed").asInt() == 0,
            "coordinator released the same run");
        check(udpPorts().isEmpty(), "no camera UDP endpoints remain");
        for (int port : ports) {
            try (var bind = new DatagramSocket(null)) { bind.bind(new InetSocketAddress(LOOPBACK, port)); }
        }
        for (var uri : xaddrs) {
            var answer = HTTP.send(HttpRequest.newBuilder(uri).timeout(REQUEST).build(), HttpResponse.BodyHandlers.discarding());
            check(answer.statusCode() == 404, "released SOAP camera route no longer exists");
        }
        System.out.println("PAIRED_COMPOSE_ONVIF_PASS devices=2 uniqueEpr=2 uniqueSerial=2 soapClocks=2"
            + " resolvedRtspUris=4 udpPortsReleased=2 soapRoutesRemoved=2 network=loopback-only");
    }

    private static boolean isLoopback(NetworkInterface iface) {
        try { return iface.isLoopback() && iface.isUp(); }
        catch (IOException e) { throw new IllegalStateException(e); }
    }

    private static List<Integer> udpPorts() throws IOException {
        try (var rows = Files.lines(Path.of("/proc/net/udp"))) {
            return rows.skip(1).map(String::strip).map(row -> row.split("\\s+")[1])
                .filter(addr -> addr.startsWith("0100007F:"))
                .map(addr -> Integer.parseInt(addr.substring(9), 16)).distinct().sorted().toList();
        }
    }

    private static void post(String path) throws Exception {
        var req = HttpRequest.newBuilder(URI.create(CONSOLE + path)).timeout(REQUEST)
            .POST(HttpRequest.BodyPublishers.noBody()).build();
        var reply = HTTP.send(req, HttpResponse.BodyHandlers.ofString());
        check(reply.statusCode() == 202, "expected console action accepted: " + reply.body());
    }

    private static JsonNode await(String state) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(35);
        JsonNode last = null;
        var req = HttpRequest.newBuilder(URI.create(CONSOLE + "/api/status")).timeout(REQUEST).build();
        do {
            try {
                var reply = HTTP.send(req, HttpResponse.BodyHandlers.ofString());
                if (reply.statusCode() == 200) {
                    last = JSON.readTree(reply.body());
                    if (last.path("state").asText().equals(state)) return last;
                    if (last.path("state").asText().equals("FAILED")) break;
                    if (!state.equals("DESTROYED") && last.path("state").asText().equals("DESTROYED")) break;
                }
            } catch (IOException e) {
                if (!state.equals("IDLE")) throw e;
            }
            Thread.sleep(40);
        } while (System.nanoTime() < deadline);
        throw new AssertionError("expected actual console state " + state + ", last=" + last);
    }

    private static void check(boolean ok, String issue) {
        if (!ok) throw new AssertionError(issue);
    }
}
