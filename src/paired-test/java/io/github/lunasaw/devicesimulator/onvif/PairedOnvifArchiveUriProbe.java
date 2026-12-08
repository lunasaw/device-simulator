package io.github.lunasaw.devicesimulator.onvif;

import io.github.lunasaw.onvif.client.Discovery;
import io.github.lunasaw.onvif.client.OnvifClient;
import io.github.lunasaw.onvif.client.RecordingClient;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.ConnectException;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/** Test-only client: resolve real SOAP archives without ever requesting a live Media1 URI. */
public final class PairedOnvifArchiveUriProbe {
    private static final Instant RED = Instant.parse("2026-01-01T00:00:00Z");
    private static final Instant BLUE = RED.plusSeconds(10);
    private static final Duration SHORT = Duration.ofMillis(400);

    private record Camera(RecordingClient client, URI search, PairedOnvifEngine.Endpoint endpoint) {}
    private record Result(Camera camera, RecordingClient.Coverage recording) {}

    public static void main(String[] args) throws Exception {
        if (args.length != 1) throw new IllegalArgumentException("Expected one local archive relay port");
        int port = Integer.parseInt(args[0]);
        if (port < 1024 || port > 65535) throw new IllegalArgumentException("Invalid loopback archive port");
        URI liveA = uri(port, "not-published-main");
        URI liveB = uri(port, "not-published-sub");
        var auth = new OnvifClient.Credentials("archive-fixture", UUID.randomUUID().toString());
        URI redUri = uri(port, "recorded-red");
        URI blueUri = uri(port, "recorded-blue");
        List<Camera> cameras;
        try (var red = engine(liveA, liveB, redUri, RED, auth, "red");
             var blue = engine(liveA, liveB, blueUri, BLUE, auth, "blue")) {
            var client = new OnvifClient(Duration.ofSeconds(3));
            var redCamera = start(red, client, auth, "recorded-red-camera");
            var blueCamera = start(blue, client, auth, "recorded-blue-camera");
            cameras = List.of(redCamera, blueCamera);
            var redMatches = search(cameras, RED, RED.plusSeconds(3), auth);
            var blueMatches = search(cameras, BLUE, BLUE.plusSeconds(3), auth);
            verify(redMatches, redCamera, RED);
            verify(blueMatches, blueCamera, BLUE);
            check(search(cameras, RED.plusSeconds(3), BLUE, auth).isEmpty(), "gap produced no matching archive");
            check(search(cameras, BLUE.plusSeconds(3), BLUE.plusSeconds(5), auth).isEmpty(), "later query empty");
            // An empty search is a successful empty result and must never call GetReplayUri.
            var replayRed = redMatches.get(0).camera.client.replayUri(redMatches.get(0).recording.token(), auth);
            var replayBlue = blueMatches.get(0).camera.client.replayUri(blueMatches.get(0).recording.token(), auth);
            check(replayRed.equals(redUri) && replayBlue.equals(blueUri) && !replayRed.equals(replayBlue),
                "only exact, distinct configured archive RTSP destinations");
            System.out.println("ONVIF_ARCHIVE_REPLAY\t" + replayRed + "\t" + replayBlue + "\tEMPTY_NO_URI");
            System.out.flush();
            try (var in = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8))) {
                check("release".equals(in.readLine()), "explicit teardown signal");
            }
            check(red.stop("recorded-red-camera").get(2, TimeUnit.SECONDS), "red stop");
            check(blue.stop("recorded-blue-camera").get(2, TimeUnit.SECONDS), "blue stop");
        }
        for (var camera : cameras) {
            try (var udp = new DatagramSocket(null)) { udp.bind(camera.endpoint.discovery()); }
            try (var tcp = new Socket()) {
                tcp.connect(new InetSocketAddress("127.0.0.1", camera.endpoint.soap().getPort()), 1200);
                throw new AssertionError("archive camera SOAP closed only logically");
            } catch (ConnectException expected) { /* Actual shared group listener stopped. */ }
        }
        System.out.println("ONVIF_ARCHIVE_RELEASED");
    }

    private static PairedOnvifEngine engine(URI main, URI sub, URI replay, Instant start,
            OnvifClient.Credentials auth, String name) throws Exception {
        return new PairedOnvifEngine(main, sub, "finite-archive-" + name, 1, auth,
            new PairedOnvifEngine.ArchiveFixture(replay, start, start.plusSeconds(3)));
    }

    private static Camera start(PairedOnvifEngine engine, OnvifClient client, OnvifClient.Credentials auth, String id)
            throws Exception {
        check(engine.start(id).get(4, TimeUnit.SECONDS), "camera started");
        var endpoint = engine.endpoint(id).orElseThrow();
        var found = new Discovery().unicast(endpoint.discovery(), SHORT);
        check(found.size() == 1 && found.get(0).deviceService().equals(endpoint.soap()), "camera exact XAddr");
        check(client.deviceInformation(found.get(0).deviceService(), auth).model().equals(id), "authenticated camera identity");
        var services = client.services(found.get(0).deviceService(), auth);
        return new Camera(new RecordingClient(client, services.get(RecordingClient.RECORDING_SERVICE),
            services.get(RecordingClient.REPLAY_SERVICE)), services.get(RecordingClient.SEARCH_SERVICE), endpoint);
    }

    private static List<Result> search(List<Camera> cameras, Instant from, Instant to, OnvifClient.Credentials auth)
            throws Exception {
        var matches = new ArrayList<Result>();
        for (var camera : cameras) {
            for (var entry : camera.client.search(camera.search, from, to, auth)) matches.add(new Result(camera, entry));
        }
        return List.copyOf(matches);
    }

    private static void verify(List<Result> rows, Camera expected, Instant start) {
        check(rows.size() == 1, "exactly one eligible camera archive");
        var only = rows.get(0);
        check(only.camera == expected && only.recording.earliest().equals(start)
            && only.recording.latest().equals(start.plusSeconds(3)) && only.recording.token().equals("lab-replay"),
            "matching exact advertised UTC coverage on correct camera");
    }

    private static URI uri(int port, String path) { return URI.create("rtsp://127.0.0.1:" + port + "/" + path); }
    private static void check(boolean ok, String issue) { if (!ok) throw new AssertionError(issue); }
}
