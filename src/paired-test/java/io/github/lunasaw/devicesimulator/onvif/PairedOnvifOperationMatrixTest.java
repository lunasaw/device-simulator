package io.github.lunasaw.devicesimulator.onvif;

import io.github.lunasaw.onvif.client.Discovery;
import io.github.lunasaw.onvif.client.EventClient;
import io.github.lunasaw.onvif.client.MatrixWireProbe;
import io.github.lunasaw.onvif.client.OnvifClient;
import io.github.lunasaw.onvif.client.PtzClient;
import io.github.lunasaw.onvif.client.RecordingClient;
import org.junit.jupiter.api.Test;
import org.w3c.dom.Element;

import java.net.DatagramSocket;
import java.net.URI;
import java.nio.file.Files;
import java.time.Duration;
import java.time.Instant;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

final class PairedOnvifOperationMatrixTest {
    private static final URI MAIN = URI.create("rtsp://127.0.0.1:8854/matrix-main");
    private static final URI SUB = URI.create("rtsp://127.0.0.1:8854/matrix-sub");
    private static final URI ARCHIVE = URI.create("rtsp://127.0.0.1:8854/matrix-archive");
    private static final Instant START = Instant.parse("2026-01-01T00:00:00Z");
    private static final Instant END = START.plusSeconds(60);
    private static final String DEVICE = "http://www.onvif.org/ver10/device/wsdl";
    private static final String MEDIA = "http://www.onvif.org/ver10/media/wsdl";
    private static final Duration SHORT = Duration.ofMillis(300);

