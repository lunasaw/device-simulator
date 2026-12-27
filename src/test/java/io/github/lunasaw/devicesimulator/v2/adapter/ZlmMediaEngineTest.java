package io.github.lunasaw.devicesimulator.v2.adapter;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import gov.nist.javax.sip.message.SIPMessage;
import io.github.lunasaw.devicesimulator.v2.V2Application;
import io.github.lunasaw.devicesimulator.v2.adapter.LoopbackProtocolRegistry.GbUpperController;
import io.github.lunasaw.devicesimulator.v2.adapter.MediaSessionGateway.DecoderObserver;
import io.github.lunasaw.devicesimulator.v2.adapter.MediaSessionGateway.PlayerObserver;
import io.github.lunasaw.devicesimulator.v2.adapter.MediaSessionGateway.SessionContext;
import io.github.lunasaw.devicesimulator.v2.http.OpenApiCatalog;
import io.github.lunasaw.devicesimulator.v2.http.OpenApiSchemaValidator;
import io.github.lunasaw.devicesimulator.v2.http.StrictJson;
import io.github.lunasaw.devicesimulator.v2.http.V2Exception;
import io.github.lunasaw.devicesimulator.v2.http.V2Router;
import io.github.lunasaw.devicesimulator.v2.lab.TimelineService;
import io.github.lunasaw.devicesimulator.v2.runtime.DeploymentPolicy;
import io.github.lunasaw.devicesimulator.v2.runtime.LogRingBuffer;
import io.github.lunasaw.sip.common.entity.FromDevice;
import io.github.lunasaw.sip.common.entity.ToDevice;
import io.github.lunasaw.sip.common.transmit.request.SipRequestBuilderFactory;
import io.github.lunasaw.sip.common.utils.SipRequestUtils;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.sip.header.CSeqHeader;
import javax.sip.header.CallIdHeader;
import javax.sip.header.ContactHeader;
import javax.sip.header.ToHeader;
import javax.sip.message.Request;
import javax.sip.message.Response;
import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static io.github.lunasaw.devicesimulator.v2.http.StrictJson.obj;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Pure offline Phase 2B regression suite for optional ZLM media engine & honest 5-stage + DEMUX evidence.
 * Uses an in-process loopback HttpServer (127.0.0.1:0) and loopback SIP device stub; zero containers or external traffic.
 */
class ZlmMediaEngineTest {
    private static final String ZLM_SECRET = "zlm-top-secret-987654321";
    private static final String UPPER_GB = "34020000002000000001";
    private static final String EXT_DEV_GB = "34020000001310000007";
    private static final String EXT_CH_GB = "34020000001310000007";

    private final OpenApiCatalog catalog = OpenApiCatalog.load();
    private final OpenApiSchemaValidator validator = new OpenApiSchemaValidator(catalog);

    // ==================== 1. Engine Config, Authorization & Boundary Isolation ====================

    @Test
    void zlmConfigMissingOrUnauthorizedIsRejectedWithoutFallingBackToBuiltin(@TempDir Path dir) throws Exception {
        // 1a. Default builtin engine rejects mediaEngine=ZLM and TCP modes with 422 UNSUPPORTED (never falls back)
        Properties builtinProps = new Properties();
        builtinProps.setProperty("v2.allowNoAuth", "true");
        try (var app = V2Application.withLoopbackAdapters(dir.resolve("builtin"), "run-b1", "tok", "pg", false, builtinProps);
             var dev = new FakeGbDevice(EXT_DEV_GB, EXT_CH_GB)) {
            var setup = setupExternalDeviceLab(app, dev);
            ObjectNode zlmPlay = playBody("UDP", "ZLM", null);
            assertThatThrownBy(() -> app.labs().play(app.operations(), "req-b-zlm", "fp-b-zlm", "S1", setup.labId, zlmPlay))
                    .isInstanceOf(V2Exception.class)
                    .extracting("httpStatus", "code").containsExactly(422, "UNSUPPORTED");
            assertThatThrownBy(() -> app.labs().play(app.operations(), "req-b-tcp", "fp-b-tcp", "S1", setup.labId,
                    playBody("TCP_PASSIVE", null, null)))
                    .isInstanceOf(V2Exception.class)
                    .extracting("httpStatus", "code").containsExactly(422, "UNSUPPORTED");
            ObjectNode capZlm = queryCapability(app, Map.of("action", "play", "sceneId", "S1", "labId", setup.labId,
                    "mediaEngine", "ZLM", "mediaTransport", "TCP_PASSIVE"));
            assertThat(capZlm.path("available").asBoolean()).isFalse();
            assertThat(capZlm.path("code").asText()).isEqualTo("UNSUPPORTED");
            assertThat(dev.inviteCount.get()).isZero();
            assertThat(app.labs().listAllSessions(null)).isEmpty();
        }

        // 1b. v2.media.engine=zlm with missing apiUrl / secret / mediaIp -> 422 UNSUPPORTED
        for (String missing : List.of("v2.zlm.apiUrl", "v2.zlm.secret", "v2.zlm.mediaIp")) {
            Properties props = zlmProps("http://127.0.0.1:18080", ZLM_SECRET, "127.0.0.1");
            props.remove(missing);
            try (var app = V2Application.withLoopbackAdapters(dir.resolve("miss-" + missing), "run-m-" + missing,
                    "tok", "pg", false, props);
                 var dev = new FakeGbDevice(EXT_DEV_GB, EXT_CH_GB)) {
                var setup = setupExternalDeviceLab(app, dev);
                assertThatThrownBy(() -> app.labs().play(app.operations(), "req-m", "fp-m", "S1", setup.labId,
                        playBody("UDP", "ZLM", null)))
                        .as("missing %s", missing)
                        .isInstanceOf(V2Exception.class)
                        .extracting("httpStatus", "code").containsExactly(422, "UNSUPPORTED");
                assertThat(dev.inviteCount.get()).isZero();
            }
        }

        // 1c. Unauthorized mediaIp (0.0.0.0, public IP) and unauthorized apiUrl (0.0.0.0, public IP, userinfo) -> 403 TARGET_DENIED
        List<String[]> badConfigs = List.of(
                new String[]{"http://127.0.0.1:18080", "0.0.0.0"},
                new String[]{"http://127.0.0.1:18080", "192.0.2.8"},
                new String[]{"http://127.0.0.1:18080", "192.168.10.10"},
                new String[]{"http://0.0.0.0:18080", "127.0.0.1"},
                new String[]{"http://192.0.2.9:18080", "127.0.0.1"},
                new String[]{"http://user:pass@127.0.0.1:18080", "127.0.0.1"}
        );
        int idx = 0;
        for (String[] pair : badConfigs) {
            Properties props = zlmProps(pair[0], ZLM_SECRET, pair[1]);
            try (var app = V2Application.withLoopbackAdapters(dir.resolve("denied-" + (++idx)), "run-d-" + idx,
                    "tok", "pg", false, props);
                 var dev = new FakeGbDevice(EXT_DEV_GB, EXT_CH_GB)) {
                var setup = setupExternalDeviceLab(app, dev);
                assertThatThrownBy(() -> app.labs().play(app.operations(), "req-d", "fp-d", "S1", setup.labId,
                        playBody("UDP", "ZLM", null)))
                        .as("apiUrl=%s mediaIp=%s", pair[0], pair[1])
                        .isInstanceOf(V2Exception.class)
                        .extracting("httpStatus", "code").containsExactly(403, "TARGET_DENIED");
                assertThat(dev.inviteCount.get()).isZero();
            }
        }

        // 1d. Ambiguous TCP without tcpMode and conflicting transport/tcpMode -> 422 UNSUPPORTED (never downgrades to UDP)
        try (var zlm = new FakeZlmServer();
             var app = V2Application.withLoopbackAdapters(dir.resolve("ambig"), "run-ambig", "tok", "pg", false,
                     zlmProps(zlm.apiUrl(), ZLM_SECRET, "127.0.0.1"));
             var dev = new FakeGbDevice(EXT_DEV_GB, EXT_CH_GB)) {
            var setup = setupExternalDeviceLab(app, dev);
            assertThatThrownBy(() -> app.labs().play(app.operations(), "req-tcp-no-mode", "fp-1", "S1", setup.labId,
                    playBody("TCP", "ZLM", null)))
                    .isInstanceOf(V2Exception.class)
                    .extracting("httpStatus", "code").containsExactly(422, "UNSUPPORTED");
            assertThatThrownBy(() -> app.labs().play(app.operations(), "req-tcp-conflict", "fp-2", "S1", setup.labId,
                    playBody("TCP_PASSIVE", "ZLM", "TCP_ACTIVE")))
                    .isInstanceOf(V2Exception.class)
                    .extracting("httpStatus", "code").containsExactly(422, "UNSUPPORTED");
            assertThat(zlm.callCount("/index/api/openRtpServer")).isZero();
            assertThat(dev.inviteCount.get()).isZero();
        }
    }

    @Test
    void engineSwitchOnlyAffectsSubsequentSessionsAndExternalReceiverNeverUsesLocalZlm(@TempDir Path dir) throws Exception {
        try (var zlm = new FakeZlmServer();
             var dev = new FakeGbDevice(EXT_DEV_GB, EXT_CH_GB)) {
            Properties props = zlmProps(zlm.apiUrl(), ZLM_SECRET, "127.0.0.1");
            try (var app = V2Application.withLoopbackAdapters(dir.resolve("switch"), "run-sw", "tok", "pg", false, props)) {
                var setup = setupExternalDeviceLab(app, dev);
                zlm.setTracksAvailable(true);
                dev.answerMode = FakeGbDevice.AnswerMode.UDP;

                // Session 1 on ZLM
                ObjectNode opZlm = awaitOp(app, app.labs().play(app.operations(), "sw-1", "fp-sw1", "S1", setup.labId,
                        playBody("UDP", "ZLM", null)));
                String sid1 = opZlm.path("sessionId").asText();
                ObjectNode sess1 = app.labs().getSession("S1", sid1);
                assertSchema("DS2Session", sess1);
                assertThat(sess1.path("mediaEngine").asText()).isEqualTo("ZLM");
                assertThat(zlm.callCount("/index/api/openRtpServer")).isEqualTo(1);

                // Switch deployment property to builtin for subsequent sessions
                props.setProperty("v2.media.engine", "builtin");

                // Subsequent ZLM request is rejected (no downgrade), while existing ZLM session still owns its ZLM stream
                assertThatThrownBy(() -> app.labs().play(app.operations(), "sw-2", "fp-sw2", "S1", setup.labId,
                        playBody("UDP", "ZLM", null)))
                        .isInstanceOf(V2Exception.class)
                        .extracting("httpStatus", "code").containsExactly(422, "UNSUPPORTED");

                // Stopping session 1 still closes its ZLM stream cleanly
                ObjectNode stop1 = awaitOp(app, app.labs().stopSession(app.operations(), "sw-stop1", "fp-sws1", "S1", sid1));
                assertThat(stop1.path("state").asText()).isEqualTo("SUCCEEDED");
                assertThat(zlm.callCount("/index/api/closeRtpServer")).isEqualTo(1);

                // C2/C5 external receiver (receiverObservable=false) is NEVER observed by local ZLM
                props.setProperty("v2.media.engine", "zlm");
                var gw = (LoopbackMediaSessionGateway) app.adapterBundle().mediaGateway();
                var extObs = gw.startSession(new SessionContext("S1", setup.labId, "M-EXT-NO", "GB28181",
                        setup.managedId, EXT_CH_GB, setup.upperPeerId, "UDP",
                        obj().put("type", "LIVE"), 400, false, EXT_DEV_GB, EXT_CH_GB, setup.leaseId,
                        "ZLM", null, app.runtime().instanceId(), app.runtime().runId(), 1L));
                assertThat(extObs.sessionState()).isEqualTo("FAILED");
                assertThat(extObs.issue().path("code").asText()).isEqualTo("UNSUPPORTED");
                assertThat(zlm.callCount("/index/api/openRtpServer")).isEqualTo(1);
            }
        }
    }

