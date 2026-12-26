package io.github.lunasaw.devicesimulator.v2.lab;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import gov.nist.javax.sip.message.SIPMessage;
import gov.nist.javax.sip.parser.StringMsgParser;
import io.github.lunasaw.devicesimulator.v2.V2Application;
import io.github.lunasaw.devicesimulator.v2.adapter.LoopbackProtocolRegistry;
import io.github.lunasaw.devicesimulator.v2.adapter.SyntheticMediaCodec;
import io.github.lunasaw.devicesimulator.v2.domain.PhysicalStateService;
import io.github.lunasaw.devicesimulator.v2.http.CursorCodec;
import io.github.lunasaw.devicesimulator.v2.http.OpenApiCatalog;
import io.github.lunasaw.devicesimulator.v2.http.OpenApiSchemaValidator;
import io.github.lunasaw.devicesimulator.v2.http.StrictJson;
import io.github.lunasaw.devicesimulator.v2.http.V2Exception;
import io.github.lunasaw.gbproxy.server.transmit.request.register.DigestServerAuthenticationHelper;
import io.github.lunasaw.sip.common.entity.FromDevice;
import io.github.lunasaw.sip.common.entity.ToDevice;
import io.github.lunasaw.sip.common.transmit.request.SipRequestBuilderFactory;
import io.github.lunasaw.sip.common.utils.SipRequestUtils;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.sip.header.AuthorizationHeader;
import javax.sip.header.CSeqHeader;
import javax.sip.header.CallIdHeader;
import javax.sip.header.ContactHeader;
import javax.sip.header.ExpiresHeader;
import javax.sip.header.FromHeader;
import javax.sip.header.ToHeader;
import javax.sip.header.ViaHeader;
import javax.sip.message.Message;
import javax.sip.message.Request;
import javax.sip.message.Response;
import java.io.IOException;
import java.lang.reflect.Field;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static io.github.lunasaw.devicesimulator.v2.http.StrictJson.obj;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Pure offline isolated loopback UDP regression suite for Phase 3 Submodule A:
 * Local GB_LOWER multi-upper cascade (C4 / C5), per-upper grants & shared codes,
 * proxy queries/PTZ/subscriptions/alarm forwarding/media isolation, and revocation.
 */
class LowerCascadeMultiUpperTest {
    private static final String SCENE = "S1";
    private static final String UPPER_A_GB = "34020000002000001001";
    private static final String UPPER_B_GB = "34020000002000001002";
    private static final String UPPER_C_GB = "34020000002000001003";
    private static final String UPPER_D_GB = "34020000002000001004";
    private static final String EXT_UPPER_GB = "34020000002000009101";
    private static final String LOWER_GB = "34020000002010001001";
    private static final String SECRET = "synth-p3-lower-secret";
    private static final String EXT_SECRET = "synth-p3-ext-upper-secret";

    private static final String CODE_A1 = "34020000001311001001";
    private static final String CODE_A2 = "34020000001311001002";
    private static final String CODE_B2 = "34020000001312002002";
    private static final String CODE_B3 = "34020000001312002003";
    private static final String CODE_SAME = "34020000001313003001";
    private static final String CODE_SRC1 = "34020000001314004001";
    private static final String CODE_EXT2 = "34020000001319009002";

    private static final String ARCHIVE_START = "2026-12-23T08:00:00Z";
    private static final String ARCHIVE_END = "2026-12-23T12:00:00Z";

    private final OpenApiCatalog catalog = OpenApiCatalog.load();
    private final OpenApiSchemaValidator validator = new OpenApiSchemaValidator(catalog);
    private final AtomicInteger seq = new AtomicInteger();

    // ==================== 1. §6.3 双上级甲乙完整验收样例 (C4) ====================

