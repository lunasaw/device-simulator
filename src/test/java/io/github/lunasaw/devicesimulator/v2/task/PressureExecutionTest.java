package io.github.lunasaw.devicesimulator.v2.task;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.devicesimulator.v2.V2Application;
import io.github.lunasaw.devicesimulator.v2.http.OpenApiSchemaValidator;
import io.github.lunasaw.devicesimulator.v2.http.V2Exception;
import io.github.lunasaw.devicesimulator.v2.store.ReportExporter;
import io.github.lunasaw.devicesimulator.v2.store.TabularCodec;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Properties;
import java.util.concurrent.TimeUnit;

import static io.github.lunasaw.devicesimulator.v2.http.StrictJson.obj;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PressureExecutionTest {
    @TempDir Path dir;

    private V2Application open() {
        Properties props = new Properties();
        props.setProperty("v2.listenPortRange", "36100-36299");
        return V2Application.withLoopbackAdapters(dir, "run-1", "test", "page", false, props);
    }

    private static ObjectNode input(String upper, String role, String action, int count, int seconds) {
        var body = obj();
        var p = body.putObject("pressure").put("peerId", upper).put("role", role).put("protocol", "GB28181").put("version", "2016");
        var gen = p.putObject("devices").put("source", "TEMPORARY").put("identityPolicy", "FIXED").putObject("generation");
        gen.putObject("rule").put("startGbId", "34020000001320075001").put("increment", 1).put("prefix", "PRESS").put("seed", "run");
        gen.putArray("populations").addObject().put("templateId", "fixed").put("count", count);
        p.putObject("load").put("mode", "ACTIVE").put("action", action).put("ratePerSecond", 2)
                .put("concurrency", 2).put("durationSeconds", seconds);
        return body;
    }

    private static String upper(V2Application app) {
        return app.peers().createPeerDirectly("S1", obj().put("name", "Upper").put("source", "LOCAL").put("role", "GB_UPPER"), true);
    }

    private static String start(V2Application app, String key, ObjectNode body) {
        var tc = app.testCenter();
        var plan = tc.previewPressure("S1", body, "fp-" + key);
        assertThat(plan.path("executable").asBoolean()).as(plan.path("issues").toString()).isTrue();
        return tc.executePressure(app.operations(), key, "fp-" + key, "S1", plan.path("planId").asText(), body)
                .path("operationId").asText();
    }

    @Test void realDevicesBindToSelectedUpperAndRunForTheRequestedWindow() throws Exception {
        try (var app = open()) {
            var tc = app.testCenter();
            String peer = upper(app);
            long time = System.nanoTime();
            String op = start(app, "registration", input(peer, "GB_DEVICE", "REGISTER", 2, 2));
            var operation = app.operations().awaitTerminal(op, 9000);
            assertThat(operation.path("state").asText()).as(operation.toString()).isEqualTo("SUCCEEDED");
            assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - time)).isGreaterThanOrEqualTo(1900);
            String id = operation.path("taskId").asText();
            var task = tc.getTask("S1", id);
            var validator = new OpenApiSchemaValidator(app.catalog());
            assertThat(validator.validate(app.catalog().schema("DS2Task"), task)).isEmpty();
            var report = app.reports().getReport(task.path("reportId").asText());
            assertThat(validator.validate(app.catalog().schema("DS2Report"), report)).isEmpty();
            assertThat(report.at("/conditions/durationMs").asLong()).isEqualTo(2000);
            assertThat(report.at("/conditions/actualDurationMs").asLong()).isGreaterThanOrEqualTo(1900);
            assertThat(report.at("/conditions/peer/id").asText()).isEqualTo(peer);
            assertThat(task.at("/latest/registered").asInt()).isEqualTo(2);
            assertThat(task.at("/latest/heartbeatAcks").asInt()).isGreaterThanOrEqualTo(2);
            assertThat(task.at("/latest/firstFrames").isMissingNode()).isTrue();
            assertThat(task.at("/cleanup/remote").asText()).isEqualTo("CONFIRMED");
            assertThat(tc.listMetrics("S1", id, null, null)).hasSizeGreaterThanOrEqualTo(2);
            assertThat(tc.listTaskItems("S1", id, null, null, null, null, null, null, null)).hasSize(2).allSatisfy(i -> {
                assertThat(i.at("/device/bindings/0/peerId").asText()).isEqualTo(peer);
                assertThat(i.at("/device/bindings/0/sharedChannels/0/gbId").asText()).isEqualTo(i.at("/allocation/channelCodes/0").asText());
            });
            assertThat(app.devices().countDevices("S1")).isZero();
        }
    }

    @Test void newAlarmBindingRenewsAfterAdmissionAndSendsOnlyOneAlarm() throws Exception {
        try (var app = open()) {
            var task = verify(app, "alarm-admission", input(upper(app), "GB_DEVICE", "ALARM", 1, 2));
            // The initial lease and the post-catalog renewal each have an acknowledged heartbeat.
            assertThat(task.at("/latest/heartbeatAcks").asInt()).isGreaterThanOrEqualTo(2);
            assertThat(task.at("/latest/registered").asInt()).isOne();
            assertThat(task.at("/latest/requests").asInt()).isOne();
            assertThat(task.at("/latest/accepted").asInt()).isOne();
            assertThat(task.at("/latest/reconnects").asInt()).isZero();
            assertThat(task.at("/cleanup/remote").asText()).isEqualTo("CONFIRMED");
            assertThat(app.devices().countDevices("S1")).isZero();
        }
    }

    @Test void emergencyStopsNewAttemptsAndRetainsReport() throws Exception {
        try (var app = open()) {
            var tc = app.testCenter();
            String op = start(app, "interrupt", input(upper(app), "GB_DEVICE", "REGISTER", 7, 8));
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (System.nanoTime() < deadline && tc.listTasks("S1", "PRESSURE", true, null).stream()
                    .noneMatch(t -> t.at("/counts/executed").asInt() > 0)) Thread.sleep(20);
            var running = tc.listTasks("S1", "PRESSURE", true, null);
            assertThat(running).hasSize(1);
            assertThat(app.devices().listDevices("S1", null, null, null, null)).isEmpty();
            var id = running.get(0).path("taskId").asText();
            var stop = tc.stopTask(app.operations(), "stop", "fp-stop", "S1", id, obj().put("mode", "EMERGENCY"));
            app.operations().awaitTerminal(stop.path("operationId").asText(), 1500);
            assertThat(app.operations().awaitTerminal(op, 4500).path("state").asText()).isEqualTo("CANCELLED");
            var task = tc.getTask("S1", id);
            assertThat(task.path("reportId").asText()).isNotBlank();
            assertThat(task.at("/counts/notStarted").asInt()).isPositive();
            assertThat(task.at("/counts/notStarted").asInt()+task.at("/counts/executed").asInt()).isEqualTo(7);
            assertThat(task.at("/cleanup/local").asText()).isEqualTo("RELEASED");
            assertThat(app.devices().countDevices("S1")).isZero();
        }
    }

    private static ObjectNode onvifInput(String client, String action) {
        var body = input(client, "ONVIF_CLIENT", action, 1, 3);
        var p = (ObjectNode) body.path("pressure");
        p.put("protocol", "ONVIF").putArray("profiles").add("S");
        p.remove("version");
        ((ObjectNode) p.at("/devices/generation/rule")).remove("startGbId");
        return body;
    }

    @Test void fixesIdentitiesByProtocolAndChangesTheWholeFreshSegment() throws Exception {
        try (var app = open()) {
            var tc = app.testCenter();
            String peer = upper(app);
            var fixed = input(peer, "GB_DEVICE", "REGISTER", 2, 2);
            var a = tc.previewPressure("S1", fixed, "a").path("allocations");
            assertThat(tc.previewPressure("S1", fixed, "b").path("allocations")).isEqualTo(a);
            var nvr = fixed.deepCopy();
            ((ObjectNode) nvr.at("/pressure/devices/generation/populations/0")).put("templateId", "nvr-16");
            var multi = tc.previewPressure("S1", nvr, "multi");
            assertThat(multi.path("executable").asBoolean()).as(multi.path("issues").toString()).isTrue();
            assertThat(multi.at("/allocations/0/channelCodes")).hasSize(16).doesNotHaveDuplicates();
            var fresh = fixed.deepCopy();
            ((ObjectNode) fresh.at("/pressure/devices")).put("identityPolicy", "FRESH");
            var b = tc.previewPressure("S1", fresh, "c").path("allocations");
            var c = tc.previewPressure("S1", fresh, "d").path("allocations");
            for (String path : new String[]{"/0/identity/gbId", "/0/identity/serial", "/0/identity/mac", "/0/channelCodes/0"}) {
                assertThat(a.at(path)).isNotEqualTo(b.at(path));
                assertThat(b.at(path)).isNotEqualTo(c.at(path));
            }
            String client = app.peers().createPeerDirectly("S1", obj().put("name", "Client").put("role", "ONVIF_CLIENT").put("source", "LOCAL"), true);
            var p = tc.previewPressure("S1", onvifInput(client, "ACCESS"), "e");
            assertThat(p.at("/allocations/0/identity/onvifUuid").asText()).startsWith("urn:uuid:");
            assertThat(p.at("/allocations/0/identity").has("gbId")).isFalse();
            assertThat(app.devices().countDevices("S1")).isZero();
        }
    }

    private static ObjectNode verify(V2Application app, String key, ObjectNode body) throws Exception {
        var op = app.operations().awaitTerminal(start(app, key, body), 18000);
        var tc = app.testCenter();
        String id = op.path("taskId").asText();
        var task = tc.getTask("S1", id);
        var validator = new OpenApiSchemaValidator(app.catalog());
        var items = tc.listTaskItems("S1", id, null, null, null, null, null, null, null);
        assertThat(items).isNotEmpty().allSatisfy(i -> {
            assertThat(i.path("state").asText()).as(key + " " + i.path("issue") + " " + i.path("cleanup")).isEqualTo("PASSED");
            assertThat(validator.validate(app.catalog().schema("DS2TaskItem"), i)).as(key).isEmpty();
        });
        assertThat(task.path("state").asText()).isEqualTo("SUCCEEDED");
        assertThat(validator.validate(app.catalog().schema("DS2Task"), task)).isEmpty();
        assertThat(task.at("/cleanup/remaining")).isEmpty();
        return task;
    }

    @Test void localUpperSendsQueriesAndOnlyStopsItsOwnLiveSession() throws Exception {
        try (var app = open()) {
            String peer = upper(app);
            for (String action : new String[]{"QUERY","LIVE","STOP"}) {
                var task = verify(app, "gb-" + action, input(peer, "GB_UPPER", action, 1, 4));
                if (!"QUERY".equals(action)) assertThat(task.at("/latest/firstPackets").asInt()).isEqualTo(1);
            }
        }
    }

    @Test void localOnvifClientExercisesAccessQueryLiveAndStop() throws Exception {
        try (var app = open()) {
            String client = app.peers().createPeerDirectly("S1", obj().put("name", "Client").put("role", "ONVIF_CLIENT").put("source", "LOCAL"), true);
            for (String action : new String[]{"ACCESS","QUERY","LIVE","STOP"}) {
                var task = verify(app, "soap-" + action, onvifInput(client, action));
                if (action.equals("LIVE") || action.equals("STOP")) assertThat(task.at("/latest/firstPackets").asInt()).isEqualTo(1);
            }
        }
    }


    @Test void previewRejectsWrongControllerActionAndCapacityBeforeItSendsTraffic() throws Exception {
        try (var app = open()) {
            String up = upper(app);
            String ext = app.peers().createPeerDirectly("S1", obj().put("role", "GB_UPPER").put("source", "EXTERNAL")
                    .put("name", "External").set("address", obj().put("ip", "127.0.0.1").put("port", 39080)), false);
            var tc = app.testCenter();
            for (var request : java.util.List.of(input(ext, "GB_UPPER", "QUERY", 2, 2),
                    input(up, "GB_DEVICE", "LIVE", 2, 2), input(up, "GB_DEVICE", "REGISTER", 51, 2),
                    input(up, "GB_LOWER", "REGISTER", 1, 2))) {
                var plan = tc.previewPressure("S1", request, "negative-" + request.hashCode());
                assertThat(plan.path("executable").asBoolean()).isFalse();
                assertThat(plan.path("issues")).isNotEmpty();
            }
            assertThat(app.devices().countDevices("S1")).isZero();
        }
    }


    @Test void lowerUsesItsGrantedSourceAndOneBindingThenRestoresIt() throws Exception {
        try (var app = open()) {
            String peer = upper(app);
            var cfg = obj().put("name", "source").put("templateId", "fixed").put("startNow", true);
            var overrides = cfg.putObject("overrides");
            overrides.putArray("protocols").add("GB28181");
            overrides.putObject("track").put("mode","FIXED").putArray("points").addObject().put("longitude", 120.1).put("latitude", 30.2);
            String source = app.devices().createDeviceDirectly("S1", cfg, null);
            var local = obj().put("role", "GB_LOWER").put("source","LOCAL").put("name","cascade");
            local.putArray("uppers").addObject().put("peerId",peer);
            local.putArray("sharedSources").addObject().put("channelId","C1").put("deviceId",source).put("sourceChannelId","C1");
            String lower = app.peers().createPeerDirectly("S1", local, true);
            for (String action : new String[]{"REGISTER", "HEARTBEAT", "ALARM", "POSITION", "RECONNECT"}) {
                var body = input(peer,"GB_LOWER",action,1,2);
                var p = (ObjectNode) body.path("pressure");
                p.put("lowerId",lower).putObject("devices").put("source","EXISTING")
                        .putObject("selection").putArray("deviceIds").add(source);
                var task = verify(app,"cascade-"+action,body);
                assertThat(task.at("/latest/registered").asInt()).isOne();
                assertThat(task.at("/latest/heartbeatAcks").asInt()).isPositive();
                if ("ALARM".equals(action)) {
                    assertThat(task.at("/latest/heartbeatAcks").asInt()).isGreaterThanOrEqualTo(2);
                }
                assertThat(task.at("/cleanup/remote").asText()).isEqualTo("CONFIRMED");
                assertThat(app.peers().getPeer("S1", lower).at("/status/bindings/0/state").asText()).isEqualTo("IDLE");
                assertThat(app.devices().getDevice("S1",source).at("/status/bindings")).isEmpty();
            }
        }
    }


    @Test void pressureExportsKeepMeasuredValuesAndOmitMissingMediaEvidence() {
        var doc = obj();
        var report = doc.putObject("report").put("type", "PRESSURE").put("reportId", "r");
        report.putObject("conditions").put("actualDurationMs", 2231)
                .putObject("pressure").put("peerId", "P5").put("role", "GB_DEVICE");
        report.putObject("metrics").put("heartbeatAcks", 9).put("released", 2).put("p95Ms", 580);
        var findings = doc.putArray("findings");
        for (int i = 1; i <= 2; i++) findings.addObject().put("itemId", "ITM" + i).put("verdict", "PASSED");
        for (var format : new String[]{"HTML", "JSON", "PDF"}) {
            String data = new String(ReportExporter.export(format, doc), StandardCharsets.UTF_8);
            assertThat(data).as(format).contains("heartbeatAcks", "2231", "p95Ms", "released").doesNotContain("firstFrames");
        }
        var table = TabularCodec.parseXlsx(ReportExporter.export("XLSX", doc));
        assertThat(table.rows()).hasSize(2);
        assertThat(table.rows().get(0)).containsEntry("task.heartbeatAcks", "9").containsEntry("task.released", "2");
        assertThat(table.rows().get(1).get("task.released")).isNullOrEmpty();
        assertThat(table.headers()).doesNotContain("task.firstFrames");
    }

    @Test void pressureRetryCannotClaimRestorationOfAnAlreadyReleasedItem() throws Exception {
        try (var app = open()) {
            var task = verify(app, "released", input(upper(app), "GB_DEVICE", "REGISTER", 1, 1));
            var tc = app.testCenter();
            String id = task.path("taskId").asText();
            var item = tc.listTaskItems("S1", id, null, null, null, null, null, null, null).get(0);
            var body = obj().put("mode", "CLEANUP");
            body.putArray("itemIds").add(item.path("itemId").asText());
            assertThatThrownBy(() -> tc.previewRetryItems("S1", id, body, "released")).isInstanceOf(V2Exception.class);
            body.put("mode", "FAILED_ITEMS");
            assertThatThrownBy(() -> tc.previewRetryItems("S1", id, body, "failed")).isInstanceOf(V2Exception.class);
        }
    }

}
