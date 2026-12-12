package io.github.lunasaw.devicesimulator.gb;

import io.github.lunasaw.devicesimulator.gb.media.LabLiveDispatcher;
import io.github.lunasaw.devicesimulator.gb.media.LocalPsFixtureProvider;
import io.github.lunasaw.devicesimulator.gb.media.RtpReceiverPolicy;
import java.nio.file.Path;
import java.time.Clock;
import java.time.DateTimeException;
import java.time.ZoneId;
import java.util.concurrent.TimeUnit;

/** One lab device, one channel, and one fixed loopback SIP/RTP peer. */
public final class SingleGbMain {
    private static final String LOOPBACK = "127.0.0.1";
    private static final String USAGE =
            "Usage: java -jar device-simulator.jar DEVICE_ID SIP_PORT RTP_RECEIVER_PORT RTP_SOURCE_PORT";

    private SingleGbMain() {}

    record Options(String deviceId, int sipPort, RtpReceiverPolicy receiver, int sourcePort) {
        Options(String deviceId, int sipPort, int receiverPort, int sourcePort) {
            this(deviceId,sipPort,new RtpReceiverPolicy(receiverPort,receiverPort,false),sourcePort);
        }

        static Options parse(String[] args) { return parse(args,null,null); }

        static Options parse(String[] args, String mode, String receiverMax) {
            if (args.length != 4 || !args[0].matches("[0-9]{10}132[0-9]{7}")) {
                throw new IllegalArgumentException("Supply one 20-digit lab device ID of type 132");
            }
            int sip = port(args[1]), receiver = port(args[2]), source = port(args[3]);
            if(sip==source) throw new IllegalArgumentException("SIP and RTP sender ports must be distinct");
            if(mode!=null && !"true".equals(mode) && !"false".equals(mode))
                throw new IllegalArgumentException("Compatibility switch must be true or false");
            boolean compat="true".equals(mode);
            if(compat!=(receiverMax!=null)) throw new IllegalArgumentException("RTP receiver maximum requires enabled compatibility (and vice versa)");
            var policy=new RtpReceiverPolicy(receiver,compat?port(receiverMax):receiver,compat).excluding(sip,source);
            return new Options(args[0],sip,policy,source);
        }

        private static int port(String value) {
            if (!value.matches("[0-9]{1,5}")) throw new IllegalArgumentException("Use numeric loopback ports");
            int port = Integer.parseInt(value);
            if (port < 1024 || port > 65535) throw new IllegalArgumentException("Use unprivileged ports (1024–65535)");
            return port;
        }
    }

    static ZoneId positionZone(String configured) {
        if (configured == null || configured.isBlank()) return ZoneId.systemDefault();
        try {
            return ZoneId.of(configured.strip());
        } catch (DateTimeException invalid) {
            throw new IllegalArgumentException("DEVICE_SIMULATOR_POSITION_ZONE must be a valid station time zone");
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 1 && "--help".equals(args[0])) {
            System.out.println(USAGE+"\nWeb mode: insert --web HTTP_PORT before DEVICE_ID");
            return;
        }
        int webPort=0;
        boolean configuredWeb=args.length>0 && "--web-config".equals(args[0]);
        boolean webMode=configuredWeb || (args.length>0 && "--web".equals(args[0]));
        ManagedSipBundle bundle = null;
        Options options;
        Clock stationClock = null;
        try {
            if (configuredWeb) {
                if (args.length!=2) throw new IllegalArgumentException("Use --web-config HTTP_PORT");
                webPort=Options.port(args[1]);
                stationClock=Clock.system(positionZone(System.getenv("DEVICE_SIMULATOR_POSITION_ZONE")));
                String file=System.getenv("DEVICE_SIMULATOR_SIP_CONFIG_FILE");
                if (file == null || file.isBlank()) throw new IllegalArgumentException("Managed SIP config file is not mounted");
                bundle=ManagedSipBundle.read(Path.of(file));
                args=new String[]{bundle.deviceId(),Integer.toString(bundle.port()),
                    System.getenv().getOrDefault("DEVICE_SIMULATOR_RTP_RECEIVER_MIN","31000"),
                    System.getenv().getOrDefault("DEVICE_SIMULATOR_RTP_SOURCE_PORT","32091")};
            } else if (webMode) {
                if (args.length!=6) throw new IllegalArgumentException("Web mode requires --web HTTP_PORT before the four device arguments");
                webPort=Options.port(args[1]);
                stationClock=Clock.system(positionZone(System.getenv("DEVICE_SIMULATOR_POSITION_ZONE")));
                args=java.util.Arrays.copyOfRange(args,2,args.length);
            }
            options = Options.parse(args,System.getenv("DEVICE_SIMULATOR_VOGLANDER_COMPAT"),
                    System.getenv("DEVICE_SIMULATOR_RTP_RECEIVER_MAX"));
        } catch (IllegalArgumentException e) {
            System.err.println(e.getMessage());
            System.err.println(USAGE);
            System.exit(2);
            return;
        }

        final ManagedSipBundle config = bundle;
        // Media stays restricted to the proven loopback namespace; a private routed peer is signaling-only.
        boolean mediaEnabled = config == null || LOOPBACK.equals(config.host());
        try (var fixture = mediaEnabled ? LocalPsFixtureProvider.prepare(options.receiver(), options.sourcePort()) : null;
             var engine = openEngine(options, config, fixture == null ? null
                     : new LabLiveDispatcher.Configuration(options.receiver(), options.sourcePort(), fixture))) {
            if (webMode) {
                try (var web=new SingleGbWeb(engine,options.deviceId(),webPort,stationClock)) {
                    var webHook=new Thread(web::close,"gb-web-shutdown");
                    Runtime.getRuntime().addShutdownHook(webHook);
                    try { web.run(); }
                    finally {
                        try { Runtime.getRuntime().removeShutdownHook(webHook); }
                        catch (IllegalStateException ignored) {}
                    }
                }
                return;
            }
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

    private static GbEngine openEngine(Options options, ManagedSipBundle config, LabLiveDispatcher.Configuration media) {
        if (config == null) return new GbEngine(LOOPBACK, options.sipPort(), media);
        return new GbEngine(config.host(), options.sipPort(), config.serverId(),
            device -> config.deviceId().equals(device) ? config.password() : null, true, media, config.commandPort());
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
