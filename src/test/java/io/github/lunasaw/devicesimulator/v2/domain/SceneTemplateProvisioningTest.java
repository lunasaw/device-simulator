package io.github.lunasaw.devicesimulator.v2.domain;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.devicesimulator.v2.V2Application;
import io.github.lunasaw.devicesimulator.v2.http.OpenApiCatalog;
import io.github.lunasaw.devicesimulator.v2.http.OpenApiSchemaValidator;
import io.github.lunasaw.devicesimulator.v2.http.StrictJson;
import io.github.lunasaw.devicesimulator.v2.http.V2Exception;
import io.github.lunasaw.devicesimulator.web.ControlServer;
import io.github.lunasaw.devicesimulator.core.DeviceManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Verifies all 11 built-in SCENE_TYPE templates end-to-end against a real V2Application (loopback adapters)
 * and strict OpenAPI schema validation, covering creation, rollback, lifecycle start/stop, copy remapping, and reload.
 */
class SceneTemplateProvisioningTest {

    private static final String TOKEN = "test-scene-tpl-token-123456";
    private static final String PAGE_TOKEN = "test-scene-tpl-page-123456";

    @Test
    void allElevenSceneTemplatesMatchDescriptionsAndConformToOpenApi(@TempDir Path dir) throws Exception {
        OpenApiCatalog catalog = OpenApiCatalog.load();
        OpenApiSchemaValidator validator = new OpenApiSchemaValidator(catalog);
        Properties cfg = new Properties();
        cfg.setProperty("v2.adapters", "loopback");

        try (V2Application app = V2Application.withLoopbackAdapters(
                dir.resolve("v2"), "run-tpl-1", TOKEN, PAGE_TOKEN, false, cfg)) {
            HttpClient client = HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY).build();
            try (var mgr = new DeviceManager(new Properties(), dir.resolve("dm"), false);
                 var server = new ControlServer(mgr, 0, TOKEN, false, app.httpHandler())) {
                String base = "http://127.0.0.1:" + server.port();
                String runId = "run-tpl-1";

                // 0. OpenAPI SCENE_TYPE enum matches SceneService.BUILTIN_TEMPLATES exactly
                List<String> oasTemplates = new ArrayList<>();
                catalog.schema("DS2CreateSceneInput").path("properties").path("template").path("enum")
                        .forEach(n -> oasTemplates.add(n.asText()));
                assertThat(SceneService.BUILTIN_TEMPLATES).containsExactlyInAnyOrderElementsOf(oasTemplates);

                // 1. Unknown template rejected with 400 INVALID_INPUT and leaves no orphan scene
                int beforeCount = getJson(client, base + "/sim/v2/scenes", runId).path("items").size();
                HttpResponse<String> badRes = sendJson(client, "POST", base + "/sim/v2/scenes", runId,
                        "req-bad-tpl", null, null, null,
                        StrictJson.obj().put("name", "非法模板").put("template", "UNKNOWN_TPL"));
                assertThat(badRes.statusCode()).isEqualTo(400);
                assertThat(StrictJson.MAPPER.readTree(badRes.body()).path("error").path("code").asText())
                        .isEqualTo("INVALID_INPUT");
                assertThat(getJson(client, base + "/sim/v2/scenes", runId).path("items")).hasSize(beforeCount);

                // Expected counts (devices, peers, recipes, demo) for every built-in template
                record Spec(int devices, int peers, int recipes, boolean demo) {}
                Map<String, Spec> specs = new LinkedHashMap<>();
                specs.put("EMPTY", new Spec(0, 0, 0, false));
                specs.put("DEMO", new Spec(1, 2, 0, true));
                specs.put("GB28181", new Spec(1, 1, 0, false));
                specs.put("ONVIF", new Spec(1, 1, 0, false));
                specs.put("DUAL", new Spec(1, 2, 0, false));
                specs.put("NVR", new Spec(2, 2, 0, false));
                specs.put("CASCADE", new Spec(1, 2, 0, false));
                specs.put("MOBILE", new Spec(1, 2, 0, false));
                specs.put("ALARM", new Spec(1, 2, 0, false));
                specs.put("FAULT", new Spec(1, 2, 0, false));
                specs.put("LOAD", new Spec(0, 1, 2, false));
                assertThat(specs.keySet()).containsExactlyInAnyOrderElementsOf(oasTemplates);

                Map<String, String> createdIds = new LinkedHashMap<>();
                for (var entry : specs.entrySet()) {
                    String tpl = entry.getKey();
                    Spec spec = entry.getValue();
                    String sceneId = createSceneHttp(client, base, runId, validator, catalog,
                            "模板-" + tpl, tpl, "req-tpl-" + tpl);
                    createdIds.put(tpl, sceneId);

                    ObjectNode sc = (ObjectNode) getJson(client, base + "/sim/v2/scenes/" + sceneId, runId);
                    assertThat(validator.validate(catalog.schema("DS2Scene"), sc)).as("DS2Scene %s", tpl).isEmpty();
                    assertThat(sc.path("state").asText()).as("%s initial state", tpl).isEqualTo("STOPPED");
                    assertThat(sc.path("autoStart").asBoolean()).as("%s autoStart", tpl).isFalse();
                    assertThat(sc.path("demo").asBoolean()).as("%s demo", tpl).isEqualTo(spec.demo());
                    assertThat(sc.path("deviceCount").asInt()).as("%s deviceCount", tpl).isEqualTo(spec.devices());
                    assertThat(sc.path("peerCount").asInt()).as("%s peerCount", tpl).isEqualTo(spec.peers());

                    JsonNode devs = getJson(client, base + "/sim/v2/scenes/" + sceneId + "/devices", runId).path("items");
                    JsonNode prs = peerDetails(client, base, sceneId, runId, validator, catalog);
                    JsonNode recs = getJson(client, base + "/sim/v2/scenes/" + sceneId + "/recipes", runId).path("items");
                    JsonNode tasks = getJson(client, base + "/sim/v2/tasks?sceneId=" + sceneId, runId).path("items");
                    assertThat(devs).hasSize(spec.devices());
                    assertThat(prs).hasSize(spec.peers());
                    assertThat(recs).hasSize(spec.recipes());
                    assertThat(tasks).as("%s must not start tasks on creation", tpl).isEmpty();

                    for (JsonNode d : devs) {
                        assertThat(validator.validate(catalog.schema("DS2Device"), d)).as("DS2Device %s", tpl).isEmpty();
                        assertThat(d.path("status").path("power").asText()).as("%s device stopped", tpl).isEqualTo("OFF");
                        assertThat(d.path("saved").path("autoStart").asBoolean()).isFalse();
                    }
                    for (JsonNode p : prs) {
                        assertThat(validator.validate(catalog.schema("DS2Peer"), p)).as("DS2Peer %s", tpl).isEmpty();
                        assertThat(p.path("status").path("state").asText()).as("%s peer stopped", tpl).isEqualTo("STOPPED");
                        assertThat(p.path("saved").path("autoStart").asBoolean()).isFalse();
                    }
                    for (JsonNode r : recs) {
                        assertThat(validator.validate(catalog.schema("DS2SavedRecipe"), r)).as("DS2SavedRecipe %s", tpl).isEmpty();
                    }

                    // Template-specific semantic assertions
                    switch (tpl) {
                        case "GB28181" -> {
                            assertThat(texts(devs.get(0).path("saved").path("protocols"))).containsExactly("GB28181");
                            assertThat(devs.get(0).path("saved").path("uppers")).hasSize(1);
                            assertThat(devs.get(0).path("saved").path("identity").has("gbId")).isTrue();
                            assertThat(devs.get(0).path("saved").path("identity").has("onvifUuid")).isFalse();
                            assertThat(prs.get(0).path("saved").path("role").asText()).isEqualTo("GB_UPPER");
                        }
                        case "ONVIF" -> {
                            assertThat(texts(devs.get(0).path("saved").path("protocols"))).containsExactly("ONVIF");
                            assertThat(devs.get(0).path("saved").path("uppers")).isEmpty();
                            assertThat(devs.get(0).path("saved").path("identity").has("onvifUuid")).isTrue();
                            assertThat(devs.get(0).path("saved").path("identity").has("gbId")).isFalse();
                            assertThat(prs.get(0).path("saved").path("role").asText()).isEqualTo("ONVIF_CLIENT");
                        }
                        case "DUAL", "DEMO" -> {
                            assertThat(texts(devs.get(0).path("saved").path("protocols"))).containsExactlyInAnyOrder("GB28181", "ONVIF");
                            assertThat(devs.get(0).path("saved").path("uppers")).hasSize(1);
                            assertThat(devs.get(0).path("saved").path("identity").has("gbId")).isTrue();
                            assertThat(devs.get(0).path("saved").path("identity").has("onvifUuid")).isTrue();
                            assertThat(peerRoles(prs)).containsExactlyInAnyOrder("GB_UPPER", "ONVIF_CLIENT");
                            if ("DEMO".equals(tpl)) {
                                assertThat(devs.get(0).path("saved").path("channels").get(0).path("capabilities"))
                                        .anySatisfy(c -> assertThat(c.asText()).isEqualTo("PTZ"));
                            }
                        }
                        case "NVR" -> {
                            JsonNode ipc = findDeviceByKind(devs, "IPC");
                            JsonNode nvr = findDeviceByKind(devs, "NVR");
                            assertThat(ipc).isNotNull();
                            assertThat(nvr).isNotNull();
                            String ipcId = ipc.path("status").path("deviceId").asText();
                            assertThat(texts(nvr.path("saved").path("protocols"))).containsExactlyInAnyOrder("GB28181", "ONVIF");
                            JsonNode chs = nvr.path("saved").path("channels");
                            assertThat(chs).hasSize(4);
                            assertThat(chs.get(0).path("source").path("type").asText()).isEqualTo("BUILTIN");
                            assertThat(chs.get(1).path("source").path("type").asText()).isEqualTo("IPC");
                            assertThat(chs.get(1).path("source").path("ipcId").asText()).isEqualTo(ipcId);
                            assertThat(chs.get(1).path("source").path("access").asText()).isEqualTo("DIRECT");
                            assertThat(chs.get(2).path("source").path("type").asText()).isEqualTo("IPC");
                            assertThat(chs.get(2).path("source").path("ipcId").asText()).isEqualTo(ipcId);
                            assertThat(chs.get(2).path("source").path("access").asText()).isEqualTo("ONVIF_RTSP");
                            assertThat(chs.get(3).path("source").path("type").asText()).isEqualTo("BUILTIN");
                            assertThat(peerRoles(prs)).containsExactlyInAnyOrder("GB_UPPER", "ONVIF_CLIENT");
                        }
                        case "CASCADE" -> {
                            JsonNode upper = findPeerByRole(prs, "GB_UPPER");
                            JsonNode lower = findPeerByRole(prs, "GB_LOWER");
                            assertThat(upper).isNotNull();
                            assertThat(lower).isNotNull();
                            String upperId = upper.path("status").path("peerId").asText();
                            String ipcId = devs.get(0).path("status").path("deviceId").asText();
                            assertThat(devs.get(0).path("saved").path("uppers")).isEmpty();
                            assertThat(lower.path("saved").path("uppers")).hasSize(1);
                            assertThat(lower.path("saved").path("uppers").get(0).path("peerId").asText()).isEqualTo(upperId);
                            assertThat(lower.path("saved").path("sharedSources")).hasSize(1);
                            assertThat(lower.path("saved").path("sharedSources").get(0).path("deviceId").asText()).isEqualTo(ipcId);
                        }
                        case "MOBILE" -> {
                            assertThat(devs.get(0).path("saved").path("track").path("mode").asText()).isEqualTo("ROUTE");
                            assertThat(devs.get(0).path("saved").path("track").path("points")).hasSizeGreaterThanOrEqualTo(2);
                            assertThat(peerRoles(prs)).containsExactlyInAnyOrder("GB_UPPER", "ONVIF_CLIENT");
                        }
                        case "ALARM" -> {
                            assertThat(devs.get(0).path("saved").path("alarmRules")).hasSizeGreaterThanOrEqualTo(2);
                            assertThat(peerRoles(prs)).containsExactlyInAnyOrder("GB_UPPER", "ONVIF_CLIENT");
                        }
                        case "FAULT" -> {
                            assertThat(devs.get(0).path("saved").path("faultRules")).hasSizeGreaterThanOrEqualTo(2);
                            assertThat(peerRoles(prs)).containsExactlyInAnyOrder("GB_UPPER", "ONVIF_CLIENT");
                        }
                        case "LOAD" -> {
                            assertThat(peerRoles(prs)).containsExactly("GB_UPPER");
                            List<String> recipeTypes = new ArrayList<>();
                            for (JsonNode r : recs) recipeTypes.add(r.path("recipe").path("type").asText());
                            assertThat(recipeTypes).containsExactlyInAnyOrder("GENERATION", "PRESSURE");
                            String upperId = prs.get(0).path("status").path("peerId").asText();
                            for (JsonNode r : recs) {
                                if ("PRESSURE".equals(r.path("recipe").path("type").asText())) {
                                    assertThat(r.path("recipe").path("pressure").path("peerId").asText()).isEqualTo(upperId);
                                }
                            }
                        }
                    }
                }

                // 2. Real loopback START -> verify running -> STOP on DUAL, NVR, CASCADE, LOAD
                for (String tpl : List.of("DUAL", "NVR", "CASCADE", "LOAD")) {
                    String sid = createdIds.get(tpl);
                    runSceneHttp(client, base, runId, sid, 1L, "START", "req-start-" + tpl);
                    JsonNode running = getJson(client, base + "/sim/v2/scenes/" + sid, runId);
                    assertThat(running.path("state").asText()).as("%s running", tpl).isEqualTo("RUNNING");
                    if ("DUAL".equals(tpl)) {
                        JsonNode d = getJson(client, base + "/sim/v2/scenes/" + sid + "/devices", runId).path("items").get(0);
                        assertThat(d.path("status").path("power").asText()).isEqualTo("ON");
                        assertThat(d.path("status").path("gb").asText()).isEqualTo("READY");
                        assertThat(d.path("status").path("onvif").asText()).isEqualTo("READY");
                        assertThat(d.path("status").path("bindings")).hasSize(1);
                    }
                    if ("NVR".equals(tpl)) {
                        JsonNode nvr = findDeviceByKind(getJson(client, base + "/sim/v2/scenes/" + sid + "/devices", runId).path("items"), "NVR");
                        assertThat(nvr.path("status").path("power").asText()).isEqualTo("ON");
                        assertThat(nvr.path("status").path("channels").get(1).path("online").asBoolean()).as("NVR C2 DIRECT").isTrue();
                    }
                    runSceneHttp(client, base, runId, sid, 1L, "STOP", "req-stop-" + tpl);
                    assertThat(getJson(client, base + "/sim/v2/scenes/" + sid, runId).path("state").asText()).isEqualTo("STOPPED");
                }

                // 3. copyScene(REALLOCATE) remaps peer/IPC/sharedSources references and copies LOAD recipes
                for (String tpl : List.of("DUAL", "NVR", "CASCADE", "LOAD")) {
                    String srcId = createdIds.get(tpl);
                    String copyId = copySceneHttp(client, base, runId, srcId, 1L, "副本-" + tpl, "req-cp-" + tpl);
                    JsonNode copySc = getJson(client, base + "/sim/v2/scenes/" + copyId, runId);
                    assertThat(copySc.path("state").asText()).isEqualTo("STOPPED");
                    assertThat(copySc.path("autoStart").asBoolean()).isFalse();
                    assertThat(copySc.path("deviceCount").asInt()).isEqualTo(specs.get(tpl).devices());
                    assertThat(copySc.path("peerCount").asInt()).isEqualTo(specs.get(tpl).peers());
                    JsonNode srcDevs = getJson(client, base + "/sim/v2/scenes/" + srcId + "/devices", runId).path("items");
                    JsonNode copyDevs = getJson(client, base + "/sim/v2/scenes/" + copyId + "/devices", runId).path("items");
                    JsonNode copyPrs = peerDetails(client, base, copyId, runId, validator, catalog);
                    Set<String> copyDevIds = new HashSet<>();
                    copyDevs.forEach(d -> copyDevIds.add(d.path("status").path("deviceId").asText()));
                    Set<String> copyPeerIds = new HashSet<>();
                    copyPrs.forEach(p -> copyPeerIds.add(p.path("status").path("peerId").asText()));
                    if ("NVR".equals(tpl)) {
                        String oldIpc = findDeviceByKind(srcDevs, "IPC").path("status").path("deviceId").asText();
                        JsonNode newNvr = findDeviceByKind(copyDevs, "NVR");
                        String linkedIpc = newNvr.path("saved").path("channels").get(1).path("source").path("ipcId").asText();
                        assertThat(linkedIpc).isNotEqualTo(oldIpc);
                        assertThat(copyDevIds).contains(linkedIpc);
                    }
                    if ("CASCADE".equals(tpl)) {
                        JsonNode lower = findPeerByRole(copyPrs, "GB_LOWER");
                        assertThat(copyPeerIds).contains(lower.path("saved").path("uppers").get(0).path("peerId").asText());
                        assertThat(copyDevIds).contains(lower.path("saved").path("sharedSources").get(0).path("deviceId").asText());
                    }
                    if ("LOAD".equals(tpl)) {
                        assertThat(getJson(client, base + "/sim/v2/scenes/" + copyId + "/recipes", runId).path("items")).hasSize(2);
                    }
                }
            }
        }

