package io.github.lunasaw.devicesimulator.gb;

import java.io.IOException;
import java.net.InetAddress;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.ZoneId;
import java.util.Locale;
import java.util.Properties;
import java.util.Set;

/** Deployment policy only. No SIP, management or SDP field can expand the allowed destinations. */
final class GbSettings {
    final String host, serverId, audioSourceId, mediaHost, profile, transport, password;
    final boolean pairAudio;
    final GbAlarmHistory history;
    final int port, commandPort, minPort, maxPort;
    final ZoneId zone;
    final Charset charset;

    GbSettings(Properties config, String target) {
        if (target == null || !target.matches("[A-Za-z0-9_-]{1,64}")) throw invalid();
        String prefix = "gb." + target + ".";
        String allow = config.getProperty(prefix + "allowPrivate", "false");
        if (!Set.of("true", "false").contains(allow)) throw invalid();
        boolean privateNetwork = Boolean.parseBoolean(allow);
        host = address(config.getProperty(prefix + "host","127.0.0.1"), privateNetwork);
        port = Integer.parseInt(config.getProperty(prefix + "port","0"));
        commandPort = Integer.parseInt(config.getProperty(prefix + "commandPort",String.valueOf(port)));
        if (port < 1 || port > 65535 || commandPort < 1 || commandPort > 65535) throw invalid();
        transport = config.getProperty(prefix + "transport","udp").toUpperCase(Locale.ROOT);
        if (!Set.of("UDP","TCP").contains(transport) || (tcp() && port != commandPort)) throw invalid();
        serverId = config.getProperty(prefix + "serverId","34020000002000000001");
        audioSourceId = config.getProperty(prefix + "audioSourceId",serverId);
        if (!serverId.matches("[0-9]{20}") || !audioSourceId.matches("[0-9]{20}")) throw invalid();
        pairAudio = switch(config.getProperty(prefix+"pairAudio","false")) {
            case "true" -> true;
            case "false" -> false;
            default -> throw invalid();
        };
        history = switch(config.getProperty(prefix+"alarmHistory","false")) {
            case "true" -> new GbAlarmHistory();
            case "false" -> null;
            default -> throw invalid();
        };
        profile = config.getProperty(prefix + "profile","lab");
        charset = switch (profile) {
            case "lab", "sdk" -> StandardCharsets.UTF_8;
            case "2022" -> Charset.forName("GB18030");
            case "2016" -> Charset.forName("GB2312");
            default -> throw invalid();
        };
        zone = ZoneId.of(config.getProperty(prefix + "zone","UTC"));
        mediaHost = address(config.getProperty(prefix + "mediaHost","127.0.0.1"),privateNetwork);
        minPort = Integer.parseInt(config.getProperty(prefix + "mediaMinPort","0"));
        maxPort = Integer.parseInt(config.getProperty(prefix + "mediaMaxPort",String.valueOf(minPort)));
        if ((minPort != 0 || maxPort != 0) && (minPort < 1024 || maxPort > 65535
                || maxPort < minPort || maxPort - minPort >= 64 || inRange(port) || inRange(commandPort)))
            throw invalid();
        if (minPort!=0 && !host.startsWith("127.") && !config.containsKey(prefix+"mediaHost")) throw invalid();
        String file = config.getProperty(prefix + "passwordFile");
        try {
            if (file!=null && (!Files.isRegularFile(Path.of(file)) || Files.size(Path.of(file))>4096)) throw invalid();
            String managed=config.getProperty(prefix+"managedFile");
            if(managed!=null) {
                if(file!=null) throw invalid();
                var bundle=ManagedSipBundle.read(Path.of(managed));
                if(!bundle.host().equals(host) || bundle.port()!=port || bundle.commandPort()!=commandPort ||
                        !bundle.serverId().equals(serverId) || !bundle.deviceId().equals(config.getProperty(prefix+"managedDeviceId")))
                    throw invalid();
                password=bundle.password();
            } else password = file == null ? null : Files.readString(Path.of(file)).stripTrailing();
            if (password != null && (password.isBlank() || password.lines().count()!=1)) throw invalid();
        } catch (IOException e) {
            throw new IllegalArgumentException("Cannot read GB credential file");
        }
    }

    boolean inRange(int candidate) { return minPort > 0 && candidate >= minPort && candidate <= maxPort; }
    boolean tcp() { return "TCP".equals(transport); }
    boolean sdk() { return "sdk".equals(profile); }
    String version() { return "2022".equals(profile) ? "3.0" : "2016".equals(profile) ? "2.0" : null; }
    private static String address(String host, boolean privateNetwork) {
        if (!host.matches("[0-9]{1,3}(\\.[0-9]{1,3}){3}")) throw invalid();
        InetAddress address = GbEngine.labAddress(host,privateNetwork);
        if (!host.equals(address.getHostAddress())) throw invalid();
        return host;
    }
    private static IllegalArgumentException invalid() { return new IllegalArgumentException("Invalid GB target policy"); }
}
