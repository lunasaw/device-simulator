package io.github.lunasaw.devicesimulator.v2.lab;

import io.github.lunasaw.devicesimulator.v2.http.V2Exception;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Map;

import static io.github.lunasaw.devicesimulator.v2.http.StrictJson.obj;
import static io.github.lunasaw.devicesimulator.v2.lab.PeerLabFixture.Route.C1;
import static io.github.lunasaw.devicesimulator.v2.lab.PeerLabFixture.Route.C7a;
import static org.junit.jupiter.api.Assertions.*;

class PreviewOwnershipTest extends PeerLabFixture {
    @ParameterizedTest
    @ValueSource(strings = {"RECEIVER", "AUDIO"})
    void onvifPreviewInheritsSessionOwnerAndRejectsOtherViews(String source) throws Exception {
        String lab = open(C7a, true);
        String session = success(write("play", lab, C7a.live(true))).required("sessionId").asText();
        var input = obj().put("viewId", "other");
        input.putObject("source").put("source", source).put("sessionId", session);
        assertEquals("TARGET_DENIED", assertThrows(V2Exception.class, () -> write("openPreview", null, input)).code);
        String id = success(write("openPreview", null, input.put("viewId", VIEW))).required("previewId").asText();
        var path = Map.of("sceneId", SCENE, "previewId", id);
        var info = schema("DS2Preview", request("preview", path, Map.of("viewId", VIEW), null));
        assertEquals(lab, info.path("labId").asText());
        assertEquals(id, labs.getLab(SCENE, lab).at("/previewIds/0").asText());
        for (String action : new String[] {"RENEW", "RELEASE"}) {
            var body = obj().put("viewId", "other").put("action", action);
            assertEquals("TARGET_DENIED", assertThrows(V2Exception.class,
                    () -> request("previewLease", path, Map.of(), body)).code);
        }
        success(write("closeLab", lab, obj().put("viewId", VIEW)));
        assertTrue(labs.getLab(SCENE, lab).path("previewIds").isEmpty());
        assertEquals("ACTIVE", labs.getSession(SCENE, session).path("state").asText());
        assertEquals("EXPIRED", assertThrows(V2Exception.class,
                () -> request("preview", path, Map.of("viewId", VIEW), null)).code);
    }

    @ParameterizedTest
    @ValueSource(strings = {"RECEIVER", "AUDIO"})
    void gbPreviewWithoutLabIdInheritsOwnerAndNeverReleasesOnCrossViewAttempt(String source) throws Exception {
        String lab = open(C1, true);
        String session = success(write("play", lab, C1.live(true))).required("sessionId").asText();
        var input = obj().put("viewId", "other");
        input.putObject("source").put("source", source).put("sessionId", session);
        assertEquals("TARGET_DENIED", assertThrows(V2Exception.class, () -> write("openPreview", null, input)).code);
        String id = success(write("openPreview", null, input.put("viewId", VIEW))).required("previewId").asText();
        var path = Map.of("sceneId", SCENE, "previewId", id);
        var info = schema("DS2Preview", request("preview", path, Map.of("viewId", VIEW), null));
        assertEquals(lab, info.path("labId").asText());
        assertEquals(id, labs.getLab(SCENE, lab).at("/previewIds/0").asText());
        assertEquals("TARGET_DENIED", assertThrows(V2Exception.class,
                () -> request("preview", path, Map.of("viewId", "other"), null)).code);
        assertEquals("TARGET_DENIED", assertThrows(V2Exception.class,
                () -> request("previewContent", path, Map.of("viewId", "other"), null)).code);
        for (String action : new String[] {"RENEW", "RELEASE"}) {
            var body = obj().put("viewId", "other").put("action", action);
            assertEquals("TARGET_DENIED", assertThrows(V2Exception.class,
                    () -> request("previewLease", path, Map.of(), body)).code);
        }
        // Cross-view RELEASE attempt must not have affected owner's active lease.
        assertEquals(id, labs.getLab(SCENE, lab).at("/previewIds/0").asText());
        assertEquals("READY", schema("DS2Preview", request("preview", path, Map.of("viewId", VIEW), null))
                .path("state").asText());
        success(write("closeLab", lab, obj().put("viewId", VIEW)));
        assertTrue(labs.getLab(SCENE, lab).path("previewIds").isEmpty());
        assertEquals("ACTIVE", labs.getSession(SCENE, session).path("state").asText());
        assertEquals("EXPIRED", assertThrows(V2Exception.class,
                () -> request("preview", path, Map.of("viewId", VIEW), null)).code);
    }
}
