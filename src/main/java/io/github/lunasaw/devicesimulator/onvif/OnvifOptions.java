package io.github.lunasaw.devicesimulator.onvif;

import com.fasterxml.jackson.databind.JsonNode;
import io.github.lunasaw.devicesimulator.core.DevicePort;
import io.github.lunasaw.onvif.client.OnvifClient;
import io.github.lunasaw.onvif.server.OnvifServer;

import java.io.IOException;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Properties;
import java.util.Set;

/** Deployment-owned settings only. A device may select a target but cannot supply URLs or files. */
final class OnvifOptions {
    private static final Set<String> FIELDS = Set.of("bind", "httpPort", "discoveryPort", "multicast",
        "channel", "main", "sub", "user", "passwordFile", "clip", "replay", "from", "to",
        "recordingDirectory", "namespace", "shared", "extended", "recordings", "httpDigest",
        "publishedOrigin", "scopes", "announce");
    final String bind, channel, clip, namespace;
    final int httpPort, discoveryPort;
    final boolean multicast, shared, extended, recordings, httpDigest, announce;
    final java.util.List<String> scopes;
    final URI publishedOrigin;
    final URI main, sub, replay;
    final Instant from, to;
    final OnvifClient.Credentials auth;
    final Path directory;

    static OnvifOptions read(Properties config, String target) {
        var fields = new Properties();
        String prefix = "onvif." + target + ".";
        for (String key : config.stringPropertyNames()) {
            if (!key.startsWith(prefix)) continue;
            String field = key.substring(prefix.length());
            if (!FIELDS.contains(field)) throw new IllegalArgumentException("Unknown ONVIF target field");
            String value = config.getProperty(key).strip();
            if (value.isEmpty()) throw new IllegalArgumentException("Blank ONVIF " + field);
            fields.setProperty(field, value);
        }
        OnvifOptions options;
        try {
            options = new OnvifOptions(fields);
        } catch (IOException | RuntimeException e) {
            // URI, date and path parsing exceptions can include the raw input.
            throw new IllegalArgumentException("Invalid ONVIF listener, credentials, source or archive");
        }
        if (options.extended) OnvifBinding.extension();
        else if (options.namespace != null) OnvifBinding.paired();
        return options;
    }

