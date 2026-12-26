package io.github.lunasaw.devicesimulator.v2.lab;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.devicesimulator.v2.adapter.DeviceProtocolGateway;
import io.github.lunasaw.devicesimulator.v2.adapter.MediaSessionGateway;
import io.github.lunasaw.devicesimulator.v2.adapter.PeerProtocolGateway;
import io.github.lunasaw.devicesimulator.v2.adapter.PreviewStreamGateway;
import io.github.lunasaw.devicesimulator.v2.domain.*;
import io.github.lunasaw.devicesimulator.v2.engine.OperationEngine;
import io.github.lunasaw.devicesimulator.v2.engine.PlanEngine;
import io.github.lunasaw.devicesimulator.v2.http.*;
import io.github.lunasaw.devicesimulator.v2.peer.PeerService;
import io.github.lunasaw.devicesimulator.v2.runtime.*;
import io.github.lunasaw.devicesimulator.v2.store.StagedFileStore;
import io.github.lunasaw.devicesimulator.v2.store.V2FileStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Clock;
import java.util.List;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class M5LabSessionTimelineCaptureTest {

    @Test
    void labsQueriesMediaStagesTimelineSubscriptionsAndCaptureExtractConformToSchema(@TempDir Path dir) throws Exception {
        OpenApiCatalog catalog = OpenApiCatalog.load();
        OpenApiSchemaValidator validator = new OpenApiSchemaValidator(catalog);
        V2FileStore store = new V2FileStore(dir);
        Properties props = new Properties();
        props.setProperty("gb.voglander.host", "127.0.0.1");
        props.setProperty("gb.voglander.port", "5060");
        props.setProperty("gb.voglander.diagnosticViewUrl", "https://voglander.local/diag");
        props.setProperty("gb.voglander.embedSupport", "SUPPORTED");

        InstanceRuntime rt = new InstanceRuntime(store, "run-1", props);
        PlanEngine plans = new PlanEngine("run-1");
        CursorCodec cursors = new CursorCodec();
        SettingsService settings = new SettingsService(store, rt, plans, c -> {});
        DeploymentPolicy policy = new DeploymentPolicy(props);
        StagedFileStore files = new StagedFileStore(store);
        IdentityAllocator ids = new IdentityAllocator();
        ResourceRegistry ports = new ResourceRegistry(settings, policy);
        TemplateService templates = new TemplateService(store, rt, plans);
        SceneService scenes = new SceneService(store, rt, plans, settings, files);
        GroupService groups = new GroupService(store, rt, plans, scenes);
        DeviceService devices = new DeviceService(store, rt, plans, settings, templates, scenes, groups, ids, ports,
                DeviceProtocolGateway.defaultLocalGateway());
        PhysicalStateService physical = new PhysicalStateService(devices, files, Clock.systemUTC());
        physical.setPlanEngine(plans);
        PreviewService previews = new PreviewService(scenes, devices, PreviewStreamGateway.defaultSyntheticGateway(), Clock.systemUTC());
        PeerService peers = new PeerService(store, rt, plans, settings, policy, scenes, devices, ports,
                new InProcessController(devices, physical));

        TimelineService timeline = new TimelineService(rt.runId(), scenes);
        // Media gateway simulating observable timeout vs unobservable vs normal decode
        String[] mode = {"TIMEOUT"};
        MediaSessionGateway mediaGw = (sessionId, protocol, mediaInput, observationMs, receiverObservable) -> {
            if ("TIMEOUT".equals(mode[0])) {
                return MediaSessionGateway.Observation.firstPacketTimeout(10, 14000, observationMs);
            } else if ("UNCONFIRMED".equals(mode[0])) {
                return MediaSessionGateway.Observation.receiverUnobservable(10, 14000);
            }
            return MediaSessionGateway.Observation.decoded(25, 35000, 25, 35000, 12);
        };
        LabService labs = new LabService(rt, plans, scenes, devices, physical, peers, previews, timeline, files, mediaGw);

        try (OperationEngine ops = new OperationEngine(store, rt.instanceId(), rt.runId())) {
            // 1. Empty scene timeline returns earliestSeq=0, lastSeq=0, nextAfter=0, omitting fromTime/toTime
            ObjectNode emptyTl = timeline.query("S1", 0L, 50, null, null, null, null, null, 0);
            assertThat(validator.validate(catalog.schema("DS2EventPage"), emptyTl)).isEmpty();
            assertThat(emptyTl.path("earliestSeq").asLong()).isZero();
            assertThat(emptyTl.has("fromTime")).isFalse();

            // Setup IPC + local GB_UPPER + external GB_UPPER
            String ipcId = devices.createDeviceDirectly("S1", StrictJson.obj().put("templateId", "ptz").put("startNow", true), null);
            String upId = peers.createPeerDirectly("S1", StrictJson.obj().put("name", "本地上级").put("source", "LOCAL").put("role", "GB_UPPER"), true);
            String extId = peers.createPeerDirectly("S1", StrictJson.obj().put("name", "外部平台").put("source", "EXTERNAL")
                    .put("role", "GB_UPPER").put("targetRef", "voglander"), false);

            ObjectNode binding = StrictJson.obj();
            binding.putArray("uppers").addObject().put("peerId", upId);
            devices.patchDeviceDirectly("S1", ipcId, binding, "NOW");
            assertThat(devices.hasRegisteredUpper("S1", ipcId, upId)).isTrue();

            // 2. Open lab + reuse same view/pair + start capture
            ObjectNode openBody = StrictJson.obj().put("viewId", "V1");
            ObjectNode pair = openBody.putObject("pair").put("protocol", "GB28181").put("channelId", "C1");
            pair.set("initiator", StrictJson.obj().put("kind", "DEVICE").put("id", ipcId).put("sceneId", "S1"));
            pair.set("responder", StrictJson.obj().put("kind", "PEER").put("id", upId).put("sceneId", "S1"));
            ObjectNode labOp = ops.awaitTerminal(labs.openLab(ops, "req-l1", "fp-l1", "S1", openBody).path("operationId").asText(), 3000);
            String labId = labOp.path("labId").asText();
            ObjectNode labDoc = labs.getLab("S1", labId);
            assertThat(validator.validate(catalog.schema("DS2Lab"), labDoc)).isEmpty();

            // labExternalView rejected on local pair
            assertThatThrownBy(() -> labs.externalView(ops, "req-evbad", "fp-evbad", "S1", labId,
                    StrictJson.obj().put("viewId", "V1").put("state", "EXPIRED")))
                    .isInstanceOf(V2Exception.class)
                    .extracting("httpStatus", "code").containsExactly(422, "ROLE_MISMATCH");

            // External pair accepts labExternalView and exposes diagnosticViewUrl
            ObjectNode extLabBody = StrictJson.obj().put("viewId", "V2");
            ObjectNode extPair = extLabBody.putObject("pair").put("protocol", "GB28181").put("channelId", "C1");
            extPair.set("initiator", StrictJson.obj().put("kind", "DEVICE").put("id", ipcId).put("sceneId", "S1"));
            extPair.set("responder", StrictJson.obj().put("kind", "PEER").put("id", extId).put("sceneId", "S1"));
            String extLabId = ops.awaitTerminal(labs.openLab(ops, "req-l2", "fp-l2", "S1", extLabBody).path("operationId").asText(), 3000)
                    .path("labId").asText();
            assertThat(labs.getLab("S1", extLabId).path("externalViewUrl").asText()).isEqualTo("https://voglander.local/diag");
            ops.awaitTerminal(labs.externalView(ops, "req-evok", "fp-evok", "S1", extLabId,
                    StrictJson.obj().put("viewId", "V2").put("state", "EXPIRED")).path("operationId").asText(), 3000);
            assertThat(labs.getLab("S1", extLabId).path("externalView").asText()).isEqualTo("EXPIRED");

            // 3. Start capture, run query + play (TIMEOUT) + stopSession + stopCapture + read-only extract
            String capId = ops.awaitTerminal(labs.startCapture(ops, "req-cap1", "fp-cap1", "S1", labId,
                    StrictJson.obj().put("viewId", "V1")).path("operationId").asText(), 3000).path("captureId").asText();

            ObjectNode qOp = ops.awaitTerminal(labs.query(ops, "req-q1", "fp-q1", "S1", labId,
                    StrictJson.obj().put("type", "CATALOG")).path("operationId").asText(), 3000);
            ObjectNode qRes = labs.getQueryResult("S1", labId, qOp.path("operationId").asText(), cursors, "fh", 50, null);
            assertThat(validator.validate(catalog.schema("DS2QueryResult"), qRes)).isEmpty();
            assertThat(qRes.path("entries")).hasSize(1);

            // Play -> FIRST_PACKET TIMEOUT
            ObjectNode playBody = StrictJson.obj().put("observationMs", 3000).put("transport", "UDP");
            playBody.set("media", StrictJson.obj().put("type", "LIVE").put("stream", "MAIN"));
            ObjectNode playOp = ops.awaitTerminal(labs.play(ops, "req-play1", "fp-play1", "S1", labId, playBody).path("operationId").asText(), 3000);
            String m1Id = playOp.path("sessionId").asText();
            ObjectNode m1 = labs.getSession("S1", m1Id);
            assertThat(validator.validate(catalog.schema("DS2Session"), m1)).isEmpty();
            assertThat(m1.path("stages")).anySatisfy(s -> {
                assertThat(s.path("phase").asText()).isEqualTo("FIRST_PACKET");
                assertThat(s.path("state").asText()).isEqualTo("TIMEOUT");
            });

            // Play -> receiver UNCONFIRMED omits receiver counters
            mode[0] = "UNCONFIRMED";
            String m2Id = ops.awaitTerminal(labs.play(ops, "req-play2", "fp-play2", "S1", labId, playBody).path("operationId").asText(), 3000)
                    .path("sessionId").asText();
            ObjectNode m2 = labs.getSession("S1", m2Id);
            assertThat(validator.validate(catalog.schema("DS2Session"), m2)).isEmpty();
            assertThat(m2.has("receiver")).isFalse();

            // Stop M1 preserves timeout evidence and records cleanup
            ops.awaitTerminal(labs.stopSession(ops, "req-stop1", "fp-stop1", "S1", m1Id).path("operationId").asText(), 3000);
            ObjectNode m1After = labs.getSession("S1", m1Id);
            assertThat(m1After.path("state").asText()).isEqualTo("RELEASED");
            assertThat(m1After.path("cleanup").path("local").asText()).isEqualTo("RELEASED");

            // Stop capture (contract body carries only action=STOP) + read-only extract conforms to DS2Extract
            ObjectNode stopCapBody = StrictJson.obj().put("action", "STOP");
            assertThat(validator.validate(catalog.operation("stopCapture").requestBodySchema(), stopCapBody)).isEmpty();
            ops.awaitTerminal(labs.stopCapture(ops, "req-capstop", "fp-capstop", "S1", labId, capId,
                    stopCapBody).path("operationId").asText(), 3000);
            ObjectNode capDoc = labs.getCapture("S1", labId, capId);
            assertThat(capDoc.path("state").asText()).isEqualTo("STOPPED");
            assertThat(validator.validate(catalog.schema("DS2Capture"), capDoc)).isEmpty();
            assertThat(capDoc.path("operationCount").asInt()).isGreaterThanOrEqualTo(3);

            ObjectNode extracted = labs.extract("S1", labId, StrictJson.obj().put("scope", "CAPTURE").put("captureId", capId));
            assertThat(validator.validate(catalog.schema("DS2Extract"), extracted)).isEmpty();
            assertThat(extracted.path("steps")).isNotEmpty();

            // 4. Subscription + notifications mutual exclusion check
            ObjectNode subOp = ops.awaitTerminal(labs.subscribe(ops, "req-sub1", "fp-sub1", "S1", labId,
                    StrictJson.obj().put("type", "ALARM").put("expiresSeconds", 300)).path("operationId").asText(), 3000);
            String subId = subOp.path("subscriptionId").asText();
            assertThat(labs.listSubscriptions("S1", labId, null)).hasSize(1);
            assertThatThrownBy(() -> labs.listNotifications("S1", subId, 0L, "cur_1", 50, cursors, "fh"))
                    .isInstanceOf(V2Exception.class)
                    .extracting("httpStatus", "code").containsExactly(400, "INVALID_INPUT");

            // 5. Close lab releases view previews without stopping active session M2
            ops.awaitTerminal(labs.closeLab(ops, "req-closelab", "fp-closelab", "S1", labId,
                    StrictJson.obj().put("viewId", "V1")).path("operationId").asText(), 3000);
            assertThat(labs.getSession("S1", m2Id).path("state").asText()).isEqualTo("ACTIVE");

            // 6. quickPair accepts the contract body (target + role) and opens a device/peer lab tab
            ObjectNode qpBody = StrictJson.obj().put("protocol", "GB28181").put("role", "GB_UPPER").put("viewId", "V3");
            qpBody.set("target", StrictJson.obj().put("kind", "CHANNEL").put("id", "C1").put("sceneId", "S1").put("deviceId", ipcId));
            assertThat(validator.validate(catalog.operation("quickPair").requestBodySchema(), qpBody)).isEmpty();
            ObjectNode qpOp = ops.awaitTerminal(labs.quickPair(ops, "req-qp1", "fp-qp1", "S1", qpBody).path("operationId").asText(), 3000);
            assertThat(qpOp.path("state").asText()).isEqualTo("SUCCEEDED");
            ObjectNode qpLab = labs.getLab("S1", qpOp.path("labId").asText());
            assertThat(validator.validate(catalog.schema("DS2Lab"), qpLab)).isEmpty();
            assertThat(qpLab.path("viewId").asText()).isEqualTo("V3");
            assertThat(qpLab.path("pair").path("channelId").asText()).isEqualTo("C1");
            assertThat(qpLab.path("pair").path("initiator").path("id").asText()).isEqualTo(ipcId);
            assertThat(qpLab.path("pair").path("responder").path("kind").asText()).isEqualTo("PEER");

            // quickPair keeps the explicitly selected channel on a DEVICE target; a role that cannot face a device is rejected
            ObjectNode qpDevBody = StrictJson.obj().put("protocol", "GB28181").put("role", "GB_UPPER").put("viewId", "V4");
            qpDevBody.set("target", StrictJson.obj().put("kind", "DEVICE").put("id", ipcId).put("sceneId", "S1").put("channelId", "C1"));
            assertThat(validator.validate(catalog.operation("quickPair").requestBodySchema(), qpDevBody)).isEmpty();
            ObjectNode qpDevOp = ops.awaitTerminal(labs.quickPair(ops, "req-qp2", "fp-qp2", "S1", qpDevBody).path("operationId").asText(), 3000);
            assertThat(labs.getLab("S1", qpDevOp.path("labId").asText()).path("pair").path("channelId").asText()).isEqualTo("C1");
            ObjectNode qpBadRole = qpDevBody.deepCopy().put("role", "ONVIF_CLIENT");
            assertThatThrownBy(() -> labs.quickPair(ops, "req-qp3", "fp-qp3", "S1", qpBadRole))
                    .isInstanceOf(V2Exception.class)
                    .extracting("httpStatus", "code").containsExactly(422, "ROLE_MISMATCH");

            // 7. remotePtz takes the command object itself as the request body
            ObjectNode rptz = StrictJson.obj().put("action", "SAVE_PRESET").put("presetId", "p1").put("name", "门口");
            assertThat(validator.validate(catalog.operation("remotePtz").requestBodySchema(), rptz)).isEmpty();
            ObjectNode rptzOp = ops.awaitTerminal(labs.remotePtz(ops, "req-rptz", "fp-rptz", "S1", qpOp.path("labId").asText(), rptz)
                    .path("operationId").asText(), 3000);
            assertThat(rptzOp.path("state").asText()).isEqualTo("SUCCEEDED");

            // 8. AC-54: external manual step records MANUAL/UNCONFIRMED and redacts platform credentials
            //    (unquoted, quoted, escaped JSON, Cookie, api_key/api-key, pwd, Digest/Token auth, URL creds, Chinese)
            //    across timeline, extract, and raw exported JSON file bytes while keeping ordinary fields intact.
            String[] fakeSecrets = {
                    "FakePass987", "FakeBearerTok654", "FakeUrlCred321", "FakeNestedTok111",
                    "FakeDoubleQ222", "FakeSingleQ333", "FakeSpacedTok444", "FakeEscJson555",
                    "FakeApiKey666", "FakeApiDash777", "FakePwd888", "FakeJsession999",
                    "FakeCookieCustom000", "FakeDigestRespAAA", "FakeDigestNonceBBB",
                    "FakeAuthTokenCCC", "FakeCnPwdDDD"
            };
            String noteText = "核对 deviceId=D1 bypass=true "
                    + "https://admin:FakeUrlCred321@voglander.local/diag "
                    + "password=FakePass987 password=\"FakeDoubleQ222\" secret='FakeSingleQ333' "
                    + "token: \"FakeSpacedTok444\" token=FakeNestedTok111 "
                    + "{\\\"password\\\":\\\"FakeEscJson555\\\"} "
                    + "api_key=FakeApiKey666 api-key=FakeApiDash777 pwd=FakePwd888 密码：FakeCnPwdDDD "
                    + "Authorization: Bearer FakeBearerTok654; "
                    + "Authorization: Digest username=\"admin\", nonce=\"FakeDigestNonceBBB\", response=\"FakeDigestRespAAA\"; "
                    + "Authorization: Token FakeAuthTokenCCC; "
                    + "Cookie: JSESSIONID=FakeJsession999; custom=FakeCookieCustom000";
            ObjectNode noteBody = StrictJson.obj()
                    .put("viewId", "V2")
                    .put("intent", "VERIFY_RESULT")
                    .put("note", noteText);
            ObjectNode noteOp = ops.awaitTerminal(labs.noteManualStep(ops, "req-note-sec", "fp-note-sec",
                    "S1", extLabId, noteBody).path("operationId").asText(), 3000);
            assertThat(noteOp.path("state").asText()).isEqualTo("SUCCEEDED");

            String tlJson = timeline.query("S1", 0L, 200, extLabId, null, null, null, true, 0).toString();
            assertThat(tlJson).doesNotContain(fakeSecrets);

            ObjectNode extExtract = labs.extract("S1", extLabId, StrictJson.obj().put("scope", "ALL"));
            assertThat(validator.validate(catalog.schema("DS2Extract"), extExtract)).isEmpty();
            String extExtractJson = extExtract.toString();
            assertThat(extExtractJson)
                    .contains("\"owner\":\"MANUAL\"")
                    .contains("\"UNCONFIRMED\"")
                    .contains("deviceId=D1")
                    .contains("bypass=true")
                    .contains("***")
                    .doesNotContain(fakeSecrets);

            ObjectNode expOp = ops.awaitTerminal(labs.exportHistory(ops, "req-exp-sec", "fp-exp-sec",
                    "S1", extLabId, StrictJson.obj().put("scope", "ALL")).path("operationId").asText(), 3000);
            assertThat(expOp.path("state").asText()).isEqualTo("SUCCEEDED");
            String expFileId = expOp.path("fileId").asText();
            String exportedRaw = new String(
                    java.util.Base64.getDecoder().decode(files.readExport(expFileId).path("contentBase64").asText()),
                    java.nio.charset.StandardCharsets.UTF_8);
            assertThat(exportedRaw)
                    .contains("\"owner\":\"MANUAL\"")
                    .contains("deviceId=D1")
                    .contains("bypass=true")
                    .contains("***")
                    .doesNotContain(fakeSecrets);
            assertThat(devices.getDevice("S1", ipcId).path("status").path("power").asText()).isEqualTo("ON");
        }
    }

    /** Explicit isolated protocol dependency. No response is synthesized by the lab service. */
    private static final class InProcessController implements PeerProtocolGateway {
        private final DeviceService devices;
        private final PhysicalStateService physical;
        private final java.util.Set<String> started = java.util.concurrent.ConcurrentHashMap.newKeySet();
        private final java.util.Set<String> subscriptions = java.util.concurrent.ConcurrentHashMap.newKeySet();

        InProcessController(DeviceService devices, PhysicalStateService physical) {
            this.devices = devices;
            this.physical = physical;
        }

        @Override public void startPeer(String id, String role, ObjectNode config, long generation) {
            if ("GB_UPPER".equals(role)) started.add(id);
        }
        @Override public void stopPeer(String id, String role, long generation) { started.remove(id); }
        @Override public DeviceProtocolGateway.RegistrationResult registerLowerBinding(String id, String binding,
                ObjectNode upper, long generation) { throw new AssertionError("unexpected lower registration"); }
        @Override public void unregisterLowerBinding(String id, String binding, long generation) {}
        @Override public List<ObjectNode> discoverOnvif(String id, String targetRef, int timeoutMs) {
            throw new AssertionError("unexpected discovery");
        }

        @Override public QueryOutcome queryPeerDetailed(String scene, String upper, String id, String channel,
                                                        String protocol, String query, ObjectNode body) {
            if (!started.contains(upper) || !devices.hasRegisteredUpper(scene, id, upper)
                    || !"CATALOG".equals(query) || !"GB28181".equals(protocol)) return null;
            var entries = devices.grantedChannelsForPeer(scene, id, upper).stream().map(row -> {
                String key = row.path("channelId").asText();
                ObjectNode entry = StrictJson.obj().put("name", key).put("sharedCode", row.path("gbId").asText());
                entry.putObject("target").put("kind", "CHANNEL").put("sceneId", scene).put("deviceId", id).put("id", key);
                return entry;
            }).toList();
            return QueryOutcome.ok(entries);
        }

        @Override public boolean sendRemotePtz(String scene, String upper, String id, String channel,
                                               String protocol, ObjectNode command) {
            if (!started.contains(upper) || !devices.isChannelGrantedToPeer(scene, id, upper, channel)) return false;
            physical.applyPtzCommand(scene, id, channel, command);
            return true;
        }

        @Override public SubscriptionHandle subscribeGb(String scene, String upper, String id, String type, int seconds) {
            if (!started.contains(upper) || !devices.hasRegisteredUpper(scene, id, upper)) return null;
            String ref = upper + "-" + id + "-" + type;
            return subscriptions.add(ref) ? new SubscriptionHandle(ref, null, null, null) : null;
        }
        @Override public boolean unsubscribeGb(String upper, String id, String ref) { return subscriptions.remove(ref); }
    }
}
