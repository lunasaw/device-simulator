package io.github.lunasaw.devicesimulator.onvif;

import io.github.lunasaw.onvif.client.OnvifClient;
import java.io.IOException;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.function.Function;

/** Fixed opt-in fixture options; not exposed through the operator HTTP API. */
public record PairedOnvifOptions(OnvifClient.Credentials credentials, PairedOnvifEngine.ArchiveFixture archive) {
    private static final int MAX_SECRET_BYTES = 1024;

    public static PairedOnvifOptions from(Function<String,String> environment) throws IOException {
        String user = environment.apply("DS_ONVIF_AUTH_USER");
        String secret = environment.apply("DS_ONVIF_AUTH_PASSWORD_FILE");
        if ((user == null) != (secret == null))
            throw new IllegalArgumentException("Configure both paired ONVIF auth user and password file, or neither");
        if (user != null && (user.isBlank() || secret.isBlank()))
            throw new IllegalArgumentException("Paired ONVIF auth user and password file must not be blank");

        String replay = environment.apply("DS_ONVIF_ARCHIVE_RTSP");
        String start = environment.apply("DS_ONVIF_ARCHIVE_START_UTC");
        String end = environment.apply("DS_ONVIF_ARCHIVE_END_UTC");
        PairedOnvifEngine.ArchiveFixture archive = null;
        if (replay != null || start != null || end != null) {
            if (replay == null || start == null || end == null)
                throw new IllegalArgumentException("Configure archive RTSP URI, start UTC and end UTC together");
            try {
                archive = new PairedOnvifEngine.ArchiveFixture(URI.create(replay), Instant.parse(start), Instant.parse(end));
            } catch (IllegalArgumentException | DateTimeParseException ex) {
                throw new IllegalArgumentException("Invalid paired ONVIF archive loopback URI or UTC coverage range");
            }
        }
        var credentials = user == null ? null : new OnvifClient.Credentials(user, readSecret(secret));
        return new PairedOnvifOptions(credentials, archive);
    }

    private static String readSecret(String path) throws IOException {
        byte[] bytes;
        try {
            Path secret = Path.of(path);
            if (!Files.isRegularFile(secret)) throw new IOException("Invalid file type");
            try (var in = Files.newInputStream(secret)) {
                bytes = in.readNBytes(MAX_SECRET_BYTES + 1);
            }
        } catch (IOException | IllegalArgumentException ex) {
            throw new IOException("Paired ONVIF auth password file could not be read");
        }
        if (bytes.length == 0 || bytes.length > MAX_SECRET_BYTES)
            throw new IllegalArgumentException("Paired ONVIF auth password file size is invalid");
        final String decoded;
        try {
            decoded = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
        } catch (CharacterCodingException ex) {
            throw new IllegalArgumentException("Paired ONVIF auth password file must be valid UTF-8");
        }
        String line = decoded.replaceFirst("\\r?\\n$", "");
        if (line.isBlank() || line.chars().anyMatch(c -> c < 32 || c == 127))
            throw new IllegalArgumentException("Paired ONVIF auth password file must contain one nonblank line");
        return line;
    }

    @Override public String toString() {
        return "PairedOnvifOptions[auth=" + (credentials == null ? "off" : "enabled")
            + ", archive=" + (archive == null ? "off" : "fixture") + "]";
    }
}