    // ==================== 2. ZLM UDP (tcp_mode=0) & SIGNAL_ONLY ====================

    @Test
    void zlmUdpNegotiationAndSignalOnlyNeverCallConnectOrLeakLease(@TempDir Path dir) throws Exception {
        try (var zlm = new FakeZlmServer();
             var dev = new FakeGbDevice(EXT_DEV_GB, EXT_CH_GB)) {
            zlm.setTracksAvailable(true);
            dev.answerMode = FakeGbDevice.AnswerMode.UDP;
            Properties props = zlmProps(zlm.apiUrl(), ZLM_SECRET, "127.0.0.1");
            try (var app = V2Application.withLoopbackAdapters(dir.resolve("udp"), "run-udp", "tok", "pg", false, props)) {
                var setup = setupExternalDeviceLab(app, dev);

                ObjectNode op = awaitOp(app, app.labs().play(app.operations(), "udp-1", "fp-udp1", "S1", setup.labId,
                        playBody("UDP", "ZLM", null)));
                String sid = op.path("sessionId").asText();
                ObjectNode sess = app.labs().getSession("S1", sid);
                assertSchema("DS2Session", sess);
                assertThat(sess.path("mediaEngine").asText()).isEqualTo("ZLM");
                assertThat(sess.path("transport").asText()).isEqualTo("UDP");
                assertThat(sess.has("tcpMode")).isFalse();
                assertThat(sess.path("state").asText()).isEqualTo("ACTIVE");

                // Verify exact openRtpServer wire contract & NO connectRtpServer
                var openReq = zlm.lastRequest("/index/api/openRtpServer");
                assertThat(openReq.query()).isNullOrEmpty();
                assertThat(openReq.form()).containsEntry("vhost", "__defaultVhost__")
                        .containsEntry("app", "rtp")
                        .containsEntry("port", "0")
                        .containsEntry("tcp_mode", "0")
                        .containsEntry("local_ip", "127.0.0.1")
                        .containsEntry("secret", ZLM_SECRET);
                String streamId = openReq.form().get("stream_id");
                assertThat(streamId).contains(app.runtime().instanceId(), "run-udp", "S1", sid);
                assertThat(zlm.callCount("/index/api/connectRtpServer")).isZero();

                // Verify SDP offer used ZLM open port and RTP/AVP without setup/connection
                assertThat(dev.lastOfferSdp.get()).contains("c=IN IP4 127.0.0.1")
                        .contains("m=video 15000 RTP/AVP 96")
                        .doesNotContain("a=setup:")
                        .doesNotContain("a=connection:new");

                // Stop releases owned stream cleanly
                ObjectNode stopOp = awaitOp(app, app.labs().stopSession(app.operations(), "udp-stop", "fp-us", "S1", sid));
                assertThat(stopOp.path("state").asText()).isEqualTo("SUCCEEDED");
                assertThat(zlm.lastRequest("/index/api/closeRtpServer").form().get("stream_id")).isEqualTo(streamId);
                assertThat(dev.byeCount.get()).isEqualTo(1);

                // SIGNAL_ONLY on ZLM-enabled instance: NO openRtpServer, 4 media stages SKIPPED
                var gw = (LoopbackMediaSessionGateway) app.adapterBundle().mediaGateway();
                int opensBefore = zlm.callCount("/index/api/openRtpServer");
                int closesBefore = zlm.callCount("/index/api/closeRtpServer");
                dev.answerMode = FakeGbDevice.AnswerMode.SIGNAL_ONLY;
                var sigObs = gw.startSession(new SessionContext("S1", setup.labId, "M-SIG", "GB28181",
                        setup.managedId, EXT_CH_GB, setup.upperPeerId, "UDP",
                        obj().put("type", "LIVE").put("mode", "SIGNAL_ONLY"), 1000, true,
                        EXT_DEV_GB, EXT_CH_GB, setup.leaseId, "ZLM", null,
                        app.runtime().instanceId(), app.runtime().runId(), 1L));
                assertThat(sigObs.issue()).isNull();
                assertThat(sigObs.receiverObservation()).isEqualTo("NOT_APPLICABLE");
                assertStages(sigObs.stages(), "SUCCEEDED", "SKIPPED", "SKIPPED", "SKIPPED", "SKIPPED");
                assertThat(zlm.callCount("/index/api/openRtpServer")).isEqualTo(opensBefore);
                var sigCleanup = gw.stopSession("M-SIG", false);
                assertThat(sigCleanup.path("local").asText()).isEqualTo("RELEASED");
                assertThat(sigCleanup.path("remote").asText()).isEqualTo("CONFIRMED");
                assertThat(zlm.callCount("/index/api/closeRtpServer")).isEqualTo(closesBefore);
            }
        }
    }

    // ==================== 3. ZLM TCP_PASSIVE (tcp_mode=1) Normal & No-Connect Timeout ====================

    @Test
    void zlmTcpPassiveNormalAndNoConnectTimeoutNeverCallsConnectRtpServer(@TempDir Path dir) throws Exception {
        try (var zlm = new FakeZlmServer();
             var dev = new FakeGbDevice(EXT_DEV_GB, EXT_CH_GB)) {
            zlm.setTracksAvailable(true);
            dev.answerMode = FakeGbDevice.AnswerMode.TCP_PASSIVE_OK;
            Properties props = zlmProps(zlm.apiUrl(), ZLM_SECRET, "127.0.0.1");
            try (var app = V2Application.withLoopbackAdapters(dir.resolve("passive"), "run-pas", "tok", "pg", false, props)) {
                var setup = setupExternalDeviceLab(app, dev);

                // Legacy transport=TCP + tcpMode=TCP_PASSIVE works and reads back transport=TCP, tcpMode=TCP_PASSIVE, mediaEngine=ZLM
                ObjectNode op = awaitOp(app, app.labs().play(app.operations(), "pas-1", "fp-p1", "S1", setup.labId,
                        playBody("TCP", "ZLM", "TCP_PASSIVE")));
                String sid = op.path("sessionId").asText();
                ObjectNode sess = app.labs().getSession("S1", sid);
                assertSchema("DS2Session", sess);
                assertThat(sess.path("transport").asText()).isEqualTo("TCP");
                assertThat(sess.path("tcpMode").asText()).isEqualTo("TCP_PASSIVE");
                assertThat(sess.path("mediaEngine").asText()).isEqualTo("ZLM");
                assertThat(sess.path("state").asText()).isEqualTo("ACTIVE");

                assertThat(zlm.lastRequest("/index/api/openRtpServer").form()).containsEntry("tcp_mode", "1");
                assertThat(zlm.callCount("/index/api/connectRtpServer")).isZero();
                assertThat(dev.lastOfferSdp.get()).contains("TCP/RTP/AVP 96")
                        .contains("a=setup:passive")
                        .contains("a=connection:new");

                // Capabilities also confirms TCP_PASSIVE with ZLM is available
                ObjectNode cap = queryCapability(app, Map.of("action", "play", "sceneId", "S1", "labId", setup.labId,
                        "mediaTransport", "TCP_PASSIVE", "mediaEngine", "ZLM"));
                assertThat(cap.path("available").asBoolean()).isTrue();
                ObjectNode capAmbig = queryCapability(app, Map.of("action", "play", "sceneId", "S1", "labId", setup.labId,
                        "mediaTransport", "TCP", "mediaEngine", "ZLM"));
                assertThat(capAmbig.path("available").asBoolean()).isFalse();
                assertThat(capAmbig.path("code").asText()).isEqualTo("UNSUPPORTED");

                awaitOp(app, app.labs().stopSession(app.operations(), "pas-stop", "fp-ps", "S1", sid));

                // No-connect timeout scenario: no tracks arrive, close returns hit=0, listRtpServer verifies released
                zlm.setTracksAvailable(false);
                zlm.setCloseHitZero(true);
                int byesBefore = dev.byeCount.get();
                ObjectNode timeoutPlay = playBody("TCP_PASSIVE", "ZLM", null).put("observationMs", 250);
                ObjectNode opTo = awaitOp(app, app.labs().play(app.operations(), "pas-to", "fp-pto", "S1", setup.labId, timeoutPlay));
                assertThat(opTo.path("state").asText()).isEqualTo("FAILED");
                String sidTo = opTo.path("sessionId").asText();
                ObjectNode sessTo = app.labs().getSession("S1", sidTo);
                assertSchema("DS2Session", sessTo);
                assertStages(sessTo.path("stages"), "SUCCEEDED", "UNCONFIRMED", "TIMEOUT", "NOT_STARTED", "NOT_STARTED");
                assertThat(sessTo.path("receiver").has("decodedFrames")).isFalse();
                assertThat(zlm.callCount("/index/api/connectRtpServer")).isZero();
                assertThat(dev.byeCount.get()).isEqualTo(byesBefore + 1);
                assertThat(zlm.callCount("/index/api/listRtpServer")).isGreaterThanOrEqualTo(1);
                assertThat(sessTo.at("/cleanup/local").asText()).isEqualTo("RELEASED");
                assertThat(sessTo.at("/cleanup/remaining")).isEmpty();
            }
        }
    }

    // ==================== 4. ZLM TCP_ACTIVE (tcp_mode=2) Re-Authorized SDP -> connectRtpServer ====================

