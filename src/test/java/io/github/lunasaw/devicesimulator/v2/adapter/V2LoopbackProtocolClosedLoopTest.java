package io.github.lunasaw.devicesimulator.v2.adapter;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.devicesimulator.v2.V2Application;
import io.github.lunasaw.devicesimulator.v2.http.OpenApiCatalog;
import io.github.lunasaw.devicesimulator.v2.http.OpenApiSchemaValidator;
import io.github.lunasaw.devicesimulator.v2.http.StrictJson;
import io.github.lunasaw.devicesimulator.v2.http.V2Exception;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Properties;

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
        Properties props = new Properties();
        props.setProperty("gb.extplat.host", "127.0.0.1");
        props.setProperty("gb.extplat.port", "59999");

        OpenApiCatalog catalog = OpenApiCatalog.load();
        OpenApiSchemaValidator validator = new OpenApiSchemaValidator(catalog);

        LoopbackProtocolRegistry reg;
        try (V2Application app = V2Application.withLoopbackAdapters(dir, "run-gb", "tok-gb", "pg-gb", false, props)) {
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
            assertStage(m1, "SEND", "SUCCEEDED");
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

            // 10. External unobservable pair -> UNCONFIRMED & omits receiver (never zero-fills)
            String extLab = app.labs().openLabDirectly("S1", "V2", gbPair("S1", devId, extUp, "C1"));
            ObjectNode extPlayOp = awaitOp(app, app.labs().play(app.operations(), "play-ext", "fp-playext", "S1", extLab, playBody));
            ObjectNode mExt = app.labs().getSession("S1", extPlayOp.path("sessionId").asText());
            assertThat(mExt.path("receiverObservation").asText()).isEqualTo("UNAVAILABLE");
            assertThat(mExt.has("receiver")).isFalse();
            assertStage(mExt, "FIRST_PACKET", "UNCONFIRMED");
            assertStage(mExt, "DECODE", "UNCONFIRMED");
            assertStage(mExt, "PRESENT", "UNCONFIRMED");

            // 11. Cascade GB_LOWER registers to GB_UPPER with real Digest auth & unregisters cleanly
            ObjectNode lowerCfg = StrictJson.obj().put("name", "级联下级平台").put("source", "LOCAL").put("role", "GB_LOWER");
            lowerCfg.putArray("uppers").add(StrictJson.obj().put("peerId", up1));
            lowerCfg.putArray("sharedSources").add(StrictJson.obj().put("deviceId", devId).put("channelId", "C1"));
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

            // 4. Real ONVIF SOAP PTZ AbsoluteMove + SavePreset -> read back shared DeviceService PTZ state & SOAP GetStatus
            ObjectNode gotoBody = StrictJson.obj();
            ObjectNode cmd = gotoBody.putObject("command").put("action", "GOTO");
            cmd.set("pose", StrictJson.obj().put("panDeg", 270.0).put("tiltDeg", 45.0).put("zoom", 10.0));
            awaitOp(app, app.labs().remotePtz(app.operations(), "onv-ptz-1", "fp-onvptz1", "S1", labId, gotoBody));

            ObjectNode chAfter = app.devices().getChannel("S1", ipcId, "C1");
            assertThat(chAfter.path("ptz").path("pose").path("panDeg").asDouble()).isCloseTo(270.0, org.assertj.core.data.Offset.offset(1.0));
            assertThat(chAfter.path("ptz").path("pose").path("tiltDeg").asDouble()).isCloseTo(45.0, org.assertj.core.data.Offset.offset(1.0));

            ObjectNode ptzStatOp = awaitOp(app, app.labs().query(app.operations(), "onv-ptzs", "fp-onvptzs",
                    "S1", labId, StrictJson.obj().put("type", "PTZ_STATUS")));
            ObjectNode ptzStatRes = app.labs().getQueryResult("S1", labId, ptzStatOp.path("operationId").asText(),
                    new io.github.lunasaw.devicesimulator.v2.http.CursorCodec(), "fh-ptzs", 50, null);
            assertThat(ptzStatRes.path("entries")).hasSize(1);
            assertThat(ptzStatRes.path("entries").get(0).path("pose").path("pose").path("panDeg").asDouble())
                    .isCloseTo(270.0, org.assertj.core.data.Offset.offset(1.5));

            // 5. Real ONVIF RTSP TCP live session -> 5-stage DECODE=SUCCEEDED -> TEARDOWN
            ObjectNode playBody = StrictJson.obj().put("observationMs", 2500).put("transport", "RTSP_TCP");
            playBody.set("media", StrictJson.obj().put("type", "LIVE").put("stream", "MAIN"));
            ObjectNode playOp = awaitOp(app, app.labs().play(app.operations(), "onv-play", "fp-onvplay", "S1", labId, playBody));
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
            assertThat(nvrChOk.path("online").asBoolean()).isTrue();
            assertThat(nvrChOk.path("sourceStages")).hasSize(7);
            for (JsonNode st : nvrChOk.path("sourceStages")) {
                assertThat(st.path("state").asText()).isEqualTo("SUCCEEDED");
            }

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
            reg1 = app.adapterBundle().registry();

            // 1. GB28181 TALK duplex audio + AUDIO preview WAV
            String up = app.peers().createPeerDirectly("S1", StrictJson.obj()
                    .put("name", "对讲上级").put("source", "LOCAL").put("role", "GB_UPPER"), true);
            ObjectNode devReq = StrictJson.obj().put("name", "对讲设备").put("templateId", "ptz").put("startNow", true);
            devReq.putObject("overrides").putArray("uppers").add(StrictJson.obj().put("peerId", up));
            String devId = app.devices().createDeviceDirectly("S1", devReq, null);
            String labId = app.labs().openLabDirectly("S1", "V1", gbPair("S1", devId, up, "C1"));

            ObjectNode talkBody = StrictJson.obj().put("observationMs", 2000).put("transport", "UDP");
            talkBody.set("media", StrictJson.obj().put("type", "TALK").put("audio", "PCMA"));
            ObjectNode talkOp = awaitOp(app, app.labs().play(app.operations(), "talk-1", "fp-talk1", "S1", labId, talkBody));
            String talkSid = talkOp.path("sessionId").asText();
            ObjectNode talkSess = app.labs().getSession("S1", talkSid);
            assertThat(talkSess.path("state").asText()).isEqualTo("ACTIVE");
            assertThat(talkSess.path("direction").asText()).isEqualTo("DUPLEX");
            assertThat(talkSess.has("reverseSender")).isTrue();
            assertThat(talkSess.has("reverseReceiver")).isTrue();

            ObjectNode audioFwd = openAndReadPreview(app, "S1", "V1",
                    StrictJson.obj().put("source", "AUDIO").put("sessionId", talkSid).put("direction", "FORWARD"), "pv-af");
            ObjectNode audioRev = openAndReadPreview(app, "S1", "V1",
                    StrictJson.obj().put("source", "AUDIO").put("sessionId", talkSid).put("direction", "REVERSE"), "pv-ar");
            assertThat(audioFwd.path("contentType").asText()).isEqualTo("audio/wav");
            assertThat(audioRev.path("contentType").asText()).isEqualTo("audio/wav");
            awaitOp(app, app.labs().stopSession(app.operations(), "talk-stop", "fp-tstop", "S1", talkSid));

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

            ObjectNode udpPlay = StrictJson.obj().put("observationMs", 2000).put("transport", "RTSP_UDP");
            udpPlay.set("media", StrictJson.obj().put("type", "LIVE").put("stream", "SUB"));
            String oSid = awaitOp(app, app.labs().play(app.operations(), "onv-udp-play", "fp-onvudp", "S1", oLab, udpPlay))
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

    private static ObjectNode gbPair(String sceneId, String deviceId, String peerId, String chId) {
        ObjectNode pair = StrictJson.obj().put("protocol", "GB28181").put("channelId", chId);
        pair.set("initiator", StrictJson.obj().put("kind", "DEVICE").put("id", deviceId).put("sceneId", sceneId));
        pair.set("responder", StrictJson.obj().put("kind", "PEER").put("id", peerId).put("sceneId", sceneId));
        return pair;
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
}
