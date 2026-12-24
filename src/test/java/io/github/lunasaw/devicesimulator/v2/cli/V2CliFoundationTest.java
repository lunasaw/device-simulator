package io.github.lunasaw.devicesimulator.v2.cli;

import com.fasterxml.jackson.databind.JsonNode;
import io.github.lunasaw.devicesimulator.core.DeviceManager;
import io.github.lunasaw.devicesimulator.v2.engine.OperationEngine;
import io.github.lunasaw.devicesimulator.v2.engine.PlanEngine;
import io.github.lunasaw.devicesimulator.v2.http.*;
import io.github.lunasaw.devicesimulator.v2.runtime.*;
import io.github.lunasaw.devicesimulator.v2.store.*;
import io.github.lunasaw.devicesimulator.web.ControlServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;

class V2CliFoundationTest {

    @Test
    void executesCommandsWithExactExitCodesAndJsonStdout(@TempDir Path dir) throws Exception {
        // 1. Missing instance file -> exit code 3 with fixed local error JSON
        Path missingInst = dir.resolve("missing.inst");
        var resMissing = runCli("instance", "--instance", missingInst.toString(), "--json");
        assertThat(resMissing.exitCode()).isEqualTo(3);
        JsonNode errJson = StrictJson.MAPPER.readTree(resMissing.stdout());
        assertThat(errJson.path("exitCode").asInt()).isEqualTo(3);
        assertThat(errJson.path("message").asText()).isNotBlank();

        // 2. Start in-process server with M1 endpoints
        String token = "22222222-2222-2222-2222-222222222222";
        Properties config = new Properties();
        try (var manager = new DeviceManager(config, dir.resolve("state"), false)) {
            OpenApiCatalog catalog = OpenApiCatalog.load();
            V2FileStore store = new V2FileStore(dir.resolve("state"));
            InstanceRuntime runtime = new InstanceRuntime(store, manager.runId, config);
            PlanEngine plans = new PlanEngine(manager.runId);
            CursorCodec cursors = new CursorCodec();
            SettingsService settings = new SettingsService(store, runtime, plans, cfg -> {});
            DeploymentPolicy policy = new DeploymentPolicy(config);
            StagedFileStore files = new StagedFileStore(store);
            BackupManager backups = new BackupManager(store, runtime, plans, settings::reloadFromDisk);
            CapabilityCatalog caps = new CapabilityCatalog(catalog);

            try (OperationEngine ops = new OperationEngine(store, runtime.instanceId(), runtime.runId())) {
                V2Router router = new V2Router(catalog);
                M1Routes.register(router, catalog, runtime, ops, plans, cursors, settings, policy, files, backups, caps);
                var handler = new V2HttpHandler(router, catalog, manager.runId, token, "page-tok", false);
                try (var server = new ControlServer(manager, 0, token, false, handler)) {
                    Path instFile = dir.resolve("sim.inst");
                    Properties ip = new Properties();
                    ip.setProperty("port", Integer.toString(server.port()));
                    ip.setProperty("runId", manager.runId);
                    ip.setProperty("token", token);
                    ip.setProperty("pid", Long.toString(ProcessHandle.current().pid()));
                    try (var out = Files.newOutputStream(instFile)) { ip.store(out, null); }
                    Files.setPosixFilePermissions(instFile, PosixFilePermissions.fromString("rw-------"));

                    // GET instance -> exit 0
                    var rInst = runCli("instance", "--instance", instFile.toString(), "--json");
                    assertThat(rInst.exitCode()).isEqualTo(0);
                    assertThat(StrictJson.MAPPER.readTree(rInst.stdout()).path("runId").asText()).isEqualTo(manager.runId);

                    // GET credentials -> exit 0
                    var rCred = runCli("credentials", "--instance", instFile.toString(), "--json");
                    assertThat(rCred.exitCode()).isEqualTo(0);
                    assertThat(StrictJson.MAPPER.readTree(rCred.stdout()).path("items").isArray()).isTrue();

                    // Boolean option without explicit true/false -> exit 2
                    var rBadBool = runCli("relations", "--sceneId", "S1", "--includeCandidates", "--instance", instFile.toString(), "--json");
                    assertThat(rBadBool.exitCode()).isEqualTo(2);

                    // Mutually exclusive --preview and --execute -> exit 2
                    var rMutex = runCli("configureSettings", "--instance", instFile.toString(), "--requestId", "r1",
                            "--preview", "--execute", "--body", "{}", "--json");
                    assertThat(rMutex.exitCode()).isEqualTo(2);

                    // Async write (backup) -> exit 7 + wait --operationId -> exit 0
                    var rAsync = runCli("backup", "--instance", instFile.toString(), "--requestId", "req-cli-bk",
                            "--async", "--body", "{\"name\":\"cli-bk\"}", "--json");
                    assertThat(rAsync.exitCode()).isEqualTo(7);
                    String opId = StrictJson.MAPPER.readTree(rAsync.stdout()).path("operationId").asText();
                    assertThat(opId).startsWith("op-");

                    var rWait = runCli("wait", "--instance", instFile.toString(),
                            "--operationId", opId, "--for", "terminal", "--timeout", "5s", "--json");
                    assertThat(rWait.exitCode()).isEqualTo(0);
                    assertThat(StrictJson.MAPPER.readTree(rWait.stdout()).path("state").asText()).isEqualTo("SUCCEEDED");
                }
            }
        }
    }

    private record CliOut(int exitCode, String stdout, String stderr) {}

    private static CliOut runCli(String... args) {
        var outBuf = new ByteArrayOutputStream();
        var errBuf = new ByteArrayOutputStream();
        int code = V2Cli.execute(args, new PrintStream(outBuf, true, StandardCharsets.UTF_8),
                new PrintStream(errBuf, true, StandardCharsets.UTF_8), System.in);
        return new CliOut(code, outBuf.toString(StandardCharsets.UTF_8), errBuf.toString(StandardCharsets.UTF_8));
    }
}