    @Test
    void dualUpperAcceptanceScenarioCatalogPtzRecordingsParallelMediaSubscriptionsAndIsolatedRevocation(@TempDir Path dir) throws Exception {
        LoopbackProtocolRegistry reg;
        try (V2Application app = V2Application.withLoopbackAdapters(dir, "run-p3-dual", "tok", "page", false, new Properties())) {
            reg = app.adapterBundle().registry();
            String devId = createSourceThreeChannelPtzDevice(app, "源球机三通道");
            String upperA = createLocalUpper(app, "上级甲", UPPER_A_GB, SECRET);
            String upperB = createLocalUpper(app, "上级乙", UPPER_B_GB, SECRET);

            ObjectNode lowerCfg = localLowerBase("级联下级甲乙", LOWER_GB, SECRET);
            addSharedSources(lowerCfg, devId, List.of("C1", "C2", "C3"), null);
            ArrayNode uppers = lowerCfg.putArray("uppers");
            uppers.add(upperBinding(upperA, List.of(grant("C1", CODE_A1), grant("C2", CODE_A2))));
            uppers.add(upperBinding(upperB, List.of(grant("C2", CODE_B2), grant("C3", CODE_B3))));
            String lowerId = app.peers().createPeerDirectly(SCENE, lowerCfg, true);

            ObjectNode lowerView = assertSchema("DS2Peer", app.peers().getPeer(SCENE, lowerId));
            String bindA = bindingIdForUpper(lowerView, upperA);
            String bindB = bindingIdForUpper(lowerView, upperB);
            assertThat(sharedCodesForUpper(lowerView, upperA)).containsExactlyInAnyOrder(CODE_A1, CODE_A2);
            assertThat(sharedCodesForUpper(lowerView, upperB)).containsExactlyInAnyOrder(CODE_B2, CODE_B3);

            // Register lower to both 甲 and 乙
            assertSucceeded(app, app.peers().lowerRegistration(app.operations(), reqId(), reqId(), SCENE, lowerId, bindA, obj().put("action", "REGISTER")));
            assertSucceeded(app, app.peers().lowerRegistration(app.operations(), reqId(), reqId(), SCENE, lowerId, bindB, obj().put("action", "REGISTER")));
            ObjectNode afterReg = app.peers().getPeer(SCENE, lowerId);
            assertThat(bindingForUpper(afterReg, upperA).path("state").asText()).isEqualTo("REGISTERED");
            assertThat(bindingForUpper(afterReg, upperA).hasNonNull("lastAckAt")).isTrue();
            assertThat(bindingForUpper(afterReg, upperB).path("state").asText()).isEqualTo("REGISTERED");
            assertThat(bindingForUpper(afterReg, upperB).hasNonNull("lastAckAt")).isTrue();

            // Open C4 labs for 甲 and 乙 (device-level & channel-level)
            String labA = app.labs().openLabDirectly(SCENE, "VA", gbLowerPair(lowerId, upperA, null));
            String labA_C2 = app.labs().openLabDirectly(SCENE, "VA", gbLowerPair(lowerId, upperA, "C2"));
            String labA_C3 = app.labs().openLabDirectly(SCENE, "VA", gbLowerPair(lowerId, upperA, "C3"));
            String labB = app.labs().openLabDirectly(SCENE, "VB", gbLowerPair(lowerId, upperB, null));
            String labB_C2 = app.labs().openLabDirectly(SCENE, "VB", gbLowerPair(lowerId, upperB, "C2"));
            String labB_C1 = app.labs().openLabDirectly(SCENE, "VB", gbLowerPair(lowerId, upperB, "C1"));

            // 1a. Catalog isolation: 甲 sees ONLY C1(CODE_A1), C2(CODE_A2); 乙 sees ONLY C2(CODE_B2), C3(CODE_B3)
            ObjectNode catAOp = assertSucceeded(app, app.labs().query(app.operations(), reqId(), reqId(), SCENE, labA, obj().put("type", "CATALOG")));
            ObjectNode catARes = assertSchema("DS2QueryResult", queryResult(app, labA, catAOp));
            assertThat(catARes.path("complete").asBoolean()).isTrue();
            assertThat(catARes.path("entries")).hasSize(2);
            assertThat(extractField(catARes.path("entries"), "sharedCode")).containsExactlyInAnyOrder(CODE_A1, CODE_A2);
            assertThat(extractTargetIds(catARes.path("entries"))).containsExactlyInAnyOrder("C1", "C2");

            ObjectNode catBOp = assertSucceeded(app, app.labs().query(app.operations(), reqId(), reqId(), SCENE, labB, obj().put("type", "CATALOG")));
            ObjectNode catBRes = assertSchema("DS2QueryResult", queryResult(app, labB, catBOp));
            assertThat(catBRes.path("complete").asBoolean()).isTrue();
            assertThat(catBRes.path("entries")).hasSize(2);
            assertThat(extractField(catBRes.path("entries"), "sharedCode")).containsExactlyInAnyOrder(CODE_B2, CODE_B3);
            assertThat(extractTargetIds(catBRes.path("entries"))).containsExactlyInAnyOrder("C2", "C3");

            // 1b. DEVICE_INFO & STATUS + timeline actor/recipient direction (upper -> lower)
            ObjectNode infoOp = assertSucceeded(app, app.labs().query(app.operations(), reqId(), reqId(), SCENE, labA, obj().put("type", "DEVICE_INFO")));
            ObjectNode infoRes = queryResult(app, labA, infoOp);
            assertThat(infoRes.path("entries")).hasSize(1);
            ObjectNode statusOp = assertSucceeded(app, app.labs().query(app.operations(), reqId(), reqId(), SCENE, labA, obj().put("type", "STATUS")));
            assertThat(queryResult(app, labA, statusOp).path("entries")).hasSize(1);

            TimelineService timeline = extractTimeline(app);
            ObjectNode infoTl = timeline.query(SCENE, 0L, 50, labA, infoOp.path("operationId").asText(), null, null, true, 0);
            assertThat(infoTl.path("items")).isNotEmpty();
            assertThat(infoTl.path("items").get(0).at("/actor/id").asText()).isEqualTo(upperA);
            assertThat(infoTl.path("items").get(0).at("/recipient/id").asText()).isEqualTo(lowerId);

            // 1c. RECORDINGS on authorized channel vs 403 NOT_SHARED on unauthorized channel
            ObjectNode recBody = obj().put("type", "RECORDINGS");
            recBody.putObject("window").put("start", ARCHIVE_START).put("end", ARCHIVE_END);
            ObjectNode recA2Op = assertSucceeded(app, app.labs().query(app.operations(), reqId(), reqId(), SCENE, labA_C2, recBody));
            ObjectNode recA2Res = queryResult(app, labA_C2, recA2Op);
            assertThat(recA2Res.path("complete").asBoolean()).isTrue();
            assertThat(recA2Res.path("entries")).isNotEmpty();

            assertThatThrownBy(() -> app.labs().query(app.operations(), reqId(), reqId(), SCENE, labA_C3, recBody))
                    .isInstanceOf(V2Exception.class).extracting("httpStatus", "code").containsExactly(403, "NOT_SHARED");
            assertThatThrownBy(() -> app.labs().query(app.operations(), reqId(), reqId(), SCENE, labB_C1, recBody))
                    .isInstanceOf(V2Exception.class).extracting("httpStatus", "code").containsExactly(403, "NOT_SHARED");

            // PTZ_STATUS: 403 NOT_SHARED on ungranted C3; honest UNSUPPORTED on granted C2 (GB/T 28181 has no PTZPosition)
            assertThatThrownBy(() -> app.labs().query(app.operations(), reqId(), reqId(), SCENE, labA_C3, obj().put("type", "PTZ_STATUS")))
                    .isInstanceOf(V2Exception.class).extracting("httpStatus", "code").containsExactly(403, "NOT_SHARED");
            ObjectNode ptzStOp = awaitOp(app, app.labs().query(app.operations(), reqId(), reqId(), SCENE, labA_C2, obj().put("type", "PTZ_STATUS")));
            assertThat(ptzStOp.path("state").asText()).isEqualTo("FAILED");
            assertThat(ptzStOp.at("/issue/code").asText()).isEqualTo("UNSUPPORTED");

            // 1d. Shared physical state PTZ + Preset cross-upper readback, unauthorized PTZ rejected without mutation
            double c2PanBefore = app.devices().getChannel(SCENE, devId, "C2").at("/ptz/pose/panDeg").asDouble();
            double c3PanBefore = app.devices().getChannel(SCENE, devId, "C3").at("/ptz/pose/panDeg").asDouble();
            double c1PanBefore = app.devices().getChannel(SCENE, devId, "C1").at("/ptz/pose/panDeg").asDouble();

            assertSucceeded(app, app.labs().remotePtz(app.operations(), reqId(), reqId(), SCENE, labA_C2,
                    obj().put("action", "MOVE").put("pan", 0.5).put("tilt", 0.0).put("zoom", 0.0)));
            assertSucceeded(app, app.labs().remotePtz(app.operations(), reqId(), reqId(), SCENE, labA_C2,
                    obj().put("action", "SAVE_PRESET").put("presetId", "12").put("name", "甲乙共享预置位")));

            double c2PanAfterA = app.devices().getChannel(SCENE, devId, "C2").at("/ptz/pose/panDeg").asDouble();
            assertThat(c2PanAfterA).isNotEqualTo(c2PanBefore);

            // 乙 reads back preset saved by 甲 on shared physical channel C2 via its own CODE_B2!
            ObjectNode presetsBOp = assertSucceeded(app, app.labs().query(app.operations(), reqId(), reqId(), SCENE, labB_C2, obj().put("type", "PRESETS")));
            ObjectNode presetsBRes = queryResult(app, labB_C2, presetsBOp);
            assertThat(presetsBRes.path("entries")).anySatisfy(e ->
                    assertThat(e.path("fields")).anySatisfy(f -> {
                        assertThat(f.path("key").asText()).isEqualTo("presetId");
                        assertThat(f.path("value").asText()).isEqualTo("P12");
                    }));

            // 甲 cannot PTZ C3; 乙 cannot PTZ C1; physical poses stay untouched!
            assertThatThrownBy(() -> app.labs().remotePtz(app.operations(), reqId(), reqId(), SCENE, labA_C3,
                    obj().put("action", "MOVE").put("pan", 0.5).put("tilt", 0.0).put("zoom", 0.0)))
                    .isInstanceOf(V2Exception.class).extracting("httpStatus", "code").containsExactly(403, "NOT_SHARED");
            assertThatThrownBy(() -> app.labs().remotePtz(app.operations(), reqId(), reqId(), SCENE, labB_C1,
                    obj().put("action", "MOVE").put("pan", 0.5).put("tilt", 0.0).put("zoom", 0.0)))
                    .isInstanceOf(V2Exception.class).extracting("httpStatus", "code").containsExactly(403, "NOT_SHARED");
            assertThat(app.devices().getChannel(SCENE, devId, "C3").at("/ptz/pose/panDeg").asDouble()).isEqualTo(c3PanBefore);
            assertThat(app.devices().getChannel(SCENE, devId, "C1").at("/ptz/pose/panDeg").asDouble()).isEqualTo(c1PanBefore);

            // 甲 cannot play C3; 乙 cannot play C1
            ObjectNode liveBody = obj().put("transport", "UDP").put("observationMs", 2500);
            liveBody.putObject("media").put("type", "LIVE").put("stream", "MAIN");
            assertThatThrownBy(() -> app.labs().play(app.operations(), reqId(), reqId(), SCENE, labA_C3, liveBody))
                    .isInstanceOf(V2Exception.class).extracting("httpStatus", "code").containsExactly(403, "NOT_SHARED");
            assertThatThrownBy(() -> app.labs().play(app.operations(), reqId(), reqId(), SCENE, labB_C1, liveBody))
                    .isInstanceOf(V2Exception.class).extracting("httpStatus", "code").containsExactly(403, "NOT_SHARED");

            // 1e. Parallel LIVE playback + Subscriptions on C2 for BOTH 甲 and 乙
            ObjectNode playAOp = assertLoopbackPlayObserved(app, app.labs().play(app.operations(), reqId(), reqId(), SCENE, labA_C2, liveBody));
            ObjectNode playBOp = assertLoopbackPlayObserved(app, app.labs().play(app.operations(), reqId(), reqId(), SCENE, labB_C2, liveBody));
            String sessAId = playAOp.required("sessionId").asText();
            String sessBId = playBOp.required("sessionId").asText();
            assertThat(sessAId).isNotEqualTo(sessBId);

            ObjectNode sessA = assertSchema("DS2Session", app.labs().getSession(SCENE, sessAId));
            ObjectNode sessB = assertSchema("DS2Session", app.labs().getSession(SCENE, sessBId));
            assertThat(sessA.path("state").asText()).isEqualTo("ACTIVE");
            assertThat(sessB.path("state").asText()).isEqualTo("ACTIVE");
            assertThat(sessA.path("receiverObservation").asText()).isEqualTo("OBSERVED");
            assertThat(sessB.path("receiverObservation").asText()).isEqualTo("OBSERVED");
            assertThat(sessA.at("/receiver/packets").asLong()).isGreaterThan(0);
            assertThat(sessB.at("/receiver/packets").asLong()).isGreaterThan(0);
            assertThat(sessA.at("/target/peerId").asText()).isEqualTo(lowerId);
            assertThat(sessA.at("/target/id").asText()).isEqualTo("C2");
            assertThat(sessB.at("/target/peerId").asText()).isEqualTo(lowerId);
            assertThat(sessB.at("/target/id").asText()).isEqualTo("C2");
            assertThat(reg.sessionBuffer(sessAId).lastDecodedVideo()).isNotNull();
            assertThat(reg.sessionBuffer(sessBId).lastDecodedVideo()).isNotNull();

            // Subscribe on both 甲 and 乙 C2 labs
            String subA = assertSucceeded(app, app.labs().subscribe(app.operations(), reqId(), reqId(), SCENE, labA_C2,
                    obj().put("type", "ALARM").put("leaseSeconds", 180))).required("subscriptionId").asText();
            String subB = assertSucceeded(app, app.labs().subscribe(app.operations(), reqId(), reqId(), SCENE, labB_C2,
                    obj().put("type", "ALARM").put("leaseSeconds", 180))).required("subscriptionId").asText();
            assertThat(subscriptionState(app, labA_C2, subA)).isEqualTo("ACTIVE");
            assertThat(subscriptionState(app, labB_C2, subB)).isEqualTo("ACTIVE");

            long genBeforeRevoke = app.peers().generation(SCENE, lowerId);

            // 1f. Revoke C2 from 甲 ONLY (keep 甲:C1 and 乙:C2,C3) -> ONLY 甲's C2 session & subscription released!
            ObjectNode revokedCfg = localLowerBase("级联下级甲乙", LOWER_GB, null);
            addSharedSources(revokedCfg, devId, List.of("C1", "C2", "C3"), null);
            ArrayNode revokedUppers = revokedCfg.putArray("uppers");
            revokedUppers.add(upperBinding(upperA, List.of(grant("C1", CODE_A1))));
            revokedUppers.add(upperBinding(upperB, List.of(grant("C2", CODE_B2), grant("C3", CODE_B3))));
            configurePeerNow(app, lowerId, revokedCfg);

            // Lower did NOT restart; bindingIds & registrations preserved!
            assertThat(app.peers().generation(SCENE, lowerId)).isEqualTo(genBeforeRevoke);
            ObjectNode afterRevoke = app.peers().getPeer(SCENE, lowerId);
            assertThat(bindingIdForUpper(afterRevoke, upperA)).isEqualTo(bindA);
            assertThat(bindingIdForUpper(afterRevoke, upperB)).isEqualTo(bindB);
            assertThat(bindingForUpper(afterRevoke, upperA).path("state").asText()).isEqualTo("REGISTERED");
            assertThat(bindingForUpper(afterRevoke, upperB).path("state").asText()).isEqualTo("REGISTERED");
            assertThat(sharedCodesForUpper(afterRevoke, upperA)).containsExactly(CODE_A1);
            assertThat(sharedCodesForUpper(afterRevoke, upperB)).containsExactlyInAnyOrder(CODE_B2, CODE_B3);

            // 甲's C2 session & subscription immediately terminated; 乙's C2 session, subscription & physical state stay ACTIVE!
            awaitCondition(() -> "RELEASED".equals(app.labs().getSession(SCENE, sessAId).path("state").asText()), 3000);
            awaitCondition(() -> "CANCELLED".equals(subscriptionState(app, labA_C2, subA)), 3000);
            assertThat(app.labs().getSession(SCENE, sessBId).path("state").asText()).isEqualTo("ACTIVE");
            assertThat(subscriptionState(app, labB_C2, subB)).isEqualTo("ACTIVE");
            assertThat(app.devices().getChannel(SCENE, devId, "C2").at("/ptz/pose/panDeg").asDouble()).isEqualTo(c2PanAfterA);

            // Verify 乙's C2 stream is STILL receiving live RTP packets after 甲's revocation!
            long packetsBefore = reg.sessionBuffer(sessBId).recvPackets.get();
            awaitCondition(() -> reg.sessionBuffer(sessBId).recvPackets.get() > packetsBefore + 2, 2000);

            // Verify 乙's subscription can still renew cleanly
            assertSucceeded(app, app.labs().subscriptionControl(app.operations(), reqId(), reqId(), SCENE, subB,
                    obj().put("action", "RENEW").put("leaseSeconds", 240)));
            assertThat(subscriptionState(app, labB_C2, subB)).isEqualTo("ACTIVE");

            // 甲's catalog cache cleared & fresh Catalog returns ONLY C1; 甲 cannot access C2 anymore
            ObjectNode regRowA = app.peers().registrations(SCENE, upperA).get(0);
            assertThat(regRowA.path("catalogChannels")).isEmpty();
            ObjectNode regRowB = app.peers().registrations(SCENE, upperB).get(0);
            assertThat(regRowB.path("catalogChannels")).hasSize(2);

            ObjectNode catA2Op = assertSucceeded(app, app.labs().query(app.operations(), reqId(), reqId(), SCENE, labA, obj().put("type", "CATALOG")));
            assertThat(extractField(queryResult(app, labA, catA2Op).path("entries"), "sharedCode")).containsExactly(CODE_A1);
            assertThatThrownBy(() -> app.labs().play(app.operations(), reqId(), reqId(), SCENE, labA_C2, liveBody))
                    .isInstanceOf(V2Exception.class).extracting("httpStatus", "code").containsExactly(403, "NOT_SHARED");

            // 1g. Completely removing 甲 from uppers[] unregisters 甲 ONLY; 乙's LIVE stream, subscription & bindingId survive!
            ObjectNode onlyBCfg = localLowerBase("级联下级甲乙", LOWER_GB, null);
            addSharedSources(onlyBCfg, devId, List.of("C1", "C2", "C3"), null);
            onlyBCfg.putArray("uppers").add(upperBinding(upperB, List.of(grant("C2", CODE_B2), grant("C3", CODE_B3))));
            configurePeerNow(app, lowerId, onlyBCfg);

            assertThat(app.peers().generation(SCENE, lowerId)).isEqualTo(genBeforeRevoke);
            ObjectNode afterRemoveA = app.peers().getPeer(SCENE, lowerId);
            assertThat(afterRemoveA.at("/status/bindings")).hasSize(1);
            assertThat(bindingIdForUpper(afterRemoveA, upperB)).isEqualTo(bindB);
            assertThat(bindingForUpper(afterRemoveA, upperB).path("state").asText()).isEqualTo("REGISTERED");
            assertThat(app.peers().registrations(SCENE, upperA).stream()
                    .filter(r -> "REGISTERED".equals(r.at("/state/state").asText())).count()).isZero();
            assertThat(app.peers().registrations(SCENE, upperB).stream()
                    .filter(r -> "REGISTERED".equals(r.at("/state/state").asText())).count()).isEqualTo(1);
            assertThat(app.labs().getSession(SCENE, sessBId).path("state").asText()).isEqualTo("ACTIVE");
            assertThat(subscriptionState(app, labB_C2, subB)).isEqualTo("ACTIVE");
            long packetsAfterRemoveA = reg.sessionBuffer(sessBId).recvPackets.get();
            awaitCondition(() -> reg.sessionBuffer(sessBId).recvPackets.get() > packetsAfterRemoveA + 2, 2000);

            // 乙 can also run REPLAY + PAUSE/RESUME + stopSession cleanly on C2
            ObjectNode replayBody = obj().put("transport", "UDP").put("observationMs", 2500);
            replayBody.putObject("media").put("type", "REPLAY").put("stream", "MAIN")
                    .putObject("window").put("start", ARCHIVE_START).put("end", ARCHIVE_END);
            String replaySessId = assertLoopbackPlayObserved(app, app.labs().play(app.operations(), reqId(), reqId(), SCENE, labB_C2, replayBody))
                    .required("sessionId").asText();
            assertThat(app.labs().getSession(SCENE, replaySessId).path("state").asText()).isEqualTo("ACTIVE");
            assertSucceeded(app, app.labs().playbackControl(app.operations(), reqId(), reqId(), SCENE, replaySessId, obj().put("action", "PAUSE")));
            assertThat(app.labs().getSession(SCENE, replaySessId).path("state").asText()).isEqualTo("PAUSED");
            assertSucceeded(app, app.labs().playbackControl(app.operations(), reqId(), reqId(), SCENE, replaySessId, obj().put("action", "RESUME")));
            assertThat(app.labs().getSession(SCENE, replaySessId).path("state").asText()).isEqualTo("ACTIVE");

            assertSucceeded(app, app.labs().stopSession(app.operations(), reqId(), reqId(), SCENE, replaySessId));
            assertSucceeded(app, app.labs().stopSession(app.operations(), reqId(), reqId(), SCENE, sessBId));
            assertSucceeded(app, app.labs().subscriptionControl(app.operations(), reqId(), reqId(), SCENE, subB, obj().put("action", "CANCEL")));
            assertThat(app.labs().getSession(SCENE, sessBId).path("state").asText()).isEqualTo("RELEASED");
        }
        assertThat(reg.openSocketCount()).isZero();
    }

