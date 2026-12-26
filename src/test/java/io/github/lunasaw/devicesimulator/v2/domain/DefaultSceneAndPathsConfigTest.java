package io.github.lunasaw.devicesimulator.v2.domain;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.devicesimulator.v2.V2Application;
import io.github.lunasaw.devicesimulator.v2.http.StrictJson;
import io.github.lunasaw.devicesimulator.v2.store.V2FileStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

class DefaultSceneAndPathsConfigTest {

    private static final String RUN_ID = "run-default-scene";
    private static final String TOKEN = "token-default-scene";
    private static final String PAGE_TOKEN = "page-default-scene";

    @Test
    void loadsDefaultSceneFromPackagedResourceAndSupportsScenesDirSwitchAndBackup(@TempDir Path root) throws Exception {
        Path stateDir = root.resolve("state");
        Path customScenesDir = root.resolve("custom-scenes");
        Path secondScenesDir = root.resolve("second-scenes");

        // Ensure classpath resource exists in src/main/resources/v2/default-scene.json
        assertThat(SceneService.class.getResource(SceneService.DEFAULT_SCENE_RESOURCE)).isNotNull();

        AtomicReference<String> fixturePwdCallback = new AtomicReference<>("");
        Properties cfg = new Properties();
        try (V2Application app = new V2Application(stateDir, RUN_ID, TOKEN, PAGE_TOKEN, false, cfg)) {
            app.setNativeFixturePasswordFileListener(fixturePwdCallback::set);

            // 1. Fresh instance gets S1 seeded from packaged default-scene.json
            ObjectNode s1 = app.scenes().getScene("S1");
            assertThat(s1.path("name").asText()).isEqualTo("默认场景");
            assertThat(Files.isRegularFile(stateDir.resolve("v2/scenes/S1/scene.json"))).isTrue();

            // 2. Create another scene S2 in the initial directory
            ObjectNode createOp = app.operations().awaitTerminal(
                    app.scenes().createScene(app.operations(), "req-s2", "fp-s2", "自定义场景", "EMPTY")
                            .path("operationId").asText(), 3000);
            assertThat(createOp.path("state").asText()).isEqualTo("SUCCEEDED");
            String s2Id = createOp.path("sceneId").asText();
            assertThat(Files.isRegularFile(stateDir.resolve("v2/scenes").resolve(s2Id).resolve("scene.json"))).isTrue();

            // 3. Configure scenesDir + nativeFixturePasswordFile via SettingsService (apply=NOW)
            Path fakePwd = root.resolve("fixture.pass");
            Files.writeString(fakePwd, "synthetic-only-password\n");
            ObjectNode initialSettings = app.settings().getState();
            long rev = initialSettings.path("revision").asLong();
            ObjectNode nextCfg = (ObjectNode) initialSettings.path("saved").deepCopy();
            nextCfg.put("scenesDir", customScenesDir.toString());
            nextCfg.put("nativeFixturePasswordFile", fakePwd.toString());
            ObjectNode body = StrictJson.obj().set("config", nextCfg);
            body.put("apply", "NOW");

            ObjectNode plan = app.settings().previewConfigure(rev, body, "fp-set-dir");
            assertThat(plan.path("executable").asBoolean()).isTrue();
            ObjectNode done = app.operations().awaitTerminal(
                    app.settings().executeConfigure(app.operations(), "req-set-dir", "fp-set-dir", rev,
                            plan.path("planId").asText(), body).path("operationId").asText(), 3000);
            assertThat(done.path("state").asText()).isEqualTo("SUCCEEDED");

            // Existing scenes migrated to customScenesDir without losing S1/S2
            assertThat(app.store().scenesDir()).isEqualTo(customScenesDir.toAbsolutePath().normalize());
            assertThat(Files.isRegularFile(customScenesDir.resolve("S1/scene.json"))).isTrue();
            assertThat(Files.isRegularFile(customScenesDir.resolve(s2Id).resolve("scene.json"))).isTrue();
            assertThat(fixturePwdCallback.get()).isEqualTo(fakePwd.toString());

            // 4. New scene created after switch is written directly to customScenesDir
            ObjectNode createS3 = app.operations().awaitTerminal(
                    app.scenes().createScene(app.operations(), "req-s3", "fp-s3", "外置目录场景", "EMPTY")
                            .path("operationId").asText(), 3000);
            assertThat(createS3.path("state").asText()).isEqualTo("SUCCEEDED");
            String s3Id = createS3.path("sceneId").asText();
            assertThat(Files.isRegularFile(customScenesDir.resolve(s3Id).resolve("scene.json"))).isTrue();
            assertThat(Files.exists(stateDir.resolve("v2/scenes").resolve(s3Id))).isFalse();

            // 5. Switching to a pre-populated second directory loads that directory's scenes
            Files.createDirectories(secondScenesDir.resolve("S9"));
            Files.writeString(secondScenesDir.resolve("S9/scene.json"),
                    StrictJson.obj().put("sceneId", "S9").put("name", "已存在场景").put("revision", 1)
                            .put("autoStart", false).put("demo", false).put("state", "STOPPED")
                            .put("deviceCount", 0).put("peerCount", 0).toString());
            long rev2 = app.settings().revision();
            ObjectNode nextCfg2 = app.settings().activeSettings();
            nextCfg2.put("scenesDir", secondScenesDir.toString());
            ObjectNode body2 = StrictJson.obj().set("config", nextCfg2);
            body2.put("apply", "NOW");
            String plan2 = app.settings().previewConfigure(rev2, body2, "fp-set-dir-2").path("planId").asText();
            ObjectNode done2 = app.operations().awaitTerminal(
                    app.settings().executeConfigure(app.operations(), "req-set-dir-2", "fp-set-dir-2", rev2,
                            plan2, body2).path("operationId").asText(), 3000);
            assertThat(done2.path("state").asText()).isEqualTo("SUCCEEDED");
            assertThat(app.scenes().exists("S9")).isTrue();
            assertThat(app.scenes().exists(s3Id)).isFalse();
        }
    }

    @Test
    void expandsTildeInPathSettings() {
        String home = System.getProperty("user.home");
        assertThat(V2FileStore.expandPath("~/tmp/device-simulator/scenes"))
                .isEqualTo(Path.of(home, "tmp", "device-simulator", "scenes").normalize());
        assertThat(V2FileStore.expandPath("~"))
                .isEqualTo(Path.of(home).normalize());
    }

    @Test
    void usesDeploymentDefaultPathsOnFreshBoot(@TempDir Path root) {
        Path stateDir = root.resolve("state");
        Path defaultScenes = root.resolve("default-scenes");
        Path defaultPwd = root.resolve("fixture.pass");
        Properties cfg = new Properties();
        cfg.setProperty("v2.defaultScenesDir", defaultScenes.toString());
        cfg.setProperty("v2.defaultNativeFixturePasswordFile", defaultPwd.toString());
        try (V2Application app = new V2Application(stateDir, RUN_ID, TOKEN, PAGE_TOKEN, false, cfg)) {
            assertThat(app.store().scenesDir()).isEqualTo(defaultScenes.toAbsolutePath().normalize());
            assertThat(Files.isRegularFile(defaultScenes.resolve("S1/scene.json"))).isTrue();
            assertThat(app.settings().activeSettings().path("scenesDir").asText()).isEqualTo(defaultScenes.toString());
            assertThat(app.settings().activeSettings().path("nativeFixturePasswordFile").asText()).isEqualTo(defaultPwd.toString());
        }
    }
}