    @Test
    void zlmTcpActiveConnectsToReauthorizedAnswerSdpNotSipSourceOrOfferPort(@TempDir Path dir) throws Exception {
        try (var zlm = new FakeZlmServer();
             var dev = new FakeGbDevice(EXT_DEV_GB, EXT_CH_GB)) {
            zlm.setTracksAvailable(true);
            // Device SIP source is 127.0.0.1:<ephemeral>, offer port is 15008, answer SDP advertises 127.0.0.2:25008
            dev.answerMode = FakeGbDevice.AnswerMode.TCP_ACTIVE_OK;
            dev.answerIp = "127.0.0.2";
            dev.answerPort = 25008;
            Properties props = zlmProps(zlm.apiUrl(), ZLM_SECRET, "127.0.0.1");
            try (var app = V2Application.withLoopbackAdapters(dir.resolve("active"), "run-act", "tok", "pg", false, props)) {
                var setup = setupExternalDeviceLab(app, dev);

                ObjectNode op = awaitOp(app, app.labs().play(app.operations(), "act-1", "fp-a1", "S1", setup.labId,
                        playBody("TCP_ACTIVE", "ZLM", null)));
                String sid = op.path("sessionId").asText();
                ObjectNode sess = app.labs().getSession("S1", sid);
                assertSchema("DS2Session", sess);
                assertThat(sess.path("transport").asText()).isEqualTo("TCP");
                assertThat(sess.path("tcpMode").asText()).isEqualTo("TCP_ACTIVE");
                assertThat(sess.path("mediaEngine").asText()).isEqualTo("ZLM");
                assertThat(sess.path("state").asText()).isEqualTo("ACTIVE");

                assertThat(dev.lastOfferSdp.get()).contains("TCP/RTP/AVP 96")
                        .contains("a=setup:active")
                        .contains("a=connection:new")
                        .contains("m=video 15008 TCP/RTP/AVP 96");

                assertThat(zlm.callCount("/index/api/connectRtpServer")).isEqualTo(1);
                var connReq = zlm.lastRequest("/index/api/connectRtpServer");
                assertThat(connReq.query()).isNullOrEmpty();
                assertThat(connReq.form()).containsEntry("vhost", "__defaultVhost__")
                        .containsEntry("app", "rtp")
                        .containsEntry("dst_url", "127.0.0.2")
                        .containsEntry("dst_port", "25008")
                        .containsEntry("stream_id", zlm.lastRequest("/index/api/openRtpServer").form().get("stream_id"));
                // Verify it did NOT use SIP source 127.0.0.1 or offer port 15008!
                assertThat(connReq.form().get("dst_url")).isNotEqualTo("127.0.0.1");
                assertThat(connReq.form().get("dst_port")).isNotEqualTo("15008");

                awaitOp(app, app.labs().stopSession(app.operations(), "act-stop", "fp-as", "S1", sid));
            }
        }
    }

    // ==================== 5. Conflict Answer SDP & Denied Answer Destination ====================

    @Test
    void conflictSetupAndUnauthorizedAnswerTargetRejectBeforeConnectAndCleanUpDialog(@TempDir Path dir) throws Exception {
        try (var zlm = new FakeZlmServer();
             var dev = new FakeGbDevice(EXT_DEV_GB, EXT_CH_GB)) {
            Properties props = zlmProps(zlm.apiUrl(), ZLM_SECRET, "127.0.0.1");
            try (var app = V2Application.withLoopbackAdapters(dir.resolve("bad-sdp"), "run-bsdp", "tok", "pg", false, props)) {
                var setup = setupExternalDeviceLab(app, dev);

                // 5a. Same-direction conflict (a=setup:active in answer) -> PEER_REJECTED, NO connect, ACK+BYE+close
                dev.answerMode = FakeGbDevice.AnswerMode.TCP_CONFLICT_ACTIVE;
                ObjectNode opConflict = awaitOp(app, app.labs().play(app.operations(), "bad-c1", "fp-bc1", "S1", setup.labId,
                        playBody("TCP_ACTIVE", "ZLM", null)));
                assertThat(opConflict.path("state").asText()).isEqualTo("FAILED");
                assertThat(opConflict.at("/issue/code").asText()).isEqualTo("PEER_REJECTED");
                assertThat(zlm.callCount("/index/api/connectRtpServer")).isZero();
                assertThat(dev.ackCount.get()).isEqualTo(1);
                assertThat(dev.byeCount.get()).isEqualTo(1);
                assertThat(zlm.callCount("/index/api/closeRtpServer")).isEqualTo(1);

                // 5b. Denied destination (192.0.2.8) -> TARGET_DENIED, NO connect, ACK+BYE+close
                dev.answerMode = FakeGbDevice.AnswerMode.TCP_ACTIVE_OK;
                dev.answerIp = "192.0.2.8";
                dev.answerPort = 25008;
                ObjectNode opDenied = awaitOp(app, app.labs().play(app.operations(), "bad-d1", "fp-bd1", "S1", setup.labId,
                        playBody("TCP_ACTIVE", "ZLM", null)));
                assertThat(opDenied.path("state").asText()).isEqualTo("FAILED");
                assertThat(opDenied.at("/issue/code").asText()).isEqualTo("TARGET_DENIED");
                assertThat(zlm.callCount("/index/api/connectRtpServer")).isZero();
                assertThat(dev.ackCount.get()).isEqualTo(2);
                assertThat(dev.byeCount.get()).isEqualTo(2);
                assertThat(zlm.callCount("/index/api/closeRtpServer")).isEqualTo(2);

                // 5c. Wildcard 0.0.0.0 destination -> TARGET_DENIED, NO connect, ACK+BYE+close
                dev.answerIp = "0.0.0.0";
                ObjectNode opWild = awaitOp(app, app.labs().play(app.operations(), "bad-w1", "fp-bw1", "S1", setup.labId,
                        playBody("TCP_ACTIVE", "ZLM", null)));
                assertThat(opWild.path("state").asText()).isEqualTo("FAILED");
                assertThat(opWild.at("/issue/code").asText()).isEqualTo("TARGET_DENIED");
                assertThat(zlm.callCount("/index/api/connectRtpServer")).isZero();
                assertThat(dev.byeCount.get()).isEqualTo(3);
                assertThat(zlm.callCount("/index/api/closeRtpServer")).isEqualTo(3);

                // 5d. Wrong SSRC in answer SDP -> PEER_REJECTED, NO connect, ACK+BYE+close
                dev.answerIp = "127.0.0.2";
                dev.corruptSsrc = true;
                ObjectNode opSsrc = awaitOp(app, app.labs().play(app.operations(), "bad-s1", "fp-bs1", "S1", setup.labId,
                        playBody("TCP_ACTIVE", "ZLM", null)));
                dev.corruptSsrc = false;
                assertThat(opSsrc.path("state").asText()).isEqualTo("FAILED");
                assertThat(opSsrc.at("/issue/code").asText()).isEqualTo("PEER_REJECTED");
                assertThat(zlm.callCount("/index/api/connectRtpServer")).isZero();
                assertThat(dev.byeCount.get()).isEqualTo(4);
                assertThat(zlm.callCount("/index/api/closeRtpServer")).isEqualTo(4);
            }
        }
    }

    // ==================== 6. openRtpServer -300 / connectRtpServer -1 & Timeout / ZLM Offline ====================

    @Test
    void openDuplicateNeverClosesForeignStreamAndConnectFailuresOrOfflineNeverClaimSuccess(@TempDir Path dir) throws Exception {
        try (var zlm = new FakeZlmServer();
             var dev = new FakeGbDevice(EXT_DEV_GB, EXT_CH_GB)) {
            dev.answerMode = FakeGbDevice.AnswerMode.TCP_ACTIVE_OK;
            dev.answerIp = "127.0.0.2";
            dev.answerPort = 25008;
            Properties props = zlmProps(zlm.apiUrl(), ZLM_SECRET, "127.0.0.1");
            props.setProperty("v2.zlm.httpTimeoutMs", "350");
            props.setProperty("v2.zlm.connectTimeoutMs", "350");
            try (var app = V2Application.withLoopbackAdapters(dir.resolve("errs"), "run-errs", "tok", "pg", false, props)) {
                var setup = setupExternalDeviceLab(app, dev);

                // 6a. openRtpServer returns -300 (duplicate stream_id) -> NEVER calls closeRtpServer, NEVER sends INVITE!
                zlm.openCode = -300;
                zlm.openMsg = "This stream already exists";
                ObjectNode opDup = awaitOp(app, app.labs().play(app.operations(), "err-dup", "fp-dup", "S1", setup.labId,
                        playBody("TCP_ACTIVE", "ZLM", null)));
                assertThat(opDup.path("state").asText()).isEqualTo("FAILED");
                assertThat(opDup.at("/issue/code").asText()).isEqualTo("RESOURCE_CONFLICT");
                assertThat(zlm.callCount("/index/api/closeRtpServer")).isZero();
                assertThat(dev.inviteCount.get()).isZero();

                // 6b. connectRtpServer returns code=-1 -> FAILED, no receive success, BYE + closeRtpServer
                zlm.openCode = 0;
                zlm.connectCode = -1;
                zlm.connectMsg = "Connection refused";
                ObjectNode opConnFail = awaitOp(app, app.labs().play(app.operations(), "err-cf", "fp-cf", "S1", setup.labId,
                        playBody("TCP_ACTIVE", "ZLM", null)));
                assertThat(opConnFail.path("state").asText()).isEqualTo("FAILED");
                ObjectNode sessCf = app.labs().getSession("S1", opConnFail.path("sessionId").asText());
                assertSchema("DS2Session", sessCf);
                assertThat(sessCf.path("state").asText()).isEqualTo("FAILED");
                assertThat(sessCf.has("receiver")).isFalse();
                assertThat(dev.byeCount.get()).isEqualTo(1);
                assertThat(zlm.callCount("/index/api/closeRtpServer")).isEqualTo(1);

                // 6c. connectRtpServer times out -> FAILED (TIMEOUT), no receive success, BYE + closeRtpServer
                zlm.connectCode = 0;
                zlm.connectDelayMs = 800;
                ObjectNode opConnTo = awaitOp(app, app.labs().play(app.operations(), "err-ct", "fp-ct", "S1", setup.labId,
                        playBody("TCP_ACTIVE", "ZLM", null)));
                zlm.connectDelayMs = 0;
                assertThat(opConnTo.path("state").asText()).isEqualTo("FAILED");
                assertThat(opConnTo.at("/issue/code").asText()).isEqualTo("TIMEOUT");
                ObjectNode sessCt = app.labs().getSession("S1", opConnTo.path("sessionId").asText());
                assertSchema("DS2Session", sessCt);
                assertThat(sessCt.has("receiver")).isFalse();
                assertThat(dev.byeCount.get()).isEqualTo(2);
                assertThat(zlm.callCount("/index/api/closeRtpServer")).isEqualTo(2);

                // 6d. ZLM unreachable (server stopped) -> UNREACHABLE, NEVER falls back to builtin!
                zlm.close();
                int invitesBeforeOffline = dev.inviteCount.get();
                ObjectNode opOff = awaitOp(app, app.labs().play(app.operations(), "err-off", "fp-off", "S1", setup.labId,
                        playBody("UDP", "ZLM", null)));
                assertThat(opOff.path("state").asText()).isEqualTo("FAILED");
                assertThat(opOff.at("/issue/code").asText()).isEqualTo("UNREACHABLE");
                assertThat(dev.inviteCount.get()).isEqualTo(invitesBeforeOffline);
            }
        }
    }

