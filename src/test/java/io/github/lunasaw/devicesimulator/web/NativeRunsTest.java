package io.github.lunasaw.devicesimulator.web;

import io.github.lunasaw.devicesimulator.core.Coordinator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import static org.junit.jupiter.api.Assertions.*;

class NativeRunsTest {
    @TempDir Path directory;
    private final HttpClient client=HttpClient.newHttpClient();

    @Test void defaultUnavailableAndUnknownProfilesAreNeverRun() throws Exception {
        var fence=directory.resolve("active-run.fence");
        try(var c=new Coordinator(20,null,null,fence);
            var n=new NativeRuns(directory,fence,null);
            var server=new ConsoleServer(0,c,n)) {
            server.start();
            assertTrue(call(server,"GET","/api/native/status").body().contains("\"configured\":false"));
            assertEquals(400,call(server,"POST","/api/native/start?profile=host.example").statusCode());
            assertEquals(400,call(server,"POST","/api/native/start?profile=tcp-smoke&target=127.0.0.1").statusCode());
            assertEquals(409,call(server,"POST","/api/native/start?profile=tcp-smoke").statusCode());
            assertEquals(404,call(server,"GET","/api/native/report").statusCode());
            assertFalse(Files.exists(fence));
        }
    }

    @Test void publishesFixedTaskDefaultsAndRejectsMismatchesBeforeStarting() throws Exception {
        var fence=directory.resolve("active-run.fence");
        try(var c=new Coordinator(20,null,null,fence);
            var n=new NativeRuns(directory,fence,null);
            var server=new ConsoleServer(0,c,n)) {
            server.start();
            var config=call(server,"GET","/api/native/config");
            assertEquals(200,config.statusCode());
            var data=new com.fasterxml.jackson.databind.ObjectMapper().readTree(config.body());
            assertFalse(data.path("configured").booleanValue());
            assertFalse(data.path("allowCredentialOverride").booleanValue());
            assertEquals("127.0.0.1",data.path("upstream").path("host").textValue());
            assertEquals("per-device-id",data.path("upstream").path("usernameMode").textValue());
            assertFalse(data.path("upstream").has("password"));
            assertEquals(600,data.path("profiles").get(1).path("steadySeconds").intValue());
            String pinned="""
                {"profile":"tcp-10k","upstream":{"host":"127.0.0.1","port":25060,"platformId":"34020000002000000001",
                "transport":"TCP"},"rules":{"heartbeatSeconds":5,"renewalSeconds":150}}
                """;
            assertEquals(409,jsonStart(server,pinned).statusCode()); // Valid, but the fixture is disabled.
            for(String denied:java.util.List.of(
                pinned.replace("127.0.0.1","192.0.2.2"),pinned.replace("25060","25112"),pinned.replace(":150",":10"),
                "{\"profile\":\"tcp-smoke\",\"upstream\":{\"password\":\"never-echo-this\"}}",
                "{\"profile\":\"tcp-smoke\",\"upstream\":{\"username\":\"shared-user\"}}",
                "{\"profile\":\"tcp-smoke\",\"profile\":\"tcp-10k\"}",
                "{\"profile\":\"tcp-smoke\"} {}", "{\"profile\":\"tcp-smoke\",\"rules\":null}", "null", "x".repeat(2049))) {
                var response=jsonStart(server,denied);
                assertEquals(400,response.statusCode());
                assertFalse(response.body().contains("never-echo-this"));
            }
            assertFalse(Files.exists(fence));
        }
    }

