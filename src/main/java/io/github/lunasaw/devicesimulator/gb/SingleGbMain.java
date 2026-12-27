package io.github.lunasaw.devicesimulator.gb;

import io.github.lunasaw.devicesimulator.gb.media.RtpReceiverPolicy;
import java.nio.file.Path;
import java.time.Clock;
import java.time.DateTimeException;
import java.time.ZoneId;
import java.util.concurrent.CountDownLatch;

/** One lab device, one channel, and one fixed loopback SIP/RTP peer. */
public final class SingleGbMain {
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

        static Options managed(ManagedSipBundle bundle) {
            return fromEnvironment(new String[]{bundle.deviceId(),Integer.toString(bundle.port()),
                    System.getenv().getOrDefault("DEVICE_SIMULATOR_RTP_RECEIVER_MIN","31000"),
                    System.getenv().getOrDefault("DEVICE_SIMULATOR_RTP_SOURCE_PORT","32091")});
        }

        static Options fromEnvironment(String[] args) {
            return parse(args,System.getenv("DEVICE_SIMULATOR_VOGLANDER_COMPAT"),
                    System.getenv("DEVICE_SIMULATOR_RTP_RECEIVER_MAX"));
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
        if (args.length > 0 && "v2".equals(args[0])) {
            System.exit(io.github.lunasaw.devicesimulator.v2.cli.V2Cli.execute(java.util.Arrays.copyOfRange(args, 1, args.length)));
            return;
        }
        if (args.length>0 && args[0].matches("[a-z][a-z-]*")) {
            System.exit(io.github.lunasaw.devicesimulator.web.SimulatorCli.execute(args));
            return;
        }
        if (args.length == 1 && "--help".equals(args[0])) {
            System.out.println(USAGE+"\nWeb mode: insert --web HTTP_PORT before DEVICE_ID\nSimulator: run --config FILE --instance FILE [--web] [--zlm|--no-zlm] [--zlm-port PORT] | check --config FILE | status|metrics|wait|start|stop|shutdown --instance FILE [--json]");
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
            } else if (webMode) {
                if (args.length!=6) throw new IllegalArgumentException("Web mode requires --web HTTP_PORT before the four device arguments");
                webPort=Options.port(args[1]);
                stationClock=Clock.system(positionZone(System.getenv("DEVICE_SIMULATOR_POSITION_ZONE")));
                args=java.util.Arrays.copyOfRange(args,2,args.length);
            }
            options = configuredWeb ? Options.managed(bundle) : Options.fromEnvironment(args);
        } catch (IllegalArgumentException e) {
            System.err.println(e.getMessage());
            System.err.println(USAGE);
            System.exit(2);
            return;
        }

        try (var session = SingleGbSession.open(options, bundle)) {
            if (webMode) {
                try (var web = new SingleGbWeb(session,webPort,stationClock)) {
                    Runtime.getRuntime().addShutdownHook(new Thread(web::close,"gb-web-shutdown"));
                    web.run();
                }
            } else {
                Runtime.getRuntime().addShutdownHook(new Thread(session::close,"gb-single-shutdown"));
                if (session.register(true).authenticationRejected())
                    throw new IllegalStateException("SIP registration rejected, check the configured credentials");
                new CountDownLatch(1).await();
            }
        }
    }
}
