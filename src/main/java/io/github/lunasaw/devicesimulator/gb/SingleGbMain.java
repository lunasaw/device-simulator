package io.github.lunasaw.devicesimulator.gb;

import io.github.lunasaw.devicesimulator.gb.media.LabLiveDispatcher;
import io.github.lunasaw.devicesimulator.gb.media.LocalPsFixtureProvider;
import java.util.HashSet;
import java.util.concurrent.TimeUnit;

/** One lab device, one channel, and one fixed loopback SIP/RTP peer. */
public final class SingleGbMain {
    private static final String LOOPBACK = "127.0.0.1";
    private static final String USAGE =
            "Usage: java -jar device-simulator.jar DEVICE_ID SIP_PORT RTP_RECEIVER_PORT RTP_SOURCE_PORT";

    private SingleGbMain() {}

    record Options(String deviceId, int sipPort, int receiverPort, int sourcePort) {
        static Options parse(String[] args) {
            if (args.length != 4 || !args[0].matches("[0-9]{10}132[0-9]{7}")) {
                throw new IllegalArgumentException("Supply one 20-digit lab device ID of type 132");
            }
            int sip = port(args[1]), receiver = port(args[2]), source = port(args[3]);
            if (new HashSet<>(java.util.List.of(sip, receiver, source)).size() != 3) {
                throw new IllegalArgumentException("SIP, RTP receiver, and RTP sender ports must be distinct");
            }
            return new Options(args[0], sip, receiver, source);
        }

        private static int port(String value) {
            if (!value.matches("[0-9]{1,5}")) throw new IllegalArgumentException("Use numeric loopback ports");
            int port = Integer.parseInt(value);
            if (port < 1024 || port > 65535) throw new IllegalArgumentException("Use unprivileged ports (1024–65535)");
            return port;
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 1 && "--help".equals(args[0])) {
            System.out.println(USAGE);
            return;
        }
        Options options;
        try {
            options = Options.parse(args);
        } catch (IllegalArgumentException e) {
            System.err.println(e.getMessage());
            System.err.println(USAGE);
            System.exit(2);
            return;
        }

        try (var fixture = LocalPsFixtureProvider.prepare(options.receiverPort(), options.sourcePort());
             var engine = new GbEngine(LOOPBACK, options.sipPort(),
                     new LabLiveDispatcher.Configuration(options.receiverPort(), options.sourcePort(), fixture))) {
            var stop = new Stop(engine, options.deviceId());
            var hook = new Thread(stop::run, "gb-single-shutdown");
            Runtime.getRuntime().addShutdownHook(hook);
            try {
                if (!engine.start(options.deviceId()).get(6, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("The lab peer did not confirm device registration");
                }
                System.out.println("Registered " + options.deviceId() + "; waiting for loopback Play");
                int failures = 0;
                while (true) {
                    Thread.sleep(10_000);
                    if (engine.tick(options.deviceId()).get(4, TimeUnit.SECONDS)) failures = 0;
                    else if (++failures >= 3) throw new IllegalStateException("The lab peer stopped confirming heartbeats");
                }
            } finally {
                stop.run();
                try { Runtime.getRuntime().removeShutdownHook(hook); }
                catch (IllegalStateException shutdownInProgress) { /* Hook is already joined by the JVM. */ }
            }
        }
    }

    private static final class Stop {
        private final GbEngine engine;
        private final String device;
        private boolean done;

        private Stop(GbEngine engine, String device) { this.engine = engine; this.device = device; }

        synchronized void run() {
            if (done) return;
            done = true;
            try {
                if (engine.stop(device).get(11, TimeUnit.SECONDS)) System.out.println("Unregistered " + device);
                else System.err.println("Lab peer did not confirm unregistration");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                System.err.println("Unregistration interrupted");
            } catch (Exception e) {
                System.err.println("Unregistration not confirmed before shutdown");
            } finally { engine.close(); }
        }
    }
}