    @Test void releaseSdkOnlyPublishesSmallProfilesAndBlocksUnsupportedRunsBeforeCreatingFence() throws Exception {
        var fence=directory.resolve("active-run.fence");
        var cfg=new NativeRuns.Config(script("exit 1\n"),directory,"local fixture",directory,true);
        try(var c=new Coordinator(20,null,null,fence);
            var n=new NativeRuns(directory,fence,cfg);
            var server=new ConsoleServer(0,c,n)) {
            server.start();
            var config=call(server,"GET","/api/native/config");
            var profiles=new com.fasterxml.jackson.databind.ObjectMapper().readTree(config.body()).path("profiles");
            assertEquals(java.util.List.of("tcp-single","tcp-pair"),profiles.findValuesAsText("id"));
            for(String id:java.util.List.of("tcp-smoke","tcp-10k")) {
                assertEquals(409,call(server,"POST","/api/native/start?profile="+id).statusCode());
                assertEquals(409,jsonStart(server,"{\"profile\":\""+id+"\"}").statusCode());
            }
            assertFalse(Files.exists(fence));
            assertEquals("IDLE",n.snapshot().state());
        }
    }

    @Test void syntheticCredentialIsPipedToRunnerAndNeverReturned() throws Exception {
        var fence=directory.resolve("active-run.fence");
        var keyfile=directory.resolve("original");
        Files.writeString(keyfile,"operator-original");
        var check=script("""
            set -eu
            if test "${SIP_CONSOLE_PASSWORD_STDIN:-}" = 1; then
                test -z "${SIP_FIXTURE_PASSWORD_FILE:-}"
                IFS= read -r synthetic
                test "$synthetic" = 'synthetic_Only-plus44'
            else
                test "$(cat "$SIP_FIXTURE_PASSWORD_FILE")" = 'operator-original'
            fi
            d="$SIP_EVIDENCE_ROOT/sip-native-smoke.local"
            mkdir "$d"
            echo "$d" >"$SIP_RUN_POINTER"
            echo '{"phase":"summary","registered":0,"logout":0,"cancelled":true}' >"$d/wire.jsonl"
            echo 'STOCK_SIP t=1 sessions=0 register=0 challenge=0 online=0 offline=0 keepalive=0' >"$d/final.txt"
            echo 'POINTAPP resource nano=1 dialogs=0' >"$d/final-resource.txt"
            exit 10
            """);
        try(var c=new Coordinator(20,null,null,fence);
            var n=new NativeRuns(directory,fence,new NativeRuns.Config(check,directory,"local fixture",keyfile,false));
            var server=new ConsoleServer(0,c,n)) {
            server.start();
            var cfg=call(server,"GET","/api/native/config").body();
            assertTrue(cfg.contains("\"allowCredentialOverride\":true"));
            assertFalse(cfg.contains("operator-original"));
            assertEquals(400,jsonStart(server,"{\"profile\":\"tcp-smoke\",\"upstream\":{\"password\":\"short\"}}").statusCode());
            assertEquals(202,jsonStart(server,"{\"profile\":\"tcp-smoke\",\"upstream\":{\"password\":\"synthetic_Only-plus44\"}}").statusCode());
            await(n,"CANCELLED");
            assertFalse(call(server,"GET","/api/native/status").body().contains("synthetic_Only-plus44"));
            assertFalse(Files.exists(fence));
            assertTrue(n.reset());
            assertEquals(202,call(server,"POST","/api/native/start?profile=tcp-smoke").statusCode());
            await(n,"CANCELLED");
            assertEquals("operator-original",Files.readString(keyfile));
            assertFalse(Files.exists(fence));
            try(var artifacts=Files.walk(directory)) {
                for(Path file:artifacts.filter(Files::isRegularFile).toList()) {
                    if(!file.equals(check))
                        assertFalse(Files.readString(file).contains("synthetic_Only-plus44"),file.toString());
                }
            }
        }
    }