    // ==================== 7. Honest 5-Stage + DEMUX + SyntheticMediaCodec + Decoder/Player Observers ====================

    @Test
    void tracksOnlyKeepsDecodeAndPresentUnconfirmedAndObserversDriveHonestDecodeAndPresent(@TempDir Path dir) throws Exception {
        // 7a. SyntheticMediaCodec rejects non-IDR slice (NAL type 1) and incomplete fragments (no fake valid frames!)
        byte[] nonIdrSlice = new byte[]{0, 0, 0, 1, 0x67, 0x42, (byte) 0xC0, 0x1E,
                0, 0, 0, 1, 0x68, (byte) 0xCE, 0x3C, (byte) 0x80,
                0, 0, 0, 1, 0x41, (byte) 0x9A, 0x22, 0x33};
        assertThat(SyntheticMediaCodec.parseH264AccessUnit(nonIdrSlice)).isNull();
        byte[] idrWithoutSpsPps = new byte[]{0, 0, 0, 1, 0x65, (byte) 0x88, (byte) 0x84, 0x21, 0x43, 0x65};
        assertThat(SyntheticMediaCodec.parseH264AccessUnit(idrWithoutSpsPps)).isNull();

        try (var zlm = new FakeZlmServer();
             var dev = new FakeGbDevice(EXT_DEV_GB, EXT_CH_GB)) {
            zlm.setTracksAvailable(true);
            dev.answerMode = FakeGbDevice.AnswerMode.TCP_ACTIVE_OK;
            dev.answerIp = "127.0.0.2";
            dev.answerPort = 25008;
            Properties props = zlmProps(zlm.apiUrl(), ZLM_SECRET, "127.0.0.1");
            try (var app = V2Application.withLoopbackAdapters(dir.resolve("ev"), "run-ev", "tok", "pg", false, props)) {
                var setup = setupExternalDeviceLab(app, dev);
                var gw = (LoopbackMediaSessionGateway) app.adapterBundle().mediaGateway();

                // 7b. tracks-only (no decoder observer) -> FIRST_PACKET=SUCCEEDED, DECODE=UNCONFIRMED (no decodedFrames!), PRESENT=UNCONFIRMED, DEMUX only in evidence checkpoint!
                ObjectNode opTracks = awaitOp(app, app.labs().play(app.operations(), "ev-tracks", "fp-tr", "S1", setup.labId,
                        playBody("TCP_ACTIVE", "ZLM", null)));
                assertThat(opTracks.path("state").asText()).isEqualTo("UNCONFIRMED");
                String sidTracks = opTracks.path("sessionId").asText();
                ObjectNode sessTracks = app.labs().getSession("S1", sidTracks);
                assertSchema("DS2Session", sessTracks);
                assertStages(sessTracks.path("stages"), "SUCCEEDED", "UNCONFIRMED", "SUCCEEDED", "UNCONFIRMED", "UNCONFIRMED");
                assertThat(sessTracks.path("receiver").path("bytes").asLong()).isEqualTo(16384L);
                assertThat(sessTracks.path("receiver").has("decodedFrames")).isFalse();
                assertThat(sessTracks.path("receiver").has("firstFrameAt")).isFalse();

                // Check timeline evidence carries checkpoint=DEMUX (never in stages!)
                TimelineService tl = extractTimeline(app);
                ObjectNode evPage = tl.query("S1", 0L, 100, setup.labId, opTracks.path("operationId").asText(), sidTracks, null, true, 0);
                assertThat(evPage.path("items")).anySatisfy(item -> {
                    assertSchema("DS2Evidence", (ObjectNode) item);
                    assertThat(item.path("checkpoint").asText()).isEqualTo("DEMUX");
                });
                awaitOp(app, app.labs().stopSession(app.operations(), "ev-tr-stop", "fp-trs", "S1", sidTracks));

                // 7c. Damaged frame -> DecoderObserver reports failure -> DECODE=FAILED, PRESENT=NOT_STARTED, no decodedFrames
                gw.setDecoderObserver((sid, ch, au) -> DecoderObserver.DecodeResult.failed("fixture-decoder", "corrupt H264 slice"));
                ObjectNode opDamaged = awaitOp(app, app.labs().play(app.operations(), "ev-dmg", "fp-dmg", "S1", setup.labId,
                        playBody("TCP_ACTIVE", "ZLM", null)));
                assertThat(opDamaged.path("state").asText()).isEqualTo("FAILED");
                String sidDmg = opDamaged.path("sessionId").asText();
                ObjectNode sessDmg = app.labs().getSession("S1", sidDmg);
                assertSchema("DS2Session", sessDmg);
                assertStages(sessDmg.path("stages"), "SUCCEEDED", "UNCONFIRMED", "SUCCEEDED", "FAILED", "NOT_STARTED");
                assertThat(sessDmg.path("receiver").has("decodedFrames")).isFalse();
                awaitOp(app, app.labs().stopSession(app.operations(), "ev-dmg-stop", "fp-dmgs", "S1", sidDmg));

                // 7d. Real decoder outputs frame (no player) -> DECODE=SUCCEEDED with decodedFrames, PRESENT=UNCONFIRMED
                gw.setDecoderObserver((sid, ch, au) -> DecoderObserver.DecodeResult.decoded(3, "fixture-decoder"));
                ObjectNode opDec = awaitOp(app, app.labs().play(app.operations(), "ev-dec", "fp-dec", "S1", setup.labId,
                        playBody("TCP_ACTIVE", "ZLM", null)));
                assertThat(opDec.path("state").asText()).isEqualTo("SUCCEEDED");
                String sidDec = opDec.path("sessionId").asText();
                ObjectNode sessDec = app.labs().getSession("S1", sidDec);
                assertSchema("DS2Session", sessDec);
                assertStages(sessDec.path("stages"), "SUCCEEDED", "UNCONFIRMED", "SUCCEEDED", "SUCCEEDED", "UNCONFIRMED");
                assertThat(sessDec.path("receiver").path("decodedFrames").asLong()).isEqualTo(3L);
                ObjectNode decEv = tl.query("S1", 0L, 100, setup.labId, opDec.path("operationId").asText(), sidDec, null, true, 0);
                assertThat(decEv.path("items")).anySatisfy(item -> {
                    assertSchema("DS2Evidence", (ObjectNode) item);
                    assertThat(item.path("phase").asText()).isEqualTo("DECODE");
                    assertThat(item.path("decoder").asText()).isEqualTo("fixture-decoder");
                });
                awaitOp(app, app.labs().stopSession(app.operations(), "ev-dec-stop", "fp-decs", "S1", sidDec));

                // 7e. Real decoder + explicit PlayerObserver -> PRESENT=SUCCEEDED
                gw.setPlayerObserver((sid, ch, frames) -> PlayerObserver.PresentResult.presented("fixture-player", StrictJson.nowUtc()));
                ObjectNode opPres = awaitOp(app, app.labs().play(app.operations(), "ev-pres", "fp-pres", "S1", setup.labId,
                        playBody("TCP_ACTIVE", "ZLM", null)));
                assertThat(opPres.path("state").asText()).isEqualTo("SUCCEEDED");
                String sidPres = opPres.path("sessionId").asText();
                ObjectNode sessPres = app.labs().getSession("S1", sidPres);
                assertSchema("DS2Session", sessPres);
                assertStages(sessPres.path("stages"), "SUCCEEDED", "UNCONFIRMED", "SUCCEEDED", "SUCCEEDED", "SUCCEEDED");
                awaitOp(app, app.labs().stopSession(app.operations(), "ev-pres-stop", "fp-press", "S1", sidPres));

                // 7f. Full observable window with zero packets -> FIRST_PACKET=TIMEOUT, DECODE=NOT_STARTED, PRESENT=NOT_STARTED
                gw.setDecoderObserver(null);
                gw.setPlayerObserver(null);
                zlm.setTracksAvailable(false);
                dev.answerMode = FakeGbDevice.AnswerMode.UDP;
                ObjectNode opZeroUdp = awaitOp(app, app.labs().play(app.operations(), "ev-zero2", "fp-zero2", "S1", setup.labId,
                        playBody("UDP", "ZLM", null).put("observationMs", 250)));
                assertThat(opZeroUdp.path("state").asText()).isEqualTo("FAILED");
                ObjectNode sessZero = app.labs().getSession("S1", opZeroUdp.path("sessionId").asText());
                assertSchema("DS2Session", sessZero);
                assertStages(sessZero.path("stages"), "SUCCEEDED", "UNCONFIRMED", "TIMEOUT", "NOT_STARTED", "NOT_STARTED");
                assertThat(sessZero.path("receiver").path("packets").asLong(-1)).isZero();
                assertThat(sessZero.path("receiver").has("decodedFrames")).isFalse();
            }
        }
    }

    // ==================== 8. Stale Generation Late Hook Isolation ====================

