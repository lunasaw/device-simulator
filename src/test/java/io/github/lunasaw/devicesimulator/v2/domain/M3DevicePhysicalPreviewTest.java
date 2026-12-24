package io.github.lunasaw.devicesimulator.v2.domain;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.devicesimulator.v2.adapter.DeviceProtocolGateway;
import io.github.lunasaw.devicesimulator.v2.adapter.PreviewStreamGateway;
import io.github.lunasaw.devicesimulator.v2.engine.OperationEngine;
import io.github.lunasaw.devicesimulator.v2.engine.PlanEngine;
import io.github.lunasaw.devicesimulator.v2.http.OpenApiCatalog;
import io.github.lunasaw.devicesimulator.v2.http.OpenApiSchemaValidator;
import io.github.lunasaw.devicesimulator.v2.http.StrictJson;
import io.github.lunasaw.devicesimulator.v2.http.V2Exception;
import io.github.lunasaw.devicesimulator.v2.lab.PreviewService;
import io.github.lunasaw.devicesimulator.v2.runtime.*;
import io.github.lunasaw.devicesimulator.v2.store.StagedFileStore;
import io.github.lunasaw.devicesimulator.v2.store.V2FileStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class M3DevicePhysicalPreviewTest {

    @Test
    void deviceLifecycleRollbackBindingsNvrOnvifRtspFaultsPtzAndPreviewLease(@TempDir Path dir) throws Exception {
        OpenApiCatalog catalog = OpenApiCatalog.load();
        OpenApiSchemaValidator validator = new OpenApiSchemaValidator(catalog);
        V2FileStore store = new V2FileStore(dir);
        InstanceRuntime rt = new InstanceRuntime(store, "run-1", new Properties());
        PlanEngine plans = new PlanEngine("run-1");
        SettingsService settings = new SettingsService(store, rt, plans, c -> {});
        DeploymentPolicy policy = new DeploymentPolicy(new Properties());
        StagedFileStore files = new StagedFileStore(store);
        IdentityAllocator ids = new IdentityAllocator();
        ResourceRegistry ports = new ResourceRegistry(settings, policy);
        TemplateService templates = new TemplateService(store, rt, plans);
        SceneService scenes = new SceneService(store, rt, plans, settings, files);
        GroupService groups = new GroupService(store, rt, plans, scenes);

        AtomicBoolean failNextApply = new AtomicBoolean(false);
        AtomicBoolean failNvrSetup = new AtomicBoolean(true);
        DeviceProtocolGateway gateway = new DeviceProtocolGateway() {
            @Override public void startProtocol(String deviceId, String protocol, ObjectNode activeConfig, long gen) {
                if (failNextApply.getAndSet(false)) throw new IllegalStateException("simulated apply failure");
            }
            @Override public void stopProtocol(String deviceId, String protocol, long gen) {}
            @Override public RegistrationResult registerBinding(String deviceId, String bindingId, ObjectNode upper, long gen) {
                return new RegistrationResult("REGISTERED", "FRESH", null);
            }
            @Override public void unregisterBinding(String deviceId, String bindingId, long gen) {}
            @Override public List<ObjectNode> probeOnvifRtspSource(String nvrId, String channelId, String ipcId, long gen) {
                if (failNvrSetup.get()) {
                    return List.of(
                            StrictJson.obj().put("phase", "DISCOVERY").put("state", "SUCCEEDED"),
                            StrictJson.obj().put("phase", "AUTH").put("state", "SUCCEEDED"),
                            StrictJson.obj().put("phase", "PROFILE").put("state", "SUCCEEDED"),
                            StrictJson.obj().put("phase", "STREAM_URI").put("state", "SUCCEEDED"),
                            StrictJson.obj().put("phase", "SETUP").put("state", "FAILED"),
                            StrictJson.obj().put("phase", "FIRST_PACKET").put("state", "NOT_STARTED"),
                            StrictJson.obj().put("phase", "DECODE").put("state", "NOT_STARTED")
                    );
                }
                return List.of(
                        StrictJson.obj().put("phase", "SETUP").put("state", "SUCCEEDED"),
                        StrictJson.obj().put("phase", "FIRST_PACKET").put("state", "SUCCEEDED"),
                        StrictJson.obj().put("phase", "DECODE").put("state", "SUCCEEDED"));
            }
        };

        Instant[] now = {Instant.parse("2026-12-24T10:00:00Z")};
        Clock clock = new Clock() {
            @Override public java.time.ZoneId getZone() { return ZoneOffset.UTC; }
            @Override public Clock withZone(java.time.ZoneId zone) { return this; }
            @Override public Instant instant() { return now[0]; }
        };
        PreviewStreamGateway previewGw = new PreviewStreamGateway() {
            @Override public byte[] snapshotJpeg(String sceneId, String deviceId, String channelId) {
                return new byte[]{(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xD9};
            }
            @Override public StreamPayload openStream(String sceneId, ObjectNode previewInput) {
                if ("AUDIO".equals(previewInput.path("source").asText())) {
                    return new StreamPayload("audio/wav", null, "RIFFWAVE".getBytes(StandardCharsets.UTF_8));
                }
                return new StreamPayload("video/mp4", "avc1.42E01E", new byte[]{0, 0, 0, 24, 'f', 't', 'y', 'p'});
            }
        };

        DeviceService devices = new DeviceService(store, rt, plans, settings, templates, scenes, groups, ids, ports, gateway);
        PhysicalStateService physical = new PhysicalStateService(devices, files, clock);
        PreviewService previews = new PreviewService(scenes, devices, previewGw, clock);

        try (OperationEngine ops = new OperationEngine(store, rt.instanceId(), rt.runId())) {
            // 1. Quick create built-in ptz without planId (only EXECUTE)
            ObjectNode createBody = StrictJson.obj().put("templateId", "ptz").put("startNow", true);
            ObjectNode rcpt = devices.executeCreate(ops, "req-c1", "fp-c1", "S1", null, createBody);
            ObjectNode op = ops.awaitTerminal(rcpt.path("operationId").asText(), 3000);
            assertThat(op.path("state").asText()).isEqualTo("SUCCEEDED");
            String ipcId = op.path("deviceId").asText();
            ObjectNode ipc = devices.getDevice("S1", ipcId);
            assertThat(validator.validate(catalog.schema("DS2Device"), ipc)).isEmpty();
            assertThat(ipc.path("status").path("power").asText()).isEqualTo("ON");

            // 2. Duplicate uppers[].peerId rejected with 400 INVALID_INPUT
            ObjectNode dupPatch = StrictJson.obj().put("apply", "LATER");
            ObjectNode patchObj = dupPatch.putObject("patch");
            ArrayNode ups = patchObj.putArray("uppers");
            ups.add(StrictJson.obj().put("peerId", "P1"));
            ups.add(StrictJson.obj().put("peerId", "P1"));
            assertThatThrownBy(() -> devices.previewConfigure("S1", ipcId, 1L, dupPatch, "fp-dup"))
                    .isInstanceOf(V2Exception.class)
                    .extracting("httpStatus", "code").containsExactly(400, "INVALID_INPUT");

            // 3. Configure 2 uppers (P1, P2) -> bindingId stability + MANUAL_OFF isolation
            ObjectNode twoUp = StrictJson.obj().put("apply", "NOW");
            ArrayNode u2 = twoUp.putObject("patch").putArray("uppers");
            u2.add(StrictJson.obj().put("peerId", "P1"));
            u2.add(StrictJson.obj().put("peerId", "P2"));
            String pUp = devices.previewConfigure("S1", ipcId, 1L, twoUp, "fp-u2").path("planId").asText();
            ops.awaitTerminal(devices.executeConfigure(ops, "req-u2", "fp-u2", "S1", ipcId, 1L, pUp, twoUp).path("operationId").asText(), 3000);
            ObjectNode dAfterU2 = devices.getDevice("S1", ipcId);
            String b1Id = dAfterU2.path("status").path("bindings").get(0).path("bindingId").asText();
            String b2Id = dAfterU2.path("status").path("bindings").get(1).path("bindingId").asText();

            // Unregister B1 -> MANUAL_OFF while B2 stays REGISTERED
            ops.awaitTerminal(devices.registration(ops, "req-unreg", "fp-unreg", "S1", ipcId, b1Id,
                    StrictJson.obj().put("action", "UNREGISTER")).path("operationId").asText(), 3000);
            ObjectNode dAfterUnreg = devices.getDevice("S1", ipcId);
            assertThat(dAfterUnreg.path("status").path("bindings").get(0).path("state").asText()).isEqualTo("MANUAL_OFF");
            assertThat(dAfterUnreg.path("status").path("bindings").get(1).path("state").asText()).isEqualTo("REGISTERED");

            // 4. Review Focus #3: NOW config apply failure rolls back and bumps revision
            long curRev = dAfterUnreg.path("revision").asLong();
            ObjectNode nameChange = StrictJson.obj().put("apply", "NOW");
            nameChange.putObject("patch").put("name", "WillFail");
            String pFail = devices.previewConfigure("S1", ipcId, curRev, nameChange, "fp-fail").path("planId").asText();
            failNextApply.set(true);
            ObjectNode failOp = ops.awaitTerminal(devices.executeConfigure(ops, "req-fail", "fp-fail", "S1", ipcId, curRev, pFail, nameChange)
                    .path("operationId").asText(), 3000);
            assertThat(failOp.path("state").asText()).isEqualTo("FAILED");
            assertThat(failOp.path("effect").asText()).isEqualTo("ROLLED_BACK");
            ObjectNode dRolled = devices.getDevice("S1", ipcId);
            assertThat(dRolled.path("revision").asLong()).isGreaterThan(curRev);
            assertThat(dRolled.path("active").path("name").asText()).isNotEqualTo("WillFail");
            // Old revision gets 412 STALE_REVISION
            assertThatThrownBy(() -> devices.previewConfigure("S1", ipcId, curRev, nameChange, "fp-stale"))
                    .isInstanceOf(V2Exception.class)
                    .extracting("httpStatus", "code").containsExactly(412, "STALE_REVISION");

            // 5. POWER_LOSS fault blocks power START with 409 BUSY pointing to faultId
            ObjectNode faultBody = StrictJson.obj();
            faultBody.set("target", StrictJson.obj().put("scope", "DEVICE"));
            faultBody.set("rule", StrictJson.obj().put("type", "POWER_LOSS").set("schedule", StrictJson.obj().put("mode", "MANUAL")));
            String fPlan = physical.previewInjectFault("S1", ipcId, faultBody, "fp-f1").path("planId").asText();
            ObjectNode fOp = ops.awaitTerminal(physical.executeInjectFault(ops, "req-f1", "fp-f1", "S1", ipcId, fPlan, faultBody)
                    .path("operationId").asText(), 3000);
            String faultId = fOp.path("faultId").asText();
            assertThatThrownBy(() -> devices.power(ops, "req-pstart", "fp-pstart", "S1", ipcId, "START"))
                    .isInstanceOf(V2Exception.class)
                    .extracting("httpStatus", "code").containsExactly(409, "BUSY");
            ops.awaitTerminal(physical.recoverFault(ops, "req-frec", "fp-frec", "S1", ipcId, faultId)
                    .path("operationId").asText(), 3000);
            ops.awaitTerminal(devices.power(ops, "req-pstart-ok", "fp-pstart-ok", "S1", ipcId, "START")
                    .path("operationId").asText(), 3000);

            // 6. PTZ preset + Alarm deliveries + Recording segments minus gaps
            ops.awaitTerminal(physical.ptz(ops, "req-ptz1", "fp-ptz1", "S1", ipcId, "C1",
                    StrictJson.obj().set("command", StrictJson.obj().put("action", "GOTO")
                            .set("pose", StrictJson.obj().put("panDeg", 45.0).put("tiltDeg", 15.0).put("zoom", 2.0))))
                    .path("operationId").asText(), 3000);
            ObjectNode chState = devices.getChannel("S1", ipcId, "C1");
            assertThat(validator.validate(catalog.schema("DS2ChannelState"), chState)).isEmpty();
            assertThat(chState.path("ptz").path("pose").path("panDeg").asDouble()).isEqualTo(45.0);

            ObjectNode alOp = ops.awaitTerminal(physical.alarm(ops, "req-al1", "fp-al1", "S1", ipcId, "C1",
                    StrictJson.obj().put("action", "TRIGGER").put("type", "MOTION")).path("operationId").asText(), 3000);
            assertThat(alOp.path("alarmId").asText()).isNotBlank();
            var alarms = physical.listAlarms("S1", ipcId, "C1");
            assertThat(alarms).hasSize(1);
            assertThat(validator.validate(catalog.schema("DS2Alarm"), alarms.get(0))).isEmpty();

            var segs = physical.segments("S1", ipcId, "C1", "2026-12-23T08:00:00Z", "2026-12-23T12:00:00Z");
            assertThat(segs).hasSize(1);
            assertThat(validator.validate(catalog.schema("DS2Segment"), segs.get(0))).isEmpty();

            // 7. Review Focus #4 (NVR): ONVIF_RTSP source failure exposes sourceStages, never falls back to BUILTIN
            ObjectNode nvrBody = StrictJson.obj().put("templateId", "nvr-4").put("startNow", true);
            ObjectNode nvrOv = nvrBody.putObject("overrides");
            ArrayNode nvrChs = nvrOv.putArray("channels");
            ObjectNode c1 = StrictJson.obj().put("channelId", "C1").put("name", "RTSP-IPC").put("enabled", true);
            c1.set("source", StrictJson.obj().put("type", "IPC").put("ipcId", ipcId).put("access", "ONVIF_RTSP"));
            nvrChs.add(c1);
            String nvrPlan = devices.previewCreate("S1", nvrBody, "fp-nvr").path("planId").asText();
            ObjectNode nvrOp = ops.awaitTerminal(devices.executeCreate(ops, "req-nvr", "fp-nvr", "S1", nvrPlan, nvrBody)
                    .path("operationId").asText(), 3000);
            String nvrId = nvrOp.path("deviceId").asText();
            ObjectNode nvrCh1 = devices.getChannel("S1", nvrId, "C1");
            assertThat(nvrCh1.path("online").asBoolean()).isFalse();
            assertThat(nvrCh1.path("sourceStages")).anySatisfy(st -> {
                assertThat(st.path("phase").asText()).isEqualTo("SETUP");
                assertThat(st.path("state").asText()).isEqualTo("FAILED");
            });

            // Delete IPC referenced by NVR -> preview non-executable
            ObjectNode delIpcBody = StrictJson.obj().put("confirm", "DELETE");
            ObjectNode delIpcPlan = devices.previewDelete("S1", ipcId, devices.getDevice("S1", ipcId).path("revision").asLong(), delIpcBody, "fp-delipc");
            assertThat(delIpcPlan.path("executable").asBoolean()).isFalse();

            // 8. Review Focus #4 (Preview): viewId ownership (403) + TTL expiry (410) + fMP4 codec header
            ObjectNode pvInput = StrictJson.obj().put("viewId", "V1");
            pvInput.set("input", StrictJson.obj().put("source", "LOCAL").put("deviceId", ipcId).put("channelId", "C1"));
            ObjectNode pvOp = ops.awaitTerminal(previews.openPreview(ops, "req-pv1", "fp-pv1", "S1", pvInput)
                    .path("operationId").asText(), 3000);
            String pvId = pvOp.path("previewId").asText();
            ObjectNode pvDoc = previews.getPreview("S1", pvId, "V1");
            assertThat(validator.validate(catalog.schema("DS2Preview"), pvDoc)).isEmpty();

            // Wrong viewId -> 403 TARGET_DENIED
            assertThatThrownBy(() -> previews.readContent("S1", pvId, "V-other"))
                    .isInstanceOf(V2Exception.class)
                    .extracting("httpStatus", "code").containsExactly(403, "TARGET_DENIED");

            // Correct viewId -> fMP4 + X-DS-Media-Codec
            var payload = previews.readContent("S1", pvId, "V1");
            assertThat(payload.contentType()).isEqualTo("video/mp4");
            assertThat(payload.codecHeader()).isEqualTo("avc1.42E01E");

            // Expire after 31s -> 410 EXPIRED
            now[0] = now[0].plus(Duration.ofSeconds(31));
            assertThatThrownBy(() -> previews.readContent("S1", pvId, "V1"))
                    .isInstanceOf(V2Exception.class)
                    .extracting("httpStatus", "code").containsExactly(410, "EXPIRED");
        }
    }
}
