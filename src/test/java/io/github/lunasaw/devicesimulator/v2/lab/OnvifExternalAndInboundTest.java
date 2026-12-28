package io.github.lunasaw.devicesimulator.v2.lab;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import io.github.lunasaw.devicesimulator.v2.V2Application;
import io.github.lunasaw.devicesimulator.v2.adapter.LoopbackProtocolRegistry;
import io.github.lunasaw.devicesimulator.v2.adapter.LoopbackRtspServer;
import io.github.lunasaw.devicesimulator.v2.http.CursorCodec;
import io.github.lunasaw.devicesimulator.v2.http.OpenApiCatalog;
import io.github.lunasaw.devicesimulator.v2.http.OpenApiSchemaValidator;
import io.github.lunasaw.devicesimulator.v2.http.StrictJson;
import io.github.lunasaw.devicesimulator.v2.http.V2Exception;
import io.github.lunasaw.devicesimulator.v2.runtime.DeploymentPolicy;
import io.github.lunasaw.onvif.client.EventClient;
import io.github.lunasaw.onvif.client.OnvifClient;
import io.github.lunasaw.onvif.client.PtzClient;
import io.github.lunasaw.onvif.server.EventSource;
import io.github.lunasaw.onvif.server.MediaProvider;
import io.github.lunasaw.onvif.server.OnvifServer;
import io.github.lunasaw.onvif.server.PtzPort;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import static io.github.lunasaw.devicesimulator.v2.http.StrictJson.obj;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Pure offline in-process ONVIF specialization suite covering C7a, C7b, and C8 (P2-03, §6.6, §8.1):
 * - C7b: External ONVIF_DEVICE <- Local ONVIF_CLIENT (direct address.ip + targetRef, per-hop policy checks,
 *        SOAP queries/PTZ/PullPoint, real RTSP TCP/UDP pull & independent TEARDOWN, fault/auth/cross-device guards)
 * - C8:  Local ONVIF_DEVICE <- External ONVIF_CLIENT (inbound SOAP & RTSP timeline, EXTERNAL_INBOUND sessions,
 *        0-view & multi-view sharing, concurrent reader isolation on TEARDOWN/disconnect/expiry/device stop,
 *        unattributed external client without IP guessing, 422 ROLE_MISMATCH on local active control)
 * - C7a: Local ONVIF_DEVICE <- Local ONVIF_CLIENT full regression with shared physical PTZ state & independent cleanup
 */
class OnvifExternalAndInboundTest {
    private static final String EXT_USER = "extcam";
    private static final String EXT_PASS = "ext-onvif-secret-2026";
    private static final String SCENE = "S1";

    private final OpenApiCatalog catalog = OpenApiCatalog.load();
    private final OpenApiSchemaValidator validator = new OpenApiSchemaValidator(catalog);
    private final AtomicInteger reqSeq = new AtomicInteger();

    // ==================== 1. C7b Positive Full Lifecycle (targetRef + address.ip) ====================