    private OnvifOptions(Properties p) throws IOException {
        bind = p.getProperty("bind", "127.0.0.1");
        httpPort = port(p, "httpPort");
        discoveryPort = port(p, "discoveryPort");
        multicast = flag(p, "multicast");
        shared = flag(p, "shared");
        channel = p.getProperty("channel");
        extended = flag(p, "extended");
        namespace = p.getProperty("namespace", extended ? "default" : null);
        recordings = flag(p, "recordings");
        httpDigest = flag(p, "httpDigest");
        announce = flag(p, "announce");
        scopes = p.containsKey("scopes") ? java.util.List.of(p.getProperty("scopes").split(", *",-1)) : java.util.List.of();
        publishedOrigin = p.containsKey("publishedOrigin") ? URI.create(p.getProperty("publishedOrigin")) : null;
        clip = p.getProperty("clip");
        main = uri(p, "main");
        sub = uri(p, "sub");
        replay = uri(p, "replay");
        from = p.containsKey("from") ? Instant.parse(p.getProperty("from")) : null;
        to = p.containsKey("to") ? Instant.parse(p.getProperty("to")) : null;
        directory = p.containsKey("recordingDirectory") ? Path.of(p.getProperty("recordingDirectory")) : null;
        if (p.containsKey("user") != p.containsKey("passwordFile")) throw new IllegalArgumentException();
        if (p.containsKey("user")) {
            var file = Path.of(p.getProperty("passwordFile"));
            if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.size(file) > 1024)
                throw new IllegalArgumentException();
            String password = Files.readString(file).replaceFirst("\\R\\z", "");
            if (password.isBlank() || password.lines().count() != 1) throw new IllegalArgumentException();
            auth = new OnvifClient.Credentials(p.getProperty("user"), password);
        } else {
            auth = null;
        }
        if (!bind.matches("(0|[1-9][0-9]{0,2})(\\.(0|[1-9][0-9]{0,2})){3}"))
            throw new IllegalArgumentException();
        var address = InetAddress.getByName(bind);
        if (!address.isLoopbackAddress() && (!address.isSiteLocalAddress() || auth == null))
            throw new IllegalArgumentException();
        var nic = NetworkInterface.getByInetAddress(address);
        if (nic == null || !nic.isUp()) throw new IllegalArgumentException();
        if (multicast) requireIsolatedLink(nic, address);
        if (!extended && (httpDigest || recordings || announce || publishedOrigin != null || !scopes.isEmpty())
                || httpDigest && auth == null || announce && !multicast
                || recordings && (!"127.0.0.1".equals(bind) || clip != null || replay != null || directory != null))
            throw new IllegalArgumentException();
        if ((main == null) != (sub == null) || (main == null && !"127.0.0.1".equals(bind))
                || (main != null && (main.equals(sub) || main.equals(replay) || sub.equals(replay)))
                || (clip != null && replay != null) || (from == null) != (to == null)
                || (from != null && (replay == null || !from.isBefore(to)))
                || (directory != null && (auth == null || replay == null || from != null
                    || !Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS) || !Files.isWritable(directory)))
                || (clip != null && !"127.0.0.1".equals(bind))
                || (shared && (namespace == null || directory != null || multicast || !"127.0.0.1".equals(bind)))
                || (namespace != null && !namespace.matches("[A-Za-z0-9_.-]{1,80}")))
            throw new IllegalArgumentException();
    }

    // Require an explicit single private IPv4 interface with no gateway or route off that link.
    private void requireIsolatedLink(NetworkInterface nic, InetAddress address) throws IOException {
        if (!address.isSiteLocalAddress() || !nic.supportsMulticast() || (discoveryPort != 0 && discoveryPort != 3702))
            throw new IllegalArgumentException();
        for (var other : NetworkInterface.networkInterfaces().toList()) {
            if (!other.isUp() || other.isLoopback()) continue;
            if (!other.equals(nic) || other.inetAddresses().anyMatch(a -> !a.equals(address) && !a.isLinkLocalAddress()))
                throw new IllegalArgumentException();
        }
        try (var rows = Files.lines(Path.of("/proc/net/route"))) {
            var routes = rows.skip(1).filter(r -> !r.isBlank()).toList();
            if (routes.size() != 1) throw new IllegalArgumentException();
            var fields = routes.get(0).strip().split("\\s+");
            if (fields.length < 8 || !nic.getName().equals(fields[0]) || !"00000000".equals(fields[2])
                    || !"0001".equals(fields[3]) || "00000000".equals(fields[7])) throw new IllegalArgumentException();
        }
    }

    private static int port(Properties p, String key) {
        int port = Integer.parseInt(p.getProperty(key, "0"));
        if (port < 0 || port > 65535) throw new IllegalArgumentException();
        return port;
    }

    private static boolean flag(Properties p, String key) {
        return switch (p.getProperty(key, "false")) {
            case "true" -> true;
            case "false" -> false;
            default -> throw new IllegalArgumentException();
        };
    }

    private URI uri(Properties p, String key) {
        if (!p.containsKey(key)) return null;
        URI uri = URI.create(p.getProperty(key));
        if (!"rtsp".equals(uri.getScheme()) || !bind.equals(uri.getHost()) || uri.getPort() < 1
                || uri.getPort() > 65535 || uri.getRawUserInfo() != null || uri.getRawFragment() != null
                || uri.getRawQuery() != null || uri.getRawPath().length() < 2 || uri.toASCIIString().length() > 1024)
            throw new IllegalArgumentException();
        return uri;
    }

    String select(JsonNode channels) {
        if (channel == null && channels.size() == 1) return channels.get(0).required("channelId").asText();
        for (JsonNode candidate : channels) {
            if (candidate.path("channelId").asText().equals(channel)) return channel;
        }
        throw new IllegalArgumentException("Select one existing ONVIF channel for this SDK");
    }

    OnvifServer.Config resolve(DevicePort device, String channelId, String model) {
        URI playback = replay;
        Instant start = from, end = to;
        if (clip != null) {
            var item = device.media().query(channelId, 0, Long.MAX_VALUE).stream()
                .filter(row -> clip.equals(row.id())).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Unknown sealed ONVIF clip"));
            playback = URI.create(device.media().rtspClip(channelId, clip));
            start = Instant.ofEpochMilli(item.startMillis());
            end = Instant.ofEpochMilli(item.endMillis());
        }
        return new OnvifServer.Config(bind, shared ? 0 : httpPort, discoveryPort,
            main == null ? URI.create(device.media().rtsp(channelId, "main")) : main,
            sub == null ? URI.create(device.media().rtsp(channelId, "sub")) : sub,
            model, auth == null ? null : auth.username(), auth == null ? null : auth.password(),
            multicast, playback, start, end, directory);
    }
}
