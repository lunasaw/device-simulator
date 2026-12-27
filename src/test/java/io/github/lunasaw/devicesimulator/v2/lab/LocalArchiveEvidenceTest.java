package io.github.lunasaw.devicesimulator.v2.lab;

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Map;

import static io.github.lunasaw.devicesimulator.v2.http.StrictJson.obj;
import static io.github.lunasaw.devicesimulator.v2.lab.PeerLabFixture.End.IPC;
import static org.assertj.core.api.Assertions.*;

class LocalArchiveEvidenceTest extends PeerLabFixture {
    private String openArchive(String action) throws Exception {
        ObjectNode archive = obj().put("enabled", true).put("capacityBytes", 1073741824L).put("health", "HEALTHY");
        archive.putArray("windows").addObject().put("start", "2026-12-23T08:00:00Z").put("end", "2026-12-23T08:00:10Z");
        archive.putArray("gaps").addObject().put("start", "2026-12-23T08:00:03Z").put("end", "2026-12-23T08:00:05Z");
        app.devices().patchDeviceDirectly(SCENE, ids.get(IPC), obj().set("archive", archive), "NOW");
        ObjectNode body = obj().put("action", action);
        body.putObject("window").put("start", "2026-12-23T08:00:00Z").put("end", "2026-12-23T08:00:07Z");
        return success(request("localPlayback", Map.of("sceneId", SCENE, "deviceId", ids.get(IPC), "channelId", "C1"),
                Map.of(), body)).path("sessionId").asText();
    }

    @Test void downloadUsesTheActionAndExportsActualSimulatedSamplesWithoutFakeDecodeEvidence() throws Exception {
        String id = openArchive("DOWNLOAD");
        var session = schema("DS2Session", labs.getSession(SCENE, id));
        assertThat(session.path("type").asText()).isEqualTo("DOWNLOAD");
        assertThat(session.path("state").asText()).isEqualTo("RELEASED");
        assertThat(session.path("stages")).noneMatch(s -> "DECODE".equals(s.path("phase").asText())
                && "SUCCEEDED".equals(s.path("state").asText()));
        var file = request("file", Map.of("fileId", session.path("fileId").asText()), Map.of(), null);
        byte[] bytes = Base64.getDecoder().decode(file.path("contentBase64").asText());
        assertThat(bytes.length).isGreaterThan(10000);
        assertThat(new String(bytes, StandardCharsets.ISO_8859_1)).contains("ftyp", "moof", "mdat");
        assertThat(outbound).isEmpty();
    }

    @Test void replayOnlyChangesTheLocalClockAndCannotSeekAcrossAGap() throws Exception {
        String id = openArchive("REPLAY");
        var path = Map.of("sceneId", SCENE, "sessionId", id);
        var session = schema("DS2Session", labs.getSession(SCENE, id));
        assertThat(session.path("stages")).noneMatch(s -> "DECODE".equals(s.path("phase").asText())
                && "SUCCEEDED".equals(s.path("state").asText()));
        success(request("playbackControl", path, Map.of(), obj().put("action", "SPEED").put("rate", 2.0)));
        success(request("playbackControl", path, Map.of(), obj().put("action", "PAUSE")));
        var paused = labs.getSession(SCENE, id);
        assertThat(paused.path("state").asText()).isEqualTo("PAUSED");
        assertThat(paused.path("rate").asDouble()).isEqualTo(2.0);
        assertThatThrownBy(() -> request("playbackControl", path, Map.of(),
                obj().put("action", "SEEK").put("at", "2026-12-23T08:00:04Z")))
                .isInstanceOf(io.github.lunasaw.devicesimulator.v2.http.V2Exception.class)
                .extracting("code").isEqualTo("PRECONDITION");
        assertThat(labs.getSession(SCENE, id)).isEqualTo(paused);
        success(request("playbackControl", path, Map.of(), obj().put("action", "RESUME")));
        success(request("stopSession", path, Map.of(), obj().put("action", "STOP")));
        assertThat(labs.getSession(SCENE, id).at("/cleanup/remote").asText()).isEqualTo("NOT_NEEDED");
        assertThat(outbound).isEmpty();
    }
}