    @Test
    void c7bExternalOnvifDeviceFullLifecycleViaTargetRefAndDirectAddress(@TempDir Path dir) throws Exception {
        Path pwFile = dir.resolve("ext-onvif.secret");
        Files.writeString(pwFile, EXT_PASS + "\n");

        try (var extCam = new IsolatedExternalOnvifCamera("EXT-CAM-1", "ext_main", "ext_sub", EXT_USER, EXT_PASS)) {
            Properties props = new Properties();
            props.setProperty("v2.credential.ext-onvif-cred.protocol", "ONVIF");
            props.setProperty("v2.credential.ext-onvif-cred.scope", "EXTERNAL");
            props.setProperty("v2.credential.ext-onvif-cred.username", EXT_USER);
            props.setProperty("v2.credential.ext-onvif-cred.passwordFile", pwFile.toString());
            props.setProperty("v2.endpoint.ext-cam-ref.role", "ONVIF_DEVICE");
            props.setProperty("v2.endpoint.ext-cam-ref.alias", "隔离外部ONVIF相机");
            props.setProperty("v2.endpoint.ext-cam-ref.address", extCam.soapUri().toASCIIString());
            props.setProperty("v2.endpoint.ext-cam-ref.credentialRef", "ext-onvif-cred");
            props.setProperty("v2.endpoint.ext-cam-ref.discoveryPort", String.valueOf(extCam.discoveryPort()));

            try (var app = V2Application.withLoopbackAdapters(dir.resolve("app"), "run-c7b", "tok", "pg", false, props)) {
                String clientId = app.peers().createPeerDirectly(SCENE, obj()
                        .put("name", "本地ONVIF客户端")
                        .put("source", "LOCAL")
                        .put("role", "ONVIF_CLIENT"), true);

                // 1a. Discover approved external ONVIF targetRef via WS-Discovery unicast
                ObjectNode discOp = awaitOp(app, app.peers().discover(app.operations(), reqId("disc"), "fp-disc",
                        SCENE, clientId, obj().put("targetRef", "ext-cam-ref").put("timeoutMs", 1500)));
                assertThat(discOp.path("state").asText()).isEqualTo("SUCCEEDED");
                assertThat(app.peers().getPeer(SCENE, clientId).at("/status/discoveredCount").asInt()).isGreaterThanOrEqualTo(1);

                // 1b. Create external ONVIF_DEVICE via direct address.ip (omitted path defaults to /onvif/device_service)
                ObjectNode directCfg = obj()
                        .put("name", "外部直连ONVIF相机")
                        .put("source", "EXTERNAL")
                        .put("role", "ONVIF_DEVICE")
                        .put("credentialRef", "ext-onvif-cred");
                directCfg.putObject("address")
                        .put("ip", "127.0.0.1")
                        .put("port", extCam.soapUri().getPort())
                        .put("scheme", "HTTP");
                ObjectNode createOp = awaitOp(app, app.peers().createPeer(app.operations(), reqId("mk-ext"),
                        "fp-mk-ext", SCENE, directCfg));
                assertThat(createOp.path("state").asText()).isEqualTo("SUCCEEDED");
                String extDirectId = createOp.path("peerId").asText();

                // Verify password NEVER echoed in peer readback
                ObjectNode peerView = app.peers().getPeer(SCENE, extDirectId);
                assertSchema("DS2Peer", peerView);
                assertThat(peerView.toString()).doesNotContain(EXT_PASS);
                assertThat(peerView.at("/active/address/ip").asText()).isEqualTo("127.0.0.1");

                // Also create external ONVIF_DEVICE via targetRef
                ObjectNode refCfg = obj()
                        .put("name", "外部别名ONVIF相机")
                        .put("source", "EXTERNAL")
                        .put("role", "ONVIF_DEVICE")
                        .put("targetRef", "ext-cam-ref");
                String extRefId = awaitOp(app, app.peers().createPeer(app.operations(), reqId("mk-ref"),
                        "fp-mk-ref", SCENE, refCfg)).path("peerId").asText();
                assertThat(app.peers().getPeer(SCENE, extRefId).toString()).doesNotContain(EXT_PASS);

                // Confirm NO local ONVIF device exists in registry (truly detached from registry.onvifDevice!)
                assertThat(app.adapterBundle().registry().activeOnvifDeviceCount()).isZero();

                // 1c. Device-level SOAP queries on C7b (direct address peer)
                String devLab = app.labs().openLabDirectly(SCENE, "V-C7B",
                        onvifPair(SCENE, clientId, extDirectId, null, null));

                ObjectNode devInfo = runQuery(app, devLab, obj().put("type", "DEVICE_INFO"));
                assertThat(devInfo.path("complete").asBoolean()).isTrue();
                assertThat(devInfo.path("entries")).singleElement().satisfies(e -> {
                    assertThat(e.at("/target/kind").asText()).isEqualTo("PEER");
                    assertThat(e.at("/target/id").asText()).isEqualTo(extDirectId);
                    assertThat(e.path("name").asText()).isEqualTo("EXT-CAM-1");
                });

                ObjectNode services = runQuery(app, devLab, obj().put("type", "SERVICES"));
                assertThat(services.path("complete").asBoolean()).isTrue();
                assertThat(services.path("entries").size()).isGreaterThanOrEqualTo(3);

                ObjectNode caps = runQuery(app, devLab, obj().put("type", "CAPABILITIES"));
                assertThat(caps.path("complete").asBoolean()).isTrue();
                assertThat(caps.path("entries")).isNotEmpty();

                ObjectNode time = runQuery(app, devLab, obj().put("type", "TIME"));
                assertThat(time.path("complete").asBoolean()).isTrue();
                assertThat(time.at("/entries/0/fields/0/value").asText()).endsWith("Z");

                ObjectNode evSvc = runQuery(app, devLab, obj().put("type", "EVENTS"));
                assertThat(evSvc.path("complete").asBoolean()).isTrue();
                assertThat(evSvc.at("/entries/0/uri").asText()).contains("127.0.0.1");

                // 1d. PROFILES query binds tokens to (sceneId, client, extPeer)
                ObjectNode profs = runQuery(app, devLab, obj().put("type", "PROFILES"));
                assertThat(profs.path("complete").asBoolean()).isTrue();
                assertThat(profs.path("entries")).hasSize(2);
                assertThat(profs.path("entries"))
                        .extracting(e -> e.path("profileToken").asText())
                        .containsExactlyInAnyOrder("ext_main", "ext_sub");
                assertThat(profs.at("/entries/0/target/kind").asText()).isEqualTo("CHANNEL");
                assertThat(profs.at("/entries/0/target/peerId").asText()).isEqualTo(extDirectId);

                // 1e. Channel-selected C7b Lab: STREAM_URI, PTZ control & readback (PTZ_STATUS + PRESETS)
                String chLab = app.labs().openLabDirectly(SCENE, "V-C7B",
                        onvifPair(SCENE, clientId, extDirectId, "ext_main", "ext_main"));

                ObjectNode streamUri = runQuery(app, chLab, obj().put("type", "STREAM_URI"));
                assertThat(streamUri.path("complete").asBoolean()).isTrue();
                assertThat(streamUri.at("/entries/0/uri").asText()).isEqualTo(extCam.mainRtspUri().toASCIIString());

                // ContinuousMove -> Stop -> AbsoluteMove -> SetPreset -> GotoPreset -> RemovePreset
                ObjectNode moveBody = obj();
                moveBody.putObject("command").put("action", "MOVE").put("pan", 0.5).put("tilt", -0.2).put("zoom", 0.1).put("timeoutMs", 500);
                assertThat(awaitOp(app, app.labs().remotePtz(app.operations(), reqId("ptz-mv"), "fp-ptz-mv",
                        SCENE, chLab, moveBody)).path("state").asText()).isEqualTo("SUCCEEDED");
                assertThat(extCam.lastPtzAction.get()).isEqualTo("MOVE");

                ObjectNode stopBody = obj();
                stopBody.putObject("command").put("action", "STOP");
                assertThat(awaitOp(app, app.labs().remotePtz(app.operations(), reqId("ptz-st"), "fp-ptz-st",
                        SCENE, chLab, stopBody)).path("state").asText()).isEqualTo("SUCCEEDED");
                assertThat(extCam.lastPtzAction.get()).isEqualTo("STOP");

                ObjectNode gotoBody = obj();
                gotoBody.putObject("command").put("action", "GOTO")
                        .set("pose", obj().put("panDeg", 135.0).put("tiltDeg", 45.0).put("zoom", 10.0));
                assertThat(awaitOp(app, app.labs().remotePtz(app.operations(), reqId("ptz-go"), "fp-ptz-go",
                        SCENE, chLab, gotoBody)).path("state").asText()).isEqualTo("SUCCEEDED");

                ObjectNode savePreset = obj();
                savePreset.putObject("command").put("action", "SAVE_PRESET").put("presetId", "P7").put("name", "NorthGate");
                assertThat(awaitOp(app, app.labs().remotePtz(app.operations(), reqId("ptz-sp"), "fp-ptz-sp",
                        SCENE, chLab, savePreset)).path("state").asText()).isEqualTo("SUCCEEDED");

                ObjectNode ptzStatus = runQuery(app, chLab, obj().put("type", "PTZ_STATUS"));
                assertThat(ptzStatus.path("complete").asBoolean()).isTrue();
                assertThat(ptzStatus.at("/entries/0/pose/pose/panDeg").asDouble()).isCloseTo(135.0, org.assertj.core.data.Offset.offset(1.5));

                ObjectNode presets = runQuery(app, chLab, obj().put("type", "PRESETS"));
                assertThat(presets.path("complete").asBoolean()).isTrue();
                assertThat(presets.path("entries")).anySatisfy(p -> assertThat(p.path("name").asText()).isEqualTo("NorthGate"));

                ObjectNode callPreset = obj();
                callPreset.putObject("command").put("action", "CALL_PRESET").put("presetId", "P7");
                assertThat(awaitOp(app, app.labs().remotePtz(app.operations(), reqId("ptz-cp"), "fp-ptz-cp",
                        SCENE, chLab, callPreset)).path("state").asText()).isEqualTo("SUCCEEDED");
                assertThat(extCam.lastPtzAction.get()).isEqualTo("GOTO_PRESET:P7");

                ObjectNode delPreset = obj();
                delPreset.putObject("command").put("action", "DELETE_PRESET").put("presetId", "P7");
                assertThat(awaitOp(app, app.labs().remotePtz(app.operations(), reqId("ptz-dp"), "fp-ptz-dp",
                        SCENE, chLab, delPreset)).path("state").asText()).isEqualTo("SUCCEEDED");
                assertThat(runQuery(app, chLab, obj().put("type", "PRESETS")).path("entries")).isEmpty();

                // 1f. PullPoint Subscribe -> PullMessages -> Renew -> Unsubscribe (stops pulling)
                ObjectNode subOp = awaitOp(app, app.labs().subscribe(app.operations(), reqId("sub-1"), "fp-sub-1",
                        SCENE, chLab, obj().put("type", "EVENTS").put("leaseSeconds", 120)));
                assertThat(subOp.path("state").asText()).isEqualTo("SUCCEEDED");
                String subId = subOp.path("subscriptionId").asText();

                extCam.emitMotionAlarm(true);
                ObjectNode notifs1 = app.labs().listNotifications(SCENE, subId, null, null, 20, new CursorCodec(), "n1");
                assertThat(notifs1.path("items")).isNotEmpty();
                int countBeforeUnsub = notifs1.path("items").size();

                ObjectNode renewOp = awaitOp(app, app.labs().subscriptionControl(app.operations(), reqId("ren-1"), "fp-ren-1",
                        SCENE, subId, obj().put("action", "RENEW").put("leaseSeconds", 240)));
                assertThat(renewOp.path("state").asText()).isEqualTo("SUCCEEDED");

                ObjectNode cancelOp = awaitOp(app, app.labs().subscriptionControl(app.operations(), reqId("can-1"), "fp-can-1",
                        SCENE, subId, obj().put("action", "CANCEL")));
                assertThat(cancelOp.path("state").asText()).isEqualTo("SUCCEEDED");
                assertThat(app.labs().listSubscriptions(SCENE, chLab, null).get(0).path("state").asText()).isEqualTo("CANCELLED");

                // After unsubscribe, new alarms on external camera must NOT be pulled
                extCam.emitMotionAlarm(false);
                extCam.emitMotionAlarm(true);
                ObjectNode notifsAfter = app.labs().listNotifications(SCENE, subId, null, null, 20, new CursorCodec(), "n2");
                assertThat(notifsAfter.path("items").size()).isEqualTo(countBeforeUnsub);

                // 1g. Real RTSP pull (RTSP_TCP and RTSP_UDP), receiverObservable=true, DEMUX without fake DECODE/PRESENT,
                //     and independent per-Session TEARDOWN release
                String refLab = app.labs().openLabDirectly(SCENE, "V-C7B-REF",
                        onvifPair(SCENE, clientId, extRefId, null, null));
                assertThat(runQuery(app, refLab, obj().put("type", "PROFILES")).path("complete").asBoolean()).isTrue();
                String refChLab = app.labs().openLabDirectly(SCENE, "V-C7B-REF",
                        onvifPair(SCENE, clientId, extRefId, "ext_sub", "ext_sub"));

                ObjectNode playTcp = obj().put("observationMs", 2500).put("transport", "RTSP_TCP");
                playTcp.putObject("media").put("type", "LIVE").put("profileToken", "ext_main");
                ObjectNode opTcp = awaitOp(app, app.labs().play(app.operations(), reqId("play-tcp"), "fp-ptcp",
                        SCENE, chLab, playTcp));
                String sidTcp = opTcp.path("sessionId").asText();
                ObjectNode sessTcp = app.labs().getSession(SCENE, sidTcp);
                assertSchema("DS2Session", sessTcp);
                assertThat(sessTcp.path("state").asText()).isEqualTo("ACTIVE");
                assertThat(sessTcp.path("initiatedBy").asText()).isEqualTo("LOCAL_CONTROLLER");
                assertThat(sessTcp.path("transport").asText()).isEqualTo("RTSP_TCP");
                assertThat(sessTcp.path("receiverObservation").asText()).isEqualTo("OBSERVED");
                assertThat(sessTcp.path("receiver").path("packets").asLong()).isGreaterThan(0);
                assertThat(sessTcp.path("receiver").path("bytes").asLong()).isGreaterThan(0);
                assertThat(sessTcp.has("sender")).isFalse();
                assertStage(sessTcp, "SIGNAL", "SUCCEEDED");
                assertStage(sessTcp, "SEND", "UNCONFIRMED");
                assertStage(sessTcp, "FIRST_PACKET", "SUCCEEDED");
                assertStage(sessTcp, "DECODE", "UNCONFIRMED");
                assertStage(sessTcp, "PRESENT", "UNCONFIRMED");

                TimelineService tl = extractTimeline(app);
                ObjectNode sessTl = tl.query(SCENE, 0L, 100, null, null, sidTcp, null, true, 0);
                assertThat(sessTl.path("items")).anySatisfy(ev ->
                        assertThat(ev.path("checkpoint").asText()).isEqualTo("DEMUX"));
                assertThat(sessTl.toString()).doesNotContain(EXT_PASS);

                // Second concurrent session over RTSP_UDP (via targetRef peer!)
                ObjectNode playUdp = obj().put("observationMs", 2500).put("transport", "RTSP_UDP");
                playUdp.putObject("media").put("type", "LIVE").put("profileToken", "ext_sub");
                ObjectNode opUdp = awaitOp(app, app.labs().play(app.operations(), reqId("play-udp"), "fp-pudp",
                        SCENE, refChLab, playUdp));
                String sidUdp = opUdp.path("sessionId").asText();
                ObjectNode sessUdp = app.labs().getSession(SCENE, sidUdp);
                assertSchema("DS2Session", sessUdp);
                assertThat(sessUdp.path("state").asText()).isEqualTo("ACTIVE");
                assertThat(sessUdp.path("transport").asText()).isEqualTo("RTSP_UDP");
                assertThat(sessUdp.path("receiverObservation").asText()).isEqualTo("OBSERVED");
                assertThat(sessUdp.path("receiver").path("packets").asLong()).isGreaterThan(0);
                assertThat(extCam.activeRtspClients()).isEqualTo(2);

                // Stop TCP session -> releases ONLY TCP reader, UDP reader stays active!
                ObjectNode stopTcp = awaitOp(app, app.labs().stopSession(app.operations(), reqId("stop-tcp"), "fp-stcp",
                        SCENE, sidTcp));
                assertThat(stopTcp.path("state").asText()).isEqualTo("SUCCEEDED");
                ObjectNode closedTcp = app.labs().getSession(SCENE, sidTcp);
                assertThat(closedTcp.path("state").asText()).isEqualTo("RELEASED");
                assertThat(closedTcp.at("/cleanup/local").asText()).isEqualTo("RELEASED");
                assertThat(closedTcp.at("/cleanup/remote").asText()).isEqualTo("CONFIRMED");
                awaitCondition(() -> extCam.activeRtspClients() == 1, 1500);
                assertThat(app.labs().getSession(SCENE, sidUdp).path("state").asText()).isEqualTo("ACTIVE");

                // Stop UDP session -> releases remaining reader cleanly
                ObjectNode stopUdp = awaitOp(app, app.labs().stopSession(app.operations(), reqId("stop-udp"), "fp-sudp",
                        SCENE, sidUdp));
                assertThat(stopUdp.path("state").asText()).isEqualTo("SUCCEEDED");
                assertThat(app.labs().getSession(SCENE, sidUdp).path("state").asText()).isEqualTo("RELEASED");
                awaitCondition(() -> extCam.activeRtspClients() == 0, 1500);

                // External ONVIF_DEVICE config update immediately revokes active C7b sessions
                ObjectNode opRevoke = awaitOp(app, app.labs().play(app.operations(), reqId("play-rev"), "fp-prev",
                        SCENE, chLab, playTcp));
                String sidRev = opRevoke.path("sessionId").asText();
                assertThat(app.labs().getSession(SCENE, sidRev).path("state").asText()).isEqualTo("ACTIVE");
                long directRev = app.peers().getPeer(SCENE, extDirectId).path("revision").asLong();
                ObjectNode editBody = obj().put("apply", "NOW");
                editBody.set("config", extOnvifDirect("外置直连相机-改名", "127.0.0.1", extCam.soapUri().getPort(), "/onvif/device_service", "ext-onvif-cred"));
                ObjectNode plan = app.peers().previewConfigure(SCENE, extDirectId, directRev, editBody, "fp-edit-rev");
                ObjectNode editOp = awaitOp(app, app.peers().executeConfigure(app.operations(), reqId("edit-rev"),
                        "fp-edit-rev", SCENE, extDirectId, directRev, plan.path("planId").asText(), editBody));
                assertThat(editOp.path("state").asText()).isEqualTo("SUCCEEDED");
                assertThat(app.labs().getSession(SCENE, sidRev).path("state").asText()).isEqualTo("RELEASED");
                awaitCondition(() -> extCam.activeRtspClients() == 0, 1500);
            }
        }
    }

