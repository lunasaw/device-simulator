package io.github.lunasaw.devicesimulator.v2.peer;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.devicesimulator.v2.adapter.DeviceProtocolGateway;
import io.github.lunasaw.devicesimulator.v2.adapter.PeerProtocolGateway;
import io.github.lunasaw.devicesimulator.v2.domain.*;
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

import java.nio.file.Path;
import java.util.List;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class M4PeerRelationTest {

    @Test
    void localAndExternalPeersLowerBindingsDiscoveryAndRelationsConformToSchema(@TempDir Path dir) throws Exception {
        OpenApiCatalog catalog = OpenApiCatalog.load();
        OpenApiSchemaValidator validator = new OpenApiSchemaValidator(catalog);
        V2FileStore store = new V2FileStore(dir);
        Properties props = new Properties();
        props.setProperty("gb.voglander.host", "127.0.0.1");
        props.setProperty("gb.voglander.port", "5060");
        props.setProperty("gb.voglander.diagnosticViewUrl", "https://voglander.local/diag");
        props.setProperty("gb.voglander.embedSupport", "SUPPORTED");

        InstanceRuntime rt = new InstanceRuntime(store, "run-1", props);
        PlanEngine plans = new PlanEngine("run-1");
        SettingsService settings = new SettingsService(store, rt, plans, c -> {});
        DeploymentPolicy policy = new DeploymentPolicy(props);
        StagedFileStore files = new StagedFileStore(store);
        IdentityAllocator ids = new IdentityAllocator();
        ResourceRegistry ports = new ResourceRegistry(settings, policy);
        TemplateService templates = new TemplateService(store, rt, plans);
        SceneService scenes = new SceneService(store, rt, plans, settings, files);
        GroupService groups = new GroupService(store, rt, plans, scenes);
        DeviceService devices = new DeviceService(store, rt, plans, settings, templates, scenes, groups, ids, ports,
                DeviceProtocolGateway.defaultLocalGateway());
        PeerService peers = new PeerService(store, rt, plans, settings, policy, scenes, devices, ports,
                PeerProtocolGateway.defaultLocalGateway());

        try (OperationEngine ops = new OperationEngine(store, rt.instanceId(), rt.runId())) {
            // 1. Create local GB_UPPER -> starts STOPPED, then START -> READY
            ObjectNode upCfg = StrictJson.obj().put("name", "本地上级").put("source", "LOCAL").put("role", "GB_UPPER");
            ObjectNode upOp = ops.awaitTerminal(peers.createPeer(ops, "req-p1", "fp-p1", "S1", upCfg).path("operationId").asText(), 3000);
            String upId = upOp.path("peerId").asText();
            ObjectNode upDoc = peers.getPeer("S1", upId);
            assertThat(validator.validate(catalog.schema("DS2Peer"), upDoc)).isEmpty();
            assertThat(upDoc.path("status").path("state").asText()).isEqualTo("STOPPED");

            ops.awaitTerminal(peers.peerPower(ops, "req-p1-on", "fp-p1-on", "S1", upId, "START").path("operationId").asText(), 3000);
            assertThat(peers.getPeer("S1", upId).path("status").path("state").asText()).isEqualTo("READY");

            // 2. Create EXTERNAL GB_UPPER -> peerPower rejected with 422 ROLE_MISMATCH
            ObjectNode extCfg = StrictJson.obj().put("name", "外部平台").put("source", "EXTERNAL")
                    .put("role", "GB_UPPER").put("targetRef", "voglander");
            ObjectNode extOp = ops.awaitTerminal(peers.createPeer(ops, "req-pext", "fp-pext", "S1", extCfg).path("operationId").asText(), 3000);
            String extId = extOp.path("peerId").asText();
            assertThatThrownBy(() -> peers.peerPower(ops, "req-pext-on", "fp-pext-on", "S1", extId, "START"))
                    .isInstanceOf(V2Exception.class)
                    .extracting("httpStatus", "code").containsExactly(422, "ROLE_MISMATCH");

            // 3. Create local GB_LOWER with upper binding -> lowerRegistration works
            ObjectNode loCfg = StrictJson.obj().put("name", "模拟下级").put("source", "LOCAL").put("role", "GB_LOWER");
            loCfg.putArray("uppers").add(StrictJson.obj().put("peerId", upId));
            ObjectNode loOp = ops.awaitTerminal(peers.createPeer(ops, "req-plo", "fp-plo", "S1", loCfg).path("operationId").asText(), 3000);
            String loId = loOp.path("peerId").asText();
            ops.awaitTerminal(peers.peerPower(ops, "req-plo-on", "fp-plo-on", "S1", loId, "START").path("operationId").asText(), 3000);
            ObjectNode loDoc = peers.getPeer("S1", loId);
            assertThat(loDoc.path("status").path("bindings")).hasSize(1);
            String lbId = loDoc.path("status").path("bindings").get(0).path("bindingId").asText();
            ops.awaitTerminal(peers.lowerRegistration(ops, "req-lreg", "fp-lreg", "S1", loId, lbId,
                    StrictJson.obj().put("action", "REGISTER")).path("operationId").asText(), 3000);
            var regs = peers.registrations("S1", loId);
            assertThat(regs).hasSize(1);
            assertThat(validator.validate(catalog.schema("DS2Registration"), regs.get(0))).isEmpty();

            // 4. Local ONVIF_CLIENT discover -> registers discovered endpoint
            ObjectNode ocCfg = StrictJson.obj().put("name", "ONVIF客户端").put("source", "LOCAL").put("role", "ONVIF_CLIENT");
            ObjectNode ocOp = ops.awaitTerminal(peers.createPeer(ops, "req-poc", "fp-poc", "S1", ocCfg).path("operationId").asText(), 3000);
            String ocId = ocOp.path("peerId").asText();
            ops.awaitTerminal(peers.peerPower(ops, "req-poc-on", "fp-poc-on", "S1", ocId, "START").path("operationId").asText(), 3000);
            ObjectNode discOp = ops.awaitTerminal(peers.discover(ops, "req-disc", "fp-disc", "S1", ocId,
                    StrictJson.obj().put("targetRef", "voglander").put("timeoutMs", 1000)).path("operationId").asText(), 3000);
            assertThat(discOp.path("state").asText()).isEqualTo("SUCCEEDED");

            // 5. Relations returns directional relations + candidates conforming to DS2Relation
            String ipcId = devices.createDeviceDirectly("S1", StrictJson.obj().put("templateId", "ptz").put("startNow", true), null);
            var rels = peers.relations("S1", ipcId, null, null, true);
            assertThat(rels).isNotEmpty();
            for (ObjectNode r : rels) {
                assertThat(validator.validate(catalog.schema("DS2Relation"), r)).isEmpty();
            }

            // 6. Direct GB external peers (GB_UPPER / GB_LOWER / GB_DEVICE) without targetRef, including 0.0.0.0 and plaintext password
            for (String[] spec : new String[][]{
                    {"GB_UPPER", "0.0.0.0", "5060"},
                    {"GB_LOWER", "203.0.113.10", "5061"},
                    {"GB_DEVICE", "192.168.1.50", "5062"}
            }) {
                String role = spec[0];
                ObjectNode directCfg = StrictJson.obj()
                        .put("name", "直连-" + role)
                        .put("source", "EXTERNAL")
                        .put("role", role)
                        .put("gbId", "34020000002000000001")
                        .put("realm", "3402000000")
                        .put("version", "2022")
                        .put("password", "test-raw-value");
                directCfg.set("address", StrictJson.obj()
                        .put("ip", spec[1])
                        .put("port", Integer.parseInt(spec[2]))
                        .put("transport", "UDP"));
                ObjectNode op = ops.awaitTerminal(peers.createPeer(ops, "req-dir-" + role, "fp-dir-" + role, "S1", directCfg)
                        .path("operationId").asText(), 3000);
                assertThat(op.path("state").asText()).isEqualTo("SUCCEEDED");
                ObjectNode savedPeer = peers.getPeer("S1", op.path("peerId").asText());
                assertThat(validator.validate(catalog.schema("DS2Peer"), savedPeer)).isEmpty();
                assertThat(savedPeer.path("saved").path("address").path("ip").asText()).isEqualTo(spec[1]);
                assertThat(savedPeer.path("saved").path("password").asText()).isEqualTo("test-raw-value");
                assertThat(savedPeer.path("saved").has("targetRef")).isFalse();
            }

            // Invalid IPv4 still rejected
            ObjectNode badDirect = StrictJson.obj()
                    .put("name", "非法地址")
                    .put("source", "EXTERNAL")
                    .put("role", "GB_UPPER")
                    .put("gbId", "34020000002000000001");
            badDirect.set("address", StrictJson.obj().put("ip", "999.0.0.1").put("port", 5060));
            assertThatThrownBy(() -> peers.createPeer(ops, "req-dir-bad", "fp-dir-bad", "S1", badDirect))
                    .isInstanceOf(V2Exception.class)
                    .extracting("httpStatus").isEqualTo(400);
        }
    }
}