    @Test void authenticatedTwoCameraOperationMatrix() throws Exception {
        var auth = new OnvifClient.Credentials("matrix-camera", UUID.randomUUID().toString());
        var wrong = new OnvifClient.Credentials("matrix-camera", UUID.randomUUID().toString());
        var client = new OnvifClient(Duration.ofSeconds(3));
        var archive = new PairedOnvifEngine.ArchiveFixture(ARCHIVE, START, END);
        try (var engine = new PairedOnvifEngine(MAIN, SUB, "phase-one-matrix", 2, auth, archive)) {
            assertTrue(engine.start("fixture-a").get(4, TimeUnit.SECONDS));
            assertTrue(engine.start("fixture-b").get(4, TimeUnit.SECONDS));
            var a = engine.endpoint("fixture-a").orElseThrow();
            var b = engine.endpoint("fixture-b").orElseThrow();
            var discovered = new Discovery();
            var da = discovered.unicast(a.discovery(), SHORT).get(0);
            var db = discovered.unicast(b.discovery(), SHORT).get(0);
            assertEquals(a.soap(), da.deviceService());
            assertEquals(b.soap(), db.deviceService());
            assertNotEquals(da.endpointId(), db.endpointId());
            fault(401, () -> client.deviceInformation(a.soap(), null));
            fault(401, () -> client.deviceInformation(a.soap(), wrong));
            assertFalse(client.deviceUtcTime(a.soap()).isBlank(), "device clock bootstrap is public");
            var ia = client.deviceInformation(a.soap(), auth);
            var ib = client.deviceInformation(b.soap(), auth);
            assertEquals("fixture-a", ia.model());
            assertEquals("fixture-b", ib.model());
            assertNotEquals(ia.serial(), ib.serial());
            assertFalse(ia.manufacturer().isBlank());
            assertFalse(ia.firmware().isBlank());
            assertFalse(ia.hardware().isBlank());
            assertTrue(engine.tick("fixture-a").get(4, TimeUnit.SECONDS));
            var sa = client.services(a.soap(), auth);
            var sb = client.services(b.soap(), auth);
            assertEquals(Set.of(DEVICE, MEDIA, PtzClient.SERVICE, EventClient.SERVICE, RecordingClient.RECORDING_SERVICE,
                RecordingClient.REPLAY_SERVICE, RecordingClient.SEARCH_SERVICE), sa.keySet());
            assertEquals(sa.keySet(), sb.keySet());
            assertEquals(sa.get(MEDIA), client.mediaCapability(a.soap(), auth).orElseThrow());
            var media = client.open(a.soap(), auth);
            assertEquals(MAIN, media.resolve("main", auth));
            assertEquals(SUB, media.resolve("sub", auth));
            assertTrue(media.profiles().stream().allMatch(profile -> "H264".equals(profile.codec())));
            fault(401, () -> media.resolve("main", wrong));
            fault(400, () -> soap(client, a.soap(), DEVICE, "SetSystemDateAndTime", "", auth));
            fault(400, () -> soap(client, sa.get(MEDIA), MEDIA, "SetVideoEncoderConfiguration", "", auth));
            fault(400, () -> soap(client, sa.get(MEDIA), MEDIA, "GetSnapshotUri", field("ProfileToken", "main"), auth));
            fault(404, () -> soap(client, a.soap().resolve("imaging_service"), "http://www.onvif.org/ver20/imaging/wsdl",
                "GetImagingSettings", "", auth));

            var pta = new PtzClient(client, sa.get(PtzClient.SERVICE));
            var ptb = new PtzClient(client, sb.get(PtzClient.SERVICE));
            URI ptz = sa.get(PtzClient.SERVICE);
            String ptzWsdl = PtzClient.SERVICE;
            var config = first(soap(client, ptz, ptzWsdl, "GetConfigurations", "", auth), ptzWsdl, "PTZConfiguration");
            String configToken = config.getAttribute("token");
            assertFalse(configToken.isBlank());
            assertEquals(configToken, first(soap(client, ptz, ptzWsdl, "GetConfiguration",
                field("PTZConfigurationToken", configToken), auth), ptzWsdl, "PTZConfiguration").getAttribute("token"));
            assertTrue(soap(client, ptz, ptzWsdl, "GetConfigurationOptions", field("ConfigurationToken", configToken), auth)
                .getTextContent().contains("PT30S"));
            var node = first(soap(client, ptz, ptzWsdl, "GetNodes", "", auth), ptzWsdl, "PTZNode");
            String nodeToken = node.getAttribute("token");
            assertFalse(nodeToken.isBlank());
            assertEquals(nodeToken, first(soap(client, ptz, ptzWsdl, "GetNode", field("NodeToken", nodeToken), auth),
                ptzWsdl, "PTZNode").getAttribute("token"));
            assertEquals("true", first(soap(client, ptz, ptzWsdl, "GetServiceCapabilities", "", auth),
                ptzWsdl, "Capabilities").getAttribute("StatusPosition"));
            fault(400, () -> soap(client, ptz, ptzWsdl, "SetConfiguration", "", auth));
            fault(401, () -> pta.absoluteMove("main", new PtzClient.Vector(.9, .1, .1), wrong));
            assertEquals(0, pta.status("main", auth).position().pan(), .015);
            pta.absoluteMove("main", new PtzClient.Vector(.2, .1, .3), auth);
            pta.relativeMove("sub", new PtzClient.Vector(.1, -.1, .1), auth);
            assertEquals(.3, pta.status("main", auth).position().pan(), .015);
            assertEquals(0, ptb.status("main", auth).position().pan(), .015);
            pta.continuousMove("main", new PtzClient.Vector(.4, 0, 0), Duration.ofSeconds(2), auth);
            assertEquals("MOVING", pta.status("main", auth).panTiltState());
            Thread.sleep(180);
            pta.stop("main", true, true, auth);
            double locked = pta.status("main", auth).position().pan();
            assertTrue(locked > .31);
            assertEquals("IDLE", pta.status("main", auth).panTiltState());
            Thread.sleep(80);
            assertEquals(locked, pta.status("main", auth).position().pan(), .015);
            String preset = pta.setPreset("main", "Before pan", null, auth);
            assertEquals(preset, pta.setPreset("main", "Renamed & saved", preset, auth));
            assertTrue(pta.presets("main", auth).stream().anyMatch(p -> p.token().equals(preset) && p.name().equals("Renamed & saved")));
            assertTrue(ptb.presets("main", auth).isEmpty());
            pta.absoluteMove("main", new PtzClient.Vector(0, 0, 0), auth);
            pta.gotoPreset("main", preset, auth);
            assertEquals(locked, pta.status("main", auth).position().pan(), .015);
            pta.removePreset("main", preset, auth);
            fault(400, () -> pta.gotoPreset("main", preset, auth));

            var ea = new EventClient(client, sa.get(EventClient.SERVICE));
            var eb = new EventClient(client, sb.get(EventClient.SERVICE));
            assertTrue(soap(client, sa.get(EventClient.SERVICE), EventClient.SERVICE, "GetEventProperties", "", auth)
                .getTextContent().contains("ConcreteSet"));
            var eventCaps = first(soap(client, sa.get(EventClient.SERVICE), EventClient.SERVICE,
                "GetServiceCapabilities", "", auth), EventClient.SERVICE, "Capabilities");
            assertEquals("true", eventCaps.getAttribute("WSPullPointSupport"));
            assertEquals("false", eventCaps.getAttribute("PersistentNotificationStorage"));
            fault(401, () -> ea.subscribe(Duration.ofSeconds(10), wrong));
            var oa = ea.subscribe(Duration.ofSeconds(10), auth);
            var ob = eb.subscribe(Duration.ofSeconds(10), auth);
            assertNotEquals(oa.endpoint(), ob.endpoint());
            assertEquals("true", ea.pull(oa, SHORT, 1, auth).notifications().get(0).data().get("IsMotion"));
            var notices = eb.pull(ob, SHORT, 4, auth).notifications();
            assertEquals(2, notices.size(), "A consumed one event without touching B");
            assertEquals("true", notices.get(0).data().get("IsMotion"));
            assertEquals("false", notices.get(1).data().get("IsMotion"));
            String bad = oa.endpoint().toString().replaceFirst("[^/]+$", ob.endpoint().getPath().replaceFirst(".*/", ""));
            var wrongScope = new EventClient.Subscription(URI.create(bad), oa.currentTime(), oa.terminationTime());
            fault(404, () -> ea.pull(wrongScope, SHORT, 1, auth));
            soap(client, oa.endpoint(), EventClient.SERVICE, "SetSynchronizationPoint", "", auth);
            var synchronizedA = ea.pull(oa, SHORT, 4, auth).notifications();
            assertEquals(1, synchronizedA.size());
            assertEquals("false", synchronizedA.get(0).data().get("IsMotion"));
            assertTrue(eb.pull(ob, SHORT, 4, auth).notifications().isEmpty(), "A synchronization did not mutate B");
            var renewed = ea.renew(oa, Duration.ofSeconds(20), auth);
            assertTrue(Instant.parse(renewed.terminationTime()).isAfter(Instant.parse(oa.terminationTime())));
            ea.unsubscribe(renewed, auth);
            fault(404, () -> ea.pull(renewed, SHORT, 1, auth));
            var expiry = ea.subscribe(Duration.ofSeconds(1), auth);
            Thread.sleep(1150);
            fault(404, () -> ea.pull(expiry, SHORT, 1, auth));
            var stopSubscription = ea.subscribe(Duration.ofSeconds(20), auth);

            verifyArchive(client, sa, a.soap(), auth);
            verifyArchive(client, sb, b.soap(), auth);
            assertTrue(engine.stop("fixture-a").get(4, TimeUnit.SECONDS));
            assertFalse(engine.tick("fixture-a").get(4, TimeUnit.SECONDS));
            fault(404, () -> ea.pull(stopSubscription, SHORT, 1, auth));
            fault(404, () -> pta.status("main", auth));
            assertTrue(eb.pull(ob, SHORT, 4, auth).notifications().isEmpty());
            assertTrue(engine.tick("fixture-b").get(4, TimeUnit.SECONDS));
            try (var socket = new DatagramSocket(null)) { socket.bind(a.discovery()); }
            System.out.println("PAIRED_ONVIF_OPERATION_MATRIX_PASS wsse=good/wrong/missing ptz=readback+preset+isolation"
                + " pullpoint=renew+expiry+unsubscribe+isolation archive=static-list+config+search+uri cleanup=true");
        }
    }