    // ==================== 2. C7b Negative & Security Guards ====================

    @Test
    void c7bAddressRulesPerHopAuthorizationFaultAuthCrossDeviceAndRoleGuards(@TempDir Path dir) throws Exception {
        Path rightPw = dir.resolve("right.secret");
        Path wrongPw = dir.resolve("wrong.secret");
        Files.writeString(rightPw, EXT_PASS);
        Files.writeString(wrongPw, "wrong-secret-must-not-leak");

        // Isolated HTTP SOAP stub simulating custom .cgi path, HTTP 302 redirect, bad XAddr, bad RTSP URI, 401, SOAP Fault
        AtomicReference<String> mode = new AtomicReference<>("CGI_OK");
        HttpServer stubHttp = HttpServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 8);
        int stubPort = stubHttp.getAddress().getPort();
        stubHttp.createContext("/", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            String m = mode.get();
            if ("REDIRECT".equals(m)) {
                exchange.getResponseHeaders().set("Location", "http://192.0.2.9/onvif/evil");
                exchange.sendResponseHeaders(302, -1);
                exchange.close();
                return;
            }
            if ("AUTH_401".equals(m)) {
                exchange.sendResponseHeaders(401, -1);
                exchange.close();
                return;
            }
            if ("SOAP_FAULT".equals(m)) {
                byte[] fault = ("<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
                        + "<s:Envelope xmlns:s=\"http://www.w3.org/2003/05/soap-envelope\">"
                        + "<s:Body><s:Fault><s:Code><s:Value>s:Sender</s:Value></s:Code>"
                        + "<s:Reason><s:Text xml:lang=\"en\">InvalidArgVal</s:Text></s:Reason>"
                        + "</s:Fault></s:Body></s:Envelope>").getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/soap+xml; charset=utf-8");
                exchange.sendResponseHeaders(500, fault.length);
                exchange.getResponseBody().write(fault);
                exchange.close();
                return;
            }
            String reply;
            if (body.contains("GetDeviceInformation")) {
                reply = "<tds:GetDeviceInformationResponse xmlns:tds=\"http://www.onvif.org/ver10/device/wsdl\">"
                        + "<tds:Manufacturer>Stub</tds:Manufacturer><tds:Model>CgiCam</tds:Model>"
                        + "<tds:FirmwareVersion>1.0</tds:FirmwareVersion><tds:SerialNumber>CGI-1</tds:SerialNumber>"
                        + "<tds:HardwareId>HW-1</tds:HardwareId></tds:GetDeviceInformationResponse>";
            } else if (body.contains("GetServices")) {
                String mediaXaddr = "BAD_SERVICE_XADDR".equals(m)
                        ? "http://192.0.2.50:8080/onvif/media_service"
                        : "http://127.0.0.1:" + stubPort + "/onvif/media_service.cgi";
                String ptzXaddr = "BAD_SERVICE_XADDR".equals(m)
                        ? "http://192.0.2.50:8080/onvif/ptz_service"
                        : "http://127.0.0.1:" + stubPort + "/onvif/ptz_service.cgi";
                reply = "<tds:GetServicesResponse xmlns:tds=\"http://www.onvif.org/ver10/device/wsdl\">"
                        + "<tds:Service><tds:Namespace>http://www.onvif.org/ver10/media/wsdl</tds:Namespace>"
                        + "<tds:XAddr>" + mediaXaddr + "</tds:XAddr></tds:Service>"
                        + "<tds:Service><tds:Namespace>http://www.onvif.org/ver20/ptz/wsdl</tds:Namespace>"
                        + "<tds:XAddr>" + ptzXaddr + "</tds:XAddr></tds:Service>"
                        + "</tds:GetServicesResponse>";
            } else if (body.contains("GetProfiles")) {
                reply = "<trt:GetProfilesResponse xmlns:trt=\"http://www.onvif.org/ver10/media/wsdl\""
                        + " xmlns:tt=\"http://www.onvif.org/ver10/schema\">"
                        + "<trt:Profiles token=\"cgi_main\"><tt:Name>CgiMain</tt:Name>"
                        + "<tt:VideoEncoderConfiguration><tt:Encoding>H264</tt:Encoding>"
                        + "<tt:Resolution><tt:Width>1280</tt:Width><tt:Height>720</tt:Height></tt:Resolution>"
                        + "<tt:RateControl><tt:FrameRateLimit>25</tt:FrameRateLimit></tt:RateControl>"
                        + "</tt:VideoEncoderConfiguration></trt:Profiles></trt:GetProfilesResponse>";
            } else if (body.contains("GetStreamUri")) {
                String uri = "BAD_RTSP_URI".equals(m)
                        ? "rtsp://192.0.2.55:554/hijack"
                        : "rtsp://127.0.0.1:" + stubPort + "/cgi/main";
                reply = "<trt:GetStreamUriResponse xmlns:trt=\"http://www.onvif.org/ver10/media/wsdl\""
                        + " xmlns:tt=\"http://www.onvif.org/ver10/schema\">"
                        + "<trt:MediaUri><tt:Uri>" + uri + "</tt:Uri></trt:MediaUri></trt:GetStreamUriResponse>";
            } else {
                reply = "<tds:GetSystemDateAndTimeResponse xmlns:tds=\"http://www.onvif.org/ver10/device/wsdl\"/>";
            }
            byte[] xml = ("<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
                    + "<s:Envelope xmlns:s=\"http://www.w3.org/2003/05/soap-envelope\"><s:Body>"
                    + reply + "</s:Body></s:Envelope>").getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/soap+xml; charset=utf-8");
            exchange.sendResponseHeaders(200, xml.length);
            exchange.getResponseBody().write(xml);
            exchange.close();
        });
        stubHttp.start();

        try (var camA = new IsolatedExternalOnvifCamera("CAM-A", "camA_main", "camA_sub", EXT_USER, EXT_PASS);
             var camB = new IsolatedExternalOnvifCamera("CAM-B", "camB_main", "camB_sub", EXT_USER, EXT_PASS)) {
            Properties props = new Properties();
            props.setProperty("v2.credential.c-ok.protocol", "ONVIF");
            props.setProperty("v2.credential.c-ok.scope", "EXTERNAL");
            props.setProperty("v2.credential.c-ok.username", EXT_USER);
            props.setProperty("v2.credential.c-ok.passwordFile", rightPw.toString());
            props.setProperty("v2.credential.c-bad.protocol", "ONVIF");
            props.setProperty("v2.credential.c-bad.scope", "EXTERNAL");
            props.setProperty("v2.credential.c-bad.username", EXT_USER);
            props.setProperty("v2.credential.c-bad.passwordFile", wrongPw.toString());

            try (var app = V2Application.withLoopbackAdapters(dir.resolve("app"), "run-c7b-neg", "tok", "pg", false, props)) {
                String clientId = app.peers().createPeerDirectly(SCENE, obj()
                        .put("name", "本地ONVIF客户端").put("source", "LOCAL").put("role", "ONVIF_CLIENT"), true);

                // Legacy address.host (instead of frozen address.ip) MUST be rejected by DS2OnvifAddress schema
                ObjectNode hostField = obj().put("name", "非法host字段").put("source", "EXTERNAL").put("role", "ONVIF_DEVICE");
                hostField.putObject("address").put("host", "127.0.0.1").put("port", stubPort).put("scheme", "http");
                assertThat(new OpenApiSchemaValidator(app.catalog())
                        .validate(app.catalog().schema("DS2PeerConfig"), hostField)).isNotEmpty();

                // 2a. Out-of-policy IP rejected 403 TARGET_DENIED; '..' path rejected 400 INVALID_INPUT; '.' path allowed
                for (String badIp : List.of("192.0.2.99", "0.0.0.0", "10.0.0.8")) {
                    ObjectNode bad = extOnvifDirect("越界相机", badIp, 8080, null, null);
                    assertThatThrownBy(() -> app.peers().createPeer(app.operations(), reqId("badip"), "fp-" + badIp, SCENE, bad))
                            .isInstanceOfSatisfying(V2Exception.class, ex -> {
                                assertThat(ex.httpStatus).isEqualTo(403);
                                assertThat(ex.code).isEqualTo("TARGET_DENIED");
                            });
                }

                ObjectNode dotDot = extOnvifDirect("穿越路径", "127.0.0.1", stubPort, "/onvif/../secret", null);
                assertThatThrownBy(() -> app.peers().createPeer(app.operations(), reqId("dotdot"), "fp-dd", SCENE, dotDot))
                        .isInstanceOfSatisfying(V2Exception.class, ex -> {
                            assertThat(ex.httpStatus).isEqualTo(400);
                            assertThat(ex.code).isEqualTo("INVALID_INPUT");
                            assertThat(ex.field).isEqualTo("/address/path");
                        });

                // Path with '.' (e.g. /onvif/device_service.cgi) MUST be allowed and callable
                ObjectNode cgiCfg = extOnvifDirect("CGI路径相机", "127.0.0.1", stubPort, "/onvif/device_service.cgi", "c-bad");
                String cgiPeerId = awaitOp(app, app.peers().createPeer(app.operations(), reqId("cgi"), "fp-cgi",
                        SCENE, cgiCfg)).path("peerId").asText();
                String cgiLab = app.labs().openLabDirectly(SCENE, "V-NEG", onvifPair(SCENE, clientId, cgiPeerId, null, null));

                ObjectNode cgiInfo = runQuery(app, cgiLab, obj().put("type", "DEVICE_INFO"));
                assertThat(cgiInfo.path("complete").asBoolean()).isTrue();
                assertThat(cgiInfo.at("/entries/0/name").asText()).isEqualTo("CgiCam");

                // Editing external ONVIF_DEVICE to out-of-policy IP MUST also reject with 403 TARGET_DENIED
                long cgiRev = app.peers().getPeer(SCENE, cgiPeerId).path("revision").asLong();
                ObjectNode badEdit = obj().put("apply", "NOW");
                badEdit.set("config", extOnvifDirect("越界修改", "192.0.2.88", 8080, null, null));
                assertThatThrownBy(() -> app.peers().previewConfigure(SCENE, cgiPeerId, cgiRev, badEdit, "fp-bad-edit"))
                        .isInstanceOfSatisfying(V2Exception.class, ex -> {
                            assertThat(ex.httpStatus).isEqualTo(403);
                            assertThat(ex.code).isEqualTo("TARGET_DENIED");
                        });
                assertThat(runQuery(app, cgiLab, obj().put("type", "PROFILES")).path("complete").asBoolean()).isTrue();
                String cgiChLab = app.labs().openLabDirectly(SCENE, "V-NEG",
                        onvifPair(SCENE, clientId, cgiPeerId, "cgi_main", "cgi_main"));

                // 2b. HTTP 302 redirect -> TARGET_DENIED
                mode.set("REDIRECT");
                ObjectNode redirRes = runQueryAllowFail(app, cgiLab, obj().put("type", "DEVICE_INFO"));
                assertThat(redirRes.path("complete").asBoolean()).isFalse();
                assertThat(redirRes.at("/issue/code").asText()).isEqualTo("TARGET_DENIED");

                // 2c. Out-of-policy Service XAddr -> TARGET_DENIED
                mode.set("BAD_SERVICE_XADDR");
                ObjectNode badSvcRes = runQueryAllowFail(app, cgiLab, obj().put("type", "SERVICES"));
                assertThat(badSvcRes.path("complete").asBoolean()).isFalse();
                assertThat(badSvcRes.at("/issue/code").asText()).isEqualTo("TARGET_DENIED");

                // 2c-extra. WS-Discovery ProbeMatches advertising out-of-policy XAddr (192.0.2.77) MUST be rejected/ignored
                try (DatagramSocket fakeDisc = new DatagramSocket(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0))) {
                    int badDiscPort = fakeDisc.getLocalPort();
                    Thread responder = new Thread(() -> {
                        try {
                            fakeDisc.setSoTimeout(2000);
                            byte[] buf = new byte[4096];
                            DatagramPacket p = new DatagramPacket(buf, buf.length);
                            fakeDisc.receive(p);
                            String reqXml = new String(p.getData(), 0, p.getLength(), StandardCharsets.UTF_8);
                            String msgId = "urn:uuid:probe-1";
                            int idx = reqXml.indexOf("MessageID>");
                            if (idx > 0) {
                                int end = reqXml.indexOf('<', idx + 10);
                                if (end > idx + 10) msgId = reqXml.substring(idx + 10, end).trim();
                            }
                            byte[] match = ("<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
                                    + "<e:Envelope xmlns:e=\"http://www.w3.org/2003/05/soap-envelope\""
                                    + " xmlns:w=\"http://schemas.xmlsoap.org/ws/2004/08/addressing\""
                                    + " xmlns:d=\"http://schemas.xmlsoap.org/ws/2005/04/discovery\">"
                                    + "<e:Header><w:MessageID>urn:uuid:" + UUID.randomUUID() + "</w:MessageID>"
                                    + "<w:RelatesTo>" + msgId + "</w:RelatesTo>"
                                    + "<w:To>http://schemas.xmlsoap.org/ws/2004/08/addressing/role/anonymous</w:To>"
                                    + "<w:Action>http://schemas.xmlsoap.org/ws/2005/04/discovery/ProbeMatches</w:Action></e:Header>"
                                    + "<e:Body><d:ProbeMatches><d:ProbeMatch>"
                                    + "<w:EndpointReference><w:Address>urn:uuid:" + UUID.randomUUID() + "</w:Address></w:EndpointReference>"
                                    + "<d:Types>dn:NetworkVideoTransmitter</d:Types>"
                                    + "<d:Scopes>onvif://www.onvif.org/Profile/Streaming</d:Scopes>"
                                    + "<d:XAddrs>http://192.0.2.77:8080/onvif/device_service</d:XAddrs>"
                                    + "<d:MetadataVersion>1</d:MetadataVersion>"
                                    + "</d:ProbeMatch></d:ProbeMatches></e:Body></e:Envelope>").getBytes(StandardCharsets.UTF_8);
                            fakeDisc.send(new DatagramPacket(match, match.length, p.getSocketAddress()));
                        } catch (IOException ignored) {}
                    }, "test-evil-disc");
                    responder.setDaemon(true);
                    responder.start();

                    Properties evilDiscProps = new Properties();
                    evilDiscProps.setProperty("v2.endpoint.evil-disc.role", "ONVIF_DEVICE");
                    evilDiscProps.setProperty("v2.endpoint.evil-disc.address", "http://127.0.0.1:" + stubPort + "/onvif/device_service");
                    evilDiscProps.setProperty("v2.endpoint.evil-disc.discoveryPort", String.valueOf(badDiscPort));
                    try (var discApp = V2Application.withLoopbackAdapters(dir.resolve("disc-app"), "run-disc", "tok", "pg", false, evilDiscProps)) {
                        String dc = discApp.peers().createPeerDirectly(SCENE, obj()
                                .put("name", "发现客户端").put("source", "LOCAL").put("role", "ONVIF_CLIENT"), true);
                        awaitOp(discApp, discApp.peers().discover(discApp.operations(), reqId("ed"), "fp-ed",
                                SCENE, dc, obj().put("targetRef", "evil-disc").put("timeoutMs", 800)));
                        assertThat(discApp.peers().getPeer(SCENE, dc).at("/status/discoveredCount").asInt()).isZero();
                    }
                    responder.join(1000);
                }

                // 2d. Out-of-policy RTSP URI -> TARGET_DENIED on both STREAM_URI and play (no RTSP leak)
                mode.set("BAD_RTSP_URI");
                ObjectNode badRtspQuery = runQueryAllowFail(app, cgiChLab, obj().put("type", "STREAM_URI"));
                assertThat(badRtspQuery.path("complete").asBoolean()).isFalse();
                assertThat(badRtspQuery.at("/issue/code").asText()).isEqualTo("TARGET_DENIED");

                ObjectNode playBadRtsp = obj().put("observationMs", 1000).put("transport", "RTSP_TCP");
                playBadRtsp.putObject("media").put("type", "LIVE").put("profileToken", "cgi_main");
                ObjectNode playBadOp = awaitOp(app, app.labs().play(app.operations(), reqId("p-badrtsp"), "fp-pbr",
                        SCENE, cgiChLab, playBadRtsp));
                assertThat(playBadOp.path("state").asText()).isEqualTo("FAILED");
                assertThat(playBadOp.at("/issue/code").asText()).isEqualTo("TARGET_DENIED");

                // 2e. HTTP 401 -> AUTH_FAILED and NEVER leaks secret
                mode.set("AUTH_401");
                ObjectNode auth401 = runQueryAllowFail(app, cgiLab, obj().put("type", "DEVICE_INFO"));
                assertThat(auth401.path("complete").asBoolean()).isFalse();
                assertThat(auth401.at("/issue/code").asText()).isEqualTo("AUTH_FAILED");
                assertThat(auth401.toString()).doesNotContain("wrong-secret-must-not-leak");

                // Also real OnvifServer wrong password -> AUTH_FAILED without secret leak
                String wrongAuthPeer = awaitOp(app, app.peers().createPeer(app.operations(), reqId("wa"), "fp-wa",
                        SCENE, extOnvifDirect("错密相机", "127.0.0.1", camA.soapUri().getPort(), null, "c-bad"))).path("peerId").asText();
                String wrongLab = app.labs().openLabDirectly(SCENE, "V-WA", onvifPair(SCENE, clientId, wrongAuthPeer, null, null));
                ObjectNode wrongRes = runQueryAllowFail(app, wrongLab, obj().put("type", "DEVICE_INFO"));
                assertThat(wrongRes.path("complete").asBoolean()).isFalse();
                assertThat(wrongRes.at("/issue/code").asText()).isEqualTo("AUTH_FAILED");
                assertThat(wrongRes.toString()).doesNotContain("wrong-secret-must-not-leak");

                // 2f. SOAP Fault -> PEER_REJECTED (on both query and remotePtz)
                mode.set("SOAP_FAULT");
                ObjectNode faultRes = runQueryAllowFail(app, cgiLab, obj().put("type", "DEVICE_INFO"));
                assertThat(faultRes.path("complete").asBoolean()).isFalse();
                assertThat(faultRes.at("/issue/code").asText()).isEqualTo("PEER_REJECTED");

                ObjectNode faultPtzOp = awaitOp(app, app.labs().remotePtz(app.operations(), reqId("fptz"), "fp-fptz",
                        SCENE, cgiChLab, obj().set("command", obj().put("action", "STOP"))));
                assertThat(faultPtzOp.path("state").asText()).isEqualTo("FAILED");
                assertThat(faultPtzOp.at("/issue/code").asText()).isEqualTo("PEER_REJECTED");

                // 2g. Cross-device Profile token MUST be rejected
                String peerA = awaitOp(app, app.peers().createPeer(app.operations(), reqId("pa"), "fp-pa",
                        SCENE, extOnvifDirect("相机A", "127.0.0.1", camA.soapUri().getPort(), null, "c-ok"))).path("peerId").asText();
                String peerB = awaitOp(app, app.peers().createPeer(app.operations(), reqId("pb"), "fp-pb",
                        SCENE, extOnvifDirect("相机B", "127.0.0.1", camB.soapUri().getPort(), null, "c-ok"))).path("peerId").asText();

                String labA = app.labs().openLabDirectly(SCENE, "V-CROSS", onvifPair(SCENE, clientId, peerA, null, null));
                String labB = app.labs().openLabDirectly(SCENE, "V-CROSS", onvifPair(SCENE, clientId, peerB, null, null));
                assertThat(runQuery(app, labA, obj().put("type", "PROFILES")).path("complete").asBoolean()).isTrue();
                assertThat(runQuery(app, labB, obj().put("type", "PROFILES")).path("complete").asBoolean()).isTrue();

                // Trying camA's token on camB MUST fail before hitting camB!
                String crossLab = app.labs().openLabDirectly(SCENE, "V-CROSS",
                        onvifPair(SCENE, clientId, peerB, "camA_main", "camA_main"));
                ObjectNode stopPtz = obj();
                stopPtz.putObject("command").put("action", "STOP");
                assertThatThrownBy(() -> app.labs().remotePtz(app.operations(), reqId("cross-ptz"), "fp-cptz",
                        SCENE, crossLab, stopPtz))
                        .isInstanceOfSatisfying(V2Exception.class, ex -> assertThat(ex.code).isEqualTo("PRECONDITION"));
                assertThat(camB.lastPtzAction.get()).isNull();

                // Also passing cross-device profileToken in request body on camB's valid channel lab -> TARGET_DENIED
                String validLabB = app.labs().openLabDirectly(SCENE, "V-CROSS",
                        onvifPair(SCENE, clientId, peerB, "camB_main", "camB_main"));
                ObjectNode hijackPlay = obj().put("observationMs", 500).put("transport", "RTSP_TCP");
                hijackPlay.putObject("media").put("type", "LIVE").put("profileToken", "camA_main");
                assertThatThrownBy(() -> app.labs().play(app.operations(), reqId("cross-play"), "fp-cplay",
                        SCENE, validLabB, hijackPlay))
                        .isInstanceOfSatisfying(V2Exception.class, ex -> assertThat(ex.code).isEqualTo("TARGET_DENIED"));

                // 2h. External ONVIF_DEVICE cannot be started/stopped locally, cannot be NVR channel source, and ONVIF rejects GB CATALOG
                assertThatThrownBy(() -> app.peers().peerPower(app.operations(), reqId("ext-pow"), "fp-epow",
                        SCENE, peerA, "START"))
                        .isInstanceOfSatisfying(V2Exception.class, ex -> {
                            assertThat(ex.httpStatus).isEqualTo(422);
                            assertThat(ex.code).isEqualTo("ROLE_MISMATCH");
                        });

                ObjectNode nvrWithExt = obj().put("name", "非法NVR").put("templateId", "nvr-4").put("startNow", false);
                ObjectNode nvrCh = nvrWithExt.putObject("overrides").putArray("channels").addObject()
                        .put("channelId", "C1").put("name", "Ch1").put("enabled", true);
                nvrCh.putObject("source").put("type", "IPC").put("ipcId", peerA).put("access", "ONVIF_RTSP");
                assertThatThrownBy(() -> app.devices().createDeviceDirectly(SCENE, nvrWithExt, null))
                        .isInstanceOfSatisfying(V2Exception.class, ex -> assertThat(ex.code).isEqualTo("MISSING_REFERENCE"));

                String nvrId = app.devices().createDeviceDirectly(SCENE, obj().put("name", "正常NVR")
                        .put("templateId", "nvr-4").put("startNow", false), null);
                ObjectNode patchExtSrc = obj().put("apply", "NOW");
                patchExtSrc.putObject("patch").putArray("channels").addObject()
                        .put("channelId", "C1").put("name", "Ch1").put("enabled", true)
                        .set("source", obj().put("type", "IPC").put("ipcId", peerA).put("access", "ONVIF_RTSP"));
                long nvrRev = app.devices().getDevice(SCENE, nvrId).path("revision").asLong();
                assertThatThrownBy(() -> app.devices().previewConfigure(SCENE, nvrId, nvrRev, patchExtSrc, "fp-nvr-ext"))
                        .isInstanceOfSatisfying(V2Exception.class, ex -> assertThat(ex.code).isEqualTo("MISSING_REFERENCE"));

                assertThatThrownBy(() -> app.labs().query(app.operations(), reqId("onv-cat"), "fp-cat",
                        SCENE, labA, obj().put("type", "CATALOG")))
                        .isInstanceOfSatisfying(V2Exception.class, ex -> assertThat(ex.code).isEqualTo("UNSUPPORTED"));
            }
        } finally {
            stubHttp.stop(0);
        }
    }

    // ==================== 3. C8 Inbound Observation, Unattributed & Reader Isolation ====================

    @Test
    void c8ExternalOnvifClientInboundObservationConcurrentReaderIsolationAndRoleGuards(@TempDir Path dir) throws Exception {
        Properties props = new Properties();
        props.setProperty("v2.endpoint.ext-client-ref.role", "ONVIF_CLIENT");
        props.setProperty("v2.endpoint.ext-client-ref.address", "http://127.0.0.1:19999/client");

        try (var app = V2Application.withLoopbackAdapters(dir, "run-c8", "tok", "pg", false, props)) {
            // Start local ONVIF PTZ device
            ObjectNode ipcReq = obj().put("name", "本地ONVIF被测设备").put("templateId", "ptz").put("startNow", true);
            ipcReq.putObject("overrides").putArray("protocols").add("ONVIF");
            String devId = app.devices().createDeviceDirectly(SCENE, ipcReq, null);
            var onvifEp = app.adapterBundle().registry().onvifDevice(devId);
            assertThat(onvifEp).isNotNull();

            // Create an EXTERNAL ONVIF_CLIENT peer on 127.0.0.1 (must NEVER be guessed by source IP!)
            String extClientPeer = app.peers().createPeerDirectly(SCENE, obj()
                    .put("name", "外部ONVIF客户端档案")
                    .put("source", "EXTERNAL")
                    .put("role", "ONVIF_CLIENT")
                    .put("targetRef", "ext-client-ref"), false);

            // --- Part A: Zero open labs -> external client sends real SOAP + RTSP PLAY ---
            assertThat(app.labs().listLabs(SCENE, null, null)).isEmpty();
            OnvifClient extSoap = new OnvifClient(Duration.ofSeconds(2), onvifEp.digestAuth());
            OnvifClient.Credentials creds = new OnvifClient.Credentials(onvifEp.username(), onvifEp.password());

            var info = extSoap.deviceInformation(onvifEp.soapUri(), creds);
            assertThat(info.model()).isNotBlank();
            var svcs = extSoap.services(onvifEp.soapUri(), creds);
            URI mediaUri = svcs.get("http://www.onvif.org/ver10/media/wsdl");
            URI ptzUri = svcs.get(PtzClient.SERVICE);
            URI evUri = svcs.get(EventClient.SERVICE);
            var profs = extSoap.profiles(mediaUri, creds);
            assertThat(profs).isNotEmpty();
            URI streamUri = extSoap.streamUri(mediaUri, "main", creds);

            // External PTZ AbsoluteMove
            PtzClient extPtz = new PtzClient(extSoap, ptzUri);
            extPtz.absoluteMove("main", new PtzClient.Vector(0.5, 0.25, 0.1), creds);

            // External PullPoint Subscribe / Pull / Unsubscribe
            EventClient extEv = new EventClient(extSoap, evUri);
            var extSub = extEv.subscribe(Duration.ofSeconds(60), creds);
            extEv.pullDetailed(extSub, Duration.ofMillis(100), 8, creds);
            extEv.unsubscribe(extSub, creds);

            // Verify SOAP inbound timeline recorded under deviceId + generation, UNATTRIBUTED (never guessed to extClientPeer!)
            TimelineService tl = extractTimeline(app);
            ObjectNode soapPage = tl.query(SCENE, 0L, 100, null, null, null, "SOAP", true, 0, Map.of("deviceId", devId));
            assertThat(soapPage.path("items").size()).isGreaterThanOrEqualTo(5);
            assertThat(soapPage.path("items")).allSatisfy(ev -> {
                assertSchema("DS2Evidence", (ObjectNode) ev);
                assertThat(ev.path("initiatedBy").asText()).isEqualTo("EXTERNAL_INBOUND");
                assertThat(ev.path("generation").asLong()).isEqualTo(onvifEp.generation());
                assertThat(ev.at("/actor/id").asText()).isNotEqualTo(extClientPeer);
                assertThat(ev.path("fields")).anySatisfy(f ->
                        assertThat(f.path("key").asText() + "=" + f.path("value").asText()).isEqualTo("attribution=UNATTRIBUTED"));
            });
            assertThat(soapPage.path("items")).anySatisfy(ev -> assertThat(ev.path("message").asText()).contains("GetDeviceInformation"));
            assertThat(soapPage.path("items")).anySatisfy(ev -> assertThat(ev.path("message").asText()).contains("GetProfiles"));
            assertThat(soapPage.path("items")).anySatisfy(ev -> assertThat(ev.path("message").asText()).contains("AbsoluteMove"));
            assertThat(soapPage.path("items")).anySatisfy(ev -> assertThat(ev.path("message").asText()).contains("CreatePullPointSubscription"));

            // External RTSP Reader #1 (TCP) starts PLAY with ZERO open labs
            try (var reader1 = new StandaloneRtspClient(streamUri, false);
                 var reader2 = new StandaloneRtspClient(streamUri, true)) {
                reader1.describeSetupAndPlay(";mode=\"PLAY\"");
                assertThat(reader1.readRtpPacket(2000)).isTrue();

                awaitCondition(() -> !app.labs().listSessions(SCENE, devId, null, null).isEmpty()
                        && app.labs().listSessions(SCENE, devId, null, null).get(0).path("sender").path("packets").asLong() > 0, 2000);

                List<ObjectNode> devSessions = app.labs().listSessions(SCENE, devId, null, null);
                assertThat(devSessions).hasSize(1);
                ObjectNode s1 = devSessions.get(0);
                assertSchema("DS2Session", s1);
                String sid1 = s1.path("sessionId").asText();
                String opId1 = s1.path("operationId").asText();
                assertThat(s1.path("initiatedBy").asText()).isEqualTo("EXTERNAL_INBOUND");
                assertThat(s1.path("protocol").asText()).isEqualTo("ONVIF");
                assertThat(s1.path("transport").asText()).isEqualTo("RTSP_TCP");
                assertThat(s1.path("state").asText()).isEqualTo("ACTIVE");
                assertThat(s1.has("labId")).isFalse();
                assertThat(s1.has("peerId")).isFalse(); // Never guessed to extClientPeer!
                assertThat(s1.path("sender").path("packets").asLong()).isGreaterThan(0);
                assertThat(s1.path("sender").path("bytes").asLong()).isGreaterThan(0);
                assertThat(s1.path("receiverObservation").asText()).isEqualTo("UNAVAILABLE");
                assertThat(s1.has("receiver")).isFalse();
                assertStage(s1, "SIGNAL", "SUCCEEDED");
                assertStage(s1, "SEND", "SUCCEEDED");
                assertStage(s1, "FIRST_PACKET", "UNCONFIRMED");
                assertStage(s1, "DECODE", "UNCONFIRMED");
                assertStage(s1, "PRESENT", "UNCONFIRMED");

                // Operation queryable by both operationId and requestId without any lab
                ObjectNode op1 = app.operations().getOperation(opId1);
                assertSchema("DS2Operation", op1);
                assertThat(op1.path("initiatedBy").asText()).isEqualTo("EXTERNAL_INBOUND");
                assertThat(op1.path("sessionId").asText()).isEqualTo(sid1);
                assertThat(op1.has("peerId")).isFalse();
                assertThat(app.operations().getByRequest(op1.path("requestId").asText())).isEqualTo(op1);

                // --- Part B: Multi-view C8 sharing + Concurrent Reader #2 ---
                String c8Lab1 = app.labs().openLabDirectly(SCENE, "C8-VIEW-1",
                        onvifPair(SCENE, extClientPeer, devId, "C1", null));
                String c8Lab2 = app.labs().openLabDirectly(SCENE, "C8-VIEW-2",
                        onvifPair(SCENE, extClientPeer, devId, "C1", null));

                // Both C8 labs observe single inbound session M1 without duplicating or pinning labId
                assertThat(app.labs().getLab(SCENE, c8Lab1).path("sessionIds").toString()).contains(sid1);
                assertThat(app.labs().getLab(SCENE, c8Lab2).path("sessionIds").toString()).contains(sid1);
                assertThat(app.labs().getSession(SCENE, sid1).has("labId")).isFalse();

                // Extract under C8 view passes schema and records EXTERNAL / PLATFORM without guessing extClientPeer
                ObjectNode c8Extract = app.labs().extract(SCENE, c8Lab2, obj().put("scope", "ALL"));
                assertSchema("DS2Extract", c8Extract);
                assertThat(c8Extract.path("steps")).anySatisfy(st -> {
                    assertThat(st.path("sessionId").asText()).isEqualTo(sid1);
                    assertThat(st.path("owner").asText()).isEqualTo("PLATFORM");
                    assertThat(st.path("client").asText()).isEqualTo("EXTERNAL");
                    assertThat(st.at("/actor/id").asText()).isNotEqualTo(extClientPeer);
                });

                // C8 MUST reject local active control with 422 ROLE_MISMATCH
                assertThatThrownBy(() -> app.labs().query(app.operations(), reqId("c8-q"), "fp-c8q",
                        SCENE, c8Lab1, obj().put("type", "DEVICE_INFO")))
                        .isInstanceOfSatisfying(V2Exception.class, ex -> {
                            assertThat(ex.httpStatus).isEqualTo(422);
                            assertThat(ex.code).isEqualTo("ROLE_MISMATCH");
                        });
                ObjectNode c8Play = obj().put("observationMs", 1000).put("transport", "RTSP_TCP");
                c8Play.putObject("media").put("type", "LIVE");
                assertThatThrownBy(() -> app.labs().play(app.operations(), reqId("c8-p"), "fp-c8p",
                        SCENE, c8Lab1, c8Play))
                        .isInstanceOfSatisfying(V2Exception.class, ex -> {
                            assertThat(ex.httpStatus).isEqualTo(422);
                            assertThat(ex.code).isEqualTo("ROLE_MISMATCH");
                        });
                assertThatThrownBy(() -> app.labs().remotePtz(app.operations(), reqId("c8-ptz"), "fp-c8ptz",
                        SCENE, c8Lab1, obj().set("command", obj().put("action", "STOP"))))
                        .isInstanceOfSatisfying(V2Exception.class, ex -> {
                            assertThat(ex.httpStatus).isEqualTo(422);
                            assertThat(ex.code).isEqualTo("ROLE_MISMATCH");
                        });
                assertThatThrownBy(() -> app.labs().subscribe(app.operations(), reqId("c8-sub"), "fp-c8sub",
                        SCENE, c8Lab1, obj().put("type", "EVENTS").put("leaseSeconds", 60)))
                        .isInstanceOfSatisfying(V2Exception.class, ex -> {
                            assertThat(ex.httpStatus).isEqualTo(422);
                            assertThat(ex.code).isEqualTo("ROLE_MISMATCH");
                        });

                // Start concurrent external RTSP Reader #2 (UDP)
                reader2.describeSetupAndPlay(";mode=play");
                assertThat(reader2.readRtpPacket(2000)).isTrue();
                awaitCondition(() -> app.labs().listSessions(SCENE, devId, null, "ACTIVE").size() == 2, 2000);
                String sid2 = app.labs().listSessions(SCENE, devId, null, "ACTIVE").stream()
                        .map(s -> s.path("sessionId").asText())
                        .filter(id -> !id.equals(sid1)).findFirst().orElseThrow();

                // Closing C8-VIEW-1 does NOT stop reader1 or reader2
                awaitOp(app, app.labs().closeLab(app.operations(), reqId("cl1"), "fp-cl1",
                        SCENE, c8Lab1, obj().put("viewId", "C8-VIEW-1")));
                assertThat(app.labs().getSession(SCENE, sid1).path("state").asText()).isEqualTo("ACTIVE");
                assertThat(app.labs().getSession(SCENE, sid2).path("state").asText()).isEqualTo("ACTIVE");

                // Reader #1 TEARDOWN -> ONLY sid1 becomes RELEASED, reader #2 keeps streaming!
                reader1.teardown();
                awaitCondition(() -> "RELEASED".equals(app.labs().getSession(SCENE, sid1).path("state").asText()), 2000);
                ObjectNode s1Closed = app.labs().getSession(SCENE, sid1);
                assertSchema("DS2Session", s1Closed);
                assertThat(s1Closed.at("/cleanup/local").asText()).isEqualTo("RELEASED");
                assertThat(s1Closed.at("/cleanup/remote").asText()).isEqualTo("CONFIRMED");
                assertThat(app.labs().getSession(SCENE, sid2).path("state").asText()).isEqualTo("ACTIVE");
                assertThat(reader2.readRtpPacket(2000)).isTrue();

                // Reader #3 connects then abruptly disconnects -> ONLY sid3 released, reader #2 STILL ACTIVE!
                StandaloneRtspClient reader3 = new StandaloneRtspClient(streamUri, false);
                reader3.describeSetupAndPlay();
                assertThat(reader3.readRtpPacket(2000)).isTrue();
                awaitCondition(() -> app.labs().listSessions(SCENE, devId, null, "ACTIVE").size() == 2, 2000);
                String sid3 = app.labs().listSessions(SCENE, devId, null, "ACTIVE").stream()
                        .map(s -> s.path("sessionId").asText())
                        .filter(id -> !id.equals(sid2)).findFirst().orElseThrow();
                reader3.abruptDisconnect();
                awaitCondition(() -> "RELEASED".equals(app.labs().getSession(SCENE, sid3).path("state").asText()), 2000);
                assertThat(app.labs().getSession(SCENE, sid2).path("state").asText()).isEqualTo("ACTIVE");
                assertThat(reader2.readRtpPacket(2000)).isTrue();

                // Device stop -> releases remaining sid2 cleanly
                awaitOp(app, app.devices().power(app.operations(), reqId("dev-off"), "fp-doff", SCENE, devId, "STOP"));
                awaitCondition(() -> "RELEASED".equals(app.labs().getSession(SCENE, sid2).path("state").asText()), 2000);
                assertThat(app.labs().getSession(SCENE, sid2).at("/cleanup/local").asText()).isEqualTo("RELEASED");
            }
            assertThat(app.adapterBundle().registry().openSocketCount()).isZero();
        }
    }

    @Test
    void c8RtspReaderLeaseExpiryReleasesOnlyExpiredReader(@TempDir Path dir) throws Exception {
        Properties props = new Properties();
        props.setProperty("v2.rtsp.readerTimeoutMs", "350");

        try (var app = V2Application.withLoopbackAdapters(dir, "run-c8-exp", "tok", "pg", false, props)) {
            ObjectNode ipcReq = obj().put("name", "租约到期测试相机").put("templateId", "ptz").put("startNow", true);
            ipcReq.putObject("overrides").putArray("protocols").add("ONVIF");
            String devId = app.devices().createDeviceDirectly(SCENE, ipcReq, null);
            URI streamUri = app.adapterBundle().registry().onvifDevice(devId).mainRtspByChannel().get("C1");

            try (var idleReader = new StandaloneRtspClient(streamUri, true);
                 var activeReader = new StandaloneRtspClient(streamUri, true)) {
                idleReader.describeSetupAndPlay();
                activeReader.describeSetupAndPlay();
                assertThat(idleReader.readRtpPacket(1500)).isTrue();
                assertThat(activeReader.readRtpPacket(1500)).isTrue();
                awaitCondition(() -> app.labs().listSessions(SCENE, devId, null, "ACTIVE").size() == 2, 1500);

                // Keep activeReader alive with GET_PARAMETER while idleReader times out past 350ms
                long deadline = System.currentTimeMillis() + 1000;
                while (System.currentTimeMillis() < deadline) {
                    activeReader.getParameter();
                    if (app.labs().listSessions(SCENE, devId, null, "RELEASED").size() == 1) break;
                    Thread.sleep(100);
                }
                assertThat(app.labs().listSessions(SCENE, devId, null, "RELEASED")).hasSize(1);
                assertThat(app.labs().listSessions(SCENE, devId, null, "ACTIVE")).hasSize(1);
                assertThat(activeReader.readRtpPacket(1500)).isTrue();

                activeReader.teardown();
                awaitCondition(() -> app.labs().listSessions(SCENE, devId, null, "ACTIVE").isEmpty(), 1500);
            }
        }
    }

    // ==================== 4. C7a Full Regression ====================

    @Test
    void c7aLocalOnvifFullRegressionSharedPhysicalStateAndIndependentRelease(@TempDir Path dir) throws Exception {
        try (var app = V2Application.withLoopbackAdapters(dir, "run-c7a", "tok", "pg", false, new Properties())) {
            ObjectNode ipcReq = obj().put("name", "本地双协议球机").put("templateId", "ptz").put("startNow", true);
            ipcReq.putObject("overrides").putArray("protocols").add("GB28181").add("ONVIF");
            String devId = app.devices().createDeviceDirectly(SCENE, ipcReq, null);
            String clientId = app.peers().createPeerDirectly(SCENE, obj()
                    .put("name", "本地ONVIF客户端").put("source", "LOCAL").put("role", "ONVIF_CLIENT"), true);

            // 4a. Discover + Profiles (device-level lab first, then channel+profile lab)
            ObjectNode disc = awaitOp(app, app.peers().discover(app.operations(), reqId("c7a-d"), "fp-c7ad",
                    SCENE, clientId, obj().put("timeoutMs", 1500)));
            assertThat(disc.path("state").asText()).isEqualTo("SUCCEEDED");

            String devLab = app.labs().openLabDirectly(SCENE, "V-C7A",
                    onvifPair(SCENE, clientId, devId, null, null));
            ObjectNode profs = runQuery(app, devLab, obj().put("type", "PROFILES"));
            assertThat(profs.path("complete").asBoolean()).isTrue();
            assertThat(profs.path("entries")).anySatisfy(e -> assertThat(e.path("profileToken").asText()).isEqualTo("main"));

            String lab = app.labs().openLabDirectly(SCENE, "V-C7A",
                    onvifPair(SCENE, clientId, devId, "C1", "main"));

            // 4b. PTZ via ONVIF -> read back shared DeviceService physical state & ONVIF PTZ_STATUS
            ObjectNode gotoBody = obj();
            gotoBody.putObject("command").put("action", "GOTO")
                    .set("pose", obj().put("panDeg", 120.0).put("tiltDeg", 30.0).put("zoom", 8.0));
            assertThat(awaitOp(app, app.labs().remotePtz(app.operations(), reqId("c7a-ptz"), "fp-c7aptz",
                    SCENE, lab, gotoBody)).path("state").asText()).isEqualTo("SUCCEEDED");

            ObjectNode chState = app.devices().getChannel(SCENE, devId, "C1");
            assertThat(chState.at("/ptz/pose/panDeg").asDouble()).isCloseTo(120.0, org.assertj.core.data.Offset.offset(1.5));
            assertThat(chState.at("/ptz/pose/tiltDeg").asDouble()).isCloseTo(30.0, org.assertj.core.data.Offset.offset(1.5));

            ObjectNode ptzStatus = runQuery(app, lab, obj().put("type", "PTZ_STATUS"));
            assertThat(ptzStatus.at("/entries/0/pose/pose/panDeg").asDouble())
                    .isCloseTo(120.0, org.assertj.core.data.Offset.offset(1.5));

            // 4c. PullPoint subscription + local alarm -> PullMessages -> Renew -> Unsubscribe
            ObjectNode subOp = awaitOp(app, app.labs().subscribe(app.operations(), reqId("c7a-sub"), "fp-c7asub",
                    SCENE, lab, obj().put("type", "EVENTS").put("leaseSeconds", 120)));
            assertThat(subOp.path("state").asText()).isEqualTo("SUCCEEDED");
            String subId = subOp.path("subscriptionId").asText();
            ObjectNode notifs = app.labs().listNotifications(SCENE, subId, null, null, 20, new CursorCodec(), "c7a-n");
            assertThat(notifs.path("items")).isNotEmpty();
            assertThat(awaitOp(app, app.labs().subscriptionControl(app.operations(), reqId("c7a-unsub"), "fp-c7aunsub",
                    SCENE, subId, obj().put("action", "CANCEL"))).path("state").asText()).isEqualTo("SUCCEEDED");

            // 4d. RTSP_TCP live play -> ONLY 1 LOCAL_CONTROLLER session (never duplicate EXTERNAL_INBOUND!), honest DEMUX
            ObjectNode playReq = obj().put("observationMs", 2500).put("transport", "RTSP_TCP");
            playReq.putObject("media").put("type", "LIVE").put("profileToken", "main");
            ObjectNode playOp = awaitOp(app, app.labs().play(app.operations(), reqId("c7a-play"), "fp-c7aplay",
                    SCENE, lab, playReq));
            String sid = playOp.path("sessionId").asText();
            assertThat(app.labs().listSessions(SCENE, devId, null, null)).hasSize(1);
            ObjectNode sess = app.labs().getSession(SCENE, sid);
            assertSchema("DS2Session", sess);
            assertThat(sess.path("initiatedBy").asText()).isEqualTo("LOCAL_CONTROLLER");
            assertThat(sess.path("receiverObservation").asText()).isEqualTo("OBSERVED");
            assertThat(sess.path("receiver").path("packets").asLong()).isGreaterThan(0);
            assertStage(sess, "FIRST_PACKET", "SUCCEEDED");
            assertStage(sess, "DECODE", "UNCONFIRMED");

            ObjectNode stopOp = awaitOp(app, app.labs().stopSession(app.operations(), reqId("c7a-stop"), "fp-c7astop",
                    SCENE, sid));
            assertThat(stopOp.path("state").asText()).isEqualTo("SUCCEEDED");
            assertThat(app.labs().getSession(SCENE, sid).path("state").asText()).isEqualTo("RELEASED");
            assertThat(app.labs().getSession(SCENE, sid).at("/cleanup/remote").asText()).isEqualTo("CONFIRMED");
        }
    }

    // ==================== Test Helpers & Isolated External Fixtures ====================

    private String reqId(String prefix) {
        return prefix + "-" + reqSeq.incrementAndGet();
    }

    private ObjectNode extOnvifDirect(String name, String ip, int port, String path, String credRef) {
        ObjectNode cfg = obj().put("name", name).put("source", "EXTERNAL").put("role", "ONVIF_DEVICE");
        if (credRef != null) cfg.put("credentialRef", credRef);
        ObjectNode addr = cfg.putObject("address").put("ip", ip).put("port", port).put("scheme", "HTTP");
        if (path != null) addr.put("path", path);
        return cfg;
    }

    private static ObjectNode onvifPair(String scene, String clientPeerId, String managedId,
                                        String channelId, String profileToken) {
        boolean managedIsDevice = managedId.startsWith("D");
        ObjectNode pair = obj().put("protocol", "ONVIF");
        pair.putObject("initiator").put("kind", "PEER").put("sceneId", scene).put("id", clientPeerId);
        pair.putObject("responder").put("kind", managedIsDevice ? "DEVICE" : "PEER").put("sceneId", scene).put("id", managedId);
        if (channelId != null) pair.put("channelId", channelId);
        if (profileToken != null) pair.put("profileToken", profileToken);
        return pair;
    }

    private ObjectNode awaitOp(V2Application app, ObjectNode receipt) throws Exception {
        return app.operations().awaitTerminal(receipt.path("operationId").asText(), 5000);
    }

    private ObjectNode runQuery(V2Application app, String labId, ObjectNode body) throws Exception {
        ObjectNode op = awaitOp(app, app.labs().query(app.operations(), reqId("q"), "fp-q-" + reqSeq.get(),
                SCENE, labId, body));
        assertThat(op.path("state").asText()).as("query %s op=%s", body, op).isEqualTo("SUCCEEDED");
        ObjectNode res = app.labs().getQueryResult(SCENE, labId, op.path("operationId").asText(),
                new CursorCodec(), "fh-" + reqSeq.get(), 50, null);
        assertSchema("DS2QueryResult", res);
        return res;
    }

    private ObjectNode runQueryAllowFail(V2Application app, String labId, ObjectNode body) throws Exception {
        ObjectNode op = awaitOp(app, app.labs().query(app.operations(), reqId("qf"), "fp-qf-" + reqSeq.get(),
                SCENE, labId, body));
        ObjectNode res = app.labs().getQueryResult(SCENE, labId, op.path("operationId").asText(),
                new CursorCodec(), "fh-" + reqSeq.get(), 50, null);
        assertSchema("DS2QueryResult", res);
        return res;
    }

    private void assertSchema(String name, ObjectNode node) {
        var errs = validator.validate(catalog.schema(name), node);
        assertThat(errs).as("Schema %s errors for %s", name, node).isEmpty();
    }

    private static void assertStage(ObjectNode session, String phase, String expected) {
        for (JsonNode st : session.path("stages")) {
            if (phase.equals(st.path("phase").asText())) {
                assertThat(st.path("state").asText()).as("stage %s", phase).isEqualTo(expected);
                return;
            }
        }
        throw new AssertionError("Missing stage " + phase + " in " + session);
    }

    private static TimelineService extractTimeline(V2Application app) throws Exception {
        Field f = V2Application.class.getDeclaredField("timeline");
        f.setAccessible(true);
        return (TimelineService) f.get(app);
    }

    private static void awaitCondition(BooleanSupplier cond, long timeoutMs) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (cond.getAsBoolean()) return;
            Thread.sleep(25);
        }
        assertThat(cond.getAsBoolean()).isTrue();
    }

    /** Completely isolated external ONVIF camera + RTSP server with its own private registry. */
    private static final class IsolatedExternalOnvifCamera implements AutoCloseable {
        final LoopbackProtocolRegistry isolatedRegistry;
        final LoopbackRtspServer rtsp;
        final OnvifServer server;
        final URI mainUri;
        final URI subUri;
        final String mainToken;
        final String subToken;
        final AtomicReference<String> lastPtzAction = new AtomicReference<>();
        final AtomicReference<PtzPort.Position> pos = new AtomicReference<>(new PtzPort.Position(0, 0, 0));
        final Map<String, PtzPort.Preset> presets = new ConcurrentHashMap<>();
        final AtomicReference<Consumer<List<EventSource.State>>> eventSink = new AtomicReference<>();

        IsolatedExternalOnvifCamera(String model, String mainToken, String subToken,
                                    String user, String pass) throws IOException {
            this.mainToken = mainToken;
            this.subToken = subToken;
            Properties p = new Properties();
            this.isolatedRegistry = new LoopbackProtocolRegistry(new DeploymentPolicy(p), p, null);
            this.rtsp = new LoopbackRtspServer(isolatedRegistry);
            this.mainUri = rtsp.publish("ext", "ch1", "main");
            this.subUri = rtsp.publish("ext", "ch1", "sub");
            var cfg = new OnvifServer.Config("127.0.0.1", 0, 0, mainUri, subUri, model, user, pass, false);
            var identity = new OnvifServer.Identity(UUID.randomUUID(), "SN-" + model);
            var bridge = new FakeBridge();
            var ext = new OnvifServer.Extensions(bridge, bridge, null, bridge, null,
                    null, List.of("onvif://www.onvif.org/name/" + model, "onvif://www.onvif.org/Profile/Streaming"),
                    false, false);
            this.server = OnvifServer.start(cfg, identity, ev -> {}, ext);
        }

        URI soapUri() { return server.endpoint(); }
        int discoveryPort() { return server.discoveryPort(); }
        URI mainRtspUri() { return mainUri; }
        int activeRtspClients() { return rtsp.activeClients(); }

        void emitMotionAlarm(boolean active) {
            var sink = eventSink.get();
            if (sink != null) {
                sink.accept(List.of(new EventSource.State("ch1", EventSource.Topic.MOTION, active, Instant.now(), "")));
            }
        }

        @Override
        public void close() {
            server.close();
            rtsp.close();
        }

        private final class FakeBridge implements PtzPort, EventSource, MediaProvider {
            @Override public List<String> heads() { return List.of("ch1"); }
            @Override public String head(String profile) {
                if (mainToken.equals(profile) || subToken.equals(profile)) return "ch1";
                throw new IllegalArgumentException("Unknown profile: " + profile);
            }
            @Override public Status status(String head) { return new Status(pos.get(), false, false); }
            @Override public void move(String head, Mode mode, Double pan, Double tilt, Double zoom, Duration timeout) {
                if (mode == Mode.ABSOLUTE) {
                    lastPtzAction.set("ABSOLUTE");
                    pos.set(new Position(pan == null ? 0 : pan, tilt == null ? 0 : tilt, zoom == null ? 0 : zoom));
                } else {
                    lastPtzAction.set("MOVE");
                }
            }
            @Override public void stop(String head, boolean panTilt, boolean zoom) { lastPtzAction.set("STOP"); }
            @Override public List<Preset> presets(String head) { return new ArrayList<>(presets.values()); }
            @Override public String setPreset(String head, String token, String name) {
                String t = (token == null || token.isBlank()) ? "P1" : token;
                presets.put(t, new Preset(t, name == null || name.isBlank() ? t : name, pos.get()));
                lastPtzAction.set("SET_PRESET:" + t);
                return t;
            }
            @Override public void gotoPreset(String head, String token) {
                if (!presets.containsKey(token)) throw new IllegalArgumentException("Unknown preset: " + token);
                pos.set(presets.get(token).position());
                lastPtzAction.set("GOTO_PRESET:" + token);
            }
            @Override public void removePreset(String head, String token) {
                presets.remove(token);
                lastPtzAction.set("REMOVE_PRESET:" + token);
            }
            @Override public Runnable attach(Consumer<List<EventSource.State>> receiver) {
                eventSink.set(receiver);
                receiver.accept(List.of(new EventSource.State("ch1", EventSource.Topic.MOTION, false, Instant.now(), "")));
                return () -> eventSink.compareAndSet(receiver, null);
            }
            @Override public List<Profile> profiles() {
                return List.of(
                        new Profile(mainToken, "MainStream", "H264", 1280, 720, 25, 1500),
                        new Profile(subToken, "SubStream", "H264", 640, 360, 25, 512));
            }
            @Override public void bitrate(String token, int kbps) {}
            @Override public Image image(String source) { return new Image(50, 50, 50); }
            @Override public void image(String source, Integer b, Integer c, Integer s) {}
            @Override public URI stream(String token) {
                if (mainToken.equals(token)) return mainUri;
                if (subToken.equals(token)) return subUri;
                throw new IllegalArgumentException("Unknown stream token: " + token);
            }
            @Override public byte[] jpeg(String token) { return new byte[]{1, 2, 3}; }
        }
    }

    /** Standalone external RTSP 1.0 client (never registered with V2Application's LoopbackProtocolRegistry). */
    private static final class StandaloneRtspClient implements AutoCloseable {
        private final URI uri;
        private final boolean udp;
        private final Socket socket;
        private final DataInputStream in;
        private final DataOutputStream out;
        private DatagramSocket udpRx;
        private String sessionId;
        private int cseq;
        private volatile boolean closed;

        StandaloneRtspClient(URI uri, boolean udp) throws IOException {
            this.uri = uri;
            this.udp = udp;
            this.socket = new Socket();
            this.socket.connect(new InetSocketAddress(uri.getHost(), uri.getPort()), 2000);
            this.socket.setSoTimeout(2000);
            this.in = new DataInputStream(new BufferedInputStream(socket.getInputStream()));
            this.out = new DataOutputStream(socket.getOutputStream());
        }

        void describeSetupAndPlay() throws IOException { describeSetupAndPlay(""); }

        void describeSetupAndPlay(String mode) throws IOException {
            send("OPTIONS", uri, "");
            send("DESCRIBE", uri, "Accept: application/sdp\r\n");
            URI track = URI.create(uri.toASCIIString().replaceFirst("/$", "") + "/trackID=0");
            if (udp) {
                udpRx = new DatagramSocket(new InetSocketAddress(socket.getLocalAddress(), 0));
                int p = udpRx.getLocalPort();
                send("SETUP", track, "Transport: RTP/AVP/UDP;unicast;client_port=" + p + "-" + (p + 1) + mode + "\r\n");
            } else {
                send("SETUP", track, "Transport: RTP/AVP/TCP;unicast;interleaved=0-1" + mode + "\r\n");
            }
            send("PLAY", uri, "");
        }

        void getParameter() throws IOException {
            send("GET_PARAMETER", uri, "");
        }

        boolean readRtpPacket(int timeoutMs) throws IOException {
            if (udp) {
                udpRx.setSoTimeout(timeoutMs);
                byte[] buf = new byte[2048];
                DatagramPacket pkt = new DatagramPacket(buf, buf.length);
                udpRx.receive(pkt);
                return pkt.getLength() > 12;
            }
            socket.setSoTimeout(timeoutMs);
            while (true) {
                int b = in.read();
                if (b < 0) return false;
                if (b == '$') {
                    int ch = in.readUnsignedByte();
                    int len = in.readUnsignedShort();
                    byte[] payload = new byte[len];
                    in.readFully(payload);
                    if (ch == 0 && len > 12) return true;
                } else {
                    readHeader(in, b);
                }
            }
        }

        void teardown() {
            if (closed) return;
            try {
                if (sessionId != null && !socket.isClosed()) send("TEARDOWN", uri, "");
            } catch (IOException ignored) {
            } finally {
                abruptDisconnect();
            }
        }

        void abruptDisconnect() {
            if (closed) return;
            closed = true;
            if (udpRx != null && !udpRx.isClosed()) udpRx.close();
            try { socket.close(); } catch (IOException ignored) {}
        }

        private void send(String method, URI target, String extra) throws IOException {
            String req = method + " " + target + " RTSP/1.0\r\n"
                    + "CSeq: " + (++cseq) + "\r\n"
                    + (sessionId != null ? "Session: " + sessionId + "\r\n" : "")
                    + extra + "\r\n";
            out.write(req.getBytes(StandardCharsets.US_ASCII));
            out.flush();
            int first = in.read();
            if (first < 0) throw new IOException("RTSP EOF");
            while (first == '$') {
                in.readUnsignedByte();
                int len = in.readUnsignedShort();
                in.skipNBytes(len);
                first = in.read();
                if (first < 0) throw new IOException("RTSP EOF");
            }
            String head = readHeader(in, first);
            if (!head.startsWith("RTSP/1.0 200 ")) throw new IOException("RTSP error: " + head.split("\r\n")[0]);
            Map<String, String> headers = new HashMap<>();
            String[] lines = head.split("\r\n");
            for (int i = 1; i < lines.length; i++) {
                int idx = lines[i].indexOf(':');
                if (idx > 0) headers.put(lines[i].substring(0, idx).toLowerCase(Locale.ROOT).trim(),
                        lines[i].substring(idx + 1).trim());
            }
            if (headers.containsKey("session")) {
                sessionId = headers.get("session").split(";", 2)[0].trim();
            }
            int len = Integer.parseInt(headers.getOrDefault("content-length", "0"));
            if (len > 0) in.skipNBytes(len);
        }

        private static String readHeader(InputStream in, int first) throws IOException {
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            int state = 0;
            for (int b = first; b >= 0 && buf.size() < 8192; b = in.read()) {
                buf.write(b);
                state = (state << 8) | (b & 0xFF);
                if (state == 0x0D0A0D0A) return buf.toString(StandardCharsets.US_ASCII);
            }
            throw new IOException("Truncated RTSP response");
        }

        @Override public void close() { teardown(); }
    }
}
