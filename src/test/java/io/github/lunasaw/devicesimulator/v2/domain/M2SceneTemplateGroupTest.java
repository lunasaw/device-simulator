package io.github.lunasaw.devicesimulator.v2.domain;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.devicesimulator.v2.engine.OperationEngine;
import io.github.lunasaw.devicesimulator.v2.engine.PlanEngine;
import io.github.lunasaw.devicesimulator.v2.http.OpenApiCatalog;
import io.github.lunasaw.devicesimulator.v2.http.OpenApiSchemaValidator;
import io.github.lunasaw.devicesimulator.v2.http.StrictJson;
import io.github.lunasaw.devicesimulator.v2.http.V2Exception;
import io.github.lunasaw.devicesimulator.v2.runtime.*;
import io.github.lunasaw.devicesimulator.v2.store.StagedFileStore;
import io.github.lunasaw.devicesimulator.v2.store.V2FileStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class M2SceneTemplateGroupTest {

    @Test
    void identityAllocatorAndResourceRegistryEnforceUniquenessAndSharing(@TempDir Path dir) {
        V2FileStore store = new V2FileStore(dir);
        InstanceRuntime rt = new InstanceRuntime(store, "run-1", new Properties());
        PlanEngine plans = new PlanEngine("run-1");
        SettingsService settings = new SettingsService(store, rt, plans, c -> {});
        DeploymentPolicy policy = new DeploymentPolicy(new Properties());

        IdentityAllocator ids = new IdentityAllocator();
        ObjectNode id1 = ids.allocate("IPC", true, true, null, "owner-1");
        assertThat(id1.path("gbId").asText()).matches("[0-9]{20}");
        assertThat(id1.path("mac").asText()).matches("02:[0-9a-f]{2}(:[0-9a-f]{2}){4}");
        assertThat(id1.path("onvifUuid").asText()).startsWith("urn:uuid:");

        // Duplicate GB ID rejected with 409 RESOURCE_CONFLICT
        ObjectNode dupOverride = StrictJson.obj().put("gbId", id1.path("gbId").asText());
        assertThatThrownBy(() -> ids.allocate("IPC", true, false, dupOverride, "owner-2"))
                .isInstanceOf(V2Exception.class)
                .extracting("httpStatus", "code").containsExactly(409, "RESOURCE_CONFLICT");

        // Port registry: SHARED_IP conflict vs SHARED_LISTENER ref-counted release
        ResourceRegistry ports = new ResourceRegistry(settings, policy);
        ObjectNode ownerA = StrictJson.obj().put("kind", "DEVICE").put("id", "D1").put("sceneId", "S1");
        ObjectNode ownerB = StrictJson.obj().put("kind", "DEVICE").put("id", "D2").put("sceneId", "S1");
        int p1 = ports.reserve("127.0.0.1", 5064, "UDP", "SIP", false, null, ownerA);
        assertThat(p1).isEqualTo(5064);
        assertThatThrownBy(() -> ports.reserve("127.0.0.1", 5064, "UDP", "SIP", false, null, ownerB))
                .isInstanceOf(V2Exception.class)
                .extracting("httpStatus", "code").containsExactly(409, "RESOURCE_CONFLICT");

        int sp1 = ports.reserve("127.0.0.1", 8091, "TCP", "ONVIF_SOAP", true, "L-onvif", ownerA);
        int sp2 = ports.reserve("127.0.0.1", 8091, "TCP", "ONVIF_SOAP", true, "L-onvif", ownerB);
        assertThat(sp1).isEqualTo(8091).isEqualTo(sp2);
        ports.releaseOwner("D1");
        assertThat(ports.listPorts("127.0.0.1", 8091, "TCP")).hasSize(1);
        ports.releaseOwner("D2");
        assertThat(ports.listPorts("127.0.0.1", 8091, "TCP")).isEmpty();
    }

    @Test
    void sceneLifecycleCopyImportDemoTemplatesAndGroupsConformToSchema(@TempDir Path dir) throws Exception {
        OpenApiCatalog catalog = OpenApiCatalog.load();
        OpenApiSchemaValidator validator = new OpenApiSchemaValidator(catalog);
        V2FileStore store = new V2FileStore(dir);
        InstanceRuntime rt = new InstanceRuntime(store, "run-1", new Properties());
        PlanEngine plans = new PlanEngine("run-1");
        SettingsService settings = new SettingsService(store, rt, plans, c -> {});
        StagedFileStore files = new StagedFileStore(store);

        TemplateService templates = new TemplateService(store, rt, plans);
        SceneService scenes = new SceneService(store, rt, plans, settings, files);
        GroupService groups = new GroupService(store, rt, plans, scenes);

        try (OperationEngine ops = new OperationEngine(store, rt.instanceId(), rt.runId())) {
            // Default scene S1 exists and conforms to DS2Scene
            ObjectNode s1 = scenes.getScene("S1");
            assertThat(validator.validate(catalog.schema("DS2Scene"), s1)).isEmpty();

            // Built-in templates (6 device templates) are read-only
            assertThat(templates.list(null, null)).hasSizeGreaterThanOrEqualTo(6);
            assertThatThrownBy(() -> templates.editTemplate(ops, "req-bi", "fp-bi", "ptz", 1L,
                    StrictJson.obj().put("name", "hack").set("value", templates.getTemplate("ptz").path("value"))))
                    .isInstanceOf(V2Exception.class)
                    .extracting("httpStatus").isEqualTo(403);

            // Copy built-in template -> custom template editable
            ObjectNode copyTplRcpt = templates.copyTemplate(ops, "req-ctpl", "fp-ctpl", "ptz", 1L, "My PTZ");
            ObjectNode copyTplOp = ops.awaitTerminal(copyTplRcpt.path("operationId").asText(), 3000);
            assertThat(copyTplOp.path("state").asText()).isEqualTo("SUCCEEDED");
            String customTplId = copyTplOp.path("results").get(0).path("target").path("id").asText();
            assertThat(validator.validate(catalog.schema("DS2Template"), templates.getTemplate(customTplId))).isEmpty();

            // Create scene + editScene autoStart syncs with settings.autoStartSceneIds
            ObjectNode csRcpt = scenes.createScene(ops, "req-cs", "fp-cs", "LabScene", "GB28181");
            ObjectNode csOp = ops.awaitTerminal(csRcpt.path("operationId").asText(), 3000);
            String s2Id = csOp.path("sceneId").asText();
            ObjectNode esRcpt = scenes.editScene(ops, "req-es", "fp-es", s2Id, 1L, "LabSceneRenamed", true);
            ops.awaitTerminal(esRcpt.path("operationId").asText(), 3000);
            assertThat(settings.activeSettings().path("autoStartSceneIds")).anySatisfy(n -> assertThat(n.asText()).isEqualTo(s2Id));

            // Copy scene REALLOCATE -> stopped, autoStart=false
            ObjectNode copyBody = StrictJson.obj().put("name", "CopyS2").put("identity", "REALLOCATE");
            ObjectNode copyPlan = scenes.previewCopy(s2Id, 2L, copyBody, "fp-copy-s2");
            assertThat(copyPlan.path("executable").asBoolean()).isTrue();
            ObjectNode copyRcpt = scenes.executeCopy(ops, "req-copy-s2", "fp-copy-s2", s2Id, 2L,
                    copyPlan.path("planId").asText(), copyBody);
            ObjectNode copyOp = ops.awaitTerminal(copyRcpt.path("operationId").asText(), 3000);
            String copySceneId = copyOp.path("sceneId").asText();
            assertThat(scenes.getScene(copySceneId).path("state").asText()).isEqualTo("STOPPED");
            assertThat(scenes.getScene(copySceneId).path("autoStart").asBoolean()).isFalse();

            // Import scene via staged JSON file
            ObjectNode sceneDoc = StrictJson.obj().put("formatVersion", "2").put("name", "ImportedScene");
            sceneDoc.putArray("devices"); sceneDoc.putArray("peers"); sceneDoc.putArray("groups"); sceneDoc.putArray("recipes");
            byte[] docBytes = StrictJson.toBytes(sceneDoc);
            String stagedId = files.stage("SCENE", "JSON", StrictJson.sha256Hex(docBytes),
                    Base64.getEncoder().encodeToString(docBytes));
            ObjectNode impBody = StrictJson.obj().put("fileId", stagedId).put("name", "ImportedScene").put("identity", "REALLOCATE");
            ObjectNode impPlan = scenes.previewImport(impBody, "fp-imp");
            assertThat(impPlan.path("executable").asBoolean()).isTrue();
            ObjectNode impRcpt = scenes.executeImport(ops, "req-imp", "fp-imp", impPlan.path("planId").asText(), impBody);
            ObjectNode impOp = ops.awaitTerminal(impRcpt.path("operationId").asText(), 3000);
            assertThat(impOp.path("state").asText()).isEqualTo("SUCCEEDED");

            // Group rejects cross-scene device IDs
            assertThatThrownBy(() -> groups.createGroup(ops, "req-gbad", "fp-gbad", s2Id, "G1", List.of("D-nonexistent")))
                    .isInstanceOf(V2Exception.class)
                    .extracting("httpStatus", "code").containsExactly(422, "MISSING_REFERENCE");

            // Demo + resetDemo isolates long-term scenes
            ObjectNode demoRcpt = scenes.startDemo(ops, "req-demo", "fp-demo", "GB28181", "V-demo");
            ObjectNode demoOp = ops.awaitTerminal(demoRcpt.path("operationId").asText(), 3000);
            String demoSceneId = demoOp.path("sceneId").asText();
            assertThat(scenes.getScene(demoSceneId).path("demo").asBoolean()).isTrue();
            ObjectNode resetBody = StrictJson.obj().put("confirm", "RESET");
            ObjectNode resetPlan = scenes.previewResetDemo(demoSceneId, 1L, resetBody, "fp-rd");
            ObjectNode resetRcpt = scenes.executeResetDemo(ops, "req-rd", "fp-rd", demoSceneId, 1L,
                    resetPlan.path("planId").asText(), true, resetBody);
            ops.awaitTerminal(resetRcpt.path("operationId").asText(), 3000);
            assertThat(scenes.getScene(s2Id).path("name").asText()).isEqualTo("LabSceneRenamed");

            // Workspace conforms to DS2Workspace
            ObjectNode ws = scenes.workspace(s2Id, List.of(), List.of(), 0);
            assertThat(validator.validate(catalog.schema("DS2Workspace"), ws)).isEmpty();
        }
    }
}