    @Test void rejectsInvalidOptionsAndOmitsDisabledArchiveServices() throws Exception {
        assertThrows(IllegalArgumentException.class, () -> new PairedOnvifEngine.ArchiveFixture(ARCHIVE, END, START));
        assertThrows(IllegalArgumentException.class, () ->
            new PairedOnvifEngine(MAIN, SUB, "bad-archive", 1, null, new PairedOnvifEngine.ArchiveFixture(MAIN, START, END)));
        var scratch = Files.createTempFile("synthetic-onvif-secret", ".txt");
        try {
            var wrong = new java.util.HashMap<String,String>();
            wrong.put("DS_ONVIF_AUTH_USER", "lab");
            assertThrows(IllegalArgumentException.class, () -> PairedOnvifOptions.from(wrong::get));
            wrong.put("DS_ONVIF_AUTH_PASSWORD_FILE", scratch.toString());
            Files.writeString(scratch, "line-one\nline-two\n");
            assertThrows(IllegalArgumentException.class, () -> PairedOnvifOptions.from(wrong::get));
            wrong.remove("DS_ONVIF_AUTH_USER");
            assertThrows(IllegalArgumentException.class, () -> PairedOnvifOptions.from(wrong::get));
            wrong.put("DS_ONVIF_AUTH_USER", "lab");
            Files.writeString(scratch, "generated-synthetic-secret\n");
            assertEquals("generated-synthetic-secret", PairedOnvifOptions.from(wrong::get).credentials().password());
            assertFalse(PairedOnvifOptions.from(wrong::get).toString().contains("generated-synthetic-secret"));
            wrong.put("DS_ONVIF_ARCHIVE_RTSP", ARCHIVE.toString());
            assertThrows(IllegalArgumentException.class, () -> PairedOnvifOptions.from(wrong::get));
        } finally { Files.deleteIfExists(scratch); }

        var client = new OnvifClient(Duration.ofSeconds(3));
        try(var engine = new PairedOnvifEngine(MAIN, SUB, "no-archive", 1)) {
            assertTrue(engine.start("fixture").get(4, TimeUnit.SECONDS));
            var ep = engine.endpoint("fixture").orElseThrow().soap();
            var discovered = client.services(ep, null);
            assertFalse(discovered.containsKey(RecordingClient.RECORDING_SERVICE));
            assertFalse(discovered.containsKey(RecordingClient.REPLAY_SERVICE));
            assertFalse(discovered.containsKey(RecordingClient.SEARCH_SERVICE));
            fault(404, () -> soap(client, ep.resolve("recording_service"), RecordingClient.RECORDING_SERVICE,
                "GetRecordings", "", null));
        }
    }