    @Test
    void staleGenerationLateHooksNeverCloseOrMutateCurrentGenerationSession(@TempDir Path dir) throws Exception {
        try (var zlm = new FakeZlmServer();
             var dev = new FakeGbDevice(EXT_DEV_GB, EXT_CH_GB)) {
            zlm.setTracksAvailable(true);
            dev.answerMode = FakeGbDevice.AnswerMode.TCP_ACTIVE_OK;
            dev.answerIp = "127.0.0.2";
            dev.answerPort = 25008;
            Properties props = zlmProps(zlm.apiUrl(), ZLM_SECRET, "127.0.0.1");
            props.setProperty("v2.zlm.mediaServerId", "node1");
            try (var app = V2Application.withLoopbackAdapters(dir.resolve("hook"), "run-hk", "tok", "pg", false, props)) {
                var setup = setupExternalDeviceLab(app, dev);
                var gw = (LoopbackMediaSessionGateway) app.adapterBundle().mediaGateway();

                ObjectNode op = awaitOp(app, app.labs().play(app.operations(), "hk-1", "fp-hk1", "S1", setup.labId,
                        playBody("TCP_ACTIVE", "ZLM", null)));
                String sid = op.path("sessionId").asText();
                String currentStreamId = zlm.lastRequest("/index/api/openRtpServer").form().get("stream_id");
                String staleStreamId = currentStreamId.replaceAll("-g[0-9]+$", "-g0");
                assertThat(staleStreamId).isNotEqualTo(currentStreamId);

                // Late on_stream_changed(regist=false) from old generation -> ignored!
                ObjectNode oldDown = obj()
                        .put("mediaServerId", "node1")
                        .put("hook_index", 20)
                        .put("regist", false)
                        .put("vhost", "__defaultVhost__")
                        .put("app", "rtp")
                        .put("schema", "rtsp")
                        .put("stream", staleStreamId)
                        .put("params", "");
                var downRes = gw.zlmBridge().handleHook("on_stream_changed", oldDown);
                assertThat(downRes.matched()).isFalse();

                // Late on_rtp_server_timeout from old generation -> ignored!
                ObjectNode oldTimeout = obj()
                        .put("mediaServerId", "node1")
                        .put("hook_index", 22)
                        .put("vhost", "__defaultVhost__")
                        .put("app", "rtp")
                        .put("stream_id", staleStreamId)
                        .put("local_port", 15008)
                        .put("tcp_mode", 2)
                        .put("re_use_port", false)
                        .put("ssrc", 100000001);
                var toRes = gw.zlmBridge().handleHook("on_rtp_server_timeout", oldTimeout);
                assertThat(toRes.matched()).isFalse();

                // Wrong mediaServerId for current stream -> ignored!
                ObjectNode wrongNode = oldTimeout.deepCopy()
                        .put("mediaServerId", "rogue-node")
                        .put("stream_id", currentStreamId);
                assertThat(gw.zlmBridge().handleHook("on_rtp_server_timeout", wrongNode).matched()).isFalse();

                // Active g-current session MUST still be ACTIVE with zero BYEs and zero closeRtpServer calls!
                assertThat(app.labs().getSession("S1", sid).path("state").asText()).isEqualTo("ACTIVE");
                assertThat(dev.byeCount.get()).isZero();
                assertThat(zlm.callCount("/index/api/closeRtpServer")).isZero();

                // Restart uniqueness: different runId yields distinct stream_id
                String nextRunStream = ZlmMediaBridge.buildStreamId(
                        app.runtime().instanceId(), "run-hk-restarted", "S1", sid, 1L);
                assertThat(nextRunStream).isNotEqualTo(currentStreamId);

                awaitOp(app, app.labs().stopSession(app.operations(), "hk-stop", "fp-hks", "S1", sid));
            }
        }
    }

    // ==================== 9. closeRtpServer Failure -> cleanup.remaining & Idempotent Retry + hit=0 Verify ====================

    @Test
    void closeFailureRecordsRemainingAndRetryStopOnlyRetriesCloseWithoutResendingBye(@TempDir Path dir) throws Exception {
        try (var zlm = new FakeZlmServer();
             var dev = new FakeGbDevice(EXT_DEV_GB, EXT_CH_GB)) {
            zlm.setTracksAvailable(true);
            dev.answerMode = FakeGbDevice.AnswerMode.TCP_ACTIVE_OK;
            dev.answerIp = "127.0.0.2";
            dev.answerPort = 25008;
            Properties props = zlmProps(zlm.apiUrl(), ZLM_SECRET, "127.0.0.1");
            try (var app = V2Application.withLoopbackAdapters(dir.resolve("retry"), "run-ret", "tok", "pg", false, props)) {
                var setup = setupExternalDeviceLab(app, dev);

                ObjectNode op = awaitOp(app, app.labs().play(app.operations(), "ret-play", "fp-rp", "S1", setup.labId,
                        playBody("TCP_ACTIVE", "ZLM", null)));
                String sid = op.path("sessionId").asText();
                String streamId = zlm.lastRequest("/index/api/openRtpServer").form().get("stream_id");

                // Attempt 1: closeRtpServer returns -100 (Access denied) -> session=STOPPING, cleanup.local=FAILED, remaining has streamId!
                zlm.closeCode = -100;
                zlm.closeMsg = "Access denied";
                ObjectNode stop1 = awaitOp(app, app.labs().stopSession(app.operations(), "ret-s1", "fp-rs1", "S1", sid));
                assertThat(stop1.path("state").asText()).isEqualTo("FAILED");
                assertThat(stop1.at("/issue/code").asText()).isEqualTo("RELEASE_PENDING");
                assertThat(dev.byeCount.get()).isEqualTo(1);
                assertThat(zlm.callCount("/index/api/closeRtpServer")).isEqualTo(1);

                ObjectNode sessStopping = app.labs().getSession("S1", sid);
                assertSchema("DS2Session", sessStopping);
                assertThat(sessStopping.path("state").asText()).isEqualTo("STOPPING");
                assertThat(sessStopping.at("/cleanup/local").asText()).isEqualTo("FAILED");
                assertThat(sessStopping.at("/cleanup/remote").asText()).isEqualTo("CONFIRMED");
                assertThat(sessStopping.at("/cleanup/remaining")).hasSize(1);
                assertThat(sessStopping.at("/cleanup/remaining/0/resourceIds/0").asText()).isEqualTo(streamId);

                // Attempt 2: closeRtpServer returns hit=0, BUT listRtpServer STILL lists streamId -> STILL STOPPING & NO extra BYE!
                zlm.closeCode = 0;
                zlm.setCloseHitZero(true);
                zlm.keepListedOnHitZero = true;
                ObjectNode stop2 = awaitOp(app, app.labs().stopSession(app.operations(), "ret-s2", "fp-rs2", "S1", sid));
                assertThat(stop2.path("state").asText()).isEqualTo("FAILED");
                assertThat(app.labs().getSession("S1", sid).path("state").asText()).isEqualTo("STOPPING");
                assertThat(dev.byeCount.get()).isEqualTo(1); // MUST NOT resend BYE!
                assertThat(dev.inviteCount.get()).isEqualTo(1); // MUST NOT resend INVITE!
                assertThat(zlm.callCount("/index/api/closeRtpServer")).isEqualTo(2);
                assertThat(zlm.callCount("/index/api/listRtpServer")).isGreaterThanOrEqualTo(1);

                // Attempt 3: closeRtpServer returns hit=0 AND listRtpServer confirms streamId & port are GONE -> RELEASED!
                zlm.keepListedOnHitZero = false;
                ObjectNode stop3 = awaitOp(app, app.labs().stopSession(app.operations(), "ret-s3", "fp-rs3", "S1", sid));
                assertThat(stop3.path("state").asText()).isEqualTo("SUCCEEDED");
                ObjectNode sessReleased = app.labs().getSession("S1", sid);
                assertSchema("DS2Session", sessReleased);
                assertThat(sessReleased.path("state").asText()).isEqualTo("RELEASED");
                assertThat(sessReleased.at("/cleanup/local").asText()).isEqualTo("RELEASED");
                assertThat(sessReleased.at("/cleanup/remote").asText()).isEqualTo("CONFIRMED");
                assertThat(sessReleased.at("/cleanup/remaining")).isEmpty();
                assertThat(dev.byeCount.get()).isEqualTo(1); // STILL 1!

                // Attempt 4 (STOP_AGAIN): idempotent, no extra closeRtpServer or BYE
                int closesAfterRelease = zlm.callCount("/index/api/closeRtpServer");
                ObjectNode stop4 = awaitOp(app, app.labs().stopSession(app.operations(), "ret-s4", "fp-rs4", "S1", sid));
                assertThat(stop4.path("state").asText()).isEqualTo("SUCCEEDED");
                assertThat(stop4.path("cleanup")).isEqualTo(sessReleased.path("cleanup"));
                assertThat(zlm.callCount("/index/api/closeRtpServer")).isEqualTo(closesAfterRelease);
                assertThat(dev.byeCount.get()).isEqualTo(1);
            }
        }
    }

    // ==================== 10. Secret Never Leaks Across Any Boundary ====================

    @Test
    void zlmSecretNeverAppearsInUrlsTimelineSessionsErrorsExtractOrLogs(@TempDir Path dir) throws Exception {
        try (var zlm = new FakeZlmServer();
             var dev = new FakeGbDevice(EXT_DEV_GB, EXT_CH_GB)) {
            zlm.setTracksAvailable(true);
            dev.answerMode = FakeGbDevice.AnswerMode.TCP_ACTIVE_OK;
            dev.answerIp = "127.0.0.2";
            dev.answerPort = 25008;
            Properties props = zlmProps(zlm.apiUrl(), ZLM_SECRET, "127.0.0.1");
            try (var app = V2Application.withLoopbackAdapters(dir.resolve("sec"), "run-sec", "tok", "pg", false, props)) {
                var setup = setupExternalDeviceLab(app, dev);

                // Even if ZLM server maliciously echoes secret in error msg!
                zlm.openCode = -100;
                zlm.openMsg = "Auth failed for secret=" + ZLM_SECRET + " raw " + ZLM_SECRET;
                ObjectNode opFail = awaitOp(app, app.labs().play(app.operations(), "sec-1", "fp-sec1", "S1", setup.labId,
                        playBody("TCP_ACTIVE", "ZLM", null)));
                assertThat(opFail.toString()).doesNotContain(ZLM_SECRET);

                // Successful session + stop where close echoes secret in msg
                zlm.openCode = 0;
                ObjectNode opOk = awaitOp(app, app.labs().play(app.operations(), "sec-2", "fp-sec2", "S1", setup.labId,
                        playBody("TCP_ACTIVE", "ZLM", null)));
                String sid = opOk.path("sessionId").asText();
                zlm.closeCode = -100;
                zlm.closeMsg = "Forbidden " + ZLM_SECRET;
                ObjectNode stopFail = awaitOp(app, app.labs().stopSession(app.operations(), "sec-s1", "fp-secs1", "S1", sid));
                zlm.closeCode = 0;
                ObjectNode stopOk = awaitOp(app, app.labs().stopSession(app.operations(), "sec-s2", "fp-secs2", "S1", sid));

                // Check EVERY HTTP request URL sent to ZLM had zero secret in query/path
                for (RecordedHttp req : zlm.allRequests) {
                    assertThat(req.uri()).doesNotContain(ZLM_SECRET);
                    assertThat(req.query() == null ? "" : req.query()).doesNotContain(ZLM_SECRET);
                }

                // Check sessions, operations, timeline, extract, logs, and ZlmConfig.toString()
                assertThat(app.labs().listSessions("S1", null, null, null).toString()).doesNotContain(ZLM_SECRET);
                assertThat(opOk.toString()).doesNotContain(ZLM_SECRET);
                assertThat(stopFail.toString()).doesNotContain(ZLM_SECRET);
                assertThat(stopOk.toString()).doesNotContain(ZLM_SECRET);
                assertThat(extractTimeline(app).query("S1", 0L, 200, null, null, null, null, true, 0).toString())
                        .doesNotContain(ZLM_SECRET);
                assertThat(app.labs().extract("S1", setup.labId, obj().put("scope", "LAB")).toString())
                        .doesNotContain(ZLM_SECRET);
                assertThat(app.logBuffer().query(null, null, null, null, null, null, null, null).toString())
                        .doesNotContain(ZLM_SECRET);
                assertThat(ZlmMediaBridge.resolveConfig(new DeploymentPolicy(props), props).toString())
                        .doesNotContain(ZLM_SECRET);
            }
        }
    }

    // ==================== 11. ZlmMediaBridge Wire Classification & Passive Hook Isolation ====================

