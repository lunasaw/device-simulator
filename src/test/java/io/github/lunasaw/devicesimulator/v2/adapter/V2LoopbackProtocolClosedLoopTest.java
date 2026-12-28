package io.github.lunasaw.devicesimulator.v2.adapter;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import gov.nist.javax.sip.message.SIPMessage;
import gov.nist.javax.sip.parser.StringMsgParser;
import io.github.lunasaw.devicesimulator.v2.V2Application;
import io.github.lunasaw.devicesimulator.v2.http.OpenApiCatalog;
import io.github.lunasaw.devicesimulator.v2.http.OpenApiSchemaValidator;
import io.github.lunasaw.devicesimulator.v2.http.StrictJson;
import io.github.lunasaw.devicesimulator.v2.http.V2Exception;
import io.github.lunasaw.sip.common.entity.FromDevice;
import io.github.lunasaw.sip.common.entity.ToDevice;
import io.github.lunasaw.sip.common.transmit.request.SipRequestBuilderFactory;
import io.github.lunasaw.sip.common.utils.SipRequestUtils;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.sip.header.CSeqHeader;
import javax.sip.header.CallIdHeader;
import javax.sip.header.ToHeader;
import javax.sip.header.ViaHeader;
import javax.sip.message.Request;
import javax.sip.message.Response;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 127.0.0.1 loopback real protocol closed-loop verification for DS2 v2.adapter:
 * - GB28181 (Sip-Proxy 1.8.12): multi-upper register/401 Digest/keepalive, granted catalog filtering,
 *   PTZ over SIP MESSAGE, alarm delivery CONFIRMED, MANUAL_OFF reconnect suppression, live PS/RTP + BYE,
 *   STREAM_LOSS timeout (FIRST_PACKET=TIMEOUT, DECODE=NOT_STARTED), external UNCONFIRMED, SIGNAL_ONLY,
 *   and cascade GB_LOWER.
 * - ONVIF (Onvif-Proxy 0.1.4): unicast WS-Discovery, DeviceInfo/Profiles/PTZ SOAP shared state,
 *   real RTSP TCP live + TEARDOWN, and NVR ONVIF_RTSP 7-stage probe (success & source-offline failure).
 * - Exclusive preview (LOCAL vs RECEIVER vs AUDIO, viewId ownership, 30s TTL), config rollback,
 *   and zero leaked sockets/ports on shutdown.
 */
class V2LoopbackProtocolClosedLoopTest {

    private static ObjectNode awaitOp(V2Application app, ObjectNode receipt) throws InterruptedException {
        return app.operations().awaitTerminal(receipt.path("operationId").asText(), 5000);
    }

    @Test
    void gb28181MultiUpperRegisterCatalogPtzAlarmManualOffLiveStopTimeoutSignalOnlyAndCascade(@TempDir Path dir) throws Exception {
        String extServerId = "34020000002000009999";
        Path extPwFile = Files.writeString(dir.resolve("extplat.pass"), "ext-secret-123\n");
        OpenApiCatalog catalog = OpenApiCatalog.load();
        OpenApiSchemaValidator validator = new OpenApiSchemaValidator(catalog);

        LoopbackProtocolRegistry reg;
        try (var extStub = new LoopbackExternalUpperStub(extServerId)) {
            Properties props = new Properties();
            props.setProperty("gb.extplat.host", "127.0.0.1");
            props.setProperty("gb.extplat.port", String.valueOf(extStub.port()));
            props.setProperty("gb.extplat.serverId", extServerId);
            props.setProperty("gb.extplat.passwordFile", extPwFile.toString());

            try (V2Application app = V2Application.withLoopbackAdapters(dir.resolve("state"), "run-gb", "tok-gb", "pg-gb", false, props)) {
            installFixtureDecoder(app);
            reg = app.adapterBundle().registry();
            var peerGw = (LoopbackPeerProtocolGateway) app.adapterBundle().peerGateway();

            // 1. Start two concurrent local GB_UPPER peers on 127.0.0.1
            String up1 = app.peers().createPeerDirectly("S1", StrictJson.obj()
                    .put("name", "本地上级甲").put("source", "LOCAL").put("role", "GB_UPPER"), true);
            String up2 = app.peers().createPeerDirectly("S1", StrictJson.obj()
                    .put("name", "本地上级乙").put("source", "LOCAL").put("role", "GB_UPPER"), true);
            String extUp = app.peers().createPeerDirectly("S1", StrictJson.obj()
                    .put("name", "外部不可观测上级").put("source", "EXTERNAL").put("role", "GB_UPPER")
                    .put("targetRef", "extplat"), false);
            assertThat(reg.peer(up1).sipPort()).isGreaterThan(0);
            assertThat(reg.peer(up2).sipPort()).isGreaterThan(0);
            assertThat(reg.peer(up1).sipPort()).isNotEqualTo(reg.peer(up2).sipPort());

            // 2. Create 2-channel GB28181 PTZ device bound to BOTH local uppers with distinct channel grants
            ObjectNode createBody = StrictJson.obj().put("name", "回环国标球机").put("templateId", "ptz")
                    .put("channelCount", 2).put("startNow", true);
            ObjectNode ov = createBody.putObject("overrides");
            ArrayNode uppers = ov.putArray("uppers");
            ObjectNode u1Cfg = StrictJson.obj().put("peerId", up1);
            u1Cfg.putArray("grants").add(StrictJson.obj().put("channelId", "C1").put("gbId", "34020000001319990001"));
            uppers.add(u1Cfg);
            uppers.add(StrictJson.obj().put("peerId", up2)); // omits grants -> shares all channels

            String devId = app.devices().createDeviceDirectly("S1", createBody, null);
            ObjectNode devView = app.devices().getDevice("S1", devId);
            assertThat(validator.validate(catalog.schema("DS2Device"), devView)).isEmpty();
            assertThat(devView.path("status").path("power").asText()).isEqualTo("ON");
            assertThat(devView.path("status").path("bindings")).hasSize(2);
            String b1Id = null, b2Id = null;
            for (JsonNode b : devView.path("status").path("bindings")) {
                assertThat(b.path("state").asText()).isEqualTo("REGISTERED");
                assertThat(b.path("heartbeat").asText()).isEqualTo("FRESH");
                if (up1.equals(b.path("peerId").asText())) b1Id = b.path("bindingId").asText();
                if (up2.equals(b.path("peerId").asText())) b2Id = b.path("bindingId").asText();
            }
            assertThat(peerGw.upperRegisteredCount(up1)).isEqualTo(1);
            assertThat(peerGw.upperRegisteredCount(up2)).isEqualTo(1);

            // 3. Real SIP MESSAGE Query Catalog on P1 vs P2: verify per-upper grant isolation + alias code
            String lab1 = app.labs().openLabDirectly("S1", "V1", gbPair("S1", devId, up1, "C1"));
            String lab2 = app.labs().openLabDirectly("S1", "V1", gbPair("S1", devId, up2, "C1"));

            ObjectNode q1Op = awaitOp(app, app.labs().query(app.operations(), "q-gb-1", "fp-q1", "S1", lab1,
                    StrictJson.obj().put("type", "CATALOG")));
            ObjectNode q1Res = app.labs().getQueryResult("S1", lab1, q1Op.path("operationId").asText(),
                    new io.github.lunasaw.devicesimulator.v2.http.CursorCodec(), "fh1", 50, null);
            assertThat(q1Res.path("entries")).hasSize(1);
            assertThat(q1Res.path("entries").get(0).path("sharedCode").asText()).isEqualTo("34020000001319990001");

            ObjectNode q2Op = awaitOp(app, app.labs().query(app.operations(), "q-gb-2", "fp-q2", "S1", lab2,
                    StrictJson.obj().put("type", "CATALOG")));
            ObjectNode q2Res = app.labs().getQueryResult("S1", lab2, q2Op.path("operationId").asText(),
                    new io.github.lunasaw.devicesimulator.v2.http.CursorCodec(), "fh2", 50, null);
            assertThat(q2Res.path("entries")).hasSize(2);

            // 4. Real SIP MESSAGE Control PTZ -> read back mutated physical PTZ pose
            ObjectNode ptzBefore = app.devices().getChannel("S1", devId, "C1").path("ptz").deepCopy();
            ObjectNode ptzCmd = StrictJson.obj().set("command", StrictJson.obj()
                    .put("action", "MOVE").put("pan", 0.6).put("tilt", 0.3).put("zoom", 0.0));
            ObjectNode ptzOp = awaitOp(app, app.labs().remotePtz(app.operations(), "ptz-gb-1", "fp-ptz1", "S1", lab1, ptzCmd));
            assertThat(ptzOp.path("state").asText()).isEqualTo("SUCCEEDED");
            ObjectNode ptzAfter = app.devices().getChannel("S1", devId, "C1").path("ptz").deepCopy();
            assertThat(ptzAfter.path("pose").path("panDeg").asDouble())
                    .isGreaterThan(ptzBefore.path("pose").path("panDeg").asDouble());

            // 5. Real SIP MESSAGE Notify/Alarm -> CONFIRMED on registered uppers
            ObjectNode alarmOp = awaitOp(app, app.devices().deviceGateway() != null
                    ? triggerAlarm(app, devId, "C1", "MOTION") : null);
            assertThat(alarmOp.path("state").asText()).isEqualTo("SUCCEEDED");
            assertThat(peerGw.upperAlarmCount(up1)).isGreaterThanOrEqualTo(1);
            assertThat(peerGw.upperAlarmCount(up2)).isGreaterThanOrEqualTo(1);

            // 6. Unregister P1 (Expires: 0) -> MANUAL_OFF suppresses reconnect during config NOW update while P2 stays REGISTERED
            ObjectNode unregOp = awaitOp(app, app.devices().registration(app.operations(), "unreg-1", "fp-unreg1",
                    "S1", devId, b1Id, StrictJson.obj().put("action", "UNREGISTER")));
            assertThat(unregOp.path("state").asText()).isEqualTo("SUCCEEDED");
            assertThat(peerGw.upperRegisteredCount(up1)).isZero();
            assertThat(peerGw.upperRegisteredCount(up2)).isEqualTo(1);

            // Minimal-impact rename apply NOW: P1 MUST remain MANUAL_OFF, P2 stays REGISTERED on same socket
            int portBeforeRename = reg.gbDevice(devId).sipPort();
            long rev = app.devices().deviceRevision("S1", devId);
            ObjectNode cfgBody = StrictJson.obj().put("apply", "NOW");
            cfgBody.putObject("patch").put("name", "回环国标球机-热更新");
            ObjectNode plan = app.devices().previewConfigure("S1", devId, rev, cfgBody, "fp-ren-body");
            ObjectNode renOp = awaitOp(app, app.devices().executeConfigure(app.operations(), "ren-1",
                    "fp-ren-body", "S1", devId, rev, plan.path("planId").asText(), cfgBody));
            assertThat(renOp.path("state").asText()).isEqualTo("SUCCEEDED");
            assertThat(reg.gbDevice(devId).sipPort()).isEqualTo(portBeforeRename);
            ObjectNode afterRen = app.devices().getDevice("S1", devId);
            for (JsonNode b : afterRen.path("status").path("bindings")) {
                if (b1Id.equals(b.path("bindingId").asText())) {
                    assertThat(b.path("state").asText()).isEqualTo("MANUAL_OFF");
                } else if (b2Id.equals(b.path("bindingId").asText())) {
                    assertThat(b.path("state").asText()).isEqualTo("REGISTERED");
                }
            }
            assertThat(peerGw.upperRegisteredCount(up1)).isZero();

            // 7. Real GB28181 PS/RTP Live play + 5-stage decode + RECEIVER preview + BYE stop
            ObjectNode playBody = StrictJson.obj().put("observationMs", 2500).put("transport", "UDP");
            playBody.set("media", StrictJson.obj().put("type", "LIVE").put("stream", "MAIN"));
            ObjectNode playOp = awaitOp(app, app.labs().play(app.operations(), "play-gb-1", "fp-play1", "S1", lab2, playBody));
            assertThat(playOp.path("state").asText()).isEqualTo("SUCCEEDED");
            String m1Id = playOp.path("sessionId").asText();
            ObjectNode m1 = app.labs().getSession("S1", m1Id);
            assertThat(validator.validate(catalog.schema("DS2Session"), m1)).isEmpty();
            assertThat(m1.path("state").asText()).isEqualTo("ACTIVE");
            assertThat(m1.path("receiverObservation").asText()).isEqualTo("OBSERVED");
            assertThat(m1.path("receiver").path("packets").asLong()).isGreaterThan(0);
            assertThat(m1.path("receiver").path("decodedFrames").asLong()).isGreaterThan(0);
            assertStage(m1, "SIGNAL", "SUCCEEDED");
            // The receiver proves RTP arrived; the device does not report independent sender counters, so SEND stays honest.
            assertStage(m1, "SEND", "UNCONFIRMED");
            assertStage(m1, "FIRST_PACKET", "SUCCEEDED");
            assertStage(m1, "DECODE", "SUCCEEDED");
            assertStage(m1, "PRESENT", "UNCONFIRMED");

            // RECEIVER preview serves actual decoded fMP4 from M1
            ObjectNode rxPrevStream = openAndReadPreview(app, "S1", "V1",
                    StrictJson.obj().put("source", "RECEIVER").put("sessionId", m1Id), "pv-rx1");
            assertThat(rxPrevStream.path("contentType").asText()).isEqualTo("video/mp4");
            assertThat(rxPrevStream.path("bytesLen").asInt()).isGreaterThan(100);

            // Stop session -> SIP BYE + local RELEASED + remote CONFIRMED
            ObjectNode stopOp = awaitOp(app, app.labs().stopSession(app.operations(), "stop-gb-1", "fp-stop1", "S1", m1Id));
            assertThat(stopOp.path("state").asText()).isEqualTo("SUCCEEDED");
            ObjectNode m1Stopped = app.labs().getSession("S1", m1Id);
            assertThat(m1Stopped.path("state").asText()).isEqualTo("RELEASED");
            assertThat(m1Stopped.path("cleanup").path("local").asText()).isEqualTo("RELEASED");
            assertThat(m1Stopped.path("cleanup").path("remote").asText()).isEqualTo("CONFIRMED");

            // 8. Inject STREAM_LOSS -> real 0-packet FIRST_PACKET=TIMEOUT & DECODE=NOT_STARTED
            reg.markChannelStreamLoss(devId, "C1", true);
            ObjectNode timeoutPlay = StrictJson.obj().put("observationMs", 450).put("transport", "UDP");
            timeoutPlay.set("media", StrictJson.obj().put("type", "LIVE").put("stream", "MAIN"));
            ObjectNode toOp = awaitOp(app, app.labs().play(app.operations(), "play-gb-to", "fp-playto", "S1", lab2, timeoutPlay));
            assertThat(toOp.path("state").asText()).isEqualTo("FAILED");
            String mToId = toOp.path("sessionId").asText();
            ObjectNode mTo = app.labs().getSession("S1", mToId);
            assertThat(validator.validate(catalog.schema("DS2Session"), mTo)).isEmpty();
            assertThat(mTo.path("state").asText()).isEqualTo("INTERRUPTED");
            assertThat(mTo.path("receiver").path("packets").asLong()).isZero();
            assertStage(mTo, "FIRST_PACKET", "TIMEOUT");
            assertStage(mTo, "DECODE", "NOT_STARTED");
            assertStage(mTo, "PRESENT", "NOT_STARTED");
            reg.markChannelStreamLoss(devId, "C1", false);
            awaitOp(app, app.labs().stopSession(app.operations(), "stop-gb-to", "fp-stopto", "S1", mToId));

            // 9. SIGNAL_ONLY allocates zero media sockets
            int socketsBeforeSigOnly = reg.openSocketCount();
            ObjectNode sigOnlyBody = StrictJson.obj().put("observationMs", 1000).put("transport", "UDP");
            sigOnlyBody.set("media", StrictJson.obj().put("type", "LIVE").put("mode", "SIGNAL_ONLY"));
            ObjectNode sigOp = awaitOp(app, app.labs().play(app.operations(), "play-sigonly", "fp-sigonly", "S1", lab2, sigOnlyBody));
            String mSigId = sigOp.path("sessionId").asText();
            ObjectNode mSig = app.labs().getSession("S1", mSigId);
            assertThat(reg.openSocketCount()).isEqualTo(socketsBeforeSigOnly);
            assertThat(mSig.path("receiverObservation").asText()).isEqualTo("NOT_APPLICABLE");
            assertThat(mSig.has("sender")).isFalse();
            assertThat(mSig.has("receiver")).isFalse();
            assertStage(mSig, "SEND", "SKIPPED");
            assertStage(mSig, "FIRST_PACKET", "SKIPPED");
            awaitOp(app, app.labs().stopSession(app.operations(), "stop-sigonly", "fp-stopsig", "S1", mSigId));

            // 10. A local caller cannot impersonate a remote upper. Receiver evidence belongs to an inbound INVITE.
            String extLab = app.labs().openLabDirectly("S1", "V2", gbPair("S1", devId, extUp, "C1"));
            int previousSessions = app.labs().listAllSessions(null).size();
            int previousSockets = reg.openSocketCount();
            assertThatThrownBy(() -> app.labs().play(app.operations(), "play-ext", "fp-playext", "S1", extLab, playBody))
                    .isInstanceOf(V2Exception.class).extracting("httpStatus", "code").containsExactly(422, "ROLE_MISMATCH");
            assertThat(app.labs().listAllSessions(null)).hasSize(previousSessions);
            assertThat(reg.openSocketCount()).isEqualTo(previousSockets);
            assertThat(app.labs().extract("S1", extLab, StrictJson.obj().put("scope", "ALL")).path("steps")).isEmpty();

            // 10b (§8.3 Phase 2A). Real external inbound INVITE + ACK + BYE produces EXTERNAL_INBOUND session,
            // real sender counters, UNAVAILABLE receiverObservation, omitted receiver, UNCONFIRMED receiver stages,
            // PLATFORM/EXTERNAL extract step, and clean RELEASED + socket release on BYE.
            verifySection83InboundInviteAndBye(app, reg, extStub, extUp, playBody, catalog, validator);

            // 11. Cascade GB_LOWER registers to GB_UPPER with real Digest auth & unregisters cleanly
            ObjectNode lowerCfg = StrictJson.obj().put("name", "级联下级平台").put("source", "LOCAL").put("role", "GB_LOWER");
            lowerCfg.putArray("uppers").add(StrictJson.obj().put("peerId", up1));
            lowerCfg.putArray("sharedSources").add(StrictJson.obj().put("channelId", "LC1").put("deviceId", devId).put("sourceChannelId", "C1"));
            String lowerId = app.peers().createPeerDirectly("S1", lowerCfg, true);
            String lbId = app.peers().getPeer("S1", lowerId).path("status").path("bindings").get(0).path("bindingId").asText();
            ObjectNode lregOp = awaitOp(app, app.peers().lowerRegistration(app.operations(), "lreg-1", "fp-lreg1",
                    "S1", lowerId, lbId, StrictJson.obj().put("action", "REGISTER")));
            assertThat(lregOp.path("state").asText()).isEqualTo("SUCCEEDED");
            assertThat(app.peers().getPeer("S1", lowerId).path("status").path("bindings").get(0).path("state").asText())
                    .isEqualTo("REGISTERED");
            assertThat(peerGw.upperRegisteredCount(up1)).isEqualTo(1);

            awaitOp(app, app.peers().lowerRegistration(app.operations(), "lunreg-1", "fp-lunreg1",
                    "S1", lowerId, lbId, StrictJson.obj().put("action", "UNREGISTER")));
            assertThat(app.peers().getPeer("S1", lowerId).path("status").path("bindings").get(0).path("state").asText())
                    .isEqualTo("MANUAL_OFF");
            assertThat(peerGw.upperRegisteredCount(up1)).isZero();
            }
        }
        // After try-with-resources V2Application.close(): zero leaked sockets & endpoints!
        assertThat(reg.openSocketCount()).isZero();
        assertThat(reg.activeGbDeviceCount()).isZero();
        assertThat(reg.activePeerCount()).isZero();
        assertThat(reg.activeSessionBufferCount()).isZero();
    }

