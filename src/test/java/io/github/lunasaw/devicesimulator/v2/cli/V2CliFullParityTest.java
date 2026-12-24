package io.github.lunasaw.devicesimulator.v2.cli;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpServer;
import io.github.lunasaw.devicesimulator.v2.V2Application;
import io.github.lunasaw.devicesimulator.v2.http.OpenApiCatalog;
import io.github.lunasaw.devicesimulator.v2.http.StrictJson;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/** Verifies V2Cli parity with all 39 agent/SKILL.md command patterns, binary streaming, and exit codes. */
class V2CliFullParityTest {

    @Test
    void everyCommandPatternInAgentSkillMdMatchesRegisteredOpenApiOperation(@TempDir Path dir) throws Exception {
        String skillMd = Files.readString(Path.of("docs/contracts/product-v1/agent/SKILL.md"), StandardCharsets.UTF_8);
        Pattern pat = Pattern.compile("(?m)^ds_review\\s+([A-Za-z][A-Za-z0-9]*)");
        Matcher m = pat.matcher(skillMd);
        List<String> commands = new ArrayList<>();
        while (m.find()) commands.add(m.group(1));

        assertThat(commands).hasSizeGreaterThanOrEqualTo(30);
        try (V2Application app = new V2Application(dir, "run-skill", "tok-skill", "pg-s", false, new Properties())) {
            for (String cmd : commands) {
                if ("wait".equals(cmd)) continue;
                assertThat(app.catalog().operations()).as("SKILL.md command %s in OpenApiCatalog", cmd).containsKey(cmd);
                assertThat(app.router().registered()).as("SKILL.md command %s in V2Router", cmd).containsKey(cmd);
            }
        }
    }

    @Test
    void cliDrivesLiveV2ApplicationEndToEndWithStreamingAndExitCodes(@TempDir Path dir) throws Exception {
        String runId = "run-cli-full";
        String token = "tok-cli-full";
        try (V2Application app = new V2Application(dir, runId, token, "pg-c", false, new Properties())) {
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 32);
            int port = server.getAddress().getPort();
            server.createContext("/", ex -> app.httpHandler().handle(ex, port));
            server.start();
            try {
                Path instFile = dir.resolve("sim.instance");
                Properties p = new Properties();
                p.setProperty("port", Integer.toString(port));
                p.setProperty("runId", runId);
                p.setProperty("token", token);
                try (var out = Files.newOutputStream(instFile)) { p.store(out, null); }
                Files.setPosixFilePermissions(instFile, PosixFilePermissions.fromString("rw-------"));

                // 1. instance -> exit 0
                CliOut r1 = runCli("instance", "--instance", instFile.toString(), "--json");
                assertThat(r1.code).isEqualTo(0);
                assertThat(r1.json().path("runId").asText()).isEqualTo(runId);

                // 2. createDevice (sync wait to terminal) -> exit 0
                CliOut r2 = runCli("createDevice", "--instance", instFile.toString(), "--sceneId", "S1",
                        "--requestId", "cli-dev-1", "--execute", "--body", "{\"templateId\":\"fixed\",\"overrides\":{\"name\":\"CLI枪机\"},\"startNow\":true}", "--json");
                assertThat(r2.code).isEqualTo(0);
                String devId = r2.json().path("deviceId").asText();
                assertThat(devId).isNotBlank();

                // 3. openPreview -> previewContent --output <file> streams bytes & emits summary JSON
                CliOut r3 = runCli("openPreview", "--instance", instFile.toString(), "--sceneId", "S1",
                        "--requestId", "cli-prev-1",
                        "--body", "{\"viewId\":\"V9\",\"source\":{\"source\":\"LOCAL\",\"deviceId\":\"" + devId + "\",\"channelId\":\"C1\",\"stream\":\"MAIN\"}}", "--json");
                assertThat(r3.code).as("openPreview stdout=%s stderr=%s", r3.stdout, r3.stderr).isEqualTo(0);
                String prevId = r3.json().path("previewId").asText();

                Path mediaOut = dir.resolve("preview.mp4");
                CliOut r4 = runCli("previewContent", "--instance", instFile.toString(), "--sceneId", "S1",
                        "--previewId", prevId, "--viewId", "V9", "--output", mediaOut.toString(), "--json");
                assertThat(r4.code).isEqualTo(0);
                assertThat(Files.size(mediaOut)).isGreaterThan(0L);
                assertThat(r4.json().path("previewId").asText()).isEqualTo(prevId);
                assertThat(r4.json().path("bytesWritten").asLong()).isEqualTo(Files.size(mediaOut));

                // 4. Exit code 2: bad usage / invalid arg
                CliOut badArg = runCli("nonExistentOp", "--instance", instFile.toString(), "--json");
                assertThat(badArg.code).isEqualTo(2);

                // 5. Exit code 4: 404 NOT_FOUND
                CliOut notFound = runCli("device", "--instance", instFile.toString(), "--sceneId", "S1",
                        "--deviceId", "NO_SUCH_DEV", "--json");
                assertThat(notFound.code).isEqualTo(4);

                // 6. Exit code 3: instance unreachable
                Path deadInst = dir.resolve("dead.instance");
                Properties dp = new Properties();
                dp.setProperty("port", "1");
                dp.setProperty("runId", runId);
                dp.setProperty("token", token);
                try (var out = Files.newOutputStream(deadInst)) { dp.store(out, null); }
                Files.setPosixFilePermissions(deadInst, PosixFilePermissions.fromString("rw-------"));
                CliOut unreachable = runCli("instance", "--instance", deadInst.toString(), "--json");
                assertThat(unreachable.code).isEqualTo(3);
            } finally {
                server.stop(0);
            }
        }
    }

    private record CliOut(int code, String stdout, String stderr) {
        JsonNode json() throws Exception {
            return StrictJson.MAPPER.readTree(stdout.trim());
        }
    }

    private static CliOut runCli(String... args) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = V2Cli.execute(args,
                new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(err, true, StandardCharsets.UTF_8),
                new ByteArrayInputStream(new byte[0]));
        return new CliOut(code, out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8));
    }
}
