package io.github.lunasaw.devicesimulator.onvif;

import io.github.lunasaw.onvif.client.Discovery;
import io.github.lunasaw.onvif.client.OnvifClient;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.ConnectException;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

/** Helper process for the isolated RTSP smoke; emits only independently resolved SOAP URIs. */
public final class PairedOnvifRtspUriProbe {
    private static final String ID = "onvif-media-smoke";
    private static final Duration SHORT = Duration.ofSeconds(2);

    public static void main(String[] args) throws Exception {
        if (args.length != 1) throw new IllegalArgumentException("Expected one local fixture port");
        int port = Integer.parseInt(args[0]);
        if (port < 1024 || port > 65535) throw new IllegalArgumentException("Invalid loopback fixture port");
        URI main = URI.create("rtsp://127.0.0.1:" + port + "/synthetic-main");
        URI sub = URI.create("rtsp://127.0.0.1:" + port + "/synthetic-sub");
        PairedOnvifEngine.Endpoint listener;
        try (var engine = new PairedOnvifEngine(main, sub, "onvif-media-fixture", 1)) {
            check(engine.start(ID).get(5, TimeUnit.SECONDS), "camera start");
            listener = engine.endpoint(ID).orElseThrow();
            var found = new Discovery().unicast(listener.discovery(), Duration.ofMillis(350));
            check(found.size() == 1 && found.get(0).deviceService().equals(listener.soap()), "one UDP ProbeMatch");
            var client = new OnvifClient(SHORT);
            var session = client.open(found.get(0).deviceService(), null);
            check(session.profiles().stream().map(OnvifClient.Profile::token).collect(Collectors.toSet())
                .equals(Set.of("main", "sub")), "both exact Media1 profile tokens");
            URI discoveredMain = session.resolve("main", null);
            URI discoveredSub = session.resolve("sub", null);
            check(discoveredMain.equals(main) && discoveredSub.equals(sub), "allowlisted GetStreamUri values");
            System.out.println("ONVIF_RTSP_URIS\t" + discoveredMain + "\t" + discoveredSub);
            System.out.flush();

            try (var control = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8))) {
                check("release".equals(control.readLine()), "explicit cleanup signal");
            }
            check(engine.stop(ID).get(2, TimeUnit.SECONDS) && engine.endpoint(ID).isEmpty(), "camera removed");
            try (var udp = new DatagramSocket(null)) {
                udp.bind(listener.discovery());
            }
            var response = HttpClient.newBuilder().connectTimeout(SHORT).build().send(
                HttpRequest.newBuilder(listener.soap()).timeout(SHORT).build(), HttpResponse.BodyHandlers.discarding());
            check(response.statusCode() == 404, "camera SOAP route released");
        }
        try (var socket = new Socket()) {
            socket.connect(new InetSocketAddress("127.0.0.1", listener.soap().getPort()), 1500);
            throw new AssertionError("group SOAP listener remained open");
        } catch (ConnectException expected) {
            System.out.println("ONVIF_RTSP_RELEASED");
        }
    }

    private static void check(boolean ok, String issue) {
        if (!ok) throw new AssertionError(issue);
    }
}