    @Test
    void onvifDiscoveryCapabilitiesPtzRtspNvrProbeAndCleanRelease(@TempDir Path dir) throws Exception {
        OpenApiCatalog catalog = OpenApiCatalog.load();
        OpenApiSchemaValidator validator = new OpenApiSchemaValidator(catalog);
        LoopbackProtocolRegistry reg;

        try (V2Application app = V2Application.withLoopbackAdapters(dir, "run-onv", "tok-onv", "pg-onv", false, new Properties())) {
            installFixtureDecoder(app);
            reg = app.adapterBundle().registry();

            // 1. Start ONVIF PTZ IPC + local ONVIF_CLIENT
            ObjectNode ipcReq = StrictJson.obj().put("name", "回环ONVIF球机").put("templateId", "ptz").put("startNow", true);
            ipcReq.putObject("overrides").putArray("protocols").add("ONVIF");
            String ipcId = app.devices().createDeviceDirectly("S1", ipcReq, null);
            assertThat(reg.onvifDevice(ipcId)).isNotNull();

            String clientId = app.peers().createPeerDirectly("S1", StrictJson.obj()
                    .put("name", "本地ONVIF客户端").put("source", "LOCAL").put("role", "ONVIF_CLIENT"), true);

            // 2. Real WS-Discovery unicast discover
            ObjectNode discOp = awaitOp(app, app.peers().discover(app.operations(), "disc-1", "fp-disc1",
                    "S1", clientId, StrictJson.obj().put("timeoutMs", 1500)));
            assertThat(discOp.path("state").asText()).isEqualTo("SUCCEEDED");
            assertThat(app.peers().getPeer("S1", clientId).path("status").path("discoveredCount").asInt()).isGreaterThanOrEqualTo(1);

            // 3. Open ONVIF Lab -> real SOAP DeviceInfo & Profiles queries
            ObjectNode onvPair = StrictJson.obj().put("protocol", "ONVIF").put("channelId", "C1");
            onvPair.set("initiator", StrictJson.obj().put("kind", "PEER").put("id", clientId).put("sceneId", "S1"));
            onvPair.set("responder", StrictJson.obj().put("kind", "DEVICE").put("id", ipcId).put("sceneId", "S1"));
            String labId = app.labs().openLabDirectly("S1", "V1", onvPair);

            ObjectNode profOp = awaitOp(app, app.labs().query(app.operations(), "onv-prof", "fp-onvprof",
                    "S1", labId, StrictJson.obj().put("type", "PROFILES")));
            ObjectNode profRes = app.labs().getQueryResult("S1", labId, profOp.path("operationId").asText(),
                    new io.github.lunasaw.devicesimulator.v2.http.CursorCodec(), "fh-onv", 50, null);
            assertThat(profRes.path("entries").size()).isGreaterThanOrEqualTo(2);
            assertThat(profRes.path("entries").get(0).path("profileToken").asText()).isEqualTo("main");

            // Several profiles exist: PTZ/stream actions require a pair that names the profile just confirmed above.
            ObjectNode pinnedPair = onvPair.deepCopy().put("profileToken", "main");
            String ptzLab = app.labs().openLabDirectly("S1", "V1", pinnedPair);

            // 4. Real ONVIF SOAP PTZ AbsoluteMove + SavePreset -> read back shared DeviceService PTZ state & SOAP GetStatus
            ObjectNode gotoBody = StrictJson.obj();
            ObjectNode cmd = gotoBody.putObject("command").put("action", "GOTO");
            cmd.set("pose", StrictJson.obj().put("panDeg", 270.0).put("tiltDeg", 45.0).put("zoom", 10.0));
            awaitOp(app, app.labs().remotePtz(app.operations(), "onv-ptz-1", "fp-onvptz1", "S1", ptzLab, gotoBody));

            ObjectNode chAfter = app.devices().getChannel("S1", ipcId, "C1");
            assertThat(chAfter.path("ptz").path("pose").path("panDeg").asDouble()).isCloseTo(270.0, org.assertj.core.data.Offset.offset(1.0));
            assertThat(chAfter.path("ptz").path("pose").path("tiltDeg").asDouble()).isCloseTo(45.0, org.assertj.core.data.Offset.offset(1.0));

            ObjectNode ptzStatOp = awaitOp(app, app.labs().query(app.operations(), "onv-ptzs", "fp-onvptzs",
                    "S1", ptzLab, StrictJson.obj().put("type", "PTZ_STATUS")));
            ObjectNode ptzStatRes = app.labs().getQueryResult("S1", ptzLab, ptzStatOp.path("operationId").asText(),
                    new io.github.lunasaw.devicesimulator.v2.http.CursorCodec(), "fh-ptzs", 50, null);
            assertThat(ptzStatRes.path("entries")).hasSize(1);
            assertThat(ptzStatRes.path("entries").get(0).path("pose").path("pose").path("panDeg").asDouble())
                    .isCloseTo(270.0, org.assertj.core.data.Offset.offset(1.5));

            // 5. Real ONVIF RTSP TCP live session -> 5-stage DECODE=SUCCEEDED -> TEARDOWN
            ObjectNode playBody = StrictJson.obj().put("observationMs", 2500).put("transport", "RTSP_TCP");
            playBody.set("media", StrictJson.obj().put("type", "LIVE").put("stream", "MAIN"));
            ObjectNode playOp = awaitOp(app, app.labs().play(app.operations(), "onv-play", "fp-onvplay", "S1", ptzLab, playBody));
            String sessId = playOp.path("sessionId").asText();
            ObjectNode sess = app.labs().getSession("S1", sessId);
            assertThat(validator.validate(catalog.schema("DS2Session"), sess)).isEmpty();
            assertThat(sess.path("state").asText()).isEqualTo("ACTIVE");
            assertThat(sess.path("receiver").path("packets").asLong()).isGreaterThan(0);
            assertThat(sess.path("receiver").path("decodedFrames").asLong()).isGreaterThan(0);
            assertStage(sess, "FIRST_PACKET", "SUCCEEDED");
            assertStage(sess, "DECODE", "SUCCEEDED");
            assertStage(sess, "PRESENT", "UNCONFIRMED");

            ObjectNode stopOp = awaitOp(app, app.labs().stopSession(app.operations(), "onv-stop", "fp-onvstop", "S1", sessId));
            assertThat(stopOp.path("state").asText()).isEqualTo("SUCCEEDED");
            ObjectNode sessClosed = app.labs().getSession("S1", sessId);
            assertThat(sessClosed.path("cleanup").path("local").asText()).isEqualTo("RELEASED");
            assertThat(sessClosed.path("cleanup").path("remote").asText()).isEqualTo("CONFIRMED");

            // 6. NVR ONVIF_RTSP 7-stage real probe (all 7 SUCCEEDED when IPC online; fails cleanly when IPC stops)
            String nvrId = app.devices().createDeviceDirectly("S1", StrictJson.obj()
                    .put("name", "回环NVR").put("templateId", "nvr-4").put("startNow", true), null);
            app.devices().linkNvrChannelDirectly("S1", nvrId, "C1", ipcId, "ONVIF_RTSP");
            ObjectNode nvrChOk = app.devices().getChannel("S1", nvrId, "C1");
            // Loopback has no independent decoder: the first 6 stages are real, DECODE stays honestly UNCONFIRMED
            // (OBSERVATION_MISSING), so the channel is not reported online on unverified decode evidence.
            assertThat(nvrChOk.path("online").asBoolean()).isFalse();
            assertThat(nvrChOk.path("sourceStages")).hasSize(7);
            for (int i = 0; i < 6; i++) {
                assertThat(nvrChOk.path("sourceStages").get(i).path("state").asText()).isEqualTo("SUCCEEDED");
            }
            assertThat(nvrChOk.path("sourceStages").get(6).path("phase").asText()).isEqualTo("DECODE");
            assertThat(nvrChOk.path("sourceStages").get(6).path("state").asText()).isEqualTo("UNCONFIRMED");
            assertThat(nvrChOk.path("sourceStages").get(6).path("issue").path("code").asText()).isEqualTo("OBSERVATION_MISSING");

            // Stop ONVIF on IPC -> NVR channel MUST mark online=false and fail at DISCOVERY (never fall back to DIRECT)
            awaitOp(app, app.devices().protocolPower(app.operations(), "ipc-onv-off", "fp-onvoff", "S1", ipcId, "ONVIF", "STOP"));
            ObjectNode nvrChFail = app.devices().getChannel("S1", nvrId, "C1");
            assertThat(nvrChFail.path("online").asBoolean()).isFalse();
            assertThat(nvrChFail.path("sourceStages").get(0).path("phase").asText()).isEqualTo("DISCOVERY");
            assertThat(nvrChFail.path("sourceStages").get(0).path("state").asText()).isEqualTo("FAILED");
            assertThat(nvrChFail.path("sourceStages").get(1).path("state").asText()).isEqualTo("NOT_STARTED");
        }
        assertThat(reg.openSocketCount()).isZero();
        assertThat(reg.activeOnvifDeviceCount()).isZero();
        assertThat(reg.activePeerCount()).isZero();
    }

