package io.github.lunasaw.devicesimulator.onvif;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.lunasaw.onvif.client.Discovery;
import io.github.lunasaw.onvif.client.OnvifClient;

import java.net.ConnectException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/** Private proof helper; operator commands run only inside app; multicast probe runs only in separate client. */
public final class PairedOnvifMulticastProbe {
    private static final Duration DEADLINE = Duration.ofSeconds(2);
    private static final String DEVICE = "34020000001310000001";
    private static final String APP = "172.28.197.2";
    private static final String CLIENT = "172.28.197.3";
    private static final URI ENDPOINT = URI.create("http://" + APP + ":18082/onvif/device_service");
    private static final String CONSOLE = "http://127.0.0.1:18090";
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(DEADLINE).build();
    private static final ObjectMapper JSON = new ObjectMapper();

    public static void main(String[] args) throws Exception {
        if (args.length != 1) throw new IllegalArgumentException("One fixed fixture action required");
        switch (args[0]) {
            case "operator-start" -> {
                PairedMulticastOnvifEngine.requireIsolatedInterface(APP);
                var current = status("");
                require(current.path("state").asText().equals("IDLE")
                    || current.path("state").asText().equals("DESTROYED"), "app readiness/state");
                post("/api/init?gb=0&onvif=1&rate=10&steady=60");
                status("READY");
                post("/api/start");
                var steady = status("STEADY");
                require(steady.path("observed").asInt() == 1 && steady.path("failed").asInt() == 0, "app observes fixture camera");
                require(Files.readString(Path.of("/proc/net/igmp")).contains("FAFFFFEF"),
                    "actual app kernel group membership 239.255.255.250");
                System.out.println("ONVIF_MULTICAST_JOINED role=app group=239.255.255.250 port=3702 runId="
                    + steady.path("runId").asText());
            }
            case "operator-stop" -> {
                PairedMulticastOnvifEngine.requireIsolatedInterface(APP);
                post("/api/stop");
                var destroyed = status("DESTROYED");
                require(destroyed.path("released").asInt() == 1 && destroyed.path("allocated").asInt() == 0
                    && destroyed.path("failed").asInt() == 0, "app released fixture camera");
                System.out.println("ONVIF_MULTICAST_DESTROYED runId=" + destroyed.path("runId").asText());
            }
            case "client-probe" -> independentProbe(true);
            case "client-absent" -> independentProbe(false);
            default -> throw new IllegalArgumentException("Unknown fixed fixture action");
        }
    }

    private static void independentProbe(boolean expected) throws Exception {
        var local = PairedMulticastOnvifEngine.requireIsolatedInterface(CLIENT);
        // There is deliberately no targeted unicast call, subnet sweep, or filesystem injection of SOAP replies.
        var found = new Discovery().multicast(local, Duration.ofMillis(1200));
        if (!expected) {
            require(found.isEmpty(), "group still responded after destroy");
            try (var socket = new Socket()) {
                socket.connect(new InetSocketAddress(APP, ENDPOINT.getPort()), 1200);
                throw new AssertionError("camera still accepted SOAP after destroy");
            } catch (ConnectException expectedClose) { /* Listener closed. */ }
            System.out.println("ONVIF_MULTICAST_ABSENT probeMatches=0 soapClosed=true");
            return;
        }
        require(found.size() == 1, "one independent multicast ProbeMatch from the app container");
        var response = found.get(0);
        var expectedId = UUID.nameUUIDFromBytes(
            ("voglander-device-simulator:onvif:v1:internal-multicast-fixture:" + DEVICE).getBytes(StandardCharsets.UTF_8));
        require(ENDPOINT.equals(response.deviceService()), "ProbeMatch XAddr points to the known isolated app container");
        require(("urn:uuid:" + expectedId).equals(response.endpointId()), "stable wire ONVIF EPR");
        var auth = PairedOnvifOptions.from(System::getenv).credentials();
        require(auth != null, "proof needs the mounted synthetic fixture secret");
        var client = new OnvifClient(DEADLINE);
        var info = client.deviceInformation(response.deviceService(), auth);
        require(DEVICE.equals(info.model()) && ("VDS-" + expectedId).equals(info.serial()),
            "actual authenticated SOAP identifies the same camera and stable serial");
        System.out.println("ONVIF_MULTICAST_WIRE_PASS independentClient=" + CLIENT
            + " destination=239.255.255.250:3702 xaddr=" + response.deviceService()
            + " epr=" + response.endpointId() + " serial=" + info.serial());
    }

    private static void post(String path) throws Exception {
        var req = HttpRequest.newBuilder(URI.create(CONSOLE + path)).timeout(DEADLINE)
            .POST(HttpRequest.BodyPublishers.noBody()).build();
        var response = HTTP.send(req, HttpResponse.BodyHandlers.ofString());
        require(response.statusCode() == 202, "console action rejected: " + response.body());
    }

    private static JsonNode status(String expected) throws Exception {
        var req = HttpRequest.newBuilder(URI.create(CONSOLE + "/api/status")).timeout(DEADLINE).build();
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(16);
        JsonNode last = null;
        do {
            try {
                var response = HTTP.send(req, HttpResponse.BodyHandlers.ofString());
                if (response.statusCode() == 200) {
                    last = JSON.readTree(response.body());
                    String phase = last.path("state").asText();
                    if (expected.isEmpty() || phase.equals(expected)) return last;
                    if (phase.equals("FAILED") || (!expected.equals("DESTROYED") && phase.equals("DESTROYED"))) break;
                }
            } catch (ConnectException ex) {
                if (!expected.isEmpty()) throw ex;
            }
            Thread.sleep(50);
        } while (System.nanoTime() < until);
        throw new AssertionError("console did not reach " + expected + "; last state: " + last);
    }

    private static void require(boolean ok, String issue) { if (!ok) throw new AssertionError(issue); }
}