    // ==================== 2. 省略 grants vs 显式 grants=[] 与重排 uppers[] 保持稳定 bindingId ====================

    @Test
    void omittedGrantsInheritsAllVsExplicitEmptyGrantsZeroChannelsAndStableBindingIdOnReorder(@TempDir Path dir) throws Exception {
        try (V2Application app = V2Application.withLoopbackAdapters(dir, "run-p3-grants", "tok", "page", false, new Properties())) {
            String devId = createSourceThreeChannelPtzDevice(app, "源设备");
            String upperInherit = createLocalUpper(app, "全继承上级", UPPER_A_GB, SECRET);
            String upperEmpty = createLocalUpper(app, "零共享上级", UPPER_B_GB, SECRET);

            ObjectNode lowerCfg = localLowerBase("级联下级授权模式", LOWER_GB, SECRET);
            // C1 has explicit sharedSources[].gbId; C2 & C3 rely on stable local 20-digit allocation!
            ArrayNode sources = lowerCfg.putArray("sharedSources");
            sources.addObject().put("channelId", "C1").put("deviceId", devId).put("sourceChannelId", "C1").put("gbId", CODE_SRC1);
            sources.addObject().put("channelId", "C2").put("deviceId", devId).put("sourceChannelId", "C2");
            sources.addObject().put("channelId", "C3").put("deviceId", devId).put("sourceChannelId", "C3");

            ArrayNode uppers = lowerCfg.putArray("uppers");
            uppers.addObject().put("peerId", upperInherit); // omitted grants => inherit all!
            uppers.addObject().put("peerId", upperEmpty).putArray("grants"); // explicit [] => zero channels!

            String lowerId = app.peers().createPeerDirectly(SCENE, lowerCfg, true);
            ObjectNode view1 = assertSchema("DS2Peer", app.peers().getPeer(SCENE, lowerId));
            String bindInheritBefore = bindingIdForUpper(view1, upperInherit);
            String bindEmptyBefore = bindingIdForUpper(view1, upperEmpty);

            JsonNode inheritShared = bindingForUpper(view1, upperInherit).path("sharedChannels");
            assertThat(inheritShared).hasSize(3);
            String c1Code = channelCode(inheritShared, "C1");
            String c2Code = channelCode(inheritShared, "C2");
            String c3Code = channelCode(inheritShared, "C3");
            assertThat(c1Code).isEqualTo(CODE_SRC1);
            assertThat(c2Code).matches("[0-9]{20}").isNotEqualTo(c1Code).isNotEqualTo(LOWER_GB);
            assertThat(c3Code).matches("[0-9]{20}").isNotEqualTo(c1Code).isNotEqualTo(c2Code).isNotEqualTo(LOWER_GB);
            assertThat(bindingForUpper(view1, upperEmpty).path("sharedChannels")).isEmpty();

            // Register both uppers
            assertSucceeded(app, app.peers().lowerRegistration(app.operations(), reqId(), reqId(), SCENE, lowerId, bindInheritBefore, obj().put("action", "REGISTER")));
            assertSucceeded(app, app.peers().lowerRegistration(app.operations(), reqId(), reqId(), SCENE, lowerId, bindEmptyBefore, obj().put("action", "REGISTER")));

            // Catalog: upperInherit sees all 3; upperEmpty sees complete empty catalog (SumNum=0)
            String labInherit = app.labs().openLabDirectly(SCENE, "VI", gbLowerPair(lowerId, upperInherit, null));
            String labEmpty = app.labs().openLabDirectly(SCENE, "VE", gbLowerPair(lowerId, upperEmpty, null));
            String labEmptyC1 = app.labs().openLabDirectly(SCENE, "VE", gbLowerPair(lowerId, upperEmpty, "C1"));

            ObjectNode catInherit = queryResult(app, labInherit, assertSucceeded(app,
                    app.labs().query(app.operations(), reqId(), reqId(), SCENE, labInherit, obj().put("type", "CATALOG"))));
            assertThat(catInherit.path("complete").asBoolean()).isTrue();
            assertThat(extractField(catInherit.path("entries"), "sharedCode")).containsExactlyInAnyOrder(c1Code, c2Code, c3Code);

            ObjectNode catEmpty = queryResult(app, labEmpty, assertSucceeded(app,
                    app.labs().query(app.operations(), reqId(), reqId(), SCENE, labEmpty, obj().put("type", "CATALOG"))));
            assertThat(catEmpty.path("complete").asBoolean()).isTrue();
            assertThat(catEmpty.path("entries")).isEmpty();

            // upperEmpty rejected on C1 with 403 NOT_SHARED
            assertThatThrownBy(() -> app.labs().remotePtz(app.operations(), reqId(), reqId(), SCENE, labEmptyC1, obj().put("action", "STOP")))
                    .isInstanceOf(V2Exception.class).extracting("httpStatus", "code").containsExactly(403, "NOT_SHARED");

            // Reorder uppers[] -> [upperEmpty, upperInherit]: bindingId, registration & stable local codes MUST NOT change!
            ObjectNode reordered = localLowerBase("级联下级授权模式", LOWER_GB, null);
            reordered.set("sharedSources", sources.deepCopy());
            ArrayNode reorderedUppers = reordered.putArray("uppers");
            reorderedUppers.addObject().put("peerId", upperEmpty).putArray("grants");
            reorderedUppers.addObject().put("peerId", upperInherit);
            configurePeerNow(app, lowerId, reordered);

            ObjectNode view2 = assertSchema("DS2Peer", app.peers().getPeer(SCENE, lowerId));
            assertThat(bindingIdForUpper(view2, upperInherit)).isEqualTo(bindInheritBefore);
            assertThat(bindingIdForUpper(view2, upperEmpty)).isEqualTo(bindEmptyBefore);
            assertThat(bindingForUpper(view2, upperInherit).path("state").asText()).isEqualTo("REGISTERED");
            assertThat(bindingForUpper(view2, upperEmpty).path("state").asText()).isEqualTo("REGISTERED");
            JsonNode inheritSharedAfter = bindingForUpper(view2, upperInherit).path("sharedChannels");
            assertThat(channelCode(inheritSharedAfter, "C2")).isEqualTo(c2Code);
            assertThat(channelCode(inheritSharedAfter, "C3")).isEqualTo(c3Code);
        }
    }

    // ==================== 3. 配置校验拒绝非法映射 + 不同上级同号隔离 + 无绑定 422 ====================

    @Test
    void configValidationRejectsDuplicatesDanglingSourcesAndSameBindingCodeCollisionsWhileIsolatingAcrossUppers(@TempDir Path dir) throws Exception {
        try (V2Application app = V2Application.withLoopbackAdapters(dir, "run-p3-val", "tok", "page", false, new Properties())) {
            String devId = createSourceThreeChannelPtzDevice(app, "源设备");
            String upperA = createLocalUpper(app, "上级甲", UPPER_A_GB, SECRET);
            String upperB = createLocalUpper(app, "上级乙", UPPER_B_GB, SECRET);
            String upperUnbound = createLocalUpper(app, "未绑定上级", UPPER_C_GB, SECRET);

            // 3a. Duplicate uppers[].peerId -> 400 INVALID_INPUT
            ObjectNode dupUpper = localLowerBase("重复上级", LOWER_GB, SECRET);
            dupUpper.putArray("uppers").addObject().put("peerId", upperA);
            dupUpper.withArray("/uppers").addObject().put("peerId", upperA);
            assertThatThrownBy(() -> app.peers().createPeerDirectly(SCENE, dupUpper, false))
                    .isInstanceOf(V2Exception.class).extracting("httpStatus", "code").containsExactly(400, "INVALID_INPUT");

            // 3b. Dangling sharedSources[].deviceId -> 422 MISSING_REFERENCE
            ObjectNode missingDev = localLowerBase("缺源设备", LOWER_GB, SECRET);
            missingDev.putArray("sharedSources").addObject().put("channelId", "C1").put("deviceId", "D999").put("sourceChannelId", "C1");
            assertThatThrownBy(() -> app.peers().createPeerDirectly(SCENE, missingDev, false))
                    .isInstanceOf(V2Exception.class).extracting("httpStatus", "code").containsExactly(422, "MISSING_REFERENCE");

            // 3c. Dangling sharedSources[].sourceChannelId -> 422 MISSING_REFERENCE
            ObjectNode missingCh = localLowerBase("缺源通道", LOWER_GB, SECRET);
            missingCh.putArray("sharedSources").addObject().put("channelId", "C1").put("deviceId", devId).put("sourceChannelId", "C99");
            assertThatThrownBy(() -> app.peers().createPeerDirectly(SCENE, missingCh, false))
                    .isInstanceOf(V2Exception.class).extracting("httpStatus", "code").containsExactly(422, "MISSING_REFERENCE");

            // 3d. Duplicate sharedSources[].channelId -> 400 INVALID_INPUT
            ObjectNode dupLowerCh = localLowerBase("重复下级通道", LOWER_GB, SECRET);
            dupLowerCh.putArray("sharedSources")
                    .addObject().put("channelId", "C1").put("deviceId", devId).put("sourceChannelId", "C1");
            dupLowerCh.withArray("/sharedSources")
                    .addObject().put("channelId", "C1").put("deviceId", devId).put("sourceChannelId", "C2");
            assertThatThrownBy(() -> app.peers().createPeerDirectly(SCENE, dupLowerCh, false))
                    .isInstanceOf(V2Exception.class).extracting("httpStatus", "code").containsExactly(400, "INVALID_INPUT");

            // 3e. Duplicate sharedSources[] (deviceId, sourceChannelId) -> 400 INVALID_INPUT
            ObjectNode dupSrcPair = localLowerBase("重复映射源通道", LOWER_GB, SECRET);
            dupSrcPair.putArray("sharedSources")
                    .addObject().put("channelId", "L1").put("deviceId", devId).put("sourceChannelId", "C1");
            dupSrcPair.withArray("/sharedSources")
                    .addObject().put("channelId", "L2").put("deviceId", devId).put("sourceChannelId", "C1");
            assertThatThrownBy(() -> app.peers().createPeerDirectly(SCENE, dupSrcPair, false))
                    .isInstanceOf(V2Exception.class).extracting("httpStatus", "code").containsExactly(400, "INVALID_INPUT");

            // 3f. Dangling grant channelId not in sharedSources -> 422 MISSING_REFERENCE
            ObjectNode danglingGrant = localLowerBase("悬挂授权通道", LOWER_GB, SECRET);
            addSharedSources(danglingGrant, devId, List.of("C1"), null);
            danglingGrant.putArray("uppers").add(upperBinding(upperA, List.of(grant("C2", CODE_A2))));
            assertThatThrownBy(() -> app.peers().createPeerDirectly(SCENE, danglingGrant, false))
                    .isInstanceOf(V2Exception.class).extracting("httpStatus", "code").containsExactly(422, "MISSING_REFERENCE");

            // 3g. Duplicate resolved sharedCode within SAME binding -> 400 INVALID_INPUT
            ObjectNode dupCodeSameBinding = localLowerBase("同绑定重复编码", LOWER_GB, SECRET);
            addSharedSources(dupCodeSameBinding, devId, List.of("C1", "C2"), null);
            dupCodeSameBinding.putArray("uppers").add(upperBinding(upperA, List.of(grant("C1", CODE_SAME), grant("C2", CODE_SAME))));
            assertThatThrownBy(() -> app.peers().createPeerDirectly(SCENE, dupCodeSameBinding, false))
                    .isInstanceOf(V2Exception.class).extracting("httpStatus", "code").containsExactly(400, "INVALID_INPUT");

            // 3h. SharedCode colliding with binding's own lower gbId -> 400 INVALID_INPUT
            ObjectNode selfCode = localLowerBase("与下级同号", LOWER_GB, SECRET);
            addSharedSources(selfCode, devId, List.of("C1"), null);
            selfCode.putArray("uppers").add(upperBinding(upperA, List.of(grant("C1", LOWER_GB))));
            assertThatThrownBy(() -> app.peers().createPeerDirectly(SCENE, selfCode, false))
                    .isInstanceOf(V2Exception.class).extracting("httpStatus", "code").containsExactly(400, "INVALID_INPUT");

            // 3i. Same sharedCode on DIFFERENT uppers (甲:C1->CODE_SAME, 乙:C2->CODE_SAME) is ALLOWED and strictly isolated!
            ObjectNode crossSameCode = localLowerBase("跨上级同号隔离", LOWER_GB, SECRET);
            addSharedSources(crossSameCode, devId, List.of("C1", "C2"), null);
            ArrayNode uppers = crossSameCode.putArray("uppers");
            uppers.add(upperBinding(upperA, List.of(grant("C1", CODE_SAME))));
            uppers.add(upperBinding(upperB, List.of(grant("C2", CODE_SAME))));
            String lowerId = app.peers().createPeerDirectly(SCENE, crossSameCode, true);

            ObjectNode lowerView = app.peers().getPeer(SCENE, lowerId);
            assertSucceeded(app, app.peers().lowerRegistration(app.operations(), reqId(), reqId(), SCENE, lowerId,
                    bindingIdForUpper(lowerView, upperA), obj().put("action", "REGISTER")));
            assertSucceeded(app, app.peers().lowerRegistration(app.operations(), reqId(), reqId(), SCENE, lowerId,
                    bindingIdForUpper(lowerView, upperB), obj().put("action", "REGISTER")));

            // 甲 sends SAVE_PRESET(21) via CODE_SAME -> touches ONLY D1/C1; 乙 sends SAVE_PRESET(22) via CODE_SAME -> touches ONLY D1/C2!
            String labA = app.labs().openLabDirectly(SCENE, "VX", gbLowerPair(lowerId, upperA, CODE_SAME));
            String labB = app.labs().openLabDirectly(SCENE, "VY", gbLowerPair(lowerId, upperB, CODE_SAME));
            assertSucceeded(app, app.labs().remotePtz(app.operations(), reqId(), reqId(), SCENE, labA,
                    obj().put("action", "SAVE_PRESET").put("presetId", "21").put("name", "甲通道1")));
            assertSucceeded(app, app.labs().remotePtz(app.operations(), reqId(), reqId(), SCENE, labB,
                    obj().put("action", "SAVE_PRESET").put("presetId", "22").put("name", "乙通道2")));

            assertThat(app.devices().getChannel(SCENE, devId, "C1").at("/ptz/presets"))
                    .extracting(n -> n.path("presetId").asText()).containsExactly("P21");
            assertThat(app.devices().getChannel(SCENE, devId, "C2").at("/ptz/presets"))
                    .extracting(n -> n.path("presetId").asText()).containsExactly("P22");

            // 3j. Unbound upper -> 422 PRECONDITION on query/PTZ/play
            String labUnbound = app.labs().openLabDirectly(SCENE, "VU", gbLowerPair(lowerId, upperUnbound, "C1"));
            assertThatThrownBy(() -> app.labs().query(app.operations(), reqId(), reqId(), SCENE, labUnbound, obj().put("type", "CATALOG")))
                    .isInstanceOf(V2Exception.class).extracting("httpStatus", "code").containsExactly(422, "PRECONDITION");
            assertThatThrownBy(() -> app.labs().remotePtz(app.operations(), reqId(), reqId(), SCENE, labUnbound, obj().put("action", "STOP")))
                    .isInstanceOf(V2Exception.class).extracting("httpStatus", "code").containsExactly(422, "PRECONDITION");
        }
    }