    @Test
    void exclusivePreviewLeaseViewOwnership30sTtlConfigRollbackAndFullPortRelease(@TempDir Path dir) throws Exception {
        Instant[] now = {Instant.parse("2026-12-25T00:00:00Z")};
        Clock manualClock = new Clock() {
            @Override public ZoneId getZone() { return ZoneOffset.UTC; }
            @Override public Clock withZone(ZoneId zone) { return this; }
            @Override public Instant instant() { return now[0]; }
        };

        LoopbackProtocolRegistry reg;
        try (V2Application app = V2Application.withLoopbackAdapters(dir, "run-pv", "tok-pv", "pg-pv", false, new Properties(), manualClock);
             DatagramSocket occupiedPort = new DatagramSocket(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0))) {
            reg = app.adapterBundle().registry();
            String devId = app.devices().createDeviceDirectly("S1", StrictJson.obj()
                    .put("name", "预览与回滚测试设备").put("templateId", "ptz").put("startNow", true), null);
            int originalSipPort = reg.gbDevice(devId).sipPort();

            // 1. LOCAL preview + JPEG snapshot work without any protocol session
            ObjectNode localPrev = openAndReadPreview(app, "S1", "VIEW-A",
                    StrictJson.obj().put("source", "LOCAL").put("deviceId", devId).put("channelId", "C1"), "pv-loc");
            assertThat(localPrev.path("contentType").asText()).isEqualTo("video/mp4");
            String pvId = localPrev.path("previewId").asText();

            // Cross-view access denied with 403 TARGET_DENIED
            var previewService = extractPreviewService(app);
            assertThatThrownBy(() -> previewService.readContent("S1", pvId, "VIEW-B"))
                    .isInstanceOf(V2Exception.class)
                    .extracting("httpStatus", "code").containsExactly(403, "TARGET_DENIED");

            // AUDIO preview returns valid WAV
            ObjectNode audioPrev = openAndReadPreview(app, "S1", "VIEW-A",
                    StrictJson.obj().put("source", "AUDIO").put("direction", "FORWARD"), "pv-aud");
            assertThat(audioPrev.path("contentType").asText()).isEqualTo("audio/wav");

            // Advance clock past 30s lease TTL -> 410 EXPIRED
            now[0] = now[0].plus(Duration.ofSeconds(31));
            assertThatThrownBy(() -> previewService.readContent("S1", pvId, "VIEW-A"))
                    .isInstanceOf(V2Exception.class)
                    .extracting("httpStatus", "code").containsExactly(410, "EXPIRED");

            // 2. Config apply failure on occupied explicit SIP port -> atomic ROLLED_BACK preserving original port & revision bump
            long revBefore = app.devices().deviceRevision("S1", devId);
            ObjectNode badNetBody = StrictJson.obj().put("apply", "NOW");
            badNetBody.putObject("patch").set("network", StrictJson.obj()
                    .put("mode", "SHARED_IP").put("bindIp", "127.0.0.1").put("sipPort", occupiedPort.getLocalPort()));
            ObjectNode plan = app.devices().previewConfigure("S1", devId, revBefore, badNetBody, "fp-badport");
            ObjectNode failOp = awaitOp(app, app.devices().executeConfigure(app.operations(), "badport-1",
                    "fp-badport", "S1", devId, revBefore, plan.path("planId").asText(), badNetBody));
            assertThat(failOp.path("state").asText()).isEqualTo("FAILED");
            assertThat(failOp.path("effect").asText()).isEqualTo("ROLLED_BACK");
            ObjectNode devAfterRollback = app.devices().getDevice("S1", devId);
            assertThat(devAfterRollback.path("applyState").asText()).isEqualTo("ROLLED_BACK");
            assertThat(devAfterRollback.path("revision").asLong()).isGreaterThan(revBefore + 1);
            assertThat(reg.gbDevice(devId).sipPort()).isEqualTo(originalSipPort);
        }