        // 4. Reload from disk preserves provisioned devices, peers, and recipes in STOPPED state
        try (V2Application reopened = V2Application.withLoopbackAdapters(
                dir.resolve("v2"), "run-tpl-2", TOKEN, PAGE_TOKEN, false, cfg)) {
            List<ObjectNode> all = reopened.scenes().listScenes(null, null, "模板-DUAL");
            assertThat(all).hasSize(1);
            assertThat(all.get(0).path("deviceCount").asInt()).isEqualTo(1);
            assertThat(all.get(0).path("peerCount").asInt()).isEqualTo(2);
            assertThat(all.get(0).path("state").asText()).isEqualTo("STOPPED");
        }
    }

    @Test
    void restartWithExistingDevicesAdvancesIdentityAllocatorAndCreatesDualWithoutCollision(@TempDir Path dir) throws Exception {
        OpenApiCatalog catalog = OpenApiCatalog.load();
        OpenApiSchemaValidator validator = new OpenApiSchemaValidator(catalog);
        Properties cfg = new Properties();
        cfg.setProperty("v2.adapters", "loopback");
        Path stateDir = dir.resolve("v2");

        Set<String> preRestartSerials = new HashSet<>();
        Set<String> preRestartGbIds = new HashSet<>();
        Set<String> preRestartChGbIds = new HashSet<>();
        String firstDeviceSerial;

        // 1. Seed existing scenes & devices matching live 18090 layout (S2/D1 .. S6/D4)
        try (V2Application app1 = V2Application.withLoopbackAdapters(
                stateDir, "run-pre-restart", TOKEN, PAGE_TOKEN, false, cfg)) {
            HttpClient client = HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY).build();
            try (var mgr = new DeviceManager(new Properties(), dir.resolve("dm1"), false);
                 var server = new ControlServer(mgr, 0, TOKEN, false, app1.httpHandler())) {
                String base = "http://127.0.0.1:" + server.port();
                for (String proto : List.of("GB28181", "ONVIF", "GB28181", "ONVIF")) {
                    HttpResponse<String> r = sendJson(client, "POST", base + "/sim/v2/experiences", "run-pre-restart",
                            "req-exp-" + UUID.randomUUID(), null, null, null,
                            StrictJson.obj().put("protocol", proto));
                    assertThat(r.statusCode()).isEqualTo(202);
                    ObjectNode op = awaitOpHttp(client, base, "run-pre-restart",
                            StrictJson.MAPPER.readTree(r.body()).path("operationId").asText());
                    assertThat(op.path("state").asText()).isEqualTo("SUCCEEDED");
                    JsonNode dev = getJson(client, base + "/sim/v2/scenes/" + op.path("sceneId").asText() + "/devices",
                            "run-pre-restart").path("items").get(0);
                    preRestartSerials.add(dev.path("saved").path("identity").path("serial").asText());
                    preRestartGbIds.add(dev.path("saved").path("identity").path("gbId").asText());
                    dev.path("saved").path("channels").forEach(ch -> preRestartChGbIds.add(ch.path("gbId").asText()));
                }
                firstDeviceSerial = preRestartSerials.stream().sorted().findFirst().orElseThrow();
                assertThat(firstDeviceSerial).isEqualTo("DS-IPC-000101");
            }
        }

        // 2. Restart V2Application on the exact same directory with a new runId
        try (V2Application app2 = V2Application.withLoopbackAdapters(
                stateDir, "run-post-restart", TOKEN, PAGE_TOKEN, false, cfg)) {
            HttpClient client = HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY).build();
            try (var mgr = new DeviceManager(new Properties(), dir.resolve("dm2"), false);
                 var server = new ControlServer(mgr, 0, TOKEN, false, app2.httpHandler())) {
                String base = "http://127.0.0.1:" + server.port();

                // Creating DUAL ("Skydive验收双协议1225") must succeed with disjoint identities
                String dualId = createSceneHttp(client, base, "run-post-restart", validator, catalog,
                        "Skydive验收双协议1225", "DUAL", "req-skydive-dual");
                JsonNode dualScene = getJson(client, base + "/sim/v2/scenes/" + dualId, "run-post-restart");
                assertThat(dualScene.path("state").asText()).isEqualTo("STOPPED");
                assertThat(dualScene.path("autoStart").asBoolean()).isFalse();
                assertThat(dualScene.path("deviceCount").asInt()).isEqualTo(1);
                assertThat(dualScene.path("peerCount").asInt()).isEqualTo(2);

                JsonNode dualDev = getJson(client, base + "/sim/v2/scenes/" + dualId + "/devices",
                        "run-post-restart").path("items").get(0);
                assertThat(validator.validate(catalog.schema("DS2Device"), dualDev)).isEmpty();
                assertThat(preRestartSerials).doesNotContain(dualDev.path("saved").path("identity").path("serial").asText());
                assertThat(preRestartGbIds).doesNotContain(dualDev.path("saved").path("identity").path("gbId").asText());
                dualDev.path("saved").path("channels").forEach(ch ->
                        assertThat(preRestartChGbIds).doesNotContain(ch.path("gbId").asText()));

                // Follow-up NVR & copyScene(REALLOCATE) also avoid all existing identities
                String nvrId = createSceneHttp(client, base, "run-post-restart", validator, catalog,
                        "重启后NVR", "NVR", "req-post-nvr");
                assertThat(getJson(client, base + "/sim/v2/scenes/" + nvrId, "run-post-restart")
                        .path("deviceCount").asInt()).isEqualTo(2);
                String copiedId = copySceneHttp(client, base, "run-post-restart", dualId, 1L,
                        "重启后副本", "req-post-copy");
                assertThat(getJson(client, base + "/sim/v2/scenes/" + copiedId, "run-post-restart")
                        .path("deviceCount").asInt()).isEqualTo(1);

                // Explicit duplicate serial override MUST still be rejected (no silent reassignment)
                ObjectNode dupDevBody = StrictJson.obj().put("templateId", "fixed").put("startNow", false);
                dupDevBody.putObject("overrides").putObject("identity").put("serial", firstDeviceSerial);
                HttpResponse<String> dupPlanRes = sendJson(client, "POST",
                        base + "/sim/v2/scenes/" + dualId + "/devices", "run-post-restart",
                        "req-dup-serial-p", null, "PREVIEW", null, dupDevBody);
                assertThat(dupPlanRes.statusCode()).isEqualTo(200);
                JsonNode dupPlan = StrictJson.MAPPER.readTree(dupPlanRes.body());
                assertThat(dupPlan.path("executable").asBoolean()).isFalse();
                assertThat(dupPlan.path("issues").toString()).contains(firstDeviceSerial);

                // Channel conflict mid-create must release the device's freshly claimed identity (no leak)
                String existingChGbId = preRestartChGbIds.iterator().next();
                ObjectNode badChBody = StrictJson.obj().put("templateId", "fixed").put("startNow", false);
                badChBody.putObject("overrides").putArray("channels")
                        .add(StrictJson.obj()
                                .put("channelId", "C1")
                                .put("name", "冲突通道")
                                .put("enabled", true)
                                .put("gbId", existingChGbId)
                                .set("source", StrictJson.obj().put("type", "BUILTIN")));
                int devBefore = app2.devices().countDevices(dualId);
                assertThat(org.assertj.core.api.Assertions.catchThrowable(
                        () -> app2.devices().createDeviceDirectly(dualId, badChBody, null)))
                        .isInstanceOf(V2Exception.class);
                assertThat(app2.devices().countDevices(dualId)).isEqualTo(devBefore);
                // Verify failed device leaked neither disk file nor identity reservation
                assertThat(getJson(client, base + "/sim/v2/scenes/" + dualId + "/devices",
                        "run-post-restart").path("items")).hasSize(devBefore);
                // Subsequent normal device creation must still succeed cleanly
                String okDevId = app2.devices().createDeviceDirectly(dualId,
                        StrictJson.obj().put("templateId", "fixed").put("startNow", false), null);
                assertThat(okDevId).isNotBlank();
            }
        }
    }

    @Test
    void identityAllocatorSkipsAutoCollisionsAfterReloadWhileRejectingExplicitConflicts() {
        var ids = new io.github.lunasaw.devicesimulator.v2.runtime.IdentityAllocator();
        // Simulate reloaded D1 with auto-pattern serial 101 and manually assigned serial 102
        ids.claimExisting(StrictJson.obj().put("serial", "DS-IPC-000101").put("mac", "02:00:00:00:00:65")
                .put("gbId", "34020000001320000101"), List.of("34020000001310000102"), "D1");
        ids.claimExisting(StrictJson.obj().put("serial", "DS-IPC-000102").put("mac", "02:00:00:00:00:66")
                .put("gbId", "34020000001320000102"), List.of("34020000001310000103"), "D6");
        // Also simulate an explicit high serial outside 7-digit range (must not wrap/poison counter)
        ids.claimExisting(StrictJson.obj().put("serial", "DS-IPC-999999999"), List.of(), "D99");

        ObjectNode next = ids.allocate("IPC", true, true, null, "D7");
        assertThat(next.path("serial").asText()).isEqualTo("DS-IPC-000104");
        assertThat(next.path("gbId").asText()).isEqualTo("34020000001320000104");
        String ch = ids.allocateChannelGbId(null, "D7");
        assertThat(ch).isEqualTo("34020000001310000105");

        // Explicit conflict MUST still throw RESOURCE_CONFLICT
        org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                ids.allocate("IPC", true, false, StrictJson.obj().put("serial", "DS-IPC-000101"), "D8"))
                .isInstanceOf(V2Exception.class)
                .extracting("httpStatus", "code").containsExactly(409, "RESOURCE_CONFLICT");

        // clearAll resets counter cleanly for backup restore reload
        ids.clearAll();
        ObjectNode afterClear = ids.allocate("IPC", true, false, null, "D1");
        assertThat(afterClear.path("serial").asText()).isEqualTo("DS-IPC-000101");
    }

    @Test
    void failedTemplateProvisioningRollsBackSceneRecord(@TempDir Path dir) throws Exception {
        var store = new io.github.lunasaw.devicesimulator.v2.store.V2FileStore(dir);
        var rt = new io.github.lunasaw.devicesimulator.v2.runtime.InstanceRuntime(store, "run-rb", new Properties());
        var plans = new io.github.lunasaw.devicesimulator.v2.engine.PlanEngine("run-rb");
        var settings = new io.github.lunasaw.devicesimulator.v2.runtime.SettingsService(store, rt, plans, c -> {});
        var files = new io.github.lunasaw.devicesimulator.v2.store.StagedFileStore(store);
        SceneService scenes = new SceneService(store, rt, plans, settings, files);
        scenes.setHooks(new SceneService.SceneHooks() {
            @Override public int deviceCount(String s) { return 0; }
            @Override public int runningDeviceCount(String s) { return 0; }
            @Override public int peerCount(String s) { return 0; }
            @Override public List<String> activeSessions(String s) { return List.of(); }
            @Override public List<ObjectNode> previewStartIssues(String s) { return List.of(); }
            @Override public void startSceneObjects(String s) {}
            @Override public void stopSceneObjects(String s) {}
            @Override public void deleteSceneObjects(String s) {}
            @Override public void copySceneObjects(String src, String dst, String mode) {}
            @Override public void importSceneObjects(String dst, ObjectNode doc, String mode) {}
            @Override public Map<String, String> provisionDemoObjects(String s, String p, String v) { return Map.of(); }
            @Override public List<ObjectNode> resolveCandidates(String k, String n, String s) { return List.of(); }
            @Override public void provisionTemplateObjects(String sceneId, String template) {
                throw V2Exception.persistFailed("模拟模板初始化失败");
            }
        });

        try (var ops = new io.github.lunasaw.devicesimulator.v2.engine.OperationEngine(store, rt.instanceId(), rt.runId())) {
            int before = scenes.listScenes(null, null, null).size();
            ObjectNode rcpt = scenes.createScene(ops, "req-rb", "fp-rb", "回滚测试", "DUAL");
            ObjectNode op = ops.awaitTerminal(rcpt.path("operationId").asText(), 3000);
            assertThat(op.path("state").asText()).isEqualTo("FAILED");
            assertThat(scenes.listScenes(null, null, null)).hasSize(before);
            // Verify no orphan scene directory remains on disk (S2 rolled back completely)
            assertThat(java.nio.file.Files.exists(dir.resolve("scenes").resolve("S2"))).isFalse();
        }
    }

    @Test
    void failedDualTemplateInsideFullV2AppRollsBackPeersAndSceneDir(@TempDir Path dir) throws Exception {
        Properties cfg = new Properties();
        cfg.setProperty("v2.adapters", "loopback");
        Path stateDir = dir.resolve("v2");
        try (V2Application app = V2Application.withLoopbackAdapters(
                stateDir, "run-full-rb", TOKEN, PAGE_TOKEN, false, cfg)) {
            int beforeScenes = app.scenes().listScenes(null, null, null).size();
            // Exhaust S2's automatic identity range via an invalid explicit override? Simulate via hooks failure
            // using a conflicting channel code pre-claimed isn't enough because auto skips collisions — instead
            // verify the full deleteSceneObjects path removes created peers + scene directory on rollback.
            String sid = "S2";
            app.scenes().setHooks(new SceneService.SceneHooks() {
                @Override public int deviceCount(String s) { return app.devices().countDevices(s); }
                @Override public int runningDeviceCount(String s) { return app.devices().countRunningDevices(s); }
                @Override public int peerCount(String s) { return app.peers().countPeers(s); }
                @Override public List<String> activeSessions(String s) { return List.of(); }
                @Override public List<ObjectNode> previewStartIssues(String s) { return List.of(); }
                @Override public void startSceneObjects(String s) {}
                @Override public void stopSceneObjects(String s) {}
                @Override public void deleteSceneObjects(String s) {
                    app.devices().deleteSceneDevices(s);
                    app.peers().deleteScenePeers(s);
                }
                @Override public void copySceneObjects(String src, String dst, String mode) {}
                @Override public void importSceneObjects(String dst, ObjectNode doc, String mode) {}
                @Override public Map<String, String> provisionDemoObjects(String s, String p, String v) { return Map.of(); }
                @Override public void provisionTemplateObjects(String sceneId, String template) {
                    app.peers().createPeerDirectly(sceneId, StrictJson.obj()
                            .put("name", "临时上级").put("source", "LOCAL").put("role", "GB_UPPER").put("autoStart", false), false);
                    app.devices().createDeviceDirectly(sceneId, StrictJson.obj()
                            .put("name", "临时设备").put("templateId", "fixed").put("startNow", false), null);
                    throw V2Exception.resourceConflict("模拟第二台设备冲突", "/overrides/identity/serial", null);
                }
                @Override public List<ObjectNode> resolveCandidates(String k, String n, String s) { return List.of(); }
            });
            ObjectNode rcpt = app.scenes().createScene(app.operations(), "req-frb", "fp-frb", "全链路回滚测试", "NVR");
            ObjectNode op = app.operations().awaitTerminal(rcpt.path("operationId").asText(), 3000);
            assertThat(op.path("state").asText()).isEqualTo("FAILED");
            assertThat(op.path("effect").asText()).isEqualTo("NONE");
            assertThat(app.scenes().listScenes(null, null, null)).hasSize(beforeScenes);
            assertThat(app.scenes().exists(sid)).isFalse();
            assertThat(app.devices().countDevices(sid)).isZero();
            assertThat(app.peers().countPeers(sid)).isZero();
            assertThat(java.nio.file.Files.exists(stateDir.resolve("scenes").resolve(sid))).isFalse();
        }
    }

    private static String createSceneHttp(HttpClient client, String base, String runId,
                                          OpenApiSchemaValidator validator, OpenApiCatalog catalog,
                                          String name, String template, String reqId) throws Exception {
        HttpResponse<String> res = sendJson(client, "POST", base + "/sim/v2/scenes", runId,
                reqId, null, null, null,
                StrictJson.obj().put("name", name).put("template", template));
        assertThat(res.statusCode()).as("createScene %s -> %s", template, res.body()).isEqualTo(202);
        String opId = StrictJson.MAPPER.readTree(res.body()).path("operationId").asText();
        ObjectNode op = awaitOpHttp(client, base, runId, opId);
        assertThat(validator.validate(catalog.schema("DS2Operation"), op)).isEmpty();
        assertThat(op.path("state").asText()).as("createScene op %s -> %s", template, op).isEqualTo("SUCCEEDED");
        return op.path("sceneId").asText();
    }

    private static void runSceneHttp(HttpClient client, String base, String runId,
                                     String sceneId, long revision, String action, String reqPrefix) throws Exception {
        ObjectNode body = StrictJson.obj().put("action", action);
        HttpResponse<String> pRes = sendJson(client, "POST", base + "/sim/v2/scenes/" + sceneId + "/lifecycle",
                runId, reqPrefix + "-p", revision, "PREVIEW", null, body);
        assertThat(pRes.statusCode()).as("preview runScene %s %s -> %s", sceneId, action, pRes.body()).isEqualTo(200);
        JsonNode plan = StrictJson.MAPPER.readTree(pRes.body());
        assertThat(plan.path("executable").asBoolean()).as("plan executable %s", plan).isTrue();
        HttpResponse<String> eRes = sendJson(client, "POST", base + "/sim/v2/scenes/" + sceneId + "/lifecycle",
                runId, reqPrefix + "-e", revision, "EXECUTE", plan.path("planId").asText(), body);
        assertThat(eRes.statusCode()).as("exec runScene %s %s -> %s", sceneId, action, eRes.body()).isEqualTo(202);
        ObjectNode op = awaitOpHttp(client, base, runId, StrictJson.MAPPER.readTree(eRes.body()).path("operationId").asText());
        assertThat(op.path("state").asText()).as("runScene op %s -> %s", action, op).isEqualTo("SUCCEEDED");
    }

    private static String copySceneHttp(HttpClient client, String base, String runId,
                                        String sceneId, long revision, String name, String reqPrefix) throws Exception {
        ObjectNode body = StrictJson.obj().put("name", name).put("identity", "REALLOCATE");
        HttpResponse<String> pRes = sendJson(client, "POST", base + "/sim/v2/scenes/" + sceneId + "/copies",
                runId, reqPrefix + "-p", revision, "PREVIEW", null, body);
        assertThat(pRes.statusCode()).as("preview copyScene -> %s", pRes.body()).isEqualTo(200);
        String planId = StrictJson.MAPPER.readTree(pRes.body()).path("planId").asText();
        HttpResponse<String> eRes = sendJson(client, "POST", base + "/sim/v2/scenes/" + sceneId + "/copies",
                runId, reqPrefix + "-e", revision, "EXECUTE", planId, body);
        assertThat(eRes.statusCode()).as("exec copyScene -> %s", eRes.body()).isEqualTo(202);
        ObjectNode op = awaitOpHttp(client, base, runId, StrictJson.MAPPER.readTree(eRes.body()).path("operationId").asText());
        assertThat(op.path("state").asText()).as("copyScene op -> %s", op).isEqualTo("SUCCEEDED");
        return op.path("sceneId").asText();
    }

    private static ObjectNode awaitOpHttp(HttpClient client, String base, String runId, String opId) throws Exception {
        long deadline = System.currentTimeMillis() + 10_000;
        while (System.currentTimeMillis() < deadline) {
            ObjectNode op = (ObjectNode) getJson(client, base + "/sim/v2/operations/" + opId, runId);
            String st = op.path("state").asText();
            if (Set.of("SUCCEEDED", "FAILED", "PARTIAL", "CANCELLED", "UNCONFIRMED").contains(st)) return op;
            Thread.sleep(30);
        }
        throw new AssertionError("Operation timed out: " + opId);
    }

    private static JsonNode getJson(HttpClient client, String url, String runId) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                .header("X-DS-Token", TOKEN)
                .header("X-DS-Run", runId)
                .GET().build();
        HttpResponse<String> res = client.send(req, HttpResponse.BodyHandlers.ofString());
        assertThat(res.statusCode()).as("GET %s -> %s", url, res.body()).isEqualTo(200);
        return StrictJson.MAPPER.readTree(res.body());
    }

    private static HttpResponse<String> sendJson(HttpClient client, String method, String url, String runId,
                                                 String reqId, Long revision, String mode, String planId,
                                                 ObjectNode body) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url))
                .header("X-DS-Token", TOKEN)
                .header("X-DS-Run", runId)
                .header("Idempotency-Key", reqId)
                .header("Content-Type", "application/json");
        if (revision != null) b.header("If-Match", "\"" + revision + "\"");
        if (mode != null) b.header("X-DS-Mode", mode);
        if (planId != null) b.header("X-DS-Plan", planId);
        b.method(method, HttpRequest.BodyPublishers.ofString(body.toString()));
        return client.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static List<String> texts(JsonNode arr) {
        List<String> out = new ArrayList<>();
        arr.forEach(n -> out.add(n.asText()));
        return out;
    }

    private static JsonNode peerDetails(HttpClient client, String base, String sceneId, String runId,
                                        OpenApiSchemaValidator validator, OpenApiCatalog catalog) throws Exception {
        String url = base + "/sim/v2/scenes/" + sceneId + "/peers";
        JsonNode page = getJson(client, url, runId);
        assertThat(validator.validate(catalog.schema("DS2PeersPage"), page)).isEmpty();
        var peers = StrictJson.arr();
        for (JsonNode status : page.required("items")) {
            JsonNode peer = getJson(client, url + "/" + status.required("peerId").asText(), runId);
            assertThat(peer.path("status")).isEqualTo(status);
            peers.add(peer);
        }
        return peers;
    }

    private static List<String> peerRoles(JsonNode peers) {
        List<String> out = new ArrayList<>();
        peers.forEach(p -> out.add(p.path("saved").path("role").asText()));
        return out;
    }

    private static JsonNode findDeviceByKind(JsonNode devs, String kind) {
        for (JsonNode d : devs) if (kind.equals(d.path("saved").path("kind").asText())) return d;
        return null;
    }

    private static JsonNode findPeerByRole(JsonNode peers, String role) {
        for (JsonNode p : peers) if (role.equals(p.path("saved").path("role").asText())) return p;
        return null;
    }
}