    @Test
    void zlmBridgeClassifiesAllHttpAndZlmErrorCodesAndEnforcesConnectAndListGuards() throws Exception {
        try (var zlm = new FakeZlmServer()) {
            Properties props = zlmProps(zlm.apiUrl(), ZLM_SECRET, "127.0.0.1");
            DeploymentPolicy policy = new DeploymentPolicy(props);
            ZlmMediaBridge bridge = new ZlmMediaBridge(policy);
            ZlmMediaBridge.ZlmConfig cfg = ZlmMediaBridge.resolveConfig(policy, props);

            // -100 auth failure
            zlm.openCode = -100;
            zlm.openMsg = "Access denied";
            var authFail = bridge.openRtpServer(cfg, "i1", "r1", "S1", "M1", 1, "i1-r1-S1-M1-g1", 0, "127.0.0.1", 100000001L);
            assertThat(authFail.ok()).isFalse();
            assertThat(authFail.errorKind()).isEqualTo(ZlmMediaBridge.ErrorKind.AUTH_FAILED);
            assertThat(authFail.ds2Code()).isEqualTo("AUTH_FAILED");

            // -400 exception
            zlm.openCode = -400;
            var excFail = bridge.openRtpServer(cfg, "i1", "r1", "S1", "M1", 1, "i1-r1-S1-M1-g1", 0, "127.0.0.1", 100000001L);
            assertThat(excFail.errorKind()).isEqualTo(ZlmMediaBridge.ErrorKind.EXCEPTION);

            // Non-2xx HTTP 502
            zlm.overrideStatus = 502;
            var httpFail = bridge.openRtpServer(cfg, "i1", "r1", "S1", "M1", 1, "i1-r1-S1-M1-g1", 0, "127.0.0.1", 100000001L);
            assertThat(httpFail.errorKind()).isEqualTo(ZlmMediaBridge.ErrorKind.HTTP_ERROR);
            zlm.overrideStatus = 200;

            // Empty body
            zlm.overrideRawBody = "";
            var emptyFail = bridge.openRtpServer(cfg, "i1", "r1", "S1", "M1", 1, "i1-r1-S1-M1-g1", 0, "127.0.0.1", 100000001L);
            assertThat(emptyFail.errorKind()).isEqualTo(ZlmMediaBridge.ErrorKind.INVALID_RESPONSE);

            // Non-integer port ("15000" string instead of int)
            zlm.overrideRawBody = "{\"code\":0,\"port\":\"15000\"}";
            var badPort = bridge.openRtpServer(cfg, "i1", "r1", "S1", "M1", 1, "i1-r1-S1-M1-g1", 0, "127.0.0.1", 100000001L);
            assertThat(badPort.ok()).isFalse();
            assertThat(badPort.errorKind()).isEqualTo(ZlmMediaBridge.ErrorKind.INVALID_RESPONSE);
            zlm.overrideRawBody = null;
            zlm.openCode = 0;

            // Open passive (tcp_mode=1) -> connectRtpServer MUST be rejected locally with ZERO HTTP requests!
            var openPas = bridge.openRtpServer(cfg, "i1", "r1", "S1", "M-PAS", 7, "i1-r1-S1-M-PAS-g7", 1, "127.0.0.1", 100000001L);
            assertThat(openPas.ok()).isTrue();
            int connBefore = zlm.callCount("/index/api/connectRtpServer");
            var wrongModeConn = bridge.connectRtpServer(cfg, openPas.ownedStream(), "127.0.0.2", 25008);
            assertThat(wrongModeConn.ok()).isFalse();
            assertThat(wrongModeConn.ds2Code()).isEqualTo("UNSUPPORTED");
            assertThat(zlm.callCount("/index/api/connectRtpServer")).isEqualTo(connBefore);

            // Open active (tcp_mode=2) -> connectRtpServer with 0.0.0.0 or 192.0.2.8 rejected locally with ZERO HTTP requests!
            var openAct = bridge.openRtpServer(cfg, "i1", "r1", "S1", "M-ACT", 7, "i1-r1-S1-M-ACT-g7", 2, "127.0.0.1", 100000001L);
            assertThat(openAct.ok()).isTrue();
            for (String badIp : List.of("0.0.0.0", "192.0.2.8")) {
                var deniedConn = bridge.connectRtpServer(cfg, openAct.ownedStream(), badIp, 25008);
                assertThat(deniedConn.ok()).isFalse();
                assertThat(deniedConn.ds2Code()).isEqualTo("TARGET_DENIED");
            }
            assertThat(zlm.callCount("/index/api/connectRtpServer")).isEqualTo(connBefore);

            // getMediaInfo -500 -> NOT_FOUND
            var noMedia = bridge.getMediaInfo(cfg, "__defaultVhost__", "rtp", "i1-r1-S1-M-ACT-g7", "rtsp");
            assertThat(noMedia.ok()).isFalse();
            assertThat(noMedia.errorKind()).isEqualTo(ZlmMediaBridge.ErrorKind.NOT_FOUND);
            assertThat(noMedia.zlmCode()).isEqualTo(-500);

            // Passive miss-passive (hit=0) with live3-g7 still in listRtpServer -> confirms passive released while preserving active!
            zlm.setCloseHitZero(true);
            zlm.keepListedOnHitZero = false;
            var closePas = bridge.closeRtpServer(cfg, openPas.ownedStream());
            assertThat(closePas.released()).isTrue();
            assertThat(closePas.hit()).isZero();
            assertThat(closePas.verifiedViaList()).isTrue();
            assertThat(bridge.ownedStreamForSession("M-ACT")).isNotNull();
            assertThat(zlm.activeStreams).containsKey("i1-r1-S1-M-ACT-g7");

            // Close active -> empty listRtpServer (no data field) -> confirms released!
            var closeAct = bridge.closeRtpServer(cfg, openAct.ownedStream());
            assertThat(closeAct.released()).isTrue();
            assertThat(bridge.ownedStreamCount()).isZero();
        }
    }

    @Test
    void matchingPassiveRtpServerTimeoutHookWakesWaitAndReleasesOnlyThatStream(@TempDir Path dir) throws Exception {
        try (var zlm = new FakeZlmServer();
             var dev = new FakeGbDevice(EXT_DEV_GB, EXT_CH_GB)) {
            zlm.setTracksAvailable(false);
            zlm.setCloseHitZero(true);
            dev.answerMode = FakeGbDevice.AnswerMode.TCP_PASSIVE_OK;
            Properties props = zlmProps(zlm.apiUrl(), ZLM_SECRET, "127.0.0.1");
            props.setProperty("v2.zlm.mediaServerId", "node1");
            try (var app = V2Application.withLoopbackAdapters(dir.resolve("pas-hook"), "run-phk", "tok", "pg", false, props)) {
                var setup = setupExternalDeviceLab(app, dev);
                var gw = (LoopbackMediaSessionGateway) app.adapterBundle().mediaGateway();

                // Trigger matching on_rtp_server_timeout hook asynchronously while observation window (4s) is waiting
                ObjectNode receipt = app.labs().play(app.operations(), "phk-1", "fp-phk1", "S1", setup.labId,
                        playBody("TCP_PASSIVE", "ZLM", null).put("observationMs", 4000));
                long startMs = System.currentTimeMillis();
                long waitDeadline = startMs + 2000;
                while (zlm.callCount("/index/api/openRtpServer") == 0 && System.currentTimeMillis() < waitDeadline) {
                    Thread.sleep(15);
                }
                String streamId = zlm.lastRequest("/index/api/openRtpServer").form().get("stream_id");
                // Wait briefly until listener is registered after ACK
                Thread.sleep(80);
                ObjectNode timeoutHook = obj()
                        .put("mediaServerId", "node1")
                        .put("hook_index", 22)
                        .put("vhost", "__defaultVhost__")
                        .put("app", "rtp")
                        .put("stream_id", streamId)
                        .put("local_port", 15004)
                        .put("tcp_mode", 1)
                        .put("re_use_port", false)
                        .put("ssrc", 100000001);
                var hookRes = gw.zlmBridge().handleHook("on_rtp_server_timeout", timeoutHook);
                assertThat(hookRes.matched()).isTrue();

                ObjectNode op = awaitOp(app, receipt);
                long elapsed = System.currentTimeMillis() - startMs;
                // Returned promptly on hook rather than waiting full 4s window
                assertThat(elapsed).isLessThan(3000L);
                assertThat(op.path("state").asText()).isEqualTo("FAILED");
                ObjectNode sess = app.labs().getSession("S1", op.path("sessionId").asText());
                assertSchema("DS2Session", sess);
                assertStages(sess.path("stages"), "SUCCEEDED", "UNCONFIRMED", "TIMEOUT", "NOT_STARTED", "NOT_STARTED");
                assertThat(sess.at("/cleanup/local").asText()).isEqualTo("RELEASED");
                assertThat(dev.byeCount.get()).isEqualTo(1);
                assertThat(zlm.callCount("/index/api/connectRtpServer")).isZero();
            }
        }
    }

    // ==================== Test Fixtures & Helpers ====================

    private record LabSetup(String upperPeerId, String managedId, String leaseId, String labId) {}

    private LabSetup setupExternalDeviceLab(V2Application app, FakeGbDevice dev) throws Exception {
        ObjectNode upperCfg = obj()
                .put("name", "ZLM测试本地上级")
                .put("source", "LOCAL")
                .put("role", "GB_UPPER")
                .put("gbId", UPPER_GB)
                .put("version", "2022")
                .put("authMode", "NONE")
                .put("registrationPolicy", "OPEN")
                .put("autoStart", true);
        String upperId = app.peers().createPeerDirectly("S1", upperCfg, true);
        int upperPort = app.peers().peerGateway().boundSipPort(upperId);
        InetSocketAddress upperAddr = new InetSocketAddress("127.0.0.1", upperPort);

        dev.start(upperAddr, UPPER_GB);
        dev.registerTo(upperAddr, UPPER_GB);

        List<ObjectNode> regs = app.peers().registrations("S1", upperId);
        assertThat(regs).hasSize(1);
        ObjectNode reg = regs.get(0);
        String tempId = reg.at("/target/id").asText();
        String leaseId = reg.path("leaseId").asText();

        ObjectNode pair = obj().put("protocol", "GB28181")
                .put("managedRole", "GB_DEVICE")
                .put("leaseId", leaseId);
        pair.set("initiator", reg.path("target").deepCopy());
        pair.set("responder", obj().put("kind", "PEER").put("id", upperId).put("sceneId", "S1"));

        String labNoCh = awaitOp(app, app.labs().openLab(app.operations(), "open-noch-" + UUID.randomUUID(),
                "fp-open-" + UUID.randomUUID(), "S1", obj().put("viewId", "V1").set("pair", pair))).path("labId").asText();

        // Populate catalog via real SIP Catalog query so channel is authorized
        ObjectNode qOp = awaitOp(app, app.labs().query(app.operations(), "cat-" + UUID.randomUUID(),
                "fp-cat-" + UUID.randomUUID(), "S1", labNoCh, obj().put("type", "CATALOG")));
        assertThat(qOp.path("state").asText()).isEqualTo("SUCCEEDED");

        ObjectNode pairWithCh = pair.deepCopy().put("channelId", EXT_CH_GB);
        String labId = awaitOp(app, app.labs().openLab(app.operations(), "open-ch-" + UUID.randomUUID(),
                "fp-opench-" + UUID.randomUUID(), "S1", obj().put("viewId", "V1").set("pair", pairWithCh))).path("labId").asText();
        return new LabSetup(upperId, tempId, leaseId, labId);
    }