    // ==================== 4. 源设备报警按分上级映射转发且不泄露未授权上级 ====================

    @Test
    void sourceAlarmForwardsPerUpperSharedCodeWithoutLeakingToUngrantedEmptyOrUnregisteredUppers(@TempDir Path dir) throws Exception {
        try (V2Application app = V2Application.withLoopbackAdapters(dir, "run-p3-alarm", "tok", "page", false, new Properties())) {
            String devId = createSourceThreeChannelPtzDevice(app, "报警源设备");
            String upperA = createLocalUpper(app, "上级甲", UPPER_A_GB, SECRET);
            String upperB = createLocalUpper(app, "上级乙", UPPER_B_GB, SECRET);
            String upperEmpty = createLocalUpper(app, "空授权上级", UPPER_C_GB, SECRET);
            String upperUnreg = createLocalUpper(app, "未注册上级", UPPER_D_GB, SECRET);

            ObjectNode lowerCfg = localLowerBase("报警转发下级", LOWER_GB, SECRET);
            addSharedSources(lowerCfg, devId, List.of("C1", "C2", "C3"), null);
            ArrayNode uppers = lowerCfg.putArray("uppers");
            uppers.add(upperBinding(upperA, List.of(grant("C1", CODE_A1), grant("C2", CODE_A2))));
            uppers.add(upperBinding(upperB, List.of(grant("C2", CODE_B2), grant("C3", CODE_B3))));
            uppers.addObject().put("peerId", upperEmpty).putArray("grants");
            uppers.add(upperBinding(upperUnreg, List.of(grant("C2", CODE_SAME))));
            String lowerId = app.peers().createPeerDirectly(SCENE, lowerCfg, true);

            ObjectNode view = app.peers().getPeer(SCENE, lowerId);
            assertSucceeded(app, app.peers().lowerRegistration(app.operations(), reqId(), reqId(), SCENE, lowerId,
                    bindingIdForUpper(view, upperA), obj().put("action", "REGISTER")));
            assertSucceeded(app, app.peers().lowerRegistration(app.operations(), reqId(), reqId(), SCENE, lowerId,
                    bindingIdForUpper(view, upperB), obj().put("action", "REGISTER")));
            assertSucceeded(app, app.peers().lowerRegistration(app.operations(), reqId(), reqId(), SCENE, lowerId,
                    bindingIdForUpper(view, upperEmpty), obj().put("action", "REGISTER")));
            // upperUnreg intentionally stays IDLE (unregistered)!

            PhysicalStateService physical = extractPhysical(app);
            TimelineService timeline = extractTimeline(app);

            // Trigger alarm on D1/C2 -> delivered to 甲 (CODE_A2) and 乙 (CODE_B2), NOT upperEmpty or upperUnreg!
            ObjectNode alC2 = assertSucceeded(app, physical.alarm(app.operations(), reqId(), reqId(), SCENE, devId, "C2",
                    obj().put("action", "TRIGGER").put("type", "MOTION")));
            assertThat(app.peers().getPeer(SCENE, upperA).at("/status/alarmCount").asInt()).isEqualTo(1);
            assertThat(app.peers().getPeer(SCENE, upperB).at("/status/alarmCount").asInt()).isEqualTo(1);
            assertThat(app.peers().getPeer(SCENE, upperEmpty).at("/status/alarmCount").asInt()).isZero();
            assertThat(app.peers().getPeer(SCENE, upperUnreg).at("/status/alarmCount").asInt()).isZero();

            // Verify raw SIP alarm payload carried each upper's distinct sharedCode!
            ObjectNode tlC2 = timeline.query(SCENE, 0L, 100, null, alC2.path("operationId").asText(), null, "SIP", true, 0);
            assertThat(tlC2.path("items")).anySatisfy(ev -> {
                assertThat(ev.at("/actor/id").asText()).isEqualTo(lowerId);
                assertThat(ev.at("/recipient/id").asText()).isEqualTo(upperA);
                assertThat(ev.path("raw").asText()).contains("<DeviceID>" + CODE_A2 + "</DeviceID>");
            });
            assertThat(tlC2.path("items")).anySatisfy(ev -> {
                assertThat(ev.at("/actor/id").asText()).isEqualTo(lowerId);
                assertThat(ev.at("/recipient/id").asText()).isEqualTo(upperB);
                assertThat(ev.path("raw").asText()).contains("<DeviceID>" + CODE_B2 + "</DeviceID>");
            });

            // Trigger alarm on D1/C1 -> delivered ONLY to 甲 (CODE_A1); 乙 stays at 1!
            assertSucceeded(app, physical.alarm(app.operations(), reqId(), reqId(), SCENE, devId, "C1",
                    obj().put("action", "TRIGGER").put("type", "TAMPER")));
            assertThat(app.peers().getPeer(SCENE, upperA).at("/status/alarmCount").asInt()).isEqualTo(2);
            assertThat(app.peers().getPeer(SCENE, upperB).at("/status/alarmCount").asInt()).isEqualTo(1);
            assertThat(app.peers().getPeer(SCENE, upperEmpty).at("/status/alarmCount").asInt()).isZero();

            // Revoke C2 from 甲, trigger alarm on D1/C2 again -> 甲 stays at 2 (no leak!), 乙 increments to 2!
            ObjectNode revokeA2 = localLowerBase("报警转发下级", LOWER_GB, null);
            addSharedSources(revokeA2, devId, List.of("C1", "C2", "C3"), null);
            ArrayNode nextUppers = revokeA2.putArray("uppers");
            nextUppers.add(upperBinding(upperA, List.of(grant("C1", CODE_A1))));
            nextUppers.add(upperBinding(upperB, List.of(grant("C2", CODE_B2), grant("C3", CODE_B3))));
            nextUppers.addObject().put("peerId", upperEmpty).putArray("grants");
            nextUppers.add(upperBinding(upperUnreg, List.of(grant("C2", CODE_SAME))));
            configurePeerNow(app, lowerId, revokeA2);

            assertSucceeded(app, physical.alarm(app.operations(), reqId(), reqId(), SCENE, devId, "C2",
                    obj().put("action", "TRIGGER").put("type", "INTRUSION")));
            assertThat(app.peers().getPeer(SCENE, upperA).at("/status/alarmCount").asInt()).isEqualTo(2);
            assertThat(app.peers().getPeer(SCENE, upperB).at("/status/alarmCount").asInt()).isEqualTo(2);
            assertThat(app.peers().getPeer(SCENE, upperEmpty).at("/status/alarmCount").asInt()).isZero();
            assertThat(app.peers().getPeer(SCENE, upperUnreg).at("/status/alarmCount").asInt()).isZero();
        }
    }

    // ==================== 5. C5 外部上级主动注册、诚实 lastAckAt、外部入站 Catalog/PTZ/INVITE/ACK/BYE 与并行撤权隔离 ====================