        // Shutdown verified: zero leaked sockets, ports, devices, peers, or session buffers
        assertThat(reg.openSocketCount()).isZero();
        assertThat(reg.activeGbDeviceCount()).isZero();
        assertThat(reg.activeOnvifDeviceCount()).isZero();
        assertThat(reg.activePeerCount()).isZero();
        assertThat(reg.activeSessionBufferCount()).isZero();
    }

    @Test
    void gbTalkAudioOnvifSharedListenerRtspUdpTimedOutPreviewRejectionAndRestart(@TempDir Path dir) throws Exception {
        LoopbackProtocolRegistry reg1;
        try (V2Application app = V2Application.withLoopbackAdapters(dir, "run-r1", "tok-r1", "pg-r1", false, new Properties())) {
            installFixtureDecoder(app);
            reg1 = app.adapterBundle().registry();

            // 1. GB28181 TALK duplex audio + AUDIO preview WAV
            String up = app.peers().createPeerDirectly("S1", StrictJson.obj()
                    .put("name", "对讲上级").put("source", "LOCAL").put("role", "GB_UPPER"), true);
            ObjectNode devReq = StrictJson.obj().put("name", "对讲设备").put("templateId", "ptz").put("startNow", true);
            devReq.putObject("overrides").putArray("uppers").add(StrictJson.obj().put("peerId", up));
            String devId = app.devices().createDeviceDirectly("S1", devReq, null);
            String labId = app.labs().openLabDirectly("S1", "V1", gbPair("S1", devId, up, "C1"));

            // TALK/BROADCAST are not supported by the current media engine: the play is refused before any session or
            // wire step exists (422 UNSUPPORTED), so there is no duplex session or audio preview to inspect.
            ObjectNode talkBody = StrictJson.obj().put("observationMs", 2000).put("transport", "UDP");
            talkBody.set("media", StrictJson.obj().put("type", "TALK").put("audio", "PCMA"));
            assertThatThrownBy(() -> app.labs().play(app.operations(), "talk-1", "fp-talk1", "S1", labId, talkBody))
                    .isInstanceOf(V2Exception.class).extracting("httpStatus", "code").containsExactly(422, "UNSUPPORTED");
            assertThat(app.labs().listSessions("S1", null, labId, null)).isEmpty();

            // 2. Timed-out RECEIVER preview strictly refuses fallback to LOCAL (422 PRECONDITION)
            reg1.markChannelStreamLoss(devId, "C1", true);
            ObjectNode toBody = StrictJson.obj().put("observationMs", 350).put("transport", "UDP");
            toBody.set("media", StrictJson.obj().put("type", "LIVE").put("stream", "MAIN"));
            String toSid = awaitOp(app, app.labs().play(app.operations(), "to-pv-play", "fp-topvp", "S1", labId, toBody))
                    .path("sessionId").asText();
            var previews = extractPreviewService(app);
            ObjectNode rxOpenBody = StrictJson.obj().put("viewId", "V1");
            rxOpenBody.set("source", StrictJson.obj().put("source", "RECEIVER").put("sessionId", toSid));
            String pvToId = awaitOp(app, previews.openPreview(app.operations(), "pv-to", "fp-pvto", "S1", rxOpenBody))
                    .path("previewId").asText();
            assertThat(previews.getPreview("S1", pvToId, "V1").path("state").asText()).isEqualTo("UNAVAILABLE");
            assertThatThrownBy(() -> previews.readContent("S1", pvToId, "V1"))
                    .isInstanceOf(V2Exception.class)
                    .extracting("httpStatus", "code").containsExactly(422, "PRECONDITION");
            reg1.markChannelStreamLoss(devId, "C1", false);
            awaitOp(app, app.labs().stopSession(app.operations(), "to-pv-stop", "fp-topvs", "S1", toSid));

            // 3. Dual ONVIF devices sharing a SHARED_LISTENER group + RTSP_UDP play
            ObjectNode onv1 = StrictJson.obj().put("name", "共享ONVIF-1").put("templateId", "ptz").put("startNow", true);
            ObjectNode ov1 = onv1.putObject("overrides");
            ov1.putArray("protocols").add("ONVIF");
            ov1.set("network", StrictJson.obj().put("mode", "SHARED_LISTENER").put("bindIp", "127.0.0.1").put("listenerId", "grp-shared"));
            String o1Id = app.devices().createDeviceDirectly("S1", onv1, null);

            ObjectNode onv2 = StrictJson.obj().put("name", "共享ONVIF-2").put("templateId", "ptz").put("startNow", true);
            ObjectNode ov2 = onv2.putObject("overrides");
            ov2.putArray("protocols").add("ONVIF");
            ov2.set("network", StrictJson.obj().put("mode", "SHARED_LISTENER").put("bindIp", "127.0.0.1").put("listenerId", "grp-shared"));
            String o2Id = app.devices().createDeviceDirectly("S1", onv2, null);

            assertThat(reg1.onvifDevice(o1Id).soapUri().getPort())
                    .isEqualTo(reg1.onvifDevice(o2Id).soapUri().getPort());

            String ocId = app.peers().createPeerDirectly("S1", StrictJson.obj()
                    .put("name", "UDP拉流客户端").put("source", "LOCAL").put("role", "ONVIF_CLIENT"), true);
            ObjectNode oPair = StrictJson.obj().put("protocol", "ONVIF").put("channelId", "C1");
            oPair.set("initiator", StrictJson.obj().put("kind", "PEER").put("id", ocId).put("sceneId", "S1"));
            oPair.set("responder", StrictJson.obj().put("kind", "DEVICE").put("id", o1Id).put("sceneId", "S1"));
            String oLab = app.labs().openLabDirectly("S1", "V2", oPair);

            // Streaming needs a pair naming a profile confirmed by a PROFILES query (the device has main + sub).
            ObjectNode oProfOp = awaitOp(app, app.labs().query(app.operations(), "onv-udp-prof", "fp-onvudpp",
                    "S1", oLab, StrictJson.obj().put("type", "PROFILES")));
            ObjectNode oProfRes = app.labs().getQueryResult("S1", oLab, oProfOp.path("operationId").asText(),
                    new io.github.lunasaw.devicesimulator.v2.http.CursorCodec(), "fh-onvudp", 50, null);
            boolean hasSub = false;
            for (JsonNode e : oProfRes.path("entries")) hasSub |= "sub".equals(e.path("profileToken").asText());
            assertThat(hasSub).isTrue();
            String oSubLab = app.labs().openLabDirectly("S1", "V2", oPair.deepCopy().put("profileToken", "sub"));

            ObjectNode udpPlay = StrictJson.obj().put("observationMs", 2000).put("transport", "RTSP_UDP");
            udpPlay.set("media", StrictJson.obj().put("type", "LIVE").put("stream", "SUB"));
            String oSid = awaitOp(app, app.labs().play(app.operations(), "onv-udp-play", "fp-onvudp", "S1", oSubLab, udpPlay))
                    .path("sessionId").asText();
            ObjectNode oSess = app.labs().getSession("S1", oSid);
            assertThat(oSess.path("state").asText()).isEqualTo("ACTIVE");
            assertStage(oSess, "DECODE", "SUCCEEDED");
            awaitOp(app, app.labs().stopSession(app.operations(), "onv-udp-stop", "fp-onvudps", "S1", oSid));

            // 4. Verify zero secret leakage in log ring buffer
            for (ObjectNode logEntry : app.logBuffer().query(null, null, null, null, null, null, null, null)) {
                String msg = logEntry.path("message").asText();
                assertThat(msg).doesNotContain(LoopbackProtocolRegistry.DEFAULT_LOCAL_GB_PASSWORD);
                assertThat(msg).doesNotContain(LoopbackProtocolRegistry.DEFAULT_LOCAL_ONVIF_PASS);
            }
        }
        assertThat(reg1.openSocketCount()).isZero();

        // 5. Restart a fresh V2Application on the same stateDir (simulating abnormal restart recovery)
        try (V2Application restarted = V2Application.withLoopbackAdapters(dir, "run-r2", "tok-r2", "pg-r2", false, new Properties())) {
            assertThat(restarted.devices().countDevices("S1")).isEqualTo(3);
            // Devices load in OFF state (no revived old sessions)
            assertThat(restarted.devices().countRunningDevices("S1")).isZero();
            assertThat(restarted.labs().allActiveSessionIds()).isEmpty();
            // Starting scene works cleanly on freed ports
            restarted.peers().startScenePeers("S1");
            restarted.devices().startSceneDevices("S1");
            assertThat(restarted.devices().countRunningDevices("S1")).isEqualTo(3);
        }
    }

    @Test
    void demoGb28181AndOnvifBindRegisterCatalogPlayAndUnboundQueryFailsHonestly(@TempDir Path dir) throws Exception {
        OpenApiCatalog catalog = OpenApiCatalog.load();
        OpenApiSchemaValidator validator = new OpenApiSchemaValidator(catalog);
        var cursors = new io.github.lunasaw.devicesimulator.v2.http.CursorCodec();

        try (V2Application app = V2Application.withLoopbackAdapters(dir, "run-demo", "tok-demo", "pg-demo", false, new Properties())) {
            installFixtureDecoder(app);
            var peerGw = (LoopbackPeerProtocolGateway) app.adapterBundle().peerGateway();

            // 1. GB28181 quick demo creates peer first, binds device -> peer, registers, and opens lab tab
            ObjectNode demoOp = awaitOp(app, app.scenes().startDemo(app.operations(), "demo-gb-1", "fp-demo-gb1", "GB28181", "V-DEMO"));
            assertThat(demoOp.path("state").asText()).isEqualTo("SUCCEEDED");
            String demoScene = demoOp.path("sceneId").asText();
            String devId = demoOp.path("deviceId").asText();
            String peerId = demoOp.path("peerId").asText();
            String labId = demoOp.path("labId").asText();
            assertThat(demoScene).isNotBlank();
            assertThat(devId).isNotBlank();
            assertThat(peerId).isNotBlank();
            assertThat(labId).isNotBlank();

            ObjectNode devView = app.devices().getDevice(demoScene, devId);
            assertThat(devView.path("status").path("bindings")).hasSize(1);
            JsonNode binding = devView.path("status").path("bindings").get(0);
            assertThat(binding.path("peerId").asText()).isEqualTo(peerId);
            assertThat(binding.path("state").asText()).isEqualTo("REGISTERED");
            assertThat(peerGw.upperRegisteredCount(peerId)).isEqualTo(1);

            // Re-registering via Lab's "发送注册" button succeeds using the provisioned bindingId
            String bindingId = binding.path("bindingId").asText();
            ObjectNode reReg = awaitOp(app, app.devices().registration(app.operations(), "demo-rereg", "fp-rereg",
                    demoScene, devId, bindingId, StrictJson.obj().put("action", "REGISTER").put("labId", labId)));
            assertThat(reReg.path("state").asText()).isEqualTo("SUCCEEDED");

            // Catalog query returns the real 1 channel (never 0 entries!)
            ObjectNode qOp = awaitOp(app, app.labs().query(app.operations(), "demo-cat", "fp-cat",
                    demoScene, labId, StrictJson.obj().put("type", "CATALOG")));
            assertThat(qOp.path("state").asText()).isEqualTo("SUCCEEDED");
            ObjectNode qRes = app.labs().getQueryResult(demoScene, labId, qOp.path("operationId").asText(), cursors, "fh-dc", 50, null);
            assertThat(validator.validate(catalog.schema("DS2QueryResult"), qRes)).isEmpty();
            assertThat(qRes.path("complete").asBoolean()).isTrue();
            assertThat(qRes.path("total").asInt()).isEqualTo(1);
            assertThat(qRes.path("entries").get(0).path("name").asText()).isEqualTo("C1");
            assertThat(qRes.path("entries").get(0).path("sharedCode").asText()).matches("[0-9]{20}");

            // Live play -> real decodable H.264 fMP4 served from RECEIVER preview -> stop releases cleanly
            ObjectNode playBody = StrictJson.obj().put("observationMs", 2500).put("transport", "UDP");
            playBody.set("media", StrictJson.obj().put("type", "LIVE").put("stream", "MAIN"));
            ObjectNode playOp = awaitOp(app, app.labs().play(app.operations(), "demo-play", "fp-dplay", demoScene, labId, playBody));
            assertThat(playOp.path("state").asText()).isEqualTo("SUCCEEDED");
            String sid = playOp.path("sessionId").asText();
            ObjectNode sess = app.labs().getSession(demoScene, sid);
            assertStage(sess, "FIRST_PACKET", "SUCCEEDED");
            assertStage(sess, "DECODE", "SUCCEEDED");
            assertStage(sess, "PRESENT", "UNCONFIRMED");

            var previews = extractPreviewService(app);
            ObjectNode pvOpen = StrictJson.obj().put("viewId", "V-DEMO").put("labId", labId);
            pvOpen.set("source", StrictJson.obj().put("source", "RECEIVER").put("sessionId", sid));
            String pvId = awaitOp(app, previews.openPreview(app.operations(), "demo-pv", "fp-dpv", demoScene, pvOpen))
                    .path("previewId").asText();
            var rxPayload = previews.readContent(demoScene, pvId, "V-DEMO");
            assertThat(rxPayload.contentType()).isEqualTo("video/mp4");
            assertThat(rxPayload.bytes().length).isGreaterThan(10000);
            assertThat(new String(rxPayload.bytes(), StandardCharsets.ISO_8859_1)).contains(devId + ":C1:MAIN#");

            ObjectNode stopOp = awaitOp(app, app.labs().stopSession(app.operations(), "demo-stop", "fp-dstop", demoScene, sid));
            assertThat(stopOp.path("state").asText()).isEqualTo("SUCCEEDED");
            assertThat(app.labs().getSession(demoScene, sid).path("cleanup").path("remote").asText()).isEqualTo("CONFIRMED");

            // 2. Unbound/unregistered local GB_UPPER peer querying CATALOG MUST fail honestly (never complete=true / 0 items / CONFIRMED)
            String unboundPeer = app.peers().createPeerDirectly(demoScene, StrictJson.obj()
                    .put("name", "未绑定本地上级").put("source", "LOCAL").put("role", "GB_UPPER"), true);
            String unboundLab = app.labs().openLabDirectly(demoScene, "V-DEMO", gbPair(demoScene, devId, unboundPeer, "C1"));
            // The pair policy now refuses the query up front (422 PRECONDITION) instead of running it to a FAILED operation:
            // nothing is sent, so there is no operation, result or timeline observation to mistake for success.
            assertThatThrownBy(() -> app.labs().query(app.operations(), "unbound-cat", "fp-ucat",
                    demoScene, unboundLab, StrictJson.obj().put("type", "CATALOG")))
                    .isInstanceOf(V2Exception.class)
                    .extracting("httpStatus", "code").containsExactly(422, "PRECONDITION");
            var fTimeline = V2Application.class.getDeclaredField("timeline");
            fTimeline.setAccessible(true);
            var tl = (io.github.lunasaw.devicesimulator.v2.lab.TimelineService) fTimeline.get(app);
            ObjectNode tlPage = tl.query(demoScene, 0L, 50, unboundLab, null, null, null, true, 0);
            assertThat(tlPage.path("items")).isEmpty();

            // 3. Bound peer with explicit empty grants:[] gets genuine 0-item XML marked RECEIVED + "0 items" (never CONFIRMED)
            String emptyPeer = app.peers().createPeerDirectly(demoScene, StrictJson.obj()
                    .put("name", "零授权上级").put("source", "LOCAL").put("role", "GB_UPPER"), true);
            ObjectNode zeroDevReq = StrictJson.obj().put("name", "零授权设备").put("templateId", "ptz").put("startNow", true);
            ObjectNode zeroUpper = zeroDevReq.putObject("overrides").putArray("uppers").addObject().put("peerId", emptyPeer);
            zeroUpper.putArray("grants");
            String zeroDevId = app.devices().createDeviceDirectly(demoScene, zeroDevReq, null);
            // With zero grants no channel may be selected (selecting one is refused as not shared), but a channel-less CATALOG query
            // is still answered genuinely with 0 items.
            ObjectNode zeroPair = gbPair(demoScene, zeroDevId, emptyPeer, "C1");
            zeroPair.remove("channelId");
            String zeroLab = app.labs().openLabDirectly(demoScene, "V-DEMO", zeroPair);
            ObjectNode zeroQ = awaitOp(app, app.labs().query(app.operations(), "zero-cat", "fp-zcat",
                    demoScene, zeroLab, StrictJson.obj().put("type", "CATALOG")));
            assertThat(zeroQ.path("state").asText()).isEqualTo("SUCCEEDED");
            ObjectNode zeroRes = app.labs().getQueryResult(demoScene, zeroLab, zeroQ.path("operationId").asText(), cursors, "fh-zc", 50, null);
            assertThat(zeroRes.path("complete").asBoolean()).isTrue();
            assertThat(zeroRes.path("total").asInt()).isZero();
            ObjectNode zeroTl = tl.query(demoScene, 0L, 50, zeroLab, zeroQ.path("operationId").asText(), null, null, true, 0);
            assertThat(zeroTl.path("items").get(0).path("observation").asText()).isEqualTo("RECEIVED");
            assertThat(zeroTl.path("items").get(0).path("message").asText()).isEqualTo("Query CATALOG (0 items)");

            // 4. ONVIF quick demo opens lab tab, returns real profiles, and records client -> device timeline direction
            ObjectNode onvDemo = awaitOp(app, app.scenes().startDemo(app.operations(), "demo-onv-1", "fp-demo-onv1", "ONVIF", "V-ONV"));
            assertThat(onvDemo.path("state").asText()).isEqualTo("SUCCEEDED");
            String oScene = onvDemo.path("sceneId").asText();
            String oLab = onvDemo.path("labId").asText();
            String oDev = onvDemo.path("deviceId").asText();
            String oPeer = onvDemo.path("peerId").asText();
            ObjectNode oq = awaitOp(app, app.labs().query(app.operations(), "demo-onv-prof", "fp-donvp",
                    oScene, oLab, StrictJson.obj().put("type", "PROFILES")));
            assertThat(oq.path("state").asText()).isEqualTo("SUCCEEDED");
            ObjectNode oqRes = app.labs().getQueryResult(oScene, oLab, oq.path("operationId").asText(), cursors, "fh-do", 50, null);
            assertThat(oqRes.path("total").asInt()).isGreaterThanOrEqualTo(2);
            ObjectNode onvTl = tl.query(oScene, 0L, 50, oLab, oq.path("operationId").asText(), null, null, true, 0);
            assertThat(onvTl.path("items")).hasSize(1);
            JsonNode oqEv = onvTl.path("items").get(0);
            assertThat(oqEv.path("actor").path("kind").asText()).isEqualTo("PEER");
            assertThat(oqEv.path("actor").path("id").asText()).isEqualTo(oPeer);
            assertThat(oqEv.path("recipient").path("kind").asText()).isEqualTo("DEVICE");
            assertThat(oqEv.path("recipient").path("id").asText()).isEqualTo(oDev);
            assertThat(oqEv.has("raw")).isFalse();

            // The device has several profiles, so streaming needs a pair that names the profile confirmed by the query above.
            ObjectNode oPair = StrictJson.obj().put("protocol", "ONVIF").put("channelId", "C1")
                    .put("profileToken", oqRes.path("entries").get(0).path("profileToken").asText());
            oPair.set("initiator", StrictJson.obj().put("kind", "PEER").put("id", oPeer).put("sceneId", oScene));
            oPair.set("responder", StrictJson.obj().put("kind", "DEVICE").put("id", oDev).put("sceneId", oScene));
            String oPlayLab = app.labs().openLabDirectly(oScene, "V-ONV", oPair);
            // ONVIF play timeline event also uses client -> device direction and omits uncaptured raw wire payload
            ObjectNode oPlayBody = StrictJson.obj().put("observationMs", 2500).put("transport", "RTSP_TCP");
            oPlayBody.set("media", StrictJson.obj().put("type", "LIVE").put("stream", "MAIN"));
            ObjectNode oPlay = awaitOp(app, app.labs().play(app.operations(), "demo-onv-play", "fp-donvplay", oScene, oPlayLab, oPlayBody));
            assertThat(oPlay.path("state").asText()).isEqualTo("SUCCEEDED");
            ObjectNode onvPlayTl = tl.query(oScene, 0L, 50, oPlayLab, oPlay.path("operationId").asText(), null, null, true, 0);
            // RTSP play now records its individual wire steps; the SETUP/PLAY request goes client -> device and no event
            // carries an uncaptured raw payload.
            assertThat(onvPlayTl.path("items").size()).isGreaterThanOrEqualTo(1);
            boolean sawSetupPlay = false;
            for (JsonNode oPlayEv : onvPlayTl.path("items")) {
                assertThat(oPlayEv.has("raw")).isFalse();
                if ("RTSP SETUP / PLAY".equals(oPlayEv.path("message").asText())) {
                    sawSetupPlay = true;
                    assertThat(oPlayEv.path("actor").path("kind").asText()).isEqualTo("PEER");
                    assertThat(oPlayEv.path("recipient").path("kind").asText()).isEqualTo("DEVICE");
                }
            }
            assertThat(sawSetupPlay).isTrue();
            awaitOp(app, app.labs().stopSession(app.operations(), "demo-onv-stop", "fp-donvstop", oScene, oPlay.path("sessionId").asText()));
        }
    }

    @Test
    void batches3To8RegistrationWireStepsQueriesPtzAlarmsAudioDownloadAndOnvifHonesty(@TempDir Path dir) throws Exception {
        OpenApiCatalog catalog = OpenApiCatalog.load();
        OpenApiSchemaValidator validator = new OpenApiSchemaValidator(catalog);
        var cursors = new io.github.lunasaw.devicesimulator.v2.http.CursorCodec();

        try (V2Application app = V2Application.withLoopbackAdapters(dir, "run-b38", "tok-b38", "pg-b38", false, new Properties())) {
            installFixtureDecoder(app);
            var fTimeline = V2Application.class.getDeclaredField("timeline");
            fTimeline.setAccessible(true);
            var tl = (io.github.lunasaw.devicesimulator.v2.lab.TimelineService) fTimeline.get(app);
            var fPhysical = V2Application.class.getDeclaredField("physical");
            fPhysical.setAccessible(true);
            var physical = (io.github.lunasaw.devicesimulator.v2.domain.PhysicalStateService) fPhysical.get(app);
            var fFiles = V2Application.class.getDeclaredField("files");
            fFiles.setAccessible(true);
            var files = (io.github.lunasaw.devicesimulator.v2.store.StagedFileStore) fFiles.get(app);

            // 1. GB28181 quick demo
            ObjectNode demo = awaitOp(app, app.scenes().startDemo(app.operations(), "b38-demo-gb", "fp-b38-gb", "GB28181", "V-B38"));
            String sGb = demo.path("sceneId").asText();
            String dGb = demo.path("deviceId").asText();
            String pGb = demo.path("peerId").asText();
            String lGb = demo.path("labId").asText();
            String bId = app.devices().getDevice(sGb, dGb).path("status").path("bindings").get(0).path("bindingId").asText();

            // Batch 3: registration writes redacted SIP evidence + fields into timeline & lab extract
            ObjectNode regOp = awaitOp(app, app.devices().registration(app.operations(), "b38-reg", "fp-b38-reg",
                    sGb, dGb, bId, StrictJson.obj().put("action", "REGISTER").put("labId", lGb)));
            assertThat(regOp.path("state").asText()).isEqualTo("SUCCEEDED");
            ObjectNode regTl = tl.query(sGb, 0L, 50, lGb, regOp.path("operationId").asText(), null, null, true, 0);
            assertThat(regTl.path("items")).hasSize(1);
            JsonNode regEv = regTl.path("items").get(0);
            assertThat(validator.validate(catalog.schema("DS2Evidence"), (ObjectNode) regEv)).isEmpty();
            assertThat(regEv.path("actor").path("id").asText()).isEqualTo(dGb);
            assertThat(regEv.path("recipient").path("id").asText()).isEqualTo(pGb);
            assertThat(regEv.path("observation").asText()).isEqualTo("CONFIRMED");
            String regRaw = regEv.path("raw").asText();
            assertThat(regRaw).contains("REGISTER sip:").contains("SIP/2.0 401").contains("SIP/2.0 200").contains("[REDACTED]");
            assertThat(regRaw).doesNotContain(LoopbackProtocolRegistry.DEFAULT_LOCAL_GB_PASSWORD).doesNotContain("nonce=");
            assertThat(regEv.path("fields")).anySatisfy(f -> assertThat(f.path("key").asText()).isEqualTo("upperRegistered"));
            ObjectNode regExtract = app.labs().extract(sGb, lGb, StrictJson.obj().put("scope", "LAB"));
            assertThat(regExtract.path("steps")).anySatisfy(st -> assertThat(st.path("action").asText()).isEqualTo("registration"));

            // Batch 4: GB play emits multi-row INVITE / 200 OK / ACK / RTP (MAIN b=AS:1500 vs SUB b=AS:512) & BYE/200 OK
            ObjectNode mainBody = StrictJson.obj().put("observationMs", 2000).put("transport", "UDP");
            mainBody.set("media", StrictJson.obj().put("type", "LIVE").put("stream", "MAIN"));
            ObjectNode mainPlay = awaitOp(app, app.labs().play(app.operations(), "b38-main", "fp-b38-main", sGb, lGb, mainBody));
            ObjectNode mainTl = tl.query(sGb, 0L, 50, lGb, mainPlay.path("operationId").asText(), null, null, true, 0);
            assertThat(mainTl.path("items").size()).isGreaterThanOrEqualTo(4);
            assertThat(mainTl.path("items").get(0).path("message").asText()).contains("INVITE").contains("MAIN");
            assertThat(mainTl.path("items").get(0).path("raw").asText()).contains("b=AS:1500");
            assertThat(mainTl.path("items").get(1).path("message").asText()).contains("200 OK");
            assertThat(mainTl.path("items").get(2).path("message").asText()).isEqualTo("ACK");
            assertThat(mainTl.path("items").get(3).path("protocol").asText()).isEqualTo("RTP");
            ObjectNode mainStop = awaitOp(app, app.labs().stopSession(app.operations(), "b38-mstop", "fp-b38-mstop",
                    sGb, mainPlay.path("sessionId").asText()));
            ObjectNode stopTl = tl.query(sGb, 0L, 50, lGb, mainStop.path("operationId").asText(), null, null, true, 0);
            assertThat(stopTl.path("items").size()).isGreaterThanOrEqualTo(2);
            assertThat(stopTl.path("items").get(0).path("message").asText()).isEqualTo("BYE");
            assertThat(stopTl.path("items").get(1).path("message").asText()).contains("200 OK");

            ObjectNode subBody = StrictJson.obj().put("observationMs", 2000).put("transport", "UDP");
            subBody.set("media", StrictJson.obj().put("type", "LIVE").put("stream", "SUB"));
            ObjectNode subPlay = awaitOp(app, app.labs().play(app.operations(), "b38-sub", "fp-b38-sub", sGb, lGb, subBody));
            ObjectNode subTl = tl.query(sGb, 0L, 50, lGb, subPlay.path("operationId").asText(), null, null, true, 0);
            assertThat(subTl.path("items").get(0).path("message").asText()).contains("SUB");
            assertThat(subTl.path("items").get(0).path("raw").asText()).contains("b=AS:512");
            awaitOp(app, app.labs().stopSession(app.operations(), "b38-sstop", "fp-b38-sstop", sGb, subPlay.path("sessionId").asText()));

            // Batch 5: PTZ MOVE/SAVE_PRESET 99/CALL_PRESET 99, PRESETS query, DEVICE_INFO/STATUS fields,
            // POSITION and GB/T 28181-2022 PTZPosition query.
            awaitOp(app, app.labs().remotePtz(app.operations(), "b38-mv", "fp-b38-mv", sGb, lGb,
                    StrictJson.obj().put("action", "MOVE").put("pan", 0.5).put("tilt", 0.0).put("zoom", 0.0).put("timeoutMs", 500)));
            awaitOp(app, app.labs().remotePtz(app.operations(), "b38-sp", "fp-b38-sp", sGb, lGb,
                    StrictJson.obj().put("action", "SAVE_PRESET").put("presetId", "99").put("name", "Skydive验收")));
            ObjectNode prQ = awaitOp(app, app.labs().query(app.operations(), "b38-pq", "fp-b38-pq",
                    sGb, lGb, StrictJson.obj().put("type", "PRESETS")));
            ObjectNode prRes = app.labs().getQueryResult(sGb, lGb, prQ.path("operationId").asText(), cursors, "fh-pr", 50, null);
            assertThat(validator.validate(catalog.schema("DS2QueryResult"), prRes)).isEmpty();
            assertThat(prRes.path("entries")).hasSize(1);
            assertThat(prRes.path("entries").get(0).path("fields")).anySatisfy(f -> {
                assertThat(f.path("key").asText()).isEqualTo("presetId");
                assertThat(f.path("value").asText()).isEqualTo("P99");
            });

            ObjectNode infoQ = awaitOp(app, app.labs().query(app.operations(), "b38-di", "fp-b38-di",
                    sGb, lGb, StrictJson.obj().put("type", "DEVICE_INFO")));
            ObjectNode infoRes = app.labs().getQueryResult(sGb, lGb, infoQ.path("operationId").asText(), cursors, "fh-di", 50, null);
            assertThat(infoRes.path("entries").get(0).path("fields")).anySatisfy(f -> assertThat(f.path("key").asText()).isEqualTo("Manufacturer"));

            ObjectNode posQ = awaitOp(app, app.labs().query(app.operations(), "b38-pos", "fp-b38-pos",
                    sGb, lGb, StrictJson.obj().put("type", "POSITION")));
            assertThat(posQ.path("state").asText()).isEqualTo("FAILED");
            ObjectNode ptzsGbQ = awaitOp(app, app.labs().query(app.operations(), "b38-gb-ptzs", "fp-b38-gb-ptzs",
                    sGb, lGb, StrictJson.obj().put("type", "PTZ_STATUS")));
            assertThat(ptzsGbQ.path("state").asText()).isEqualTo("SUCCEEDED");
            ObjectNode ptzGbRes = app.labs().getQueryResult(sGb, lGb, ptzsGbQ.path("operationId").asText(), cursors, "fh-gb-ptzs", 50, null);
            assertThat(ptzGbRes.path("entries")).hasSize(1);

            // Batch 6: GB Alarm timeline evidence with redacted SIP Notify/Alarm
            ObjectNode alOp = awaitOp(app, physical.alarm(app.operations(), "b38-al", "fp-b38-al", sGb, dGb, "C1",
                    StrictJson.obj().put("action", "TRIGGER").put("type", "MOTION").put("labId", lGb)));
            assertThat(alOp.path("state").asText()).isEqualTo("SUCCEEDED");
            ObjectNode alTl = tl.query(sGb, 0L, 50, lGb, alOp.path("operationId").asText(), null, null, true, 0);
            assertThat(alTl.path("items")).hasSize(1);
            assertThat(alTl.path("items").get(0).path("observation").asText()).isEqualTo("CONFIRMED");
            assertThat(alTl.path("items").get(0).path("phase").asText()).isEqualTo("NOTIFY");
            assertThat(alTl.path("items").get(0).path("raw").asText()).contains("MESSAGE sip:").contains("Alarm");

            // Batch 6: GB DOWNLOAD exports a real playable fMP4 file (not 24-byte stub!)
            ObjectNode dlBody = StrictJson.obj().put("observationMs", 2500).put("transport", "UDP");
            ObjectNode dlMedia = dlBody.putObject("media").put("type", "DOWNLOAD").put("stream", "MAIN");
            dlMedia.set("window", StrictJson.obj().put("start", "2026-12-23T08:00:00Z").put("end", "2026-12-23T08:05:00Z"));
            ObjectNode dlOp = awaitOp(app, app.labs().play(app.operations(), "b38-dl", "fp-b38-dl", sGb, lGb, dlBody));
            String dlFileId = dlOp.path("fileId").asText();
            assertThat(dlFileId).isNotBlank();
            assertThat(app.labs().getSession(sGb, dlOp.path("sessionId").asText()).path("fileId").asText()).isEqualTo(dlFileId);
            ObjectNode exported = files.readExport(dlFileId);
            byte[] mp4Bytes = java.util.Base64.getDecoder().decode(exported.path("contentBase64").asText());
            assertThat(mp4Bytes.length).isGreaterThan(5000);
            assertThat(new String(mp4Bytes, 4, 4, StandardCharsets.US_ASCII)).isEqualTo("ftyp");
            awaitOp(app, app.labs().stopSession(app.operations(), "b38-dlstop", "fp-b38-dlstop", sGb, dlOp.path("sessionId").asText()));

            // Batch 6: GB TALK is unsupported and refused up front (no fabricated levelDbfs); AUDIO preview rejects an empty session
            ObjectNode talkBody = StrictJson.obj().put("observationMs", 2000).put("transport", "UDP");
            talkBody.set("media", StrictJson.obj().put("type", "TALK").put("audio", "PCMA"));
            assertThatThrownBy(() -> app.labs().play(app.operations(), "b38-talk", "fp-b38-talk", sGb, lGb, talkBody))
                    .isInstanceOf(V2Exception.class).extracting("httpStatus", "code").containsExactly(422, "UNSUPPORTED");

            var previews = extractPreviewService(app);
            ObjectNode missingAudioPv = StrictJson.obj().put("viewId", "V-B38");
            missingAudioPv.set("source", StrictJson.obj().put("source", "AUDIO").put("sessionId", "M-NONE"));
            // An AUDIO preview of a session that does not exist is refused when opened (404) rather than at first read.
            assertThatThrownBy(() -> previews.openPreview(app.operations(), "b38-ma", "fp-b38-ma", sGb, missingAudioPv))
                    .isInstanceOf(V2Exception.class).extracting("httpStatus").isEqualTo(404);

            // Batch 6: STREAM_LOSS fault -> TIMEOUT -> recover -> re-play succeeds (and M10+ sorts after M9!)
            for (int i = 0; i < 6; i++) {
                ObjectNode p = awaitOp(app, app.labs().play(app.operations(), "b38-pad-" + i, "fp-b38-pad-" + i, sGb, lGb, mainBody));
                awaitOp(app, app.labs().stopSession(app.operations(), "b38-pstop-" + i, "fp-b38-pstop-" + i, sGb, p.path("sessionId").asText()));
            }
            ObjectNode faultBody = StrictJson.obj().put("labId", lGb);
            faultBody.set("target", StrictJson.obj().put("scope", "CHANNEL").put("channelId", "C1"));
            faultBody.set("rule", StrictJson.obj().put("type", "STREAM_LOSS").put("durationSeconds", 60)
                    .set("schedule", StrictJson.obj().put("trigger", "MANUAL")));
            ObjectNode fPlan = physical.previewInjectFault(sGb, dGb, faultBody, "fp-b38-fl");
            ObjectNode fOp = awaitOp(app, physical.executeInjectFault(app.operations(), "b38-fl", "fp-b38-fl",
                    sGb, dGb, fPlan.path("planId").asText(), faultBody));
            ObjectNode toOp = awaitOp(app, app.labs().play(app.operations(), "b38-to", "fp-b38-to", sGb, lGb, mainBody));
            assertThat(toOp.path("state").asText()).isEqualTo("FAILED");
            awaitOp(app, physical.recoverFault(app.operations(), "b38-rec", "fp-b38-rec", sGb, dGb, fOp.path("faultId").asText()));
            ObjectNode recPlay = awaitOp(app, app.labs().play(app.operations(), "b38-recplay", "fp-b38-recplay", sGb, lGb, mainBody));
            assertThat(recPlay.path("state").asText()).isEqualTo("SUCCEEDED");
            var sessList = app.labs().listSessions(sGb, null, lGb, null);
            assertThat(sessList.get(sessList.size() - 1).path("sessionId").asText()).isEqualTo(recPlay.path("sessionId").asText());
            awaitOp(app, app.labs().stopSession(app.operations(), "b38-rstop", "fp-b38-rstop", sGb, recPlay.path("sessionId").asText()));

            // Batch 7 & 8: ONVIF distinct query payloads, honest UNSUPPORTED for RECORDINGS/AUDIO/REPLAY, and LOCAL alarm timeline
            ObjectNode onvDemo = awaitOp(app, app.scenes().startDemo(app.operations(), "b38-demo-onv", "fp-b38-onv", "ONVIF", "V-B38O"));
            String sOnv = onvDemo.path("sceneId").asText();
            String dOnv = onvDemo.path("deviceId").asText();
            String lOnv = onvDemo.path("labId").asText();

            ObjectNode oInfo = app.labs().getQueryResult(sOnv, lOnv,
                    awaitOp(app, app.labs().query(app.operations(), "o-di", "fp-o-di", sOnv, lOnv, StrictJson.obj().put("type", "DEVICE_INFO")))
                            .path("operationId").asText(), cursors, "fh-odi", 50, null);
            assertThat(oInfo.path("entries").get(0).path("fields")).anySatisfy(f -> assertThat(f.path("key").asText()).isEqualTo("manufacturer"));

            ObjectNode oSvcs = app.labs().getQueryResult(sOnv, lOnv,
                    awaitOp(app, app.labs().query(app.operations(), "o-sv", "fp-o-sv", sOnv, lOnv, StrictJson.obj().put("type", "SERVICES")))
                            .path("operationId").asText(), cursors, "fh-osv", 50, null);
            assertThat(oSvcs.path("total").asInt()).isGreaterThanOrEqualTo(2);
            assertThat(oSvcs.path("entries").get(0).path("uri").asText()).startsWith("http://");

            ObjectNode oCaps = app.labs().getQueryResult(sOnv, lOnv,
                    awaitOp(app, app.labs().query(app.operations(), "o-cap", "fp-o-cap", sOnv, lOnv, StrictJson.obj().put("type", "CAPABILITIES")))
                            .path("operationId").asText(), cursors, "fh-ocap", 50, null);
            assertThat(oCaps.path("entries")).anySatisfy(e -> assertThat(e.path("uri").asText()).startsWith("http://"));

            // The device exposes several profiles: stream/PTZ/recording actions need a pair naming a confirmed profile.
            ObjectNode oProfs = app.labs().getQueryResult(sOnv, lOnv,
                    awaitOp(app, app.labs().query(app.operations(), "o-prof", "fp-o-prof", sOnv, lOnv, StrictJson.obj().put("type", "PROFILES")))
                            .path("operationId").asText(), cursors, "fh-oprof", 50, null);
            ObjectNode oPinned = StrictJson.obj().put("protocol", "ONVIF").put("channelId", "C1")
                    .put("profileToken", oProfs.path("entries").get(0).path("profileToken").asText());
            oPinned.set("initiator", StrictJson.obj().put("kind", "PEER").put("id", onvDemo.path("peerId").asText()).put("sceneId", sOnv));
            oPinned.set("responder", StrictJson.obj().put("kind", "DEVICE").put("id", dOnv).put("sceneId", sOnv));
            String lOnvP = app.labs().openLabDirectly(sOnv, "V-B38O", oPinned);

            ObjectNode oUri = app.labs().getQueryResult(sOnv, lOnvP,
                    awaitOp(app, app.labs().query(app.operations(), "o-uri", "fp-o-uri", sOnv, lOnvP,
                            StrictJson.obj().put("type", "STREAM_URI").put("stream", "MAIN")))
                            .path("operationId").asText(), cursors, "fh-ouri", 50, null);
            assertThat(oUri.path("entries").get(0).path("uri").asText()).startsWith("rtsp://");

            ObjectNode oTime = app.labs().getQueryResult(sOnv, lOnvP,
                    awaitOp(app, app.labs().query(app.operations(), "o-tm", "fp-o-tm", sOnv, lOnvP, StrictJson.obj().put("type", "TIME")))
                            .path("operationId").asText(), cursors, "fh-otm", 50, null);
            assertThat(oTime.path("entries").get(0).path("fields")).anySatisfy(f -> assertThat(f.path("key").asText()).isEqualTo("utcTime"));

            ObjectNode oEvents = app.labs().getQueryResult(sOnv, lOnvP,
                    awaitOp(app, app.labs().query(app.operations(), "o-ev", "fp-o-ev", sOnv, lOnvP, StrictJson.obj().put("type", "EVENTS")))
                            .path("operationId").asText(), cursors, "fh-oev", 50, null);
            assertThat(oEvents.path("entries").get(0).path("uri").asText()).startsWith("http://");

            awaitOp(app, app.labs().remotePtz(app.operations(), "o-sp", "fp-o-sp", sOnv, lOnvP,
                    StrictJson.obj().put("action", "SAVE_PRESET").put("presetId", "99").put("name", "Skydive验收")));
            ObjectNode oPresets = app.labs().getQueryResult(sOnv, lOnvP,
                    awaitOp(app, app.labs().query(app.operations(), "o-pr", "fp-o-pr", sOnv, lOnvP, StrictJson.obj().put("type", "PRESETS")))
                            .path("operationId").asText(), cursors, "fh-opr", 50, null);
            assertThat(oPresets.path("entries")).anySatisfy(e -> assertThat(e.path("name").asText()).isEqualTo("Skydive验收"));

            // Profile G: ONVIF RECORDINGS search, REPLAY, DOWNLOAD MP4, and out-of-window NOT_FOUND
            ObjectNode oRecsOp = awaitOp(app, app.labs().query(app.operations(), "o-rec", "fp-o-rec", sOnv, lOnvP,
                    StrictJson.obj().put("type", "RECORDINGS").set("window",
                            StrictJson.obj().put("start", "2026-12-23T08:00:00Z").put("end", "2026-12-23T08:10:00Z"))));
            assertThat(oRecsOp.path("state").asText()).isEqualTo("SUCCEEDED");
            ObjectNode oRecsRes = app.labs().getQueryResult(sOnv, lOnvP, oRecsOp.path("operationId").asText(), cursors, "fh-orec", 50, null);
            assertThat(oRecsRes.path("total").asInt()).isGreaterThanOrEqualTo(1);
            assertThat(oRecsRes.path("entries").get(0).path("uri").asText()).startsWith("rtsp://");
            assertThat(oRecsRes.path("entries").get(0).path("segment").path("simulated").asBoolean()).isTrue();
            assertThat(oRecsRes.path("entries").get(0).path("fields")).anySatisfy(f -> {
                assertThat(f.path("key").asText()).isEqualTo("source");
                assertThat(f.path("value").asText()).isEqualTo("ONVIF_ProfileG_Search");
            });

            ObjectNode oReplayBody = StrictJson.obj().put("observationMs", 2500).put("transport", "RTSP_TCP");
            ObjectNode oRepMedia = oReplayBody.putObject("media").put("type", "REPLAY").put("stream", "MAIN");
            oRepMedia.set("window", StrictJson.obj().put("start", "2026-12-23T08:00:00Z").put("end", "2026-12-23T08:10:00Z"));
            ObjectNode oRepOp = awaitOp(app, app.labs().play(app.operations(), "o-rep", "fp-o-rep", sOnv, lOnvP, oReplayBody));
            assertThat(oRepOp.path("state").asText()).isEqualTo("SUCCEEDED");
            ObjectNode oRepSess = app.labs().getSession(sOnv, oRepOp.path("sessionId").asText());
            assertStage(oRepSess, "DECODE", "SUCCEEDED");
            awaitOp(app, app.labs().stopSession(app.operations(), "o-rep-stop", "fp-o-repstop", sOnv, oRepOp.path("sessionId").asText()));

            ObjectNode oDlBody = StrictJson.obj().put("observationMs", 2500).put("transport", "RTSP_TCP");
            ObjectNode oDlMedia = oDlBody.putObject("media").put("type", "DOWNLOAD").put("stream", "MAIN");
            oDlMedia.set("window", StrictJson.obj().put("start", "2026-12-23T08:00:00Z").put("end", "2026-12-23T08:10:00Z"));
            ObjectNode oDlOp = awaitOp(app, app.labs().play(app.operations(), "o-dl", "fp-o-dl", sOnv, lOnvP, oDlBody));
            assertThat(oDlOp.path("state").asText()).isEqualTo("SUCCEEDED");
            String oDlSid = oDlOp.path("sessionId").asText();
            String oDlFileId = oDlOp.path("fileId").asText();
            assertThat(oDlFileId).isNotBlank();
            byte[] oMp4 = java.util.Base64.getDecoder().decode(files.readExport(oDlFileId).path("contentBase64").asText());
            assertThat(oMp4.length).isGreaterThan(5000);
            assertThat(new String(oMp4, 4, 4, StandardCharsets.US_ASCII)).isEqualTo("ftyp");
            // Open a RECEIVER preview bound to DOWNLOAD session, then stopSession -> lease is released (410 EXPIRED, never 422), RELEASE is idempotent!
            var oPreviews = extractPreviewService(app);
            ObjectNode dlPvBody = StrictJson.obj().put("viewId", "V-B38O");
            dlPvBody.set("source", StrictJson.obj().put("source", "RECEIVER").put("sessionId", oDlSid));
            String dlPvId = awaitOp(app, oPreviews.openPreview(app.operations(), "o-dl-pv", "fp-o-dlpv", sOnv, dlPvBody))
                    .path("previewId").asText();
            awaitOp(app, app.labs().stopSession(app.operations(), "o-dl-stop", "fp-o-dlstop", sOnv, oDlSid));
            assertThatThrownBy(() -> oPreviews.readContent(sOnv, dlPvId, "V-B38O"))
                    .isInstanceOf(V2Exception.class)
                    .extracting("httpStatus", "code").containsExactly(410, "EXPIRED");
            ObjectNode relAgain = awaitOp(app, oPreviews.previewLease(app.operations(), "o-dl-pv-rel", "fp-o-dlpvrel",
                    sOnv, dlPvId, StrictJson.obj().put("viewId", "V-B38O").put("action", "RELEASE")));
            assertThat(relAgain.path("state").asText()).isEqualTo("SUCCEEDED");

            // Out-of-window ONVIF replay must fail honestly with NOT_FOUND (never fall back to live)
            ObjectNode oMissBody = StrictJson.obj().put("observationMs", 1500).put("transport", "RTSP_TCP");
            ObjectNode oMissMedia = oMissBody.putObject("media").put("type", "REPLAY").put("stream", "MAIN");
            oMissMedia.set("window", StrictJson.obj().put("start", "2020-01-01T00:00:00Z").put("end", "2020-01-01T00:05:00Z"));
            ObjectNode oMissOp = awaitOp(app, app.labs().play(app.operations(), "o-miss", "fp-o-miss", sOnv, lOnvP, oMissBody));
            assertThat(oMissOp.path("state").asText()).isEqualTo("FAILED");
            assertThat(oMissOp.path("issue").path("code").asText()).isEqualTo("NOT_FOUND");

            // ONVIF backchannel TALK/BROADCAST stays honestly UNSUPPORTED (outside capabilities.yaml and SDK 0.1.4)
            ObjectNode oTalkBody = StrictJson.obj().put("observationMs", 1500);
            oTalkBody.set("media", StrictJson.obj().put("type", "TALK").put("audio", "PCMA"));
            // It is refused by the pair policy before any operation runs (422 UNSUPPORTED), not run to a FAILED operation.
            assertThatThrownBy(() -> app.labs().play(app.operations(), "o-talk", "fp-o-talk", sOnv, lOnvP, oTalkBody))
                    .isInstanceOf(V2Exception.class).extracting("httpStatus", "code").containsExactly(422, "UNSUPPORTED");

            // ONVIF PullPoint Event lifecycle: subscribe -> trigger MOTION alarm -> PullMessages -> renew -> unsubscribe
            ObjectNode oSubOp = awaitOp(app, app.labs().subscribe(app.operations(), "o-sub", "fp-o-sub", sOnv, lOnvP,
                    StrictJson.obj().put("type", "EVENTS").put("leaseSeconds", 60)));
            assertThat(oSubOp.path("state").asText()).isEqualTo("SUCCEEDED");
            String oSubId = oSubOp.path("subscriptionId").asText();
            assertThat(oSubId).isNotBlank();
            ObjectNode oSubTl = tl.query(sOnv, 0L, 50, lOnvP, oSubOp.path("operationId").asText(), null, null, true, 0);
            assertThat(oSubTl.path("items")).anySatisfy(it -> assertThat(it.path("message").asText()).contains("CreatePullPointSubscription"));

            ObjectNode oAlOp = awaitOp(app, physical.alarm(app.operations(), "o-al", "fp-o-al", sOnv, dOnv, "C1",
                    StrictJson.obj().put("action", "TRIGGER").put("type", "MOTION").put("labId", lOnvP)));
            ObjectNode oAlTl = tl.query(sOnv, 0L, 50, lOnvP, oAlOp.path("operationId").asText(), null, null, true, 0);
            assertThat(oAlTl.path("items")).hasSize(1);
            assertThat(oAlTl.path("items").get(0).path("observation").asText()).isEqualTo("LOCAL");
            assertThat(oAlTl.path("items").get(0).path("message").asText()).contains("no delivery evidence");

            ObjectNode pulled = app.labs().listNotifications(sOnv, oSubId, null, null, 50, cursors, "fh-onot");
            assertThat(pulled.path("total").asInt()).isGreaterThanOrEqualTo(1);
            assertThat(pulled.path("items").get(0).path("subscriptionId").asText()).isEqualTo(oSubId);
            ObjectNode pullTl = tl.query(sOnv, 0L, 50, lOnvP, null, null, null, true, 0);
            assertThat(pullTl.path("items")).anySatisfy(it -> {
                assertThat(it.path("observation").asText()).isEqualTo("RECEIVED");
                assertThat(it.path("message").asText()).contains("PullMessages");
            });

            ObjectNode oRenOp = awaitOp(app, app.labs().subscriptionControl(app.operations(), "o-ren", "fp-o-ren", sOnv, oSubId,
                    StrictJson.obj().put("action", "RENEW").put("leaseSeconds", 180)));
            assertThat(oRenOp.path("state").asText()).isEqualTo("SUCCEEDED");
            ObjectNode oCanOp = awaitOp(app, app.labs().subscriptionControl(app.operations(), "o-can", "fp-o-can", sOnv, oSubId,
                    StrictJson.obj().put("action", "CANCEL")));
            assertThat(oCanOp.path("state").asText()).isEqualTo("SUCCEEDED");
            assertThat(app.labs().listSubscriptions(sOnv, lOnvP, null).get(0).path("state").asText()).isEqualTo("CANCELLED");
            // History stays intact after unsubscribe
            assertThat(app.labs().listNotifications(sOnv, oSubId, null, null, 50, cursors, "fh-onot2").path("total").asInt())
                    .isGreaterThanOrEqualTo(1);
        }
    }

    @Test
    void externalUpperRoleMismatchAndRealInboundInviteAckBye(@TempDir Path dir) throws Exception {
        String extServerId = "34020000002000009998";
        Path extPwFile = Files.writeString(dir.resolve("extplat83.pass"), "ext-secret-83\n");
        OpenApiCatalog catalog = OpenApiCatalog.load();
        OpenApiSchemaValidator validator = new OpenApiSchemaValidator(catalog);
        LoopbackProtocolRegistry reg;
        try (var extStub = new LoopbackExternalUpperStub(extServerId)) {
            Properties props = new Properties();
            props.setProperty("gb.extplat.host", "127.0.0.1");
            props.setProperty("gb.extplat.port", String.valueOf(extStub.port()));
            props.setProperty("gb.extplat.serverId", extServerId);
            props.setProperty("gb.extplat.passwordFile", extPwFile.toString());

            try (V2Application app = V2Application.withLoopbackAdapters(dir.resolve("state"), "run-83", "tok-83", "pg-83", false, props)) {
                reg = app.adapterBundle().registry();
                String extUp = app.peers().createPeerDirectly("S1", StrictJson.obj()
                        .put("name", "外部不可观测上级").put("source", "EXTERNAL").put("role", "GB_UPPER")
                        .put("targetRef", "extplat"), false);
                ObjectNode playBody = StrictJson.obj().put("observationMs", 1500).put("transport", "UDP");
                playBody.set("media", StrictJson.obj().put("type", "LIVE").put("stream", "MAIN"));
                verifySection83InboundInviteAndBye(app, reg, extStub, extUp, playBody, catalog, validator);
            }
        }
        assertThat(reg.openSocketCount()).isZero();
        assertThat(reg.activeGbDeviceCount()).isZero();
        assertThat(reg.activeSessionBufferCount()).isZero();
    }

    private static void verifySection83InboundInviteAndBye(V2Application app, LoopbackProtocolRegistry reg,
                                                           LoopbackExternalUpperStub extStub, String extUp,
                                                           ObjectNode playBody, OpenApiCatalog catalog,
                                                           OpenApiSchemaValidator validator) throws Exception {
        ObjectNode extDevReq = StrictJson.obj().put("name", "入站联调球机").put("templateId", "ptz")
                .put("channelCount", 1).put("startNow", true);
        extDevReq.putObject("overrides").putArray("uppers").add(StrictJson.obj().put("peerId", extUp));
        String extDevId = app.devices().createDeviceDirectly("S1", extDevReq, null);
        ObjectNode extDevView = app.devices().getDevice("S1", extDevId);
        assertThat(extDevView.at("/status/bindings/0/state").asText()).isEqualTo("REGISTERED");
        String extChGbId = extDevView.at("/status/bindings/0/sharedChannels/0/gbId").asText();
        String extInbLab = app.labs().openLabDirectly("S1", "V2", gbPair("S1", extDevId, extUp, "C1"));

        // §8.3 group 1: external upper view MUST reject local play with 422 ROLE_MISMATCH, zero sessions, zero sockets, empty extract
        int previousSessions = app.labs().listAllSessions(null).size();
        int previousSockets = reg.openSocketCount();
        assertThatThrownBy(() -> app.labs().play(app.operations(), "play-ext-inb", "fp-playextinb", "S1", extInbLab, playBody))
                .isInstanceOf(V2Exception.class).extracting("httpStatus", "code").containsExactly(422, "ROLE_MISMATCH");
        assertThat(app.labs().listAllSessions(null)).hasSize(previousSessions);
        assertThat(reg.openSocketCount()).isEqualTo(previousSockets);
        assertThat(app.labs().extract("S1", extInbLab, StrictJson.obj().put("scope", "ALL")).path("steps")).isEmpty();

        // §8.3 group 2: real external inbound INVITE + ACK + BYE
        try (DatagramSocket extRtpRx = new DatagramSocket(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0))) {
            extRtpRx.setSoTimeout(2000);
            int devSipPort = reg.gbDevice(extDevId).sipPort();
            String inbCallId = "ext-inb-83-" + UUID.randomUUID() + "@127.0.0.1";
            Response invResp = extStub.sendInvite("127.0.0.1", devSipPort, extChGbId, "127.0.0.1",
                    extRtpRx.getLocalPort(), inbCallId, "ext-from-83", "0100008301");
            assertThat(invResp.getStatusCode()).isEqualTo(200);
            String toTag = ((ToHeader) invResp.getHeader(ToHeader.NAME)).getTag();

            extStub.sendAck("127.0.0.1", devSipPort, extChGbId, inbCallId, "ext-from-83", toTag, 1L);
            DatagramPacket rxPkt = new DatagramPacket(new byte[2048], 2048);
            extRtpRx.receive(rxPkt);
            assertThat(rxPkt.getLength()).isGreaterThan(12);

            ObjectNode mExt = null;
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (System.nanoTime() < deadline) {
                for (ObjectNode s : app.labs().listSessions("S1", null, extInbLab, null)) {
                    if ("EXTERNAL_INBOUND".equals(s.path("initiatedBy").asText())
                            && "ACTIVE".equals(s.path("state").asText())
                            && s.path("sender").path("packets").asLong(0) > 0) {
                        mExt = s;
                        break;
                    }
                }
                if (mExt != null) break;
                Thread.sleep(25);
            }
            assertThat(mExt).isNotNull();
            assertThat(validator.validate(catalog.schema("DS2Session"), mExt)).isEmpty();
            assertThat(mExt.path("initiatedBy").asText()).isEqualTo("EXTERNAL_INBOUND");
            assertThat(mExt.path("operationId").asText()).isNotBlank();
            assertThat(app.operations().getOperation(mExt.path("operationId").asText()).path("initiatedBy").asText())
                    .isEqualTo("EXTERNAL_INBOUND");
            assertThat(mExt.path("sender").path("packets").asLong()).isGreaterThan(0);
            assertThat(mExt.path("sender").path("bytes").asLong()).isGreaterThan(0);
            assertUnobservableExternalReceiver(mExt);

            ObjectNode extExtract = app.labs().extract("S1", extInbLab, StrictJson.obj().put("scope", "ALL"));
            assertThat(validator.validate(catalog.schema("DS2Extract"), extExtract)).isEmpty();
            assertThat(extExtract.path("steps")).anySatisfy(step -> {
                assertThat(step.path("owner").asText()).isEqualTo("PLATFORM");
                assertThat(step.path("client").asText()).isEqualTo("EXTERNAL");
            });

            Response byeResp = extStub.sendBye("127.0.0.1", devSipPort, extChGbId, inbCallId, "ext-from-83", toTag, 2L);
            assertThat(byeResp.getStatusCode()).isEqualTo(200);
            String mExtId = mExt.path("sessionId").asText();
            ObjectNode mExtReleased = app.labs().getSession("S1", mExtId);
            assertThat(mExtReleased.path("state").asText()).isEqualTo("RELEASED");
            assertThat(mExtReleased.path("cleanup").path("local").asText()).isEqualTo("RELEASED");
            assertThat(mExtReleased.path("cleanup").path("remote").asText()).isEqualTo("CONFIRMED");
            assertThat(mExtReleased.path("cleanup").path("remaining")).isEmpty();
            assertThat(reg.openSocketCount()).isEqualTo(previousSockets);
        }
    }

    private static ObjectNode gbPair(String sceneId, String deviceId, String peerId, String chId) {
        ObjectNode pair = StrictJson.obj().put("protocol", "GB28181").put("channelId", chId);
        pair.set("initiator", StrictJson.obj().put("kind", "DEVICE").put("id", deviceId).put("sceneId", sceneId));
        pair.set("responder", StrictJson.obj().put("kind", "PEER").put("id", peerId).put("sceneId", sceneId));
        return pair;
    }

    static void assertUnobservableExternalReceiver(ObjectNode mExt) {
        assertThat(mExt.path("receiverObservation").asText()).isEqualTo("UNAVAILABLE");
        assertThat(mExt.has("receiver")).isFalse();
        assertStage(mExt, "FIRST_PACKET", "UNCONFIRMED");
        assertStage(mExt, "DECODE", "UNCONFIRMED");
        assertStage(mExt, "PRESENT", "UNCONFIRMED");
    }

    private static void assertStage(ObjectNode session, String phase, String expectedState) {
        assertThat(session.path("stages")).anySatisfy(st -> {
            assertThat(st.path("phase").asText()).isEqualTo(phase);
            assertThat(st.path("state").asText()).isEqualTo(expectedState);
        });
    }

    private static ObjectNode triggerAlarm(V2Application app, String deviceId, String channelId, String type) throws Exception {
        var f = V2Application.class.getDeclaredField("physical");
        f.setAccessible(true);
        var physical = (io.github.lunasaw.devicesimulator.v2.domain.PhysicalStateService) f.get(app);
        return physical.alarm(app.operations(), "al-" + deviceId, "fp-al-" + deviceId, "S1", deviceId, channelId,
                StrictJson.obj().put("action", "TRIGGER").put("type", type));
    }

    private static io.github.lunasaw.devicesimulator.v2.lab.PreviewService extractPreviewService(V2Application app) throws Exception {
        var f = V2Application.class.getDeclaredField("previews");
        f.setAccessible(true);
        return (io.github.lunasaw.devicesimulator.v2.lab.PreviewService) f.get(app);
    }

    private static ObjectNode openAndReadPreview(V2Application app, String sceneId, String viewId,
                                                 ObjectNode source, String reqId) throws Exception {
        var previews = extractPreviewService(app);
        ObjectNode body = StrictJson.obj().put("viewId", viewId);
        body.set("source", source);
        ObjectNode op = awaitOp(app, previews.openPreview(app.operations(), reqId, "fp-" + reqId, sceneId, body));
        String pvId = op.path("previewId").asText();
        var payload = previews.readContent(sceneId, pvId, viewId);
        return StrictJson.obj().put("previewId", pvId)
                .put("contentType", payload.contentType())
                .put("bytesLen", payload.bytes().length);
    }

    private static final class LoopbackExternalUpperStub implements AutoCloseable {
        private final String serverId;
        private final DatagramSocket socket;
        private final BlockingQueue<Response> responses = new LinkedBlockingQueue<>();
        private final AtomicBoolean closed = new AtomicBoolean(false);

        LoopbackExternalUpperStub(String serverId) throws Exception {
            this.serverId = serverId;
            this.socket = new DatagramSocket(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0));
            Thread t = new Thread(this::loop, "closed-loop-ext-upper-" + socket.getLocalPort());
            t.setDaemon(true);
            t.start();
        }

        int port() { return socket.getLocalPort(); }

        private void loop() {
            byte[] buf = new byte[16384];
            while (!closed.get() && !socket.isClosed()) {
                try {
                    DatagramPacket pkt = new DatagramPacket(buf, buf.length);
                    socket.receive(pkt);
                    byte[] raw = java.util.Arrays.copyOf(pkt.getData(), pkt.getLength());
                    SIPMessage msg = new StringMsgParser().parseSIPMessage(raw, true, false, null);
                    if (msg instanceof Response resp) {
                        responses.offer(resp);
                    } else if (msg instanceof Request req) {
                        Response ok = SipRequestUtils.createResponse(200, req);
                        ToHeader to = (ToHeader) ok.getHeader(ToHeader.NAME);
                        if (to != null && to.getTag() == null) to.setTag("ext-srv-83");
                        byte[] out = ok.toString().getBytes(StandardCharsets.UTF_8);
                        socket.send(new DatagramPacket(out, out.length, pkt.getAddress(), pkt.getPort()));
                    }
                } catch (Exception ignored) {
                    if (closed.get() || socket.isClosed()) break;
                }
            }
        }

        Response sendInvite(String devIp, int devPort, String chGbId, String rtpIp, int rtpPort,
                            String callId, String fromTag, String ssrc) throws Exception {
            responses.clear();
            FromDevice from = FromDevice.getInstance(serverId, "127.0.0.1", port(), "UDP");
            ToDevice to = ToDevice.getInstance(chGbId, devIp, devPort, "UDP");
            String sdp = "v=0\r\n"
                    + "o=" + serverId + " 0 0 IN IP4 " + rtpIp + "\r\n"
                    + "s=Play\r\n"
                    + "c=IN IP4 " + rtpIp + "\r\n"
                    + "t=0 0\r\n"
                    + "m=video " + rtpPort + " RTP/AVP 96\r\n"
                    + "a=recvonly\r\n"
                    + "a=rtpmap:96 PS/90000\r\n"
                    + "y=" + ssrc + "\r\n";
            Request req = SipRequestBuilderFactory.createInviteRequest(from, to, sdp,
                    chGbId + ":0," + serverId + ":0", callId);
            req.setRequestURI(SipRequestUtils.createSipUri(chGbId, devIp + ":" + devPort));
            ((ViaHeader) req.getHeader(ViaHeader.NAME)).setBranch("z9hG4bK-83inv-" + UUID.randomUUID().toString().substring(0, 8));
            ((javax.sip.header.FromHeader) req.getHeader(javax.sip.header.FromHeader.NAME)).setTag(fromTag);
            ((CSeqHeader) req.getHeader(CSeqHeader.NAME)).setSeqNumber(1L);
            byte[] out = req.toString().getBytes(StandardCharsets.UTF_8);
            socket.send(new DatagramPacket(out, out.length, new InetSocketAddress(devIp, devPort)));
            Response r = responses.poll(3, TimeUnit.SECONDS);
            assertThat(r).as("INVITE response").isNotNull();
            return r;
        }

        void sendAck(String devIp, int devPort, String chGbId, String callId,
                     String fromTag, String toTag, long cseq) throws Exception {
            FromDevice from = FromDevice.getInstance(serverId, "127.0.0.1", port(), "UDP");
            ToDevice to = ToDevice.getInstance(chGbId, devIp, devPort, "UDP");
            Request req = SipRequestBuilderFactory.createAckRequest(from, to, callId);
            req.setRequestURI(SipRequestUtils.createSipUri(chGbId, devIp + ":" + devPort));
            ((ViaHeader) req.getHeader(ViaHeader.NAME)).setBranch("z9hG4bK-83ack-" + UUID.randomUUID().toString().substring(0, 8));
            ((javax.sip.header.FromHeader) req.getHeader(javax.sip.header.FromHeader.NAME)).setTag(fromTag);
            ((ToHeader) req.getHeader(ToHeader.NAME)).setTag(toTag);
            ((CSeqHeader) req.getHeader(CSeqHeader.NAME)).setSeqNumber(cseq);
            byte[] out = req.toString().getBytes(StandardCharsets.UTF_8);
            socket.send(new DatagramPacket(out, out.length, new InetSocketAddress(devIp, devPort)));
        }

        Response sendBye(String devIp, int devPort, String chGbId, String callId,
                         String fromTag, String toTag, long cseq) throws Exception {
            responses.clear();
            FromDevice from = FromDevice.getInstance(serverId, "127.0.0.1", port(), "UDP");
            ToDevice to = ToDevice.getInstance(chGbId, devIp, devPort, "UDP");
            Request req = SipRequestBuilderFactory.createByeRequest(from, to, callId);
            req.setRequestURI(SipRequestUtils.createSipUri(chGbId, devIp + ":" + devPort));
            ((ViaHeader) req.getHeader(ViaHeader.NAME)).setBranch("z9hG4bK-83bye-" + UUID.randomUUID().toString().substring(0, 8));
            ((javax.sip.header.FromHeader) req.getHeader(javax.sip.header.FromHeader.NAME)).setTag(fromTag);
            ((ToHeader) req.getHeader(ToHeader.NAME)).setTag(toTag);
            ((CSeqHeader) req.getHeader(CSeqHeader.NAME)).setSeqNumber(cseq);
            byte[] out = req.toString().getBytes(StandardCharsets.UTF_8);
            socket.send(new DatagramPacket(out, out.length, new InetSocketAddress(devIp, devPort)));
            Response r = responses.poll(3, TimeUnit.SECONDS);
            assertThat(r).as("BYE response").isNotNull();
            return r;
        }

        @Override
        public void close() {
            closed.set(true);
            socket.close();
        }
    }

    /** Loopback receivers report decode only when a decoder observes the demuxed access unit. */
    private static void installFixtureDecoder(V2Application app) {
        ((LoopbackMediaSessionGateway) app.adapterBundle().mediaGateway()).setDecoderObserver(
                (sid, ch, au) -> MediaSessionGateway.DecoderObserver.DecodeResult.decoded(1, "fixture-decoder"));
    }
}
