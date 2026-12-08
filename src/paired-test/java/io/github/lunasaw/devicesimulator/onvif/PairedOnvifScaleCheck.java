package io.github.lunasaw.devicesimulator.onvif;

import io.github.lunasaw.devicesimulator.core.Coordinator;
import io.github.lunasaw.devicesimulator.gb.ShardedGbEngine;
import io.github.lunasaw.onvif.client.Discovery;
import io.github.lunasaw.onvif.client.OnvifClient;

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
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

/** A bounded, opt-in external wire audit of the actual paired Coordinator lifecycle. */
public final class PairedOnvifScaleCheck {
    private static final URI SOURCE = URI.create("rtsp://127.0.0.1:8554/scale");
    private static final Duration DISCOVERY_WINDOW = Duration.ofMillis(300);
    private static final int MAX_AUDIT_CLIENTS = 16;

    public static void main(String[] args) throws Exception {
        if (args.length > 0 && args[0].equals("--plan")) {
            var plan = Mixed.parse(args);
            plan.print();
            return;
        }
        final Mixed mixed;
        final int count;
        if (args.length > 0 && args[0].equals("--mixed")) {
            mixed = Mixed.parse(args);
            if (!"true".equals(System.getenv("DS_ALLOW_PAIRED_MIXED_LOAD")))
                throw new IllegalArgumentException("A dedicated loopback lab and DS_ALLOW_PAIRED_MIXED_LOAD=true are required");
            count = mixed.onvif;
        } else {
            if (args.length > 1) throw new IllegalArgumentException("Usage: PairedOnvifScaleCheck [device-count] | --plan|--mixed GB ONVIF [steady] [rate] [sip-csv] [evidence-csv]");
            mixed = null;
            count = PairedOnvifEngine.validateCapacity(args.length == 0 ? 2 : Integer.parseInt(args[0]));
            if (count > 2 && !"true".equals(System.getenv("DS_ALLOW_PAIRED_ONVIF_LOAD")))
                throw new IllegalArgumentException("An isolated lab and explicit DS_ALLOW_PAIRED_ONVIF_LOAD=true are required above two devices");
        }
        var ids = IntStream.rangeClosed(1, count)
            .mapToObj(i -> "3402000000131" + String.format(Locale.ROOT, "%07d", i)).toList();
        int workers = Math.min(count, MAX_AUDIT_CLIENTS);
        int steadySeconds = mixed == null ? minimumSteadySeconds(count) : mixed.steady;
        int gbCount = mixed == null ? 0 : mixed.gb;
        int total = count + gbCount;
        int rate = mixed == null ? 500 : mixed.rate;
        String namespace = mixed == null ? "paired-scale-check" : "paired-mixed-" + UUID.randomUUID();
        var sipAudit = mixed == null ? null : new ShardedSipPeerAudit(gbCount, mixed.sip, mixed.evidence);
        if (sipAudit != null) {
            mixed.print();
            sipAudit.requireEmptyPeers();
        }
        var client = new OnvifClient(Duration.ofSeconds(3));
        var http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
        var probe = new Discovery();
        var executor = Executors.newFixedThreadPool(workers);
        int sharedHttpPort;
        try {
            try (var gb = sipAudit == null ? null : new ShardedGbEngine(sipAudit.sipPorts());
                 var engine = new PairedOnvifEngine(SOURCE, SOURCE, namespace, count);
                 var coordinator = new Coordinator(total, gb, engine)) {
                check(engine.capacity() == count, "effective adapter capacity");
                check(coordinator.initialize(gbCount, count, rate, steadySeconds), "initialize");
                await(coordinator, "READY", 5);
                check(coordinator.start(), "start");
                var steady = await(coordinator, "STEADY", Math.max(120, (total + rate - 1) / rate + 120));
                check(steady.gb() == gbCount && steady.onvif() == count && steady.registered() == total
                    && steady.observed() == total && steady.failed() == 0, "coordinator saw both exact fleets");
                List<ShardedSipPeerAudit.Observed> initialSip = sipAudit == null ? List.of() : sipAudit.steady();
                if (sipAudit != null) System.out.println("MIXED_STEADY runId=" + steady.runId() + " " + initialSip);
                var endpoints = ids.stream().map(id -> engine.endpoint(id).orElseThrow()).toList();
                check(endpoints.stream().map(PairedOnvifEngine.Endpoint::discovery).distinct().count() == count,
                    "distinct UDP ports");
                check(endpoints.stream().map(PairedOnvifEngine.Endpoint::soap).distinct().count() == count,
                    "distinct SOAP paths");
                sharedHttpPort = endpoints.get(0).soap().getPort();
                check(endpoints.stream().allMatch(e -> e.soap().getPort() == sharedHttpPort), "one shared SOAP listener");
                check(engine.start(ids.get(0)).get(2, TimeUnit.SECONDS), "idempotent duplicate start");
                check(engine.endpoint(ids.get(0)).orElseThrow().equals(endpoints.get(0)), "duplicate ID has no extra endpoints");
                check(!engine.start("above-paired-capacity").get(2, TimeUnit.SECONDS), "overflow refuses a camera");
                check(engine.endpoint("above-paired-capacity").isEmpty(), "refusal did not allocate a camera");

                var wire = audit(executor, count, i -> {
                    var ep = endpoints.get(i);
                    var replies = probe.unicast(ep.discovery(), DISCOVERY_WINDOW);
                    check(replies.size() == 1 && replies.get(0).deviceService().equals(ep.soap()),
                        "one matching ProbeMatch for " + ids.get(i));
                    String epr = replies.get(0).endpointId();
                    var expected = UUID.nameUUIDFromBytes(
                        ("voglander-device-simulator:onvif:v1:" + namespace + ":" + ids.get(i))
                            .getBytes(StandardCharsets.UTF_8));
                    check(epr.equals("urn:uuid:" + expected), "exact wire EPR for " + ids.get(i));
                    var info = client.deviceInformation(ep.soap(), null);
                    check(info.model().equals(ids.get(i)) && info.serial().equals("VDS-" + expected), "exact wire model/serial");
                    check(!client.deviceUtcTime(ep.soap()).isBlank(), "initial independent SOAP health");
                    return new Identity(epr, info.serial());
                });
                check(new HashSet<>(wire.stream().map(Identity::epr).toList()).size() == count, "unique wire EPRs");
                check(new HashSet<>(wire.stream().map(Identity::serial).toList()).size() == count, "unique wire serials");
                check(coordinator.snapshot().state().equals("STEADY"), "remained in steady during wire audit");
                if (sipAudit != null)
                    System.out.println("MIXED_AFTER_ONVIF_WIRE runId=" + steady.runId() + " " + sipAudit.steady());
                for (int round = 0; round < 3; round++) {
                    audit(executor, count, i -> {
                        check(!client.deviceUtcTime(endpoints.get(i).soap()).isBlank(), "repeated independent SOAP health");
                        return true;
                    });
                    check(coordinator.snapshot().observed() == total && coordinator.snapshot().failed() == 0,
                        "all devices remained observed at repeated health checkpoint");
                    Thread.sleep(1000);
                }
                if (sipAudit != null)
                    System.out.println("MIXED_AFTER_ONVIF_HEALTH runId=" + steady.runId() + " " + sipAudit.steady());
                // SIP and camera releases share the same coordinator; large builds may pace teardown.
                int finishBudget = steadySeconds + Math.max(120, total / 100 + 60);
                var destroyed = sipAudit == null ? await(coordinator, "DESTROYED", finishBudget)
                    : awaitMixedDestroyed(coordinator, sipAudit, steady.runId(), total, finishBudget);
                check(destroyed.allocated() == 0 && destroyed.observed() == 0 && destroyed.released() == total
                    && destroyed.failed() == 0 && destroyed.remoteUnconfirmed() == 0
                    && destroyed.verdict().equals("UNVERIFIED"), "coordinator release accounting");
                check(steady.runId().equals(destroyed.runId()), "same coordinator run for both protocols");
                if (sipAudit != null)
                    System.out.println("MIXED_SIP_RELEASED runId=" + destroyed.runId() + " " + sipAudit.released(initialSip));
                audit(executor, count, i -> {
                    check(engine.endpoint(ids.get(i)).isEmpty(), "endpoint removed");
                    var ep = endpoints.get(i);
                    try (var udp = new DatagramSocket(null)) {
                        udp.bind(ep.discovery()); // A silent but still-bound socket fails here.
                    }
                    var response = http.send(HttpRequest.newBuilder(ep.soap()).timeout(Duration.ofSeconds(3)).build(),
                        HttpResponse.BodyHandlers.discarding());
                    check(response.statusCode() == 404, "removed SOAP route returned 404");
                    return true;
                });
            }
            try (var socket = new Socket()) {
                socket.connect(new InetSocketAddress("127.0.0.1", sharedHttpPort), 1500);
                throw new AssertionError("shared SOAP listener still accepts TCP after engine close");
            } catch (ConnectException expected) {
                // The last shared listener is closed, not merely a removed camera route.
            }
            System.out.printf(Locale.ROOT, "PAIRED_ONVIF_WIRE_PASS count=%d uniqueEpr=%d uniqueSerial=%d "
                + "soapHealthReplies=%d udpPortsReusable=%d soapRoutesRemoved=%d sharedListenerClosed=true%n",
                count, count, count, 4 * count, count, count);
            if (mixed != null)
                System.out.printf(Locale.ROOT, "PAIRED_MIXED_WIRE_PASS gb=%d onvif=%d released=%d independentSipShards=%d%n",
                    gbCount, count, total, mixed.sip.size());
        } finally {
            executor.shutdownNow();
        }
    }