    @Test
    void c5ExternalUpperHonestLastAckInboundCatalogPtzInviteAckByeAndIsolatedRevocation(@TempDir Path dir) throws Exception {
        LoopbackProtocolRegistry reg;
        try (var extUpper = new FakeExternalUpper(EXT_UPPER_GB, EXT_SECRET);
             V2Application app = V2Application.withLoopbackAdapters(dir, "run-p3-c5", "tok", "page", false, new Properties())) {
            reg = app.adapterBundle().registry();
            String devId = createSourceThreeChannelPtzDevice(app, "C5源球机");
            String localUpper = createLocalUpper(app, "本地并行上级", UPPER_A_GB, SECRET);

            // External GB_UPPER configured via direct address(ip, port) + password
            ObjectNode extCfg = obj().put("name", "模拟外部上级").put("source", "EXTERNAL").put("role", "GB_UPPER")
                    .put("gbId", EXT_UPPER_GB).put("realm", EXT_UPPER_GB.substring(0, 10)).put("password", EXT_SECRET);
            extCfg.putObject("address").put("ip", "127.0.0.1").put("port", extUpper.port());
            String extUpperId = app.peers().createPeerDirectly(SCENE, extCfg, false);

            ObjectNode lowerCfg = localLowerBase("C4C5双模下级", LOWER_GB, SECRET);
            addSharedSources(lowerCfg, devId, List.of("C1", "C2", "C3"), null);
            ArrayNode uppers = lowerCfg.putArray("uppers");
            uppers.add(upperBinding(localUpper, List.of(grant("C1", CODE_A1), grant("C2", CODE_A2))));
            uppers.add(upperBinding(extUpperId, List.of(grant("C2", CODE_EXT2))));
            String lowerId = app.peers().createPeerDirectly(SCENE, lowerCfg, true);

            ObjectNode view = app.peers().getPeer(SCENE, lowerId);
            String localBind = bindingIdForUpper(view, localUpper);
            String extBind = bindingIdForUpper(view, extUpperId);
            InetSocketAddress lowerAddr = new InetSocketAddress("127.0.0.1", reg.peer(lowerId).sipPort());

            // 5a. Honest lastAckAt: REJECT (403) and TIMEOUT (drop) MUST NOT fabricate lastAckAt or REGISTERED!
            extUpper.mode = FakeExternalUpper.Mode.REJECT_403;
            ObjectNode rejOp = awaitOp(app, app.peers().lowerRegistration(app.operations(), reqId(), reqId(), SCENE, lowerId, extBind, obj().put("action", "REGISTER")));
            assertThat(rejOp.path("state").asText()).isEqualTo("FAILED");
            JsonNode bRej = bindingForUpper(app.peers().getPeer(SCENE, lowerId), extUpperId);
            assertThat(bRej.path("state").asText()).isEqualTo("REJECTED");
            assertThat(bRej.has("lastAckAt")).isFalse();

            extUpper.mode = FakeExternalUpper.Mode.DROP;
            ObjectNode dropOp = awaitOp(app, app.peers().lowerRegistration(app.operations(), reqId(), reqId(), SCENE, lowerId, extBind, obj().put("action", "REGISTER")));
            assertThat(dropOp.path("state").asText()).isEqualTo("FAILED");
            JsonNode bDrop = bindingForUpper(app.peers().getPeer(SCENE, lowerId), extUpperId);
            assertThat(bDrop.path("state").asText()).isEqualTo("RECONNECTING");
            assertThat(bDrop.has("lastAckAt")).isFalse();

            // Switch external upper to Digest 401 -> 200 OK; register BOTH local and external uppers
            extUpper.mode = FakeExternalUpper.Mode.DIGEST_OK;
            assertSucceeded(app, app.peers().lowerRegistration(app.operations(), reqId(), reqId(), SCENE, lowerId, extBind, obj().put("action", "REGISTER")));
            assertSucceeded(app, app.peers().lowerRegistration(app.operations(), reqId(), reqId(), SCENE, lowerId, localBind, obj().put("action", "REGISTER")));
            JsonNode bOk = bindingForUpper(app.peers().getPeer(SCENE, lowerId), extUpperId);
            assertThat(bOk.path("state").asText()).isEqualTo("REGISTERED");
            assertThat(bOk.hasNonNull("lastAckAt")).isTrue();
            assertThat(extUpper.digestCompletedCount.get()).isGreaterThanOrEqualTo(1);

            // Pause heartbeats to keep inbound request queue clean
            assertSucceeded(app, app.peers().lowerRegistration(app.operations(), reqId(), reqId(), SCENE, lowerId, extBind, obj().put("action", "PAUSE_HEARTBEAT")));

            // 5b. External inbound Catalog -> sees ONLY C2(CODE_EXT2)
            String catXml = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\r\n"
                    + "<Query><CmdType>Catalog</CmdType><SN>501</SN><DeviceID>" + LOWER_GB + "</DeviceID></Query>";
            Response catAck = extUpper.sendAndAwaitResponse(buildMessage(EXT_UPPER_GB, extUpper.port(), LOWER_GB, lowerAddr, catXml, 10L), lowerAddr, 2000);
            assertThat(catAck.getStatusCode()).isEqualTo(200);
            Request catBiz = extUpper.awaitInboundMessage(2000, "Catalog");
            String catBody = new String(catBiz.getRawContent(), StandardCharsets.UTF_8);
            assertThat(catBody).contains("<SumNum>1</SumNum>").contains("<DeviceID>" + CODE_EXT2 + "</DeviceID>")
                    .doesNotContain(CODE_A1).doesNotContain(CODE_A2);
            extUpper.sendOnly(SipRequestUtils.createResponse(200, catBiz), lowerAddr);

            // 5c. External inbound PTZ on granted CODE_EXT2 mutates D1/C2; ungranted CODE_A1 rejected 403 without mutating D1/C1
            double c2PanBefore = app.devices().getChannel(SCENE, devId, "C2").at("/ptz/pose/panDeg").asDouble();
            double c1PanBefore = app.devices().getChannel(SCENE, devId, "C1").at("/ptz/pose/panDeg").asDouble();
            String moveRightXml = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\r\n"
                    + "<Control><CmdType>DeviceControl</CmdType><SN>502</SN><DeviceID>" + CODE_EXT2 + "</DeviceID>"
                    + "<PTZCmd>A50F010180000036</PTZCmd></Control>";
            Response ptzOk = extUpper.sendAndAwaitResponse(buildMessage(EXT_UPPER_GB, extUpper.port(), CODE_EXT2, lowerAddr, moveRightXml, 11L), lowerAddr, 2000);
            assertThat(ptzOk.getStatusCode()).isEqualTo(200);
            assertThat(app.devices().getChannel(SCENE, devId, "C2").at("/ptz/pose/panDeg").asDouble()).isNotEqualTo(c2PanBefore);

            String ungrantedPtzXml = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\r\n"
                    + "<Control><CmdType>DeviceControl</CmdType><SN>503</SN><DeviceID>" + CODE_A1 + "</DeviceID>"
                    + "<PTZCmd>A50F010180000036</PTZCmd></Control>";
            Response ptzDenied = extUpper.sendAndAwaitResponse(buildMessage(EXT_UPPER_GB, extUpper.port(), CODE_A1, lowerAddr, ungrantedPtzXml, 12L), lowerAddr, 2000);
            assertThat(ptzDenied.getStatusCode()).isEqualTo(403);
            assertThat(app.devices().getChannel(SCENE, devId, "C1").at("/ptz/pose/panDeg").asDouble()).isEqualTo(c1PanBefore);

            // 5c2. External inbound RecordInfo on granted CODE_EXT2 returns archive segment; ungranted CODE_A1 returns 403
            String recOkXml = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\r\n"
                    + "<Query><CmdType>RecordInfo</CmdType><SN>504</SN><DeviceID>" + CODE_EXT2 + "</DeviceID>"
                    + "<StartTime>" + ARCHIVE_START + "</StartTime><EndTime>" + ARCHIVE_END + "</EndTime></Query>";
            Response recOkAck = extUpper.sendAndAwaitResponse(buildMessage(EXT_UPPER_GB, extUpper.port(), CODE_EXT2, lowerAddr, recOkXml, 13L), lowerAddr, 2000);
            assertThat(recOkAck.getStatusCode()).isEqualTo(200);
            Request recBiz = extUpper.awaitInboundMessage(2000, "RecordInfo");
            String recBody = new String(recBiz.getRawContent(), StandardCharsets.UTF_8);
            assertThat(recBody).contains("<SumNum>1</SumNum>").contains("<DeviceID>" + CODE_EXT2 + "</DeviceID>");
            extUpper.sendOnly(SipRequestUtils.createResponse(200, recBiz), lowerAddr);

            String recDeniedXml = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\r\n"
                    + "<Query><CmdType>RecordInfo</CmdType><SN>505</SN><DeviceID>" + CODE_A1 + "</DeviceID>"
                    + "<StartTime>" + ARCHIVE_START + "</StartTime><EndTime>" + ARCHIVE_END + "</EndTime></Query>";
            assertThat(extUpper.sendAndAwaitResponse(buildMessage(EXT_UPPER_GB, extUpper.port(), CODE_A1, lowerAddr, recDeniedXml, 14L), lowerAddr, 2000)
                    .getStatusCode()).isEqualTo(403);

            // 5d. External inbound INVITE + ACK + BYE (EXTERNAL_INBOUND, receiverObservation=UNAVAILABLE, real sender packets)
            String c5Lab = app.labs().openLabDirectly(SCENE, "VC5", gbLowerPair(lowerId, extUpperId, "C2"));
            try (var rtpSink = new RtpSink()) {
                // Ungranted INVITE rejected 403
                Request badInv = buildInvite(EXT_UPPER_GB, extUpper.port(), CODE_A1, lowerAddr,
                        "c5-bad-" + UUID.randomUUID() + "@127.0.0.1", 20L, "z9hG4bK-c5bad", "ft-bad", "127.0.0.1", rtpSink.port(), 20001001L);
                assertThat(extUpper.sendAndAwaitResponse(badInv, lowerAddr, 2000).getStatusCode()).isEqualTo(403);

                String callId1 = "c5-bye-" + UUID.randomUUID() + "@127.0.0.1";
                Request inv1 = buildInvite(EXT_UPPER_GB, extUpper.port(), CODE_EXT2, lowerAddr,
                        callId1, 21L, "z9hG4bK-c5-1", "ft-c5-1", "127.0.0.1", rtpSink.port(), 20001002L);
                Response ok1 = extUpper.sendAndAwaitResponse(inv1, lowerAddr, 2000);
                assertThat(ok1.getStatusCode()).isEqualTo(200);
                String toTag1 = ((ToHeader) ok1.getHeader(ToHeader.NAME)).getTag();

                List<ObjectNode> c5Sessions = app.labs().listSessions(SCENE, null, c5Lab, null);
                assertThat(c5Sessions).hasSize(1);
                String c5Sid1 = c5Sessions.get(0).path("sessionId").asText();
                assertThat(app.labs().getSession(SCENE, c5Sid1).path("state").asText()).isEqualTo("NEGOTIATING");
                assertThat(rtpSink.awaitPacket(150)).isFalse(); // no RTP before ACK

                extUpper.sendOnly(buildAck(inv1, toTag1), lowerAddr);
                assertThat(rtpSink.awaitPacket(2000)).isTrue();
                awaitCondition(() -> app.labs().getSession(SCENE, c5Sid1).at("/sender/packets").asLong() > 0, 2000);

                ObjectNode activeC5 = assertSchema("DS2Session", app.labs().getSession(SCENE, c5Sid1));
                assertThat(activeC5.path("initiatedBy").asText()).isEqualTo("EXTERNAL_INBOUND");
                assertThat(activeC5.path("state").asText()).isEqualTo("ACTIVE");
                assertThat(activeC5.path("receiverObservation").asText()).isEqualTo("UNAVAILABLE");
                assertThat(activeC5.has("receiver")).isFalse();
                assertThat(activeC5.at("/sender/packets").asLong()).isGreaterThan(0);
                assertThat(activeC5.at("/sender/bytes").asLong()).isGreaterThan(0);
                assertThat(activeC5.at("/target/peerId").asText()).isEqualTo(lowerId);
                assertThat(activeC5.at("/target/id").asText()).isEqualTo("C2");

                // BYE cleanly releases C5 session
                Response byeOk = extUpper.sendAndAwaitResponse(
                        buildBye(EXT_UPPER_GB, extUpper.port(), CODE_EXT2, lowerAddr, callId1, 22L, "ft-c5-1", toTag1), lowerAddr, 2000);
                assertThat(byeOk.getStatusCode()).isEqualTo(200);
                ObjectNode releasedC5 = app.labs().getSession(SCENE, c5Sid1);
                assertThat(releasedC5.path("state").asText()).isEqualTo("RELEASED");
                assertThat(releasedC5.at("/cleanup/local").asText()).isEqualTo("RELEASED");
                assertThat(releasedC5.at("/cleanup/remote").asText()).isEqualTo("CONFIRMED");
            }

            // 5e. Parallel C4 (localUpper) + C5 (extUpper) on C2 -> revoke C2 from extUpper -> ONLY C5 stops, C4 keeps running!
            String c4Lab = app.labs().openLabDirectly(SCENE, "VC4", gbLowerPair(lowerId, localUpper, "C2"));
            ObjectNode liveBody = obj().put("transport", "UDP").put("observationMs", 2500);
            liveBody.putObject("media").put("type", "LIVE").put("stream", "MAIN");
            String c4SessId = assertLoopbackPlayObserved(app, app.labs().play(app.operations(), reqId(), reqId(), SCENE, c4Lab, liveBody))
                    .required("sessionId").asText();

            try (var rtpSink = new RtpSink()) {
                String callId2 = "c5-rev-" + UUID.randomUUID() + "@127.0.0.1";
                Request inv2 = buildInvite(EXT_UPPER_GB, extUpper.port(), CODE_EXT2, lowerAddr,
                        callId2, 31L, "z9hG4bK-c5-2", "ft-c5-2", "127.0.0.1", rtpSink.port(), 20001003L);
                Response ok2 = extUpper.sendAndAwaitResponse(inv2, lowerAddr, 2000);
                assertThat(ok2.getStatusCode()).isEqualTo(200);
                String toTag2 = ((ToHeader) ok2.getHeader(ToHeader.NAME)).getTag();
                List<ObjectNode> c5All = app.labs().listSessions(SCENE, null, c5Lab, null);
                String c5Sid2 = c5All.get(c5All.size() - 1).path("sessionId").asText();

                extUpper.sendOnly(buildAck(inv2, toTag2), lowerAddr);
                assertThat(rtpSink.awaitPacket(2000)).isTrue();
                awaitCondition(() -> "ACTIVE".equals(app.labs().getSession(SCENE, c5Sid2).path("state").asText()), 2000);

                // Revoke C2 from extUpper (set extUpper grants=[]), keep localUpper C1+C2!
                ObjectNode revokeExt = localLowerBase("C4C5双模下级", LOWER_GB, null);
                addSharedSources(revokeExt, devId, List.of("C1", "C2", "C3"), null);
                ArrayNode nextUppers = revokeExt.putArray("uppers");
                nextUppers.add(upperBinding(localUpper, List.of(grant("C1", CODE_A1), grant("C2", CODE_A2))));
                nextUppers.addObject().put("peerId", extUpperId).putArray("grants");
                configurePeerNow(app, lowerId, revokeExt);

                awaitCondition(() -> "RELEASED".equals(app.labs().getSession(SCENE, c5Sid2).path("state").asText()), 3000);
                assertThat(app.labs().getSession(SCENE, c4SessId).path("state").asText()).isEqualTo("ACTIVE");
                long c4Before = reg.sessionBuffer(c4SessId).recvPackets.get();
                awaitCondition(() -> reg.sessionBuffer(c4SessId).recvPackets.get() > c4Before + 2, 2000);

                assertSucceeded(app, app.labs().stopSession(app.operations(), reqId(), reqId(), SCENE, c4SessId));
            }
        }
        assertThat(reg.openSocketCount()).isZero();
    }

