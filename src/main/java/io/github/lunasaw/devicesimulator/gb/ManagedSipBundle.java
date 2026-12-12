package io.github.lunasaw.devicesimulator.gb;

import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Properties;

record ManagedSipBundle(String host, int port, int commandPort, String serverId, String deviceId, String password) {
    static ManagedSipBundle read(Path path) {
        try {
            if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || Files.size(path) > 4096) throw invalid();
            var props = new Properties();
            try (var stream = Files.newInputStream(path)) { props.load(stream); }
            String host = props.getProperty("host", "");
            int port = Integer.parseInt(props.getProperty("port", ""));
            int commandPort = Integer.parseInt(props.getProperty("commandPort", Integer.toString(port)));
            String server = props.getProperty("serverId", "");
            String device = props.getProperty("deviceId", "");
            String secret = props.getProperty("password", "");
            if (host.isBlank() || host.length() > 253 || port < 1024 || port > 65535 || commandPort < 1024 || commandPort > 65535 || !server.matches("[0-9]{20}") ||
                !device.matches("[0-9]{10}132[0-9]{7}") || device.equals(server) || secret.isBlank() || secret.length() > 128 ||
                secret.codePoints().anyMatch(Character::isISOControl) || !props.getProperty("revision", "").matches("0|[1-9][0-9]{0,18}")) {
                throw invalid();
            }
            return new ManagedSipBundle(host, port, commandPort, server, device, secret);
        } catch (Exception ignored) { throw invalid(); }
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("Managed SIP Server configuration is missing or invalid");
    }

    @Override public String toString() { return "ManagedSipBundle[redacted]"; }
}