    private static Coordinator.Snapshot awaitMixedDestroyed(Coordinator coordinator, ShardedSipPeerAudit sip,
            String runId, int total, int timeout) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeout);
        long nextSample = System.nanoTime();
        Coordinator.Snapshot last;
        do {
            last = coordinator.snapshot();
            if (last.state().equals("DESTROYED")) return last;
            if (last.state().equals("FAILED") || !last.runId().equals(runId)) break;
            long time = System.nanoTime();
            if (last.state().equals("STEADY") && time >= nextSample) {
                check(last.observed() == total && last.failed() == 0, "mixed steady coordinator count");
                nextSample = time + TimeUnit.SECONDS.toNanos(5);
                try {
                    var shardEvidence = sip.steady();
                    if (coordinator.snapshot().state().equals("STEADY"))
                        System.out.println("MIXED_STEADY_SAMPLE runId=" + runId + " " + shardEvidence);
                } catch (IllegalStateException e) {
                    // A peer sample that crosses the transition into drain is not a steady sample.
                    if (coordinator.snapshot().state().equals("STEADY")) throw e;
                }
            }
            Thread.sleep(100);
        } while (System.nanoTime() < deadline);
        throw new AssertionError("wanted mixed DESTROYED; got " + last);
    }

    private static int minimumSteadySeconds(int count) {
        int workers = Math.min(count, MAX_AUDIT_CLIENTS);
        return 20 + (count + workers - 1) / workers;
    }

    private record Mixed(int gb, int onvif, int steady, int rate, List<Integer> sip, List<Integer> evidence,
                         List<ShardedSipPeerAudit.Expected> expected) {
        static Mixed parse(String[] args) throws Exception {
            if (args.length < 3 || args.length > 7)
                throw new IllegalArgumentException("Usage: --plan|--mixed GB ONVIF [steady-seconds [ramp-per-sec [sip-csv [evidence-csv]]]]");
            int gb = Integer.parseInt(args[1]);
            int onvif = PairedOnvifEngine.validateCapacity(Integer.parseInt(args[2]));
            if (gb < 1 || (long) gb + onvif > 20000)
                throw new IllegalArgumentException("Mixed verifier allows 1..20000 total fixtures and needs both protocols");
            int min = minimumSteadySeconds(onvif);
            int seconds = args.length > 3 ? Integer.parseInt(args[3]) : Math.max(120, min);
            int rate = args.length > 4 ? Integer.parseInt(args[4]) : 500;
            if (seconds < min || seconds > 3600 || rate < 1 || rate > 1000)
                throw new IllegalArgumentException("Invalid mixed steady (need " + min + "..3600 seconds) or rate (1..1000)");
            var sip = args.length > 5 ? ports(args[5]) : ShardedSipPeerAudit.DEFAULT_SIP;
            var evidence = args.length > 6 ? ports(args[6]) : ShardedSipPeerAudit.DEFAULT_EVIDENCE;
            return new Mixed(gb, onvif, seconds, rate, sip, evidence, ShardedSipPeerAudit.plan(gb, sip, evidence));
        }

        private static List<Integer> ports(String csv) {
            return Arrays.stream(csv.split(",", -1)).map(String::strip).map(Integer::valueOf).toList();
        }

        void print() {
            System.out.printf(Locale.ROOT, "MIXED_PLAN gb=%d onvif=%d steadySeconds=%d rate=%d%n", gb, onvif, steady, rate);
            for (var row : expected) System.out.println("MIXED_EXPECTED " + row);
        }
    }

    private record Identity(String epr, String serial) {}
    @FunctionalInterface private interface Task<T> { T run(int index) throws Exception; }

    private static <T> List<T> audit(ExecutorService executor, int count, Task<T> task) throws Exception {
        var checks = new ArrayList<Callable<T>>(count);
        for (int i = 0; i < count; i++) {
            final int index = i;
            checks.add(() -> task.run(index));
        }
        var results = new ArrayList<T>(count);
        for (var result : executor.invokeAll(checks, 120, TimeUnit.SECONDS)) results.add(result.get());
        return results;
    }

    private static Coordinator.Snapshot await(Coordinator coordinator, String state, int seconds) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
        Coordinator.Snapshot last;
        do {
            last = coordinator.snapshot();
            if (last.state().equals(state)) return last;
            if (last.state().equals("FAILED") || (last.state().equals("DESTROYED") && !state.equals("DESTROYED"))) break;
            Thread.sleep(25);
        } while (System.nanoTime() < deadline);
        throw new AssertionError("wanted " + state + "; got " + last);
    }

    private static void check(boolean ok, String description) {
        if (!ok) throw new AssertionError(description);
    }
}