    // ==================== 6. 同端口错来源、未注册与旧代入站信令拒绝 ====================

    @Test
    void inboundWrongSourceWrongServerIdUnregisteredAndStaleGenerationRejected(@TempDir Path dir) throws Exception {
        try (var extUpper = new FakeExternalUpper(EXT_UPPER_GB, EXT_SECRET);
             var rogue = new FakeExternalUpper(EXT_UPPER_GB, EXT_SECRET);
             V2Application app = V2Application.withLoopbackAdapters(dir, "run-p3-guard", "tok", "page", false, new Properties())) {
            var reg = app.adapterBundle().registry();
            String devId = createSourceThreeChannelPtzDevice(app, "守卫源设备");

            ObjectNode extCfg = obj().put("name", "已注册外部上级").put("source", "EXTERNAL").put("role", "GB_UPPER")
                    .put("gbId", EXT_UPPER_GB).put("realm", EXT_UPPER_GB.substring(0, 10)).put("password", EXT_SECRET);
            extCfg.putObject("address").put("ip", "127.0.0.1").put("port", extUpper.port());
            String extUpperId = app.peers().createPeerDirectly(SCENE, extCfg, false);

            // Second external upper configured on lower, intentionally NOT registered yet
            String unregUpperId;
            try (var unregUpper = new FakeExternalUpper(UPPER_C_GB, EXT_SECRET)) {
                ObjectNode unregCfg = obj().put("name", "未注册外部上级").put("source", "EXTERNAL").put("role", "GB_UPPER")
                        .put("gbId", UPPER_C_GB).put("realm", UPPER_C_GB.substring(0, 10)).put("password", EXT_SECRET);
                unregCfg.putObject("address").put("ip", "127.0.0.1").put("port", unregUpper.port());
                unregUpperId = app.peers().createPeerDirectly(SCENE, unregCfg, false);

                ObjectNode lowerCfg = localLowerBase("守卫下级", LOWER_GB, SECRET);
                addSharedSources(lowerCfg, devId, List.of("C1", "C2"), null);
                ArrayNode uppers = lowerCfg.putArray("uppers");
                uppers.add(upperBinding(extUpperId, List.of(grant("C2", CODE_EXT2))));
                uppers.add(upperBinding(unregUpperId, List.of(grant("C1", CODE_A1))));
                String lowerId = app.peers().createPeerDirectly(SCENE, lowerCfg, true);

                ObjectNode view = app.peers().getPeer(SCENE, lowerId);
                String extBind = bindingIdForUpper(view, extUpperId);
                assertSucceeded(app, app.peers().lowerRegistration(app.operations(), reqId(), reqId(), SCENE, lowerId, extBind, obj().put("action", "REGISTER")));
                assertSucceeded(app, app.peers().lowerRegistration(app.operations(), reqId(), reqId(), SCENE, lowerId, extBind, obj().put("action", "PAUSE_HEARTBEAT")));
                InetSocketAddress lowerAddr = new InetSocketAddress("127.0.0.1", reg.peer(lowerId).sipPort());

                String catXml = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\r\n"
                        + "<Query><CmdType>Catalog</CmdType><SN>601</SN><DeviceID>" + LOWER_GB + "</DeviceID></Query>";
                String ptzXml = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\r\n"
                        + "<Control><CmdType>DeviceControl</CmdType><SN>602</SN><DeviceID>" + CODE_EXT2 + "</DeviceID>"
                        + "<PTZCmd>A50F010180000036</PTZCmd></Control>";
                double panBefore = app.devices().getChannel(SCENE, devId, "C2").at("/ptz/pose/panDeg").asDouble();

                // 6a. Same serverId from WRONG source port (rogue) -> 403 on Catalog, PTZ, SUBSCRIBE, INVITE
                assertThat(rogue.sendAndAwaitResponse(buildMessage(EXT_UPPER_GB, rogue.port(), LOWER_GB, lowerAddr, catXml, 1L), lowerAddr, 2000).getStatusCode()).isEqualTo(403);
                assertThat(rogue.sendAndAwaitResponse(buildMessage(EXT_UPPER_GB, rogue.port(), CODE_EXT2, lowerAddr, ptzXml, 2L), lowerAddr, 2000).getStatusCode()).isEqualTo(403);
                assertThat(rogue.sendAndAwaitResponse(buildSubscribe(EXT_UPPER_GB, rogue.port(), LOWER_GB, lowerAddr, 3L), lowerAddr, 2000).getStatusCode()).isEqualTo(403);
                assertThat(rogue.sendAndAwaitResponse(buildInvite(EXT_UPPER_GB, rogue.port(), CODE_EXT2, lowerAddr,
                        "rogue-inv@127.0.0.1", 4L, "z9hG4bK-rg4", "ft-rg", "127.0.0.1", 31234, 30001001L), lowerAddr, 2000).getStatusCode()).isEqualTo(403);

                // 6b. Exact registered source port (extUpper.port()) BUT WRONG From/serverId (UPPER_C_GB) -> MUST be 403!
                assertThat(extUpper.sendAndAwaitResponse(buildMessage(UPPER_C_GB, extUpper.port(), LOWER_GB, lowerAddr, catXml, 5L), lowerAddr, 2000).getStatusCode()).isEqualTo(403);
                assertThat(extUpper.sendAndAwaitResponse(buildMessage(UPPER_C_GB, extUpper.port(), CODE_EXT2, lowerAddr, ptzXml, 6L), lowerAddr, 2000).getStatusCode()).isEqualTo(403);
                assertThat(extUpper.sendAndAwaitResponse(buildInvite(UPPER_C_GB, extUpper.port(), CODE_EXT2, lowerAddr,
                        "wrong-from@127.0.0.1", 7L, "z9hG4bK-wf7", "ft-wf", "127.0.0.1", 31234, 30001002L), lowerAddr, 2000).getStatusCode()).isEqualTo(403);

                // 6c. Configured-but-UNREGISTERED upper (unregUpper) -> 403!
                assertThat(unregUpper.sendAndAwaitResponse(buildMessage(UPPER_C_GB, unregUpper.port(), LOWER_GB, lowerAddr, catXml, 8L), lowerAddr, 2000).getStatusCode()).isEqualTo(403);
                assertThat(unregUpper.sendAndAwaitResponse(buildInvite(UPPER_C_GB, unregUpper.port(), CODE_A1, lowerAddr,
                        "unreg-inv@127.0.0.1", 9L, "z9hG4bK-ur9", "ft-ur", "127.0.0.1", 31234, 30001003L), lowerAddr, 2000).getStatusCode()).isEqualTo(403);

                // Verify physical pose never changed and zero sessions created
                assertThat(app.devices().getChannel(SCENE, devId, "C2").at("/ptz/pose/panDeg").asDouble()).isEqualTo(panBefore);
                assertThat(app.labs().listAllSessions(null)).isEmpty();

                // 6d. After UNREGISTER -> previously valid extUpper is now rejected with 403!
                assertSucceeded(app, app.peers().lowerRegistration(app.operations(), reqId(), reqId(), SCENE, lowerId, extBind, obj().put("action", "UNREGISTER")));
                assertThat(extUpper.sendAndAwaitResponse(buildMessage(EXT_UPPER_GB, extUpper.port(), LOWER_GB, lowerAddr, catXml, 10L), lowerAddr, 2000).getStatusCode()).isEqualTo(403);

                // 6e. Re-register, restart lower (generation 2), then old-generation direct call or unregistered gen-2 request rejected!
                assertSucceeded(app, app.peers().lowerRegistration(app.operations(), reqId(), reqId(), SCENE, lowerId, extBind, obj().put("action", "REGISTER")));
                assertSucceeded(app, app.peers().peerPower(app.operations(), reqId(), reqId(), SCENE, lowerId, "RESTART"));
                InetSocketAddress lowerAddrGen2 = new InetSocketAddress("127.0.0.1", reg.peer(lowerId).sipPort());
                assertThat(extUpper.sendAndAwaitResponse(buildMessage(EXT_UPPER_GB, extUpper.port(), LOWER_GB, lowerAddrGen2, catXml, 11L), lowerAddrGen2, 2000).getStatusCode()).isEqualTo(403);
                // Old generation registerLowerBinding rejected
                var staleRes = app.adapterBundle().peerGateway().registerLowerBinding(lowerId, extBind,
                        (ObjectNode) app.peers().getPeer(SCENE, lowerId).at("/active/uppers/0"), 1L);
                assertThat(staleRes.state()).isNotEqualTo("REGISTERED");
            }
        }
    }

    // ==================== 7. C5 targetRef 外部上级解析、Digest 注册与单上级注销隔离 ====================