    private static void verifyArchive(OnvifClient transport, java.util.Map<String,URI> services, URI device,
                                      OnvifClient.Credentials auth) throws Exception {
        var rec = services.get(RecordingClient.RECORDING_SERVICE);
        var recordings = new RecordingClient(transport, rec, services.get(RecordingClient.REPLAY_SERVICE));
        fault(401, () -> recordings.list(null));
        assertEquals(java.util.List.of(new RecordingClient.Recording("lab-replay", "Read-only external archive")), recordings.list(auth));
        var cfg = soap(transport, rec, RecordingClient.RECORDING_SERVICE, "GetRecordingConfiguration",
            field("RecordingToken", "lab-replay"), auth);
        assertTrue(cfg.getTextContent().contains(device.toString()));
        assertTrue(cfg.getTextContent().contains("Read-only external archive"));
        var search = services.get(RecordingClient.SEARCH_SERVICE);
        var info = soap(transport, search, RecordingClient.SEARCH_SERVICE, "GetRecordingInformation",
            field("RecordingToken", "lab-replay"), auth);
        assertTrue(info.getTextContent().contains(device.toString()));
        assertTrue(info.getTextContent().contains(START.toString()));
        assertTrue(info.getTextContent().contains(END.toString()));
        var caps = first(soap(transport, rec, RecordingClient.RECORDING_SERVICE, "GetServiceCapabilities", "", auth),
            RecordingClient.RECORDING_SERVICE, "Capabilities");
        assertEquals("0", caps.getAttribute("MaxRecordingJobs"));
        String searchNs = RecordingClient.SEARCH_SERVICE;
        var begin = soap(transport, search, searchNs, "FindRecordings",
            "<m:Scope/><m:KeepAliveTime>PT10S</m:KeepAliveTime>", auth);
        String searchToken = first(begin, searchNs, "SearchToken").getTextContent();
        assertEquals("Completed", first(soap(transport, search, searchNs, "GetSearchState",
            field("SearchToken", searchToken), auth), searchNs, "State").getTextContent());
        soap(transport, search, searchNs, "EndSearch", field("SearchToken", searchToken), auth);
        fault(400, () -> soap(transport, search, searchNs, "GetSearchState", field("SearchToken", searchToken), auth));
        var matches = recordings.search(search, START, END, auth);
        assertEquals(1, matches.size());
        assertEquals("lab-replay", matches.get(0).token());
        assertEquals(START, matches.get(0).earliest());
        assertEquals(END, matches.get(0).latest());
        assertTrue(recordings.search(search, END, END.plusSeconds(1), auth).isEmpty());
        String replayNs = RecordingClient.REPLAY_SERVICE;
        var replayCaps = first(soap(transport, services.get(replayNs), replayNs, "GetServiceCapabilities", "", auth),
            replayNs, "Capabilities");
        assertEquals("false", replayCaps.getAttribute("ReversePlayback"));
        assertEquals(ARCHIVE, recordings.replayUri("lab-replay", auth));
        fault(400, () -> recordings.replayUri("unknown-recording", auth));
        fault(400, () -> soap(transport, rec, RecordingClient.RECORDING_SERVICE, "SetRecordingConfiguration",
            field("RecordingToken", "lab-replay"), auth));
        fault(400, () -> recordings.jobs(auth));
    }

    private static Element soap(OnvifClient client, URI endpoint, String namespace, String action, String body,
            OnvifClient.Credentials credentials) throws Exception {
        return MatrixWireProbe.query(client, endpoint, namespace, action, body, credentials);
    }

    private static Element first(Element parent, String uri, String name) {
        var node = parent.getElementsByTagNameNS(uri, name).item(0);
        assertInstanceOf(Element.class, node, name);
        return (Element) node;
    }

    private static String field(String bare, String plainValue) {
        return "<m:" + bare + ">" + plainValue + "</m:" + bare + ">";
    }

    @FunctionalInterface private interface Checked { void run() throws Exception; }
    private static void fault(int status, Checked operation) {
        assertEquals(status, assertThrows(OnvifClient.OnvifException.class, operation::run).status());
    }
}
