package io.github.lunasaw.devicesimulator.v2.domain;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.devicesimulator.v2.V2Application;
import io.github.lunasaw.devicesimulator.v2.http.StrictJson;
import io.github.lunasaw.devicesimulator.v2.http.V2Exception;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Ensures DeviceService.buildNewDeviceConfig and applyDevicePatch fill safe defaults
 * when custom templates omit optional media/archive/clock/protocols/profiles/alarmRules fields.
 */
class DeviceTemplateDefaultsRegressionTest {

    @Test
    void minimalCustomTemplateCreatesAndPatchesDeviceWithoutClassCastException(@TempDir Path dir) throws Exception {
        Path tplDir = dir.resolve("v2").resolve("templates");
        Files.createDirectories(tplDir);
        ObjectNode minimalTpl = StrictJson.obj()
                .put("templateId", "T99")
                .put("name", "极简模板")
                .put("revision", 1)
                .put("builtIn", false);
        minimalTpl.set("value", StrictJson.obj()
                .put("type", "DEVICE")
                .put("kind", "IPC")
                .put("channelCount", 1)
                .set("defaults", StrictJson.obj().put("name", "极简IPC")));
        Files.writeString(tplDir.resolve("T99.json"), minimalTpl.toString());

        Properties cfg = new Properties();
        cfg.setProperty("v2.adapters", "mock");
        try (V2Application app = new V2Application(dir, "run-tpl-def", "tok", "ptok", false, cfg)) {
            String devId = app.devices().createDeviceDirectly("S1",
                    StrictJson.obj().put("templateId", "T99").put("startNow", false), null);
            ObjectNode view = app.devices().getDevice("S1", devId);
            assertThat(view.path("saved").path("protocols").toString()).isEqualTo("[\"GB28181\",\"ONVIF\"]");
            assertThat(view.path("saved").path("profiles").toString()).isEqualTo("[\"S\"]");
            assertThat(view.path("saved").path("media").path("mode").asText()).isEqualTo("ON_DEMAND");
            assertThat(view.path("saved").path("archive").path("health").asText()).isEqualTo("HEALTHY");
            assertThat(view.path("saved").path("clock").path("timeZone").asText()).isEqualTo("UTC");
            assertThat(view.path("saved").path("alarmRules").isArray()).isTrue();
        }
    }

    @Test
    void staleConfigureReturnsProposedPatchChangesAgainstLatestSavedState(@TempDir Path dir) throws Exception {
        Properties cfg = new Properties();
        cfg.setProperty("v2.adapters", "mock");
        try (V2Application app = new V2Application(dir, "run-stale-diff", "tok", "ptok", false, cfg)) {
            String devId = app.devices().createDeviceDirectly("S1",
                    StrictJson.obj().put("templateId", "fixed").put("startNow", false), null);
            ObjectNode first = StrictJson.obj().put("apply", "NOW");
            first.set("patch", StrictJson.obj().put("name", "先保存的名称"));
            ObjectNode p1 = app.devices().previewConfigure("S1", devId, 1L, first, "fp-1");
            ObjectNode receipt = app.devices().executeConfigure(app.operations(), "req-cfg-1", "fp-1", "S1", devId, 1L, p1.path("planId").asText(), first);
            String opId = receipt.path("operationId").asText();
            long deadline = System.currentTimeMillis() + 3000;
            while (!"SUCCEEDED".equals(app.operations().getOperation(opId).path("state").asText())
                    && System.currentTimeMillis() < deadline) {
                Thread.sleep(20);
            }
            assertThat(app.operations().getOperation(opId).path("state").asText()).isEqualTo("SUCCEEDED");
            ObjectNode latest = app.devices().getDevice("S1", devId);
            assertThat(latest.path("revision").asLong()).isEqualTo(2L);

            ObjectNode stale = StrictJson.obj().put("apply", "NOW");
            stale.set("patch", StrictJson.obj().put("name", "过期草稿名称"));
            assertThatThrownBy(() -> app.devices().previewConfigure("S1", devId, 1L, stale, "fp-2"))
                    .isInstanceOf(V2Exception.class)
                    .satisfies(ex -> {
                        V2Exception v2 = (V2Exception) ex;
                        assertThat(v2.httpStatus).isEqualTo(412);
                        assertThat(v2.code).isEqualTo("STALE_REVISION");
                        assertThat(v2.currentRevision).isEqualTo(2L);
                        assertThat(v2.changes).hasSize(1);
                        assertThat(v2.changes.get(0).path("path").asText()).isEqualTo("/name");
                        assertThat(v2.changes.get(0).path("before").asText()).isEqualTo("先保存的名称");
                        assertThat(v2.changes.get(0).path("after").asText()).isEqualTo("过期草稿名称");
                    });

            // Invalid patch on stale revision must still report 412 rather than 400.
            ObjectNode staleInvalid = StrictJson.obj().put("apply", "NOW");
            ObjectNode badPatch = StrictJson.obj();
            badPatch.putArray("protocols").add("ONVIF");
            badPatch.putArray("uppers").add(StrictJson.obj().put("peerId", "P1"));
            staleInvalid.set("patch", badPatch);
            assertThatThrownBy(() -> app.devices().previewConfigure("S1", devId, 1L, staleInvalid, "fp-3"))
                    .isInstanceOf(V2Exception.class)
                    .extracting("httpStatus", "code").containsExactly(412, "STALE_REVISION");

            // Stale applyTemplate must return 412 with proposed TRACK changes diff (and never mask 412 on unknown template).
            ObjectNode staleTpl = StrictJson.obj()
                    .put("templateId", "route-patrol")
                    .put("templateRevision", 1)
                    .put("apply", "NOW");
            assertThatThrownBy(() -> app.devices().previewApplyTemplate("S1", devId, 1L, staleTpl, "fp-tpl-1"))
                    .isInstanceOf(V2Exception.class)
                    .satisfies(ex -> {
                        V2Exception v2 = (V2Exception) ex;
                        assertThat(v2.httpStatus).isEqualTo(412);
                        assertThat(v2.code).isEqualTo("STALE_REVISION");
                        assertThat(v2.currentRevision).isEqualTo(2L);
                        assertThat(v2.changes).isNotEmpty();
                        assertThat(v2.changes.get(0).path("path").asText()).startsWith("/track");
                    });

            ObjectNode staleUnknownTpl = StrictJson.obj()
                    .put("templateId", "no-such-tpl")
                    .put("templateRevision", 1)
                    .put("apply", "NOW");
            assertThatThrownBy(() -> app.devices().previewApplyTemplate("S1", devId, 1L, staleUnknownTpl, "fp-tpl-2"))
                    .isInstanceOf(V2Exception.class)
                    .extracting("httpStatus", "code").containsExactly(412, "STALE_REVISION");
        }
    }
}