    @Test
    void c5TargetRefExternalUpperRegistrationWithDigestAndUnregisterIsolation(@TempDir Path dir) throws Exception {
        LoopbackProtocolRegistry reg;
        try (var extUpper = new FakeExternalUpper(EXT_UPPER_GB, EXT_SECRET)) {
            java.nio.file.Path pwFile = java.nio.file.Files.writeString(dir.resolve("ext-cascade.pass"), EXT_SECRET + "\n");
            Properties props = new Properties();
            props.setProperty("gb.extcascade.host", "127.0.0.1");
            props.setProperty("gb.extcascade.port", String.valueOf(extUpper.port()));
            props.setProperty("gb.extcascade.serverId", EXT_UPPER_GB);
            props.setProperty("gb.extcascade.passwordFile", pwFile.toString());

            try (V2Application app = V2Application.withLoopbackAdapters(dir.resolve("state"), "run-p3-ref", "tok", "page", false, props)) {
                reg = app.adapterBundle().registry();
                String devId = createSourceThreeChannelPtzDevice(app, "TargetRef源设备");
                String localUpper = createLocalUpper(app, "并发本地上级", UPPER_A_GB, SECRET);
                String extUpperId = app.peers().createPeerDirectly(SCENE, obj()
                        .put("name", "TargetRef外部上级")
                        .put("source", "EXTERNAL")
                        .put("role", "GB_UPPER")
                        .put("gbId", EXT_UPPER_GB)
                        .put("targetRef", "extcascade"), false);

                ObjectNode lowerCfg = localLowerBase("TargetRef下级", LOWER_GB, SECRET);
                addSharedSources(lowerCfg, devId, List.of("C1", "C2"), null);
                ArrayNode uppers = lowerCfg.putArray("uppers");
                uppers.add(upperBinding(localUpper, List.of(grant("C1", CODE_A1))));
                uppers.add(upperBinding(extUpperId, List.of(grant("C2", CODE_EXT2))));
                String lowerId = app.peers().createPeerDirectly(SCENE, lowerCfg, true);

                ObjectNode view = app.peers().getPeer(SCENE, lowerId);
                String localBind = bindingIdForUpper(view, localUpper);
                String extBind = bindingIdForUpper(view, extUpperId);
                InetSocketAddress lowerAddr = new InetSocketAddress("127.0.0.1", reg.peer(lowerId).sipPort());

                assertSucceeded(app, app.peers().lowerRegistration(app.operations(), reqId(), reqId(), SCENE, lowerId, localBind, obj().put("action", "REGISTER")));
                assertSucceeded(app, app.peers().lowerRegistration(app.operations(), reqId(), reqId(), SCENE, lowerId, extBind, obj().put("action", "REGISTER")));
                assertThat(bindingForUpper(app.peers().getPeer(SCENE, lowerId), extUpperId).path("state").asText()).isEqualTo("REGISTERED");
                assertThat(bindingForUpper(app.peers().getPeer(SCENE, lowerId), extUpperId).hasNonNull("lastAckAt")).isTrue();
                assertThat(extUpper.digestCompletedCount.get()).isGreaterThanOrEqualTo(1);

                assertSucceeded(app, app.peers().lowerRegistration(app.operations(), reqId(), reqId(), SCENE, lowerId, extBind, obj().put("action", "PAUSE_HEARTBEAT")));
                String catXml = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\r\n"
                        + "<Query><CmdType>Catalog</CmdType><SN>701</SN><DeviceID>" + LOWER_GB + "</DeviceID></Query>";
                assertThat(extUpper.sendAndAwaitResponse(buildMessage(EXT_UPPER_GB, extUpper.port(), LOWER_GB, lowerAddr, catXml, 1L), lowerAddr, 2000)
                        .getStatusCode()).isEqualTo(200);
                Request catBiz = extUpper.awaitInboundMessage(2000, "Catalog");
                assertThat(new String(catBiz.getRawContent(), StandardCharsets.UTF_8))
                        .contains("<SumNum>1</SumNum>").contains("<DeviceID>" + CODE_EXT2 + "</DeviceID>");
                extUpper.sendOnly(SipRequestUtils.createResponse(200, catBiz), lowerAddr);

                // Unregister ONLY extUpper -> localUpper stays REGISTERED and queryable!
                assertSucceeded(app, app.peers().lowerRegistration(app.operations(), reqId(), reqId(), SCENE, lowerId, extBind, obj().put("action", "UNREGISTER")));
                assertThat(bindingForUpper(app.peers().getPeer(SCENE, lowerId), extUpperId).path("state").asText()).isEqualTo("MANUAL_OFF");
                assertThat(bindingForUpper(app.peers().getPeer(SCENE, lowerId), localUpper).path("state").asText()).isEqualTo("REGISTERED");
                assertThat(extUpper.sendAndAwaitResponse(buildMessage(EXT_UPPER_GB, extUpper.port(), LOWER_GB, lowerAddr, catXml, 2L), lowerAddr, 2000)
                        .getStatusCode()).isEqualTo(403);

                String localLab = app.labs().openLabDirectly(SCENE, "VLOC", gbLowerPair(lowerId, localUpper, null));
                ObjectNode locCatOp = assertSucceeded(app, app.labs().query(app.operations(), reqId(), reqId(), SCENE, localLab, obj().put("type", "CATALOG")));
                assertThat(extractField(queryResult(app, localLab, locCatOp).path("entries"), "sharedCode")).containsExactly(CODE_A1);
            }
        }
        assertThat(reg.openSocketCount()).isZero();
    }

    // ==================== Helpers ====================

    private String reqId() {
        return "p3-req-" + seq.incrementAndGet();
    }

    private String createSourceThreeChannelPtzDevice(V2Application app, String name) {
        ObjectNode req = obj().put("name", name).put("templateId", "ptz").put("channelCount", 3).put("startNow", true);
        ObjectNode ov = req.putObject("overrides");
        ov.putArray("protocols").add("GB28181");
        ArrayNode chs = ov.putArray("channels");
        for (String cid : List.of("C1", "C2", "C3")) {
            ObjectNode ch = chs.addObject().put("channelId", cid).put("name", "源通道-" + cid).put("enabled", true);
            ch.putObject("source").put("type", "BUILTIN");
            ch.putArray("capabilities").add("PTZ").add("PRESET").add("REPLAY").add("EVENTS");
        }
        ObjectNode archive = ov.putObject("archive").put("enabled", true).put("capacityBytes", 1073741824L).put("health", "HEALTHY");
        archive.putArray("windows").addObject().put("start", ARCHIVE_START).put("end", ARCHIVE_END);
        archive.putArray("gaps");
        return app.devices().createDeviceDirectly(SCENE, req, null);
    }

    private String createLocalUpper(V2Application app, String name, String gbId, String password) {
        ObjectNode cfg = obj().put("name", name).put("source", "LOCAL").put("role", "GB_UPPER")
                .put("gbId", gbId).put("password", password);
        return app.peers().createPeerDirectly(SCENE, cfg, true);
    }

    private static ObjectNode localLowerBase(String name, String gbId, String password) {
        ObjectNode cfg = obj().put("name", name).put("source", "LOCAL").put("role", "GB_LOWER").put("gbId", gbId);
        if (password != null) cfg.put("password", password);
        return cfg;
    }

    private static void addSharedSources(ObjectNode lowerCfg, String devId, List<String> chIds, List<String> gbIds) {
        ArrayNode arr = lowerCfg.putArray("sharedSources");
        for (int i = 0; i < chIds.size(); i++) {
            String cid = chIds.get(i);
            ObjectNode ss = arr.addObject().put("channelId", cid).put("deviceId", devId).put("sourceChannelId", cid);
            if (gbIds != null && i < gbIds.size() && gbIds.get(i) != null) ss.put("gbId", gbIds.get(i));
        }
    }

    private static ObjectNode upperBinding(String upperPeerId, List<ObjectNode> grants) {
        ObjectNode up = obj().put("peerId", upperPeerId);
        ArrayNode arr = up.putArray("grants");
        grants.forEach(arr::add);
        return up;
    }

    private static ObjectNode grant(String channelId, String gbId) {
        ObjectNode g = obj().put("channelId", channelId);
        if (gbId != null) g.put("gbId", gbId);
        return g;
    }

    private static ObjectNode gbLowerPair(String lowerPeerId, String upperPeerId, String channelId) {
        ObjectNode pair = obj().put("protocol", "GB28181");
        pair.putObject("initiator").put("kind", "PEER").put("id", lowerPeerId).put("sceneId", SCENE);
        pair.putObject("responder").put("kind", "PEER").put("id", upperPeerId).put("sceneId", SCENE);
        if (channelId != null) pair.put("channelId", channelId);
        return pair;
    }

    private void configurePeerNow(V2Application app, String peerId, ObjectNode config) throws Exception {
        long rev = app.peers().getPeer(SCENE, peerId).path("revision").asLong();
        ObjectNode body = obj().put("apply", "NOW");
        body.set("config", config);
        String fp = StrictJson.sha256Hex(StrictJson.canonical(body));
        String planId = app.peers().previewConfigure(SCENE, peerId, rev, body, fp).required("planId").asText();
        assertSucceeded(app, app.peers().executeConfigure(app.operations(), reqId(), fp, SCENE, peerId, rev, planId, body));
    }

    private static JsonNode bindingForUpper(ObjectNode peerView, String upperPeerId) {
        for (JsonNode b : peerView.at("/status/bindings")) {
            if (upperPeerId.equals(b.path("peerId").asText())) return b;
        }
        throw new AssertionError("No binding for upper " + upperPeerId + " in " + peerView);
    }

    private static String bindingIdForUpper(ObjectNode peerView, String upperPeerId) {
        return bindingForUpper(peerView, upperPeerId).required("bindingId").asText();
    }

    private static List<String> sharedCodesForUpper(ObjectNode peerView, String upperPeerId) {
        List<String> out = new ArrayList<>();
        for (JsonNode ch : bindingForUpper(peerView, upperPeerId).path("sharedChannels")) {
            out.add(ch.path("gbId").asText());
        }
        return out;
    }

    private static String channelCode(JsonNode sharedChannels, String channelId) {
        for (JsonNode ch : sharedChannels) {
            if (channelId.equals(ch.path("channelId").asText())) return ch.path("gbId").asText();
        }
        throw new AssertionError("No channel " + channelId + " in " + sharedChannels);
    }

    private static List<String> extractField(JsonNode entries, String field) {
        List<String> out = new ArrayList<>();
        for (JsonNode e : entries) out.add(e.path(field).asText());
        return out;
    }

    private static List<String> extractTargetIds(JsonNode entries) {
        List<String> out = new ArrayList<>();
        for (JsonNode e : entries) out.add(e.at("/target/id").asText());
        return out;
    }

    private static String subscriptionState(V2Application app, String labId, String subId) {
        return app.labs().listSubscriptions(SCENE, labId, null).stream()
                .filter(s -> subId.equals(s.path("subscriptionId").asText()))
                .map(s -> s.path("state").asText())
                .findFirst().orElse("MISSING");
    }

    private ObjectNode queryResult(V2Application app, String labId, ObjectNode op) {
        return app.labs().getQueryResult(SCENE, labId, op.required("operationId").asText(),
                new CursorCodec(), "q-" + op.path("operationId").asText(), 50, null);
    }

    private ObjectNode awaitOp(V2Application app, ObjectNode receipt) throws Exception {
        return app.operations().awaitTerminal(receipt.required("operationId").asText(), 5000);
    }

    private ObjectNode assertSucceeded(V2Application app, ObjectNode receipt) throws Exception {
        ObjectNode op = awaitOp(app, receipt);
        assertThat(op.path("state").asText()).as("op %s", op).isEqualTo("SUCCEEDED");
        return op;
    }

    private ObjectNode assertLoopbackPlayObserved(V2Application app, ObjectNode receipt) throws Exception {
        ObjectNode op = awaitOp(app, receipt);
        assertSchema("DS2Operation", op);
        assertThat(op.path("state").asText()).as("loopback play op %s", op).isEqualTo("UNCONFIRMED");
        assertStage(op, "SIGNAL", "SUCCEEDED");
        assertStage(op, "FIRST_PACKET", "SUCCEEDED");
        assertStage(op, "DECODE", "UNCONFIRMED");
        assertThat(op.at("/issue/code").asText()).isEqualTo("OBSERVATION_MISSING");
        assertThat(op.path("sessionId").asText()).isNotBlank();
        return op;
    }

    private static void assertStage(ObjectNode node, String phase, String expectedState) {
        for (JsonNode st : node.path("stages")) {
            if (phase.equals(st.path("phase").asText())) {
                assertThat(st.path("state").asText()).as("stage %s in %s", phase, node).isEqualTo(expectedState);
                return;
            }
        }
        org.assertj.core.api.Assertions.fail("Missing stage " + phase + " in " + node);
    }

    private ObjectNode assertSchema(String schemaName, ObjectNode node) {
        assertThat(validator.validate(catalog.schema(schemaName), node)).as(schemaName).isEmpty();
        return node;
    }

    private static TimelineService extractTimeline(V2Application app) throws Exception {
        Field f = V2Application.class.getDeclaredField("timeline");
        f.setAccessible(true);
        return (TimelineService) f.get(app);
    }

    private static PhysicalStateService extractPhysical(V2Application app) throws Exception {
        Field f = V2Application.class.getDeclaredField("physical");
        f.setAccessible(true);
        return (PhysicalStateService) f.get(app);
    }