    private static Properties zlmProps(String apiUrl, String secret, String mediaIp) {
        Properties props = new Properties();
        props.setProperty("v2.allowNoAuth", "true");
        props.setProperty("v2.media.engine", "zlm");
        if (apiUrl != null) props.setProperty("v2.zlm.apiUrl", apiUrl);
        if (secret != null) props.setProperty("v2.zlm.secret", secret);
        if (mediaIp != null) props.setProperty("v2.zlm.mediaIp", mediaIp);
        return props;
    }

    private static ObjectNode playBody(String transport, String mediaEngine, String tcpMode) {
        ObjectNode body = obj().put("observationMs", 1200);
        body.putObject("media").put("type", "LIVE").put("stream", "MAIN");
        if (transport != null) body.put("transport", transport);
        if (mediaEngine != null) body.put("mediaEngine", mediaEngine);
        if (tcpMode != null) body.put("tcpMode", tcpMode);
        return body;
    }

    private ObjectNode queryCapability(V2Application app, Map<String, String> query) throws Exception {
        var op = app.catalog().operation("capabilities");
        var ctx = new V2Router.RequestContext(op, op.method(), op.pathTemplate(), op.pathTemplate(),
                Map.of(), query, Map.of(), null, app.runtime().runId(), "cap-" + UUID.randomUUID(),
                null, null, null, false);
        var resp = app.router().handler("capabilities").handle(ctx);
        ObjectNode body = (ObjectNode) StrictJson.MAPPER.readTree(resp.body());
        assertThat(body.path("items")).hasSize(1);
        ObjectNode item = (ObjectNode) body.at("/items/0");
        assertSchema("DS2Capability", item);
        return item;
    }

    private ObjectNode awaitOp(V2Application app, ObjectNode receipt) throws Exception {
        ObjectNode op = app.operations().awaitTerminal(receipt.required("operationId").asText(), 5000);
        assertSchema("DS2Operation", op);
        return op;
    }

    private void assertSchema(String schemaName, ObjectNode node) {
        var errors = validator.validate(catalog.schema(schemaName), node);
        assertThat(errors).as("%s validation failed: %s\n%s", schemaName, errors, node).isEmpty();
    }

    private static void assertStages(List<ObjectNode> stages, String... expectedStates) {
        assertThat(stages).extracting(s -> s.path("phase").asText())
                .containsExactly("SIGNAL", "SEND", "FIRST_PACKET", "DECODE", "PRESENT");
        assertThat(stages).extracting(s -> s.path("state").asText())
                .containsExactly(expectedStates);
    }

    private static void assertStages(JsonNode stages, String... expectedStates) {
        List<ObjectNode> list = new ArrayList<>();
        stages.forEach(n -> list.add((ObjectNode) n));
        assertStages(list, expectedStates);
    }

    private static TimelineService extractTimeline(V2Application app) throws Exception {
        var f = V2Application.class.getDeclaredField("timeline");
        f.setAccessible(true);
        return (TimelineService) f.get(app);
    }

    private record RecordedHttp(String method, String path, String query, String uri, Map<String, String> form) {}

    /** Isolated in-process loopback ZLM HTTP API stub bound strictly to 127.0.0.1:0. */
    private static final class FakeZlmServer implements AutoCloseable {
        private final HttpServer server;
        final List<RecordedHttp> allRequests = new CopyOnWriteArrayList<>();
        final Map<String, ObjectNode> activeStreams = new java.util.concurrent.ConcurrentHashMap<>();
        volatile int openCode = 0;
        volatile String openMsg = "";
        volatile int connectCode = 0;
        volatile String connectMsg = "";
        volatile long connectDelayMs = 0;
        volatile int closeCode = 0;
        volatile String closeMsg = "";
        volatile boolean closeHitZero = false;
        volatile boolean keepListedOnHitZero = false;
        volatile boolean tracksAvailable = false;
        volatile int overrideStatus = 200;
        volatile String overrideRawBody = null;

        FakeZlmServer() throws IOException {
            this.server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            this.server.setExecutor(Executors.newCachedThreadPool(r -> {
                Thread t = new Thread(r, "fake-zlm-http");
                t.setDaemon(true);
                return t;
            }));
            this.server.createContext("/index/api/", this::handle);
            this.server.start();
        }

        String apiUrl() {
            return "http://127.0.0.1:" + server.getAddress().getPort();
        }

        void setTracksAvailable(boolean v) { this.tracksAvailable = v; }
        void setCloseHitZero(boolean v) { this.closeHitZero = v; }

        int callCount(String path) {
            return (int) allRequests.stream().filter(r -> path.equals(r.path())).count();
        }

        RecordedHttp lastRequest(String path) {
            return allRequests.stream().filter(r -> path.equals(r.path()))
                    .reduce((a, b) -> b).orElseThrow(() -> new AssertionError("No request to " + path));
        }

        private void handle(HttpExchange ex) throws IOException {
            String path = ex.getRequestURI().getPath();
            String query = ex.getRequestURI().getRawQuery();
            String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            Map<String, String> form = parseForm(body);
            allRequests.add(new RecordedHttp(ex.getRequestMethod(), path, query, ex.getRequestURI().toString(), form));

            ObjectNode resp;
            if (!"POST".equals(ex.getRequestMethod())) {
                sendJson(ex, 405, obj().put("code", -300).put("msg", "method not allowed"));
                return;
            }
            if (overrideRawBody != null) {
                byte[] raw = overrideRawBody.getBytes(StandardCharsets.UTF_8);
                ex.getResponseHeaders().set("Content-Type", "application/json");
                ex.sendResponseHeaders(overrideStatus, raw.length == 0 ? -1 : raw.length);
                if (raw.length > 0) {
                    try (var os = ex.getResponseBody()) { os.write(raw); }
                } else {
                    ex.close();
                }
                return;
            }
            if (overrideStatus != 200) {
                sendJson(ex, overrideStatus, obj().put("code", -400).put("msg", "http error"));
                return;
            }
            switch (path) {
                case "/index/api/openRtpServer" -> {
                    if (openCode != 0) {
                        resp = obj().put("code", openCode).put("msg", openMsg);
                    } else {
                        int mode = Integer.parseInt(form.getOrDefault("tcp_mode", "0"));
                        int port = mode == 0 ? 15000 : (mode == 1 ? 15004 : 15008);
                        String streamId = form.get("stream_id");
                        ObjectNode entry = obj()
                                .put("vhost", form.getOrDefault("vhost", "__defaultVhost__"))
                                .put("app", form.getOrDefault("app", "rtp"))
                                .put("stream_id", streamId)
                                .put("port", port)
                                .put("ssrc", Long.parseLong(form.getOrDefault("ssrc", "100000001")))
                                .put("tcp_mode", mode)
                                .put("only_track", 0);
                        activeStreams.put(streamId, entry);
                        resp = obj().put("code", 0).put("port", port);
                    }
                }
                case "/index/api/connectRtpServer" -> {
                    if (connectDelayMs > 0) {
                        try { Thread.sleep(connectDelayMs); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
                    }
                    if (connectCode != 0) {
                        resp = obj().put("code", connectCode).put("msg", connectMsg);
                    } else {
                        resp = obj().put("code", 0);
                    }
                }
                case "/index/api/closeRtpServer" -> {
                    if (closeCode != 0) {
                        resp = obj().put("code", closeCode).put("msg", closeMsg);
                    } else {
                        String streamId = form.get("stream_id");
                        if (closeHitZero) {
                            if (!keepListedOnHitZero) activeStreams.remove(streamId);
                            resp = obj().put("code", 0).put("hit", 0);
                        } else {
                            boolean existed = activeStreams.remove(streamId) != null;
                            resp = obj().put("code", 0).put("hit", existed ? 1 : 0);
                        }
                    }
                }
                case "/index/api/getRtpInfo" -> {
                    String streamId = form.get("stream_id");
                    ObjectNode entry = activeStreams.get(streamId);
                    if (entry != null && tracksAvailable) {
                        resp = obj().put("code", 0).put("exist", true)
                                .put("local_ip", "127.0.0.1")
                                .put("local_port", entry.path("port").asInt(15008))
                                .put("peer_ip", "127.0.0.2")
                                .put("peer_port", 25008)
                                .put("identifier", "tcp-7");
                    } else {
                        resp = obj().put("code", 0).put("exist", false);
                    }
                }
                case "/index/api/getMediaInfo" -> {
                    String streamId = form.get("stream");
                    if (activeStreams.containsKey(streamId) && tracksAvailable) {
                        resp = obj().put("code", 0)
                                .put("vhost", "__defaultVhost__")
                                .put("app", "rtp")
                                .put("stream", streamId)
                                .put("schema", form.getOrDefault("schema", "rtsp"))
                                .put("params", "")
                                .put("readerCount", 0)
                                .put("totalReaderCount", 0)
                                .put("bytesSpeed", 4096)
                                .put("totalBytes", 16384);
                        resp.putObject("originSock")
                                .put("local_ip", "127.0.0.1")
                                .put("local_port", activeStreams.get(streamId).path("port").asInt(15008))
                                .put("peer_ip", "127.0.0.2")
                                .put("peer_port", 25008)
                                .put("identifier", "tcp-7");
                        resp.putArray("tracks").addObject()
                                .put("codec_type", 0)
                                .put("codec_id", 0)
                                .put("codec_id_name", "H264")
                                .put("ready", true)
                                .put("frames", 18)
                                .put("duration", 680)
                                .put("width", 640)
                                .put("height", 360)
                                .put("key_frames", 1)
                                .put("fps", 25)
                                .put("gop_size", 0)
                                .put("gop_interval_ms", 0)
                                .put("loss", -1);
                    } else {
                        resp = obj().put("code", -500).put("msg", "can not find the stream");
                    }
                }
                case "/index/api/listRtpServer" -> {
                    resp = obj().put("code", 0);
                    if (!activeStreams.isEmpty()) {
                        ArrayNode data = resp.putArray("data");
                        activeStreams.values().forEach(v -> data.add(v.deepCopy()));
                    }
                }
                default -> resp = obj().put("code", -400).put("msg", "unknown endpoint");
            }
            sendJson(ex, 200, resp);
        }

        private static void sendJson(HttpExchange ex, int status, ObjectNode body) throws IOException {
            byte[] bytes = StrictJson.toBytes(body);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(status, bytes.length);
            try (var os = ex.getResponseBody()) {
                os.write(bytes);
            }
        }

        private static Map<String, String> parseForm(String raw) {
            Map<String, String> out = new LinkedHashMap<>();
            if (raw == null || raw.isEmpty()) return out;
            for (String pair : raw.split("&")) {
                int eq = pair.indexOf('=');
                if (eq > 0) {
                    String k = URLDecoder.decode(pair.substring(0, eq), StandardCharsets.UTF_8);
                    String v = URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8);
                    out.put(k, v);
                }
            }
            return out;
        }