    private HttpResponse<String> jsonStart(ConsoleServer server,String body) throws Exception {
        return client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+server.port()+"/api/native/start"))
            .header("Content-Type","application/json").POST(HttpRequest.BodyPublishers.ofString(body)).build(),
            HttpResponse.BodyHandlers.ofString());
    }

    @Test void verifiedCooperativeCancelReleasesFenceButBlocksConcurrentRuns() throws Exception {
        var fence=directory.resolve("active-run.fence");
        Path runner=script(
            """
            set -eu
            d="$SIP_EVIDENCE_ROOT/sip-native-smoke.local"
            mkdir "$d"
            echo "$d" >"$SIP_RUN_POINTER"
            printf '%s\n' '{"phase":"registered","actual":1}' '{"phase":"schedule"}' >"$d/wire.jsonl"
            for _ in $(seq 1 100); do test -f "$SIP_CONSOLE_STOP_FILE" && break; sleep .03; done
            test -f "$SIP_CONSOLE_STOP_FILE"
            printf '%s\n' '{"phase":"draining"}' '{"phase":"round","round":3,"misses":384}' '{"phase":"summary","registered":1,"logout":1,"cancelled":true,"misses":384,"sent_without_ack":0}' >>"$d/wire.jsonl"
            echo 'STOCK_SIP t=1 sessions=0 register=1 challenge=2 online=1 offline=1 keepalive=0' >"$d/final.txt"
            echo 'POINTAPP resource nano=1 dialogs=0' >"$d/final-resource.txt"
            exit 10
            """);
        try(var c=new Coordinator(20,null,null,fence);
            var n=new NativeRuns(directory,fence,config(runner));
            var server=new ConsoleServer(0,c,n)) {
            server.start();
            assertEquals(202,jsonStart(server,"{\"profile\":\"tcp-smoke\",\"upstream\":{\"port\":25112}}").statusCode());
            assertTrue(Files.exists(fence));
            assertEquals(409,call(server,"POST","/api/init?gb=1&onvif=0").statusCode());
            assertEquals(409,call(server,"POST","/api/native/start?profile=tcp-smoke").statusCode());
            assertEquals(202,call(server,"POST","/api/native/stop").statusCode());
            await(n,"CANCELLED");
            assertEquals("PASS",n.snapshot().verdicts().cleanup());
            assertEquals(0,n.snapshot().progress().round());
            assertEquals(0,n.snapshot().progress().misses());
            assertFalse(Files.exists(fence));
            assertEquals(202,call(server,"POST","/api/native/reset").statusCode());
            assertEquals(202,call(server,"POST","/api/init?gb=1&onvif=0").statusCode());
            assertEquals(409,call(server,"POST","/api/native/start?profile=tcp-smoke").statusCode());
        }
    }

    @Test void servesOnlyReportArtifactsAfterVerifiedCompletion() throws Exception {
        var fence=directory.resolve("active-run.fence");
        Path runner=script(
            """
            set -eu
            d="$SIP_EVIDENCE_ROOT/sip-native-smoke.local"
            mkdir "$d"
            echo "$d" >"$SIP_RUN_POINTER"
            echo '{"phase":"summary","registered":128,"logout":128,"passed_latency":true}' >"$d/wire.jsonl"
            echo 'STOCK_SIP t=1 sessions=0 register=143 challenge=271 online=143 offline=128 keepalive=384' >"$d/final.txt"
            echo 'POINTAPP resource nano=1 dialogs=0' >"$d/final-resource.txt"
            echo '{"failures":[],"rounds":3,"total_gate_fail_rounds":0}' >"$d/verified-combined-summary.json"
            echo '{"failed":0,"distinct_dialogs":6,"latency_p99_under_1s":true}' >"$d/pointplay-summary.json"
            """);
        Files.writeString(directory.resolve("report.py"),"""
            import pathlib,sys
            p=pathlib.Path(sys.argv[sys.argv.index('--output')+1])
            p.mkdir()
            (p/'index.html').write_text('<a href="heartbeat-rounds.csv">CSV</a>')
            (p/'heartbeat-rounds.csv').write_text('round,acks\\n1,128\\n')
            """);
        try(var c=new Coordinator(20,null,null,fence);
            var n=new NativeRuns(directory,fence,config(runner));
            var server=new ConsoleServer(0,c,n)) {
            server.start();
            assertEquals(202,call(server,"POST","/api/native/start?profile=tcp-smoke").statusCode());
            await(n,"COMPLETE");
            var report=call(server,"GET","/api/native/report");
            assertEquals(200,report.statusCode());
            String first="/api/native/reports/"+n.snapshot().runId();
            assertTrue(report.body().contains(first+"/heartbeat-rounds.csv"));
            var csv=call(server,"GET","/api/native/report/heartbeat-rounds.csv");
            assertEquals(200,csv.statusCode());
            assertEquals("attachment; filename=heartbeat-rounds.csv",csv.headers().firstValue("content-disposition").orElseThrow());
            assertEquals(404,call(server,"GET","/api/native/report/sdk.log").statusCode());
            assertEquals(404,call(server,"GET","/api/native/report/%2e%2e%2flauncher.log").statusCode());
            assertEquals(202,call(server,"POST","/api/native/start?profile=tcp-smoke").statusCode());
            await(n,"COMPLETE");
            assertEquals(report.body(),call(server,"GET",first).body());
            assertEquals(csv.body(),call(server,"GET",first+"/heartbeat-rounds.csv").body());
            assertEquals(404,call(server,"GET",first+"/sdk.log").statusCode());
            assertEquals(404,call(server,"GET",first+"-unknown").statusCode());

            String previous="/api/native/reports/"+n.snapshot().runId();
            Files.writeString(directory.resolve("report.py"),"raise SystemExit(1)\n");
            assertEquals(202,call(server,"POST","/api/native/start?profile=tcp-smoke").statusCode());
            await(n,"FAILED");
            assertEquals("SIGNAL_VERIFIED_REPORT_UNAVAILABLE",n.snapshot().message());
            assertFalse(n.snapshot().reportReady());
            assertEquals("PASS",n.snapshot().verdicts().cleanup());
            assertEquals(404,call(server,"GET","/api/native/report").statusCode());
            assertEquals(200,call(server,"GET",previous).statusCode());
        }
    }

    @Test void missingNativeTeardownIsNeverReconciledByWebReset() throws Exception {
        var fence=directory.resolve("active-run.fence");
        var fixture=config(script("exit 1\n"));
        try(var n=new NativeRuns(directory,fence,fixture)) {
            assertTrue(n.start("tcp-smoke"));
            await(n,"UNKNOWN");
            assertTrue(Files.exists(fence));
            assertEquals("UNVERIFIED",n.snapshot().verdicts().cleanup());
            assertFalse(n.reset());
        }
        try(var restarted=new NativeRuns(directory,fence,fixture)) {
            assertEquals("UNKNOWN",restarted.snapshot().state());
            assertFalse(restarted.reset());
        }
    }

    @Test void updatesFixturePasswordFileFromSettingsWhenEnvOmitted() throws Exception {
        var fence=directory.resolve("active-run.fence");
        var base=new NativeRuns.Config(script("exit 0\n"),directory,"local fixture",null,true);
        var tokenFile=directory.resolve("fixture.pass");
        Files.writeString(tokenFile,"synthetic-only-password\n");
        try(var n=new NativeRuns(directory,fence,base)) {
            assertFalse(n.snapshot().configured());
            n.updateFixturePasswordFile(tokenFile.toString());
            assertTrue(n.snapshot().configured());
            n.updateFixturePasswordFile("");
            assertFalse(n.snapshot().configured());
        }
    }

    private HttpResponse<String> call(ConsoleServer server,String method,String path) throws Exception {
        return client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+server.port()+path))
            .method(method,HttpRequest.BodyPublishers.noBody()).build(),HttpResponse.BodyHandlers.ofString());
    }
    private Path script(String code) throws Exception {
        Path file=directory.resolve("fixture.sh");
        Files.writeString(file,code);
        return file;
    }
    private NativeRuns.Config config(Path script) { return new NativeRuns.Config(script,directory,"local fixture",directory,false); }
    private static void await(NativeRuns runs,String expected) throws Exception {
        long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(8);
        while(System.nanoTime()<end && !runs.snapshot().state().equals(expected)) Thread.sleep(25);
        assertEquals(expected,runs.snapshot().state());
    }
}