    private static void awaitCondition(java.util.function.BooleanSupplier cond, long timeoutMs) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (System.nanoTime() < deadline) {
            if (cond.getAsBoolean()) return;
            Thread.sleep(20);
        }
        assertThat(cond.getAsBoolean()).as("condition timed out after %d ms", timeoutMs).isTrue();
    }

    // ==================== SIP Builders & Isolated Loopback External Upper / RTP Sink ====================

    private static Request buildMessage(String fromUser, int fromPort, String toUser, InetSocketAddress toAddr,
                                        String xml, long cseq) throws Exception {
        FromDevice from = FromDevice.getInstance(fromUser, "127.0.0.1", fromPort, "UDP");
        ToDevice to = ToDevice.getInstance(toUser, toAddr.getAddress().getHostAddress(), toAddr.getPort(), "UDP");
        Request req = SipRequestBuilderFactory.createMessageRequest(from, to, xml,
                "p3-msg-" + cseq + "-" + UUID.randomUUID().toString().substring(0, 8) + "@127.0.0.1");
        req.setContent(xml.getBytes(StandardCharsets.UTF_8), SipRequestUtils.createContentTypeHeader("Application", "MANSCDP+xml"));
        ((CSeqHeader) req.getHeader(CSeqHeader.NAME)).setSeqNumber(cseq);
        ((ViaHeader) req.getHeader(ViaHeader.NAME)).setBranch("z9hG4bK-m" + cseq + UUID.randomUUID().toString().substring(0, 6));
        return req;
    }

    private static Request buildSubscribe(String fromUser, int fromPort, String toUser, InetSocketAddress toAddr, long cseq) throws Exception {
        String xml = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\r\n"
                + "<Query><CmdType>Catalog</CmdType><SN>" + cseq + "</SN><DeviceID>" + toUser + "</DeviceID></Query>";
        Request req = buildMessage(fromUser, fromPort, toUser, toAddr, xml, cseq);
        req.setMethod(Request.SUBSCRIBE);
        ((CSeqHeader) req.getHeader(CSeqHeader.NAME)).setMethod(Request.SUBSCRIBE);
        req.setHeader(SipRequestUtils.createExpiresHeader(180));
        req.setHeader(SipRequestUtils.createHeader("Event", "Catalog"));
        return req;
    }

    private static Request buildInvite(String fromUser, int fromPort, String channelGbId, InetSocketAddress toAddr,
                                       String callId, long cseq, String branch, String fromTag,
                                       String sdpHost, int sdpPort, long ssrc) throws Exception {
        String sdp = "v=0\r\n"
                + "o=" + fromUser + " 0 0 IN IP4 " + sdpHost + "\r\n"
                + "s=Play\r\n"
                + "c=IN IP4 " + sdpHost + "\r\n"
                + "b=AS:1500\r\n"
                + "t=0 0\r\n"
                + "m=video " + sdpPort + " RTP/AVP 96\r\n"
                + "a=recvonly\r\n"
                + "a=rtpmap:96 PS/90000\r\n"
                + "y=" + String.format("%010d", ssrc) + "\r\n";
        FromDevice from = FromDevice.getInstance(fromUser, "127.0.0.1", fromPort, "UDP");
        from.setFromTag(fromTag);
        ToDevice to = ToDevice.getInstance(channelGbId, toAddr.getAddress().getHostAddress(), toAddr.getPort(), "UDP");
        Request inv = SipRequestBuilderFactory.createInviteRequest(from, to, sdp,
                channelGbId + ":" + ssrc + "," + fromUser + ":0", callId);
        ((FromHeader) inv.getHeader(FromHeader.NAME)).setTag(fromTag);
        ((CSeqHeader) inv.getHeader(CSeqHeader.NAME)).setSeqNumber(cseq);
        ((ViaHeader) inv.getHeader(ViaHeader.NAME)).setBranch(branch);
        return inv;
    }

    private static Request buildAck(Request invite, String toTag) throws Exception {
        Request ack = (Request) invite.clone();
        ack.setMethod(Request.ACK);
        ((CSeqHeader) ack.getHeader(CSeqHeader.NAME)).setMethod(Request.ACK);
        ((ToHeader) ack.getHeader(ToHeader.NAME)).setTag(toTag);
        ((ViaHeader) ack.getHeader(ViaHeader.NAME)).setBranch("z9hG4bK-ack-" + UUID.randomUUID().toString().substring(0, 8));
        ack.removeContent();
        return ack;
    }

    private static Request buildBye(String fromUser, int fromPort, String channelGbId, InetSocketAddress toAddr,
                                    String callId, long cseq, String fromTag, String toTag) throws Exception {
        FromDevice from = FromDevice.getInstance(fromUser, "127.0.0.1", fromPort, "UDP");
        from.setFromTag(fromTag);
        ToDevice to = ToDevice.getInstance(channelGbId, toAddr.getAddress().getHostAddress(), toAddr.getPort(), "UDP");
        Request bye = SipRequestBuilderFactory.createByeRequest(from, to, callId);
        ((FromHeader) bye.getHeader(FromHeader.NAME)).setTag(fromTag);
        ((ToHeader) bye.getHeader(ToHeader.NAME)).setTag(toTag);
        ((CSeqHeader) bye.getHeader(CSeqHeader.NAME)).setSeqNumber(cseq);
        ((ViaHeader) bye.getHeader(ViaHeader.NAME)).setBranch("z9hG4bK-bye-" + UUID.randomUUID().toString().substring(0, 8));
        return bye;
    }

    private static final class FakeExternalUpper implements AutoCloseable {
        enum Mode { DIGEST_OK, REJECT_403, DROP }

        final String serverId;
        final String secret;
        final DatagramSocket socket;
        final AtomicBoolean closed = new AtomicBoolean();
        final AtomicInteger digestCompletedCount = new AtomicInteger();
        final BlockingQueue<Response> responses = new LinkedBlockingQueue<>();
        final BlockingQueue<Request> inboundMessages = new LinkedBlockingQueue<>();
        final List<Request> receivedRegisters = new CopyOnWriteArrayList<>();
        volatile Mode mode = Mode.DIGEST_OK;

        FakeExternalUpper(String serverId, String secret) throws Exception {
            this.serverId = serverId;
            this.secret = secret;
            this.socket = new DatagramSocket(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0));
            this.socket.setSoTimeout(200);
            Thread t = new Thread(this::loop, "fake-ext-upper-" + serverId);
            t.setDaemon(true);
            t.start();
        }

        int port() { return socket.getLocalPort(); }

        private void loop() {
            byte[] buf = new byte[16384];
            StringMsgParser parser = new StringMsgParser();
            while (!closed.get() && !socket.isClosed()) {
                try {
                    DatagramPacket pkt = new DatagramPacket(buf, buf.length);
                    socket.receive(pkt);
                    byte[] slice = new byte[pkt.getLength()];
                    System.arraycopy(pkt.getData(), 0, slice, 0, pkt.getLength());
                    SIPMessage msg = parser.parseSIPMessage(slice, true, true, null);
                    InetSocketAddress src = new InetSocketAddress(pkt.getAddress(), pkt.getPort());
                    if (msg instanceof Response resp) {
                        responses.offer(resp);
                    } else if (msg instanceof Request req) {
                        if (Request.REGISTER.equals(req.getMethod())) {
                            receivedRegisters.add(req);
                            Mode m = this.mode;
                            if (m == Mode.DROP) continue;
                            if (m == Mode.REJECT_403) {
                                sendOnly(SipRequestUtils.createResponse(403, req), src);
                                continue;
                            }
                            AuthorizationHeader auth = (AuthorizationHeader) req.getHeader(AuthorizationHeader.NAME);
                            if (auth == null) {
                                Response ch = SipRequestUtils.createResponse(401, req);
                                ch.addHeader(SipRequestUtils.createHeader("WWW-Authenticate",
                                        "Digest realm=\"" + serverId.substring(0, 10) + "\", nonce=\"nonce-"
                                                + UUID.randomUUID().toString().replace("-", "").substring(0, 12)
                                                + "\", algorithm=MD5, qop=\"auth\""));
                                sendOnly(ch, src);
                            } else {
                                boolean valid = DigestServerAuthenticationHelper.doAuthenticatePlainTextPassword(req, secret);
                                if (valid) {
                                    digestCompletedCount.incrementAndGet();
                                    Response ok = SipRequestUtils.createResponse(200, req);
                                    ExpiresHeader exp = (ExpiresHeader) req.getHeader(ExpiresHeader.NAME);
                                    if (exp != null) ok.setHeader(exp);
                                    ContactHeader ch = (ContactHeader) req.getHeader(ContactHeader.NAME);
                                    if (ch != null) ok.setHeader(ch);
                                    sendOnly(ok, src);
                                } else {
                                    sendOnly(SipRequestUtils.createResponse(403, req), src);
                                }
                            }
                        } else if (Request.MESSAGE.equals(req.getMethod())) {
                            String raw = req.getRawContent() == null ? "" : new String(req.getRawContent(), StandardCharsets.UTF_8);
                            if (raw.contains("<CmdType>Keepalive</CmdType>")) {
                                sendOnly(SipRequestUtils.createResponse(200, req), src);
                            } else {
                                inboundMessages.offer(req);
                            }
                        }
                    }
                } catch (SocketTimeoutException ignored) {
                } catch (Exception ignored) {
                    if (closed.get()) break;
                }
            }
        }

        void sendOnly(Message msg, InetSocketAddress dest) throws Exception {
            byte[] bytes = ((SIPMessage) msg).encodeAsBytes("UDP");
            socket.send(new DatagramPacket(bytes, bytes.length, dest));
        }

        Response sendAndAwaitResponse(Request req, InetSocketAddress dest, long timeoutMs) throws Exception {
            String wantedCallId = ((CallIdHeader) req.getHeader(CallIdHeader.NAME)).getCallId();
            long wantedSeq = ((CSeqHeader) req.getHeader(CSeqHeader.NAME)).getSeqNumber();
            sendOnly(req, dest);
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
            while (System.nanoTime() < deadline) {
                long rem = Math.max(1L, TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()));
                Response r = responses.poll(rem, TimeUnit.MILLISECONDS);
                if (r == null) break;
                String rCallId = ((CallIdHeader) r.getHeader(CallIdHeader.NAME)).getCallId();
                long rSeq = ((CSeqHeader) r.getHeader(CSeqHeader.NAME)).getSeqNumber();
                if (wantedCallId.equals(rCallId) && wantedSeq == rSeq) return r;
            }
            throw new AssertionError("Timed out waiting for SIP response to " + req.getMethod() + " callId=" + wantedCallId);
        }

        Request awaitInboundMessage(long timeoutMs, String cmdType) throws Exception {
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
            while (System.nanoTime() < deadline) {
                long rem = Math.max(1L, TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()));
                Request req = inboundMessages.poll(rem, TimeUnit.MILLISECONDS);
                if (req == null) break;
                String raw = req.getRawContent() == null ? "" : new String(req.getRawContent(), StandardCharsets.UTF_8);
                if (raw.contains("<CmdType>" + cmdType + "</CmdType>")) return req;
            }
            throw new AssertionError("Timed out waiting for inbound MESSAGE CmdType=" + cmdType);
        }

        @Override
        public void close() {
            closed.set(true);
            socket.close();
        }
    }

    private static final class RtpSink implements AutoCloseable {
        final DatagramSocket socket;
        final AtomicBoolean closed = new AtomicBoolean();
        final AtomicInteger received = new AtomicInteger();

        RtpSink() throws IOException {
            this.socket = new DatagramSocket(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0));
            this.socket.setSoTimeout(100);
            Thread t = new Thread(this::loop, "p3-rtp-sink-" + socket.getLocalPort());
            t.setDaemon(true);
            t.start();
        }

        int port() { return socket.getLocalPort(); }
        int receivedCount() { return received.get(); }

        private void loop() {
            byte[] buf = new byte[2048];
            while (!closed.get() && !socket.isClosed()) {
                try {
                    DatagramPacket pkt = new DatagramPacket(buf, buf.length);
                    socket.receive(pkt);
                    var hdr = SyntheticMediaCodec.parseRtpHeader(pkt.getData(), pkt.getLength());
                    if (hdr != null) received.incrementAndGet();
                } catch (SocketTimeoutException ignored) {
                } catch (IOException ignored) {
                    if (closed.get()) break;
                }
            }
        }

        boolean awaitPacket(long timeoutMs) throws InterruptedException {
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
            while (System.nanoTime() < deadline) {
                if (received.get() > 0) return true;
                Thread.sleep(15);
            }
            return received.get() > 0;
        }

        @Override
        public void close() {
            closed.set(true);
            socket.close();
        }
    }
}