        @Override
        public void close() {
            server.stop(0);
        }
    }

    /** Loopback UDP SIP external GB device stub answering REGISTER, Catalog, INVITE, ACK, and BYE. */
    private static final class FakeGbDevice implements AutoCloseable {
        enum AnswerMode { UDP, SIGNAL_ONLY, TCP_PASSIVE_OK, TCP_ACTIVE_OK, TCP_CONFLICT_ACTIVE }

        private final String deviceGbId;
        private final String channelGbId;
        private final DatagramSocket socket;
        private final AtomicBoolean closed = new AtomicBoolean();
        private final AtomicInteger cseq = new AtomicInteger(1);
        final AtomicInteger inviteCount = new AtomicInteger();
        final AtomicInteger ackCount = new AtomicInteger();
        final AtomicInteger byeCount = new AtomicInteger();
        final AtomicReference<String> lastOfferSdp = new AtomicReference<>();
        volatile AnswerMode answerMode = AnswerMode.UDP;
        volatile String answerIp = "127.0.0.2";
        volatile int answerPort = 25000;
        volatile boolean corruptSsrc = false;
        private volatile InetSocketAddress upperAddr;
        private volatile String upperGbId;
        private final java.util.concurrent.CompletableFuture<Response> registerReply = new java.util.concurrent.CompletableFuture<>();

        FakeGbDevice(String deviceGbId, String channelGbId) throws IOException {
            this.deviceGbId = deviceGbId;
            this.channelGbId = channelGbId;
            this.socket = new DatagramSocket(new InetSocketAddress("127.0.0.1", 0));
        }

        void start(InetSocketAddress upperAddr, String upperGbId) {
            this.upperAddr = upperAddr;
            this.upperGbId = upperGbId;
            Thread t = new Thread(this::loop, "fake-gb-dev-" + socket.getLocalPort());
            t.setDaemon(true);
            t.start();
        }

        void registerTo(InetSocketAddress upperAddr, String upperGbId) throws Exception {
            FromDevice from = FromDevice.getInstance(deviceGbId, "127.0.0.1", socket.getLocalPort(), "UDP");
            ToDevice to = ToDevice.getInstance(upperGbId, upperAddr.getAddress().getHostAddress(), upperAddr.getPort(), "UDP");
            Request req = SipRequestBuilderFactory.createRegisterRequest(from, to, 3600,
                    UUID.randomUUID().toString().replace("-", "") + "@127.0.0.1");
            ((ToHeader) req.getHeader(ToHeader.NAME)).setAddress(
                    SipRequestUtils.createAddress(deviceGbId, upperAddr.getAddress().getHostAddress() + ":" + upperAddr.getPort()));
            ContactHeader ch = (ContactHeader) req.getHeader(ContactHeader.NAME);
            if (ch != null) ch.setExpires(3600);
            LoopbackSipSupport.assignSequenceAndBranch(req, cseq.incrementAndGet());
            byte[] bytes = LoopbackSipSupport.encodeSip(req);
            socket.send(new DatagramPacket(bytes, bytes.length, upperAddr));
            Response ok = registerReply.get(3, TimeUnit.SECONDS);
            assertThat(ok.getStatusCode()).isEqualTo(200);
        }

        private void loop() {
            byte[] buf = new byte[16384];
            while (!closed.get() && !socket.isClosed()) {
                try {
                    DatagramPacket pkt = new DatagramPacket(buf, buf.length);
                    socket.receive(pkt);
                    InetSocketAddress src = new InetSocketAddress(pkt.getAddress(), pkt.getPort());
                    SIPMessage msg = LoopbackSipSupport.parseSip(pkt.getData(), pkt.getLength());
                    if (msg instanceof Response resp) {
                        CSeqHeader cs = (CSeqHeader) resp.getHeader(CSeqHeader.NAME);
                        if (cs != null && Request.REGISTER.equals(cs.getMethod())) {
                            registerReply.complete(resp);
                        }
                    } else if (msg instanceof Request req) {
                        handleRequest(req, src);
                    }
                } catch (Exception ignored) {}
            }
        }

        private void handleRequest(Request req, InetSocketAddress src) throws Exception {
            switch (req.getMethod()) {
                case Request.MESSAGE -> {
                    send(SipRequestUtils.createResponse(200, req), src);
                    var xml = LoopbackSipSupport.parseManscdpXml(req.getRawContent());
                    if ("Query".equals(xml.root()) && "Catalog".equals(xml.cmdType())) {
                        String catXml = LoopbackSipSupport.manscdp("Response", "Catalog", xml.sn(), deviceGbId,
                                "<SumNum>1</SumNum><DeviceList Num=\"1\"><Item>"
                                        + "<DeviceID>" + channelGbId + "</DeviceID>"
                                        + "<Name>ExtCam1</Name><Status>ON</Status>"
                                        + "</Item></DeviceList>");
                        FromDevice from = FromDevice.getInstance(deviceGbId, "127.0.0.1", socket.getLocalPort(), "UDP");
                        ToDevice to = ToDevice.getInstance(upperGbId, src.getAddress().getHostAddress(), src.getPort(), "UDP");
                        Request respMsg = SipRequestBuilderFactory.createMessageRequest(from, to, catXml,
                                UUID.randomUUID().toString().replace("-", "") + "@127.0.0.1");
                        respMsg.setContent(catXml.getBytes(StandardCharsets.UTF_8),
                                SipRequestUtils.createContentTypeHeader("Application", "MANSCDP+xml"));
                        LoopbackSipSupport.assignSequenceAndBranch(respMsg, cseq.incrementAndGet());
                        send(respMsg, src);
                    }
                }
                case Request.INVITE -> {
                    inviteCount.incrementAndGet();
                    String offerRaw = req.getRawContent() == null ? "" : new String(req.getRawContent(), StandardCharsets.US_ASCII);
                    lastOfferSdp.set(offerRaw);
                    var parsedOffer = LoopbackSipSupport.parseSimpleSdp(offerRaw);
                    long answerSsrc = corruptSsrc ? parsedOffer.ssrc() + 1L : parsedOffer.ssrc();
                    String ssrcStr = String.format("%010d", answerSsrc);
                    String ansSdp = switch (answerMode) {
                        case UDP -> "v=0\r\n"
                                + "o=" + channelGbId + " 4 0 IN IP4 " + answerIp + "\r\n"
                                + "s=Play\r\n"
                                + "c=IN IP4 " + answerIp + "\r\n"
                                + "t=0 0\r\n"
                                + "m=video " + answerPort + " RTP/AVP 96\r\n"
                                + "a=sendonly\r\n"
                                + "a=rtpmap:96 PS/90000\r\n"
                                + "y=" + ssrcStr + "\r\n";
                        case SIGNAL_ONLY -> "v=0\r\n"
                                + "o=" + channelGbId + " 4 0 IN IP4 127.0.0.1\r\n"
                                + "s=Play\r\n"
                                + "c=IN IP4 127.0.0.1\r\n"
                                + "t=0 0\r\n"
                                + "m=video 0 RTP/AVP 96\r\n"
                                + "a=sendonly\r\n"
                                + "a=rtpmap:96 PS/90000\r\n"
                                + "y=" + ssrcStr + "\r\n";
                        case TCP_PASSIVE_OK -> "v=0\r\n"
                                + "o=" + channelGbId + " 5 0 IN IP4 " + answerIp + "\r\n"
                                + "s=Play\r\n"
                                + "c=IN IP4 " + answerIp + "\r\n"
                                + "t=0 0\r\n"
                                + "m=video " + answerPort + " TCP/RTP/AVP 96\r\n"
                                + "a=sendonly\r\n"
                                + "a=rtpmap:96 PS/90000\r\n"
                                + "a=setup:active\r\n"
                                + "a=connection:new\r\n"
                                + "y=" + ssrcStr + "\r\n";
                        case TCP_ACTIVE_OK -> "v=0\r\n"
                                + "o=" + channelGbId + " 6 0 IN IP4 " + answerIp + "\r\n"
                                + "s=Play\r\n"
                                + "c=IN IP4 " + answerIp + "\r\n"
                                + "t=0 0\r\n"
                                + "m=video " + answerPort + " TCP/RTP/AVP 96\r\n"
                                + "a=sendonly\r\n"
                                + "a=rtpmap:96 PS/90000\r\n"
                                + "a=setup:passive\r\n"
                                + "a=connection:new\r\n"
                                + "y=" + ssrcStr + "\r\n";
                        case TCP_CONFLICT_ACTIVE -> "v=0\r\n"
                                + "o=" + channelGbId + " 6 0 IN IP4 " + answerIp + "\r\n"
                                + "s=Play\r\n"
                                + "c=IN IP4 " + answerIp + "\r\n"
                                + "t=0 0\r\n"
                                + "m=video " + answerPort + " TCP/RTP/AVP 96\r\n"
                                + "a=sendonly\r\n"
                                + "a=rtpmap:96 PS/90000\r\n"
                                + "a=setup:active\r\n"
                                + "a=connection:new\r\n"
                                + "y=" + ssrcStr + "\r\n";
                    };
                    Response ok = SipRequestUtils.createResponse(200, req);
                    ((ToHeader) ok.getHeader(ToHeader.NAME)).setTag("dev-tag-" + inviteCount.get());
                    ok.setContent(ansSdp.getBytes(StandardCharsets.US_ASCII),
                            SipRequestUtils.createContentTypeHeader("application", "sdp"));
                    send(ok, src);
                }
                case Request.ACK -> ackCount.incrementAndGet();
                case Request.BYE -> {
                    byeCount.incrementAndGet();
                    send(SipRequestUtils.createResponse(200, req), src);
                }
                default -> send(SipRequestUtils.createResponse(200, req), src);
            }
        }

        private void send(javax.sip.message.Message msg, InetSocketAddress dest) throws IOException {
            byte[] bytes = LoopbackSipSupport.encodeSip(msg);
            socket.send(new DatagramPacket(bytes, bytes.length, dest));
        }

        @Override
        public void close() {
            if (closed.compareAndSet(false, true)) {
                socket.close();
            }
        }
    }
}
