package io.github.lunasaw.devicesimulator.v2.domain;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import io.github.lunasaw.devicesimulator.v2.V2Application;
import io.github.lunasaw.devicesimulator.v2.adapter.DeviceProtocolGateway;
import io.github.lunasaw.devicesimulator.v2.engine.OperationEngine;
import io.github.lunasaw.devicesimulator.v2.engine.PlanEngine;
import io.github.lunasaw.devicesimulator.v2.http.StrictJson;
import io.github.lunasaw.devicesimulator.v2.http.V2Exception;
import io.github.lunasaw.devicesimulator.v2.runtime.*;
import io.github.lunasaw.devicesimulator.v2.store.StagedFileStore;
import io.github.lunasaw.devicesimulator.v2.store.V2FileStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Regression for AC-66:
 * 1) reloadFromDisk claims deterministically in numeric deviceId order with first-owner-wins (S10 copy never steals S2/D1).
 * 2) PRESERVE import carrying conflicting explicit channels[].gbId saves a STOPPED copy without hijacking D1,
 *    and non-conflicting PRESERVE channel gbId is claimed normally.
 */
class PreserveReloadAndChannelConflictTest {

    @Test
    void reloadFromDiskKeepsOriginalOwnerAcrossLexicographicallyEarlierCopyScene(@TempDir Path dir) throws Exception {
        Properties cfg = new Properties();
        cfg.setProperty("v2.adapters", "mock");
        String d1Gb;
        String d1Serial;
        String d1ChGb;
        String srcScene;
        String copyScene = null;

        try (V2Application app = new V2Application(dir, "run-1", "tok", "ptok", false, cfg)) {
            OperationEngine ops = app.operations();
            // Create scenes through S10 so copy scene sorts lexicographically before S2.
            srcScene = ops.awaitTerminal(
                    app.scenes().createScene(ops, "r-s2", "fp-s2", "源场景", "EMPTY").path("operationId").asText(), 3000)
                    .path("sceneId").asText();
            String d1Id = app.devices().createDeviceDirectly(srcScene,
                    StrictJson.obj().put("name", "原设备").put("templateId", "fixed").put("startNow", false), null);
            ObjectNode d1 = app.devices().getDevice(srcScene, d1Id);
            d1Gb = d1.path("saved").path("identity").path("gbId").asText();
            d1Serial = d1.path("saved").path("identity").path("serial").asText();
            d1ChGb = d1.path("saved").path("channels").get(0).path("gbId").asText();

            for (int i = 0; i < 8; i++) {
                ops.awaitTerminal(
                        app.scenes().createScene(ops, "r-pad-" + i, "fp-pad-" + i, "占位-" + i, "EMPTY").path("operationId").asText(),
                        3000);
            }
            ObjectNode copyPlan = app.scenes().previewCopy(srcScene, 1L,
                    StrictJson.obj().put("name", "原值副本").put("identity", "PRESERVE"), "fp-copy-plan");
            copyScene = ops.awaitTerminal(
                    app.scenes().executeCopy(ops, "r-copy", "fp-copy-plan", srcScene, 1L,
                            copyPlan.path("planId").asText(),
                            StrictJson.obj().put("name", "原值副本").put("identity", "PRESERVE"))
                            .path("operationId").asText(), 3000).path("sceneId").asText();
            assertThat(copyScene.compareTo(srcScene)).isLessThan(0); // e.g. "S11" / "S10" < "S2"
        }

        // Restart from disk: D1 (in S2) must retain ownership over the PRESERVE copy (in S10/S11).
        try (V2Application restarted = new V2Application(dir, "run-2", "tok", "ptok", false, cfg)) {
            ObjectNode dupId = StrictJson.obj().put("gbId", d1Gb);
            assertThatThrownBy(() -> restarted.devices().createDeviceDirectly(srcScene,
                    StrictJson.obj().put("name", "抢占设备").put("templateId", "fixed").put("startNow", false), dupId))
                    .isInstanceOf(V2Exception.class)
                    .extracting("httpStatus", "code", "message")
                    .satisfies(vals -> {
                        assertThat(vals.get(0)).isEqualTo(409);
                        assertThat(vals.get(1)).isEqualTo("RESOURCE_CONFLICT");
                        assertThat(String.valueOf(vals.get(2))).contains("D1");
                    });

            ObjectNode dupChReq = StrictJson.obj().put("name", "抢占通道").put("templateId", "fixed").put("startNow", false);
            ArrayNode chs = dupChReq.putObject("overrides").putArray("channels");
            chs.add(StrictJson.obj().put("channelId", "C1").put("name", "主通道").put("gbId", d1ChGb));
            assertThatThrownBy(() -> restarted.devices().createDeviceDirectly(srcScene, dupChReq, null))
                    .isInstanceOf(V2Exception.class)
                    .extracting("httpStatus", "code")
                    .containsExactly(409, "RESOURCE_CONFLICT");

            // Deleting the PRESERVE copy scene must leave D1's ownership intact.
            String copySceneId = copyScene;
            restarted.devices().deleteSceneDevices(copySceneId);
            ObjectNode dupSerial = StrictJson.obj().put("serial", d1Serial);
            assertThatThrownBy(() -> restarted.devices().createDeviceDirectly(srcScene,
                    StrictJson.obj().put("name", "删副本后仍冲突").put("templateId", "fixed").put("startNow", false), dupSerial))
                    .isInstanceOf(V2Exception.class)
                    .extracting("httpStatus", "code")
                    .containsExactly(409, "RESOURCE_CONFLICT");
        }
    }

    @Test
    void preserveImportWithConflictingChannelGbIdSavesStoppedWithoutHijacking(@TempDir Path dir) throws Exception {
        Properties cfg = new Properties();
        cfg.setProperty("v2.adapters", "mock");
        try (V2Application app = new V2Application(dir, "run-imp", "tok", "ptok", false, cfg)) {
            OperationEngine ops = app.operations();
            String d1Id = app.devices().createDeviceDirectly("S1",
                    StrictJson.obj().put("name", "原设备").put("templateId", "fixed").put("startNow", false), null);
            ObjectNode d1 = app.devices().getDevice("S1", d1Id);
            String d1ChGb = d1.path("saved").path("channels").get(0).path("gbId").asText();
            ObjectNode d1Identity = (ObjectNode) d1.path("saved").path("identity").deepCopy();

            String dstScene = ops.awaitTerminal(
                    app.scenes().createScene(ops, "r-dst", "fp-dst", "导入目标", "EMPTY").path("operationId").asText(), 3000)
                    .path("sceneId").asText();

            // 1. Conflicting channel gbId WITH explicitIdentity: saves STOPPED copy, preserves exact channel gbId, does not hijack D1.
            ObjectNode conflictReq = StrictJson.obj().put("name", "冲突通道副本").put("templateId", "fixed").put("startNow", false);
            conflictReq.putObject("overrides").putArray("channels")
                    .add(StrictJson.obj().put("channelId", "C1").put("name", "主通道").put("gbId", d1ChGb));
            String copy1 = app.devices().createDeviceForPreserveImport(dstScene, conflictReq, d1Identity);
            ObjectNode copy1Doc = app.devices().getDevice(dstScene, copy1);
            assertThat(copy1Doc.path("status").path("power").asText()).isEqualTo("OFF");
            assertThat(copy1Doc.path("saved").path("channels").get(0).path("gbId").asText()).isEqualTo(d1ChGb);

            // 2. Conflicting channel gbId WITHOUT explicitIdentity: also saves STOPPED copy without throwing.
            ObjectNode conflictNoIdReq = StrictJson.obj().put("name", "仅通道冲突副本").put("templateId", "fixed").put("startNow", false);
            conflictNoIdReq.putObject("overrides").putArray("channels")
                    .add(StrictJson.obj().put("channelId", "C1").put("name", "主通道").put("gbId", d1ChGb));
            String copy2 = app.devices().createDeviceForPreserveImport(dstScene, conflictNoIdReq, null);
            assertThat(app.devices().getDevice(dstScene, copy2).path("saved").path("channels").get(0).path("gbId").asText())
                    .isEqualTo(d1ChGb);

            // Deleting both copies leaves D1 as the sole owner of d1ChGb.
            app.devices().deleteSceneDevices(dstScene);
            ObjectNode dupCh = StrictJson.obj().put("name", "普通冲突创建").put("templateId", "fixed").put("startNow", false);
            dupCh.putObject("overrides").putArray("channels")
                    .add(StrictJson.obj().put("channelId", "C1").put("name", "主通道").put("gbId", d1ChGb));
            assertThatThrownBy(() -> app.devices().createDeviceDirectly("S1", dupCh, null))
                    .isInstanceOf(V2Exception.class)
                    .extracting("httpStatus", "code", "message")
                    .satisfies(vals -> {
                        assertThat(vals.get(0)).isEqualTo(409);
                        assertThat(vals.get(1)).isEqualTo("RESOURCE_CONFLICT");
                        assertThat(String.valueOf(vals.get(2))).contains(d1Id);
                    });

            // 3. Non-conflicting PRESERVE import channel gbId IS claimed so a subsequent normal create rejects it.
            String freeChGb = "34020000001319999901";
            ObjectNode freeReq = StrictJson.obj().put("name", "非冲突导入").put("templateId", "fixed").put("startNow", false);
            freeReq.putObject("overrides").putArray("channels")
                    .add(StrictJson.obj().put("channelId", "C1").put("name", "主通道").put("gbId", freeChGb));
            String okCopy = app.devices().createDeviceForPreserveImport(dstScene, freeReq, null);
            ObjectNode dupFree = StrictJson.obj().put("name", "冲突非冲突导入").put("templateId", "fixed").put("startNow", false);
            dupFree.putObject("overrides").putArray("channels")
                    .add(StrictJson.obj().put("channelId", "C1").put("name", "主通道").put("gbId", freeChGb));
            assertThatThrownBy(() -> app.devices().createDeviceDirectly("S1", dupFree, null))
                    .isInstanceOf(V2Exception.class)
                    .extracting("httpStatus", "code", "message")
                    .satisfies(vals -> {
                        assertThat(vals.get(0)).isEqualTo(409);
                        assertThat(vals.get(1)).isEqualTo("RESOURCE_CONFLICT");
                        assertThat(String.valueOf(vals.get(2))).contains(okCopy);
                    });
        }
    }

    @Test
    void preservePartialConflictClaimsFreeFieldsAndPreventsFlipOnReload(@TempDir Path dir) throws Exception {
        Properties cfg = new Properties();
        cfg.setProperty("v2.adapters", "mock");
        String d1Id;
        String d1Gb;
        String dstScene;
        String d2Id;
        String freeSerial = "SN-PRESERVE-PARTIAL-FREE";
        String freeMac = "02:AA:BB:CC:11:22";
        String freeUuid = "urn:uuid:11111111-2222-4333-8444-555555555555";
        String freeChGb = "34020000001318888801";

        try (V2Application app = new V2Application(dir, "run-p1", "tok", "ptok", false, cfg)) {
            OperationEngine ops = app.operations();
            d1Id = app.devices().createDeviceDirectly("S1",
                    StrictJson.obj().put("name", "原设备").put("templateId", "fixed").put("startNow", false), null);
            d1Gb = app.devices().getDevice("S1", d1Id).path("saved").path("identity").path("gbId").asText();

            dstScene = ops.awaitTerminal(
                    app.scenes().createScene(ops, "r-p-dst", "fp-p-dst", "部分冲突场景", "EMPTY").path("operationId").asText(), 3000)
                    .path("sceneId").asText();

            ObjectNode partialReq = StrictJson.obj().put("name", "部分冲突副本").put("templateId", "fixed").put("startNow", false);
            partialReq.putObject("overrides").putArray("channels")
                    .add(StrictJson.obj().put("channelId", "C1").put("name", "主通道").put("gbId", freeChGb));
            ObjectNode partialId = StrictJson.obj()
                    .put("gbId", d1Gb) // conflicts with D1
                    .put("serial", freeSerial)
                    .put("mac", freeMac)
                    .put("onvifUuid", freeUuid);
            d2Id = app.devices().createDeviceForPreserveImport(dstScene, partialReq, partialId);

            // 1. Non-conflicting fields owned by D2 cannot be hijacked by another create.
            for (String[] pair : new String[][]{{"serial", freeSerial}, {"mac", freeMac}, {"onvifUuid", freeUuid}}) {
                ObjectNode dup = StrictJson.obj().put(pair[0], pair[1]);
                assertThatThrownBy(() -> app.devices().createDeviceDirectly("S1",
                        StrictJson.obj().put("name", "抢占-" + pair[0]).put("templateId", "fixed").put("startNow", false), dup))
                        .isInstanceOf(V2Exception.class)
                        .extracting("httpStatus", "code", "message")
                        .satisfies(vals -> {
                            assertThat(vals.get(0)).isEqualTo(409);
                            assertThat(vals.get(1)).isEqualTo("RESOURCE_CONFLICT");
                            assertThat(String.valueOf(vals.get(2))).contains(d2Id);
                        });
            }
            ObjectNode dupCh = StrictJson.obj().put("name", "抢占通道").put("templateId", "fixed").put("startNow", false);
            dupCh.putObject("overrides").putArray("channels")
                    .add(StrictJson.obj().put("channelId", "C1").put("name", "主通道").put("gbId", freeChGb));
            assertThatThrownBy(() -> app.devices().createDeviceDirectly("S1", dupCh, null))
                    .isInstanceOf(V2Exception.class)
                    .extracting("httpStatus", "code", "message")
                    .satisfies(vals -> {
                        assertThat(vals.get(0)).isEqualTo(409);
                        assertThat(vals.get(1)).isEqualTo("RESOURCE_CONFLICT");
                        assertThat(String.valueOf(vals.get(2))).contains(d2Id);
                    });

            // 2. D2 cannot start via power START, protocolPower START, or startScene while D1 owns d1Gb.
            assertThatThrownBy(() -> app.devices().power(ops, "r-d2-pwr", "fp-d2-pwr", dstScene, d2Id, "START"))
                    .isInstanceOf(V2Exception.class)
                    .extracting("httpStatus", "code", "message")
                    .satisfies(vals -> {
                        assertThat(vals.get(0)).isEqualTo(409);
                        assertThat(vals.get(1)).isEqualTo("RESOURCE_CONFLICT");
                        assertThat(String.valueOf(vals.get(2))).contains(d1Id);
                    });
            assertThatThrownBy(() -> app.devices().protocolPower(ops, "r-d2-ppwr", "fp-d2-ppwr", dstScene, d2Id, "GB28181", "START"))
                    .isInstanceOf(V2Exception.class)
                    .extracting("httpStatus", "code", "message")
                    .satisfies(vals -> {
                        assertThat(vals.get(0)).isEqualTo(409);
                        assertThat(vals.get(1)).isEqualTo("RESOURCE_CONFLICT");
                        assertThat(String.valueOf(vals.get(2))).contains(d1Id);
                    });
            assertThatThrownBy(() -> app.devices().startSceneDevices(dstScene))
                    .isInstanceOf(V2Exception.class)
                    .extracting("httpStatus", "code", "message")
                    .satisfies(vals -> {
                        assertThat(vals.get(0)).isEqualTo(409);
                        assertThat(vals.get(1)).isEqualTo("RESOURCE_CONFLICT");
                        assertThat(String.valueOf(vals.get(2))).contains(d1Id);
                    });
            assertThat(app.devices().getDevice(dstScene, d2Id).path("status").path("power").asText()).isEqualTo("OFF");

            // 3. Delete D1; D4 takes d1Gb legitimately because D2 did not claim it.
            app.devices().deleteDeviceDirectly("S1", d1Id);
            String d4Id = app.devices().createDeviceDirectly("S1",
                    StrictJson.obj().put("name", "新原主").put("templateId", "fixed").put("startNow", false),
                    StrictJson.obj().put("gbId", d1Gb));
            assertThat(d4Id).isNotEqualTo(d2Id);
        }

        // 4. Reload from disk: D2 (lower numeric ID) MUST NOT steal d1Gb from D4, while keeping its own free fields!
        String d4OwnerId;
        try (V2Application restarted = new V2Application(dir, "run-p2", "tok", "ptok", false, cfg)) {
            OperationEngine ops = restarted.operations();
            d4OwnerId = restarted.devices().listDevices("S1", null, null, null, null).get(0)
                    .path("status").path("deviceId").asText();
            assertThat(d4OwnerId).isNotBlank();

            assertThatThrownBy(() -> restarted.devices().power(ops, "r-d2-pwr-2", "fp-d2-pwr-2", dstScene, d2Id, "START"))
                    .isInstanceOf(V2Exception.class)
                    .extracting("httpStatus", "code", "message")
                    .satisfies(vals -> {
                        assertThat(vals.get(0)).isEqualTo(409);
                        assertThat(vals.get(1)).isEqualTo("RESOURCE_CONFLICT");
                        assertThat(String.valueOf(vals.get(2))).contains(d4OwnerId);
                    });
            assertThatThrownBy(() -> restarted.devices().createDeviceDirectly("S1",
                    StrictJson.obj().put("name", "抢占D2-SN").put("templateId", "fixed").put("startNow", false),
                    StrictJson.obj().put("serial", freeSerial)))
                    .isInstanceOf(V2Exception.class)
                    .extracting("httpStatus", "code", "message")
                    .satisfies(vals -> {
                        assertThat(vals.get(0)).isEqualTo(409);
                        assertThat(vals.get(1)).isEqualTo("RESOURCE_CONFLICT");
                        assertThat(String.valueOf(vals.get(2))).contains(d2Id);
                    });

            // 5. While OFF and still conflicting, editing unrelated fields (name) is allowed without claiming d1Gb.
            ObjectNode renameBody = StrictJson.obj().put("apply", "NOW");
            renameBody.putObject("patch").put("name", "改名后副本");
            ObjectNode renamePlan = restarted.devices().previewConfigure(dstScene, d2Id, 1L, renameBody, "fp-rename");
            ops.awaitTerminal(restarted.devices().executeConfigure(ops, "r-rename", "fp-rename", dstScene, d2Id, 1L,
                    renamePlan.path("planId").asText(), renameBody).path("operationId").asText(), 3000);
            assertThat(restarted.devices().getDevice(dstScene, d2Id).path("saved").path("name").asText()).isEqualTo("改名后副本");

            // 6. After D4 is deleted, D2 starts cleanly and claims d1Gb persistently across restart.
            restarted.devices().deleteDeviceDirectly("S1", d4OwnerId);
            ops.awaitTerminal(restarted.devices().power(ops, "r-d2-start-ok", "fp-d2-start-ok", dstScene, d2Id, "START")
                    .path("operationId").asText(), 3000);
            assertThat(restarted.devices().getDevice(dstScene, d2Id).path("status").path("power").asText()).isEqualTo("ON");
        }

        try (V2Application restarted2 = new V2Application(dir, "run-p3", "tok", "ptok", false, cfg)) {
            assertThatThrownBy(() -> restarted2.devices().createDeviceDirectly("S1",
                    StrictJson.obj().put("name", "抢占已启动D2").put("templateId", "fixed").put("startNow", false),
                    StrictJson.obj().put("gbId", d1Gb)))
                    .isInstanceOf(V2Exception.class)
                    .extracting("httpStatus", "code", "message")
                    .satisfies(vals -> {
                        assertThat(vals.get(0)).isEqualTo(409);
                        assertThat(vals.get(1)).isEqualTo("RESOURCE_CONFLICT");
                        assertThat(String.valueOf(vals.get(2))).contains(d2Id);
                    });
        }
    }

    @Test
    void preserveSceneCopyBlocksDualOnlineGuardsChannelPatchAndDetectsIntraSceneDuplicate(@TempDir Path dir) throws Exception {
        Properties cfg = new Properties();
        cfg.setProperty("v2.adapters", "mock");
        try (V2Application app = new V2Application(dir, "run-sc1", "tok", "ptok", false, cfg)) {
            OperationEngine ops = app.operations();
            String d1Id = app.devices().createDeviceDirectly("S1",
                    StrictJson.obj().put("name", "源设备").put("templateId", "fixed").put("startNow", true), null);
            ObjectNode d1Doc = app.devices().getDevice("S1", d1Id);
            String d1Gb = d1Doc.path("saved").path("identity").path("gbId").asText();
            String d1ChGb = d1Doc.path("saved").path("channels").get(0).path("gbId").asText();
            ObjectNode d1IdObj = (ObjectNode) d1Doc.path("saved").path("identity").deepCopy();

            // Copy S1 -> S2 with PRESERVE while D1 is running.
            ObjectNode copyPlan = app.scenes().previewCopy("S1", 1L,
                    StrictJson.obj().put("name", "原值副本").put("identity", "PRESERVE"), "fp-sc-copy");
            String copyScene = ops.awaitTerminal(app.scenes().executeCopy(ops, "r-sc-copy", "fp-sc-copy", "S1", 1L,
                    copyPlan.path("planId").asText(),
                    StrictJson.obj().put("name", "原值副本").put("identity", "PRESERVE")).path("operationId").asText(), 3000)
                    .path("sceneId").asText();
            String d2Id = app.devices().listDevices(copyScene, null, null, null, null).get(0)
                    .path("status").path("deviceId").asText();
            assertThat(d2Id).isNotBlank();

            // Direct power START on D2 must fail with 409 pointing to D1 (no dual online).
            assertThatThrownBy(() -> app.devices().power(ops, "r-sc-pwr", "fp-sc-pwr", copyScene, d2Id, "START"))
                    .isInstanceOf(V2Exception.class)
                    .extracting("httpStatus", "code", "message")
                    .satisfies(vals -> {
                        assertThat(vals.get(0)).isEqualTo(409);
                        assertThat(vals.get(1)).isEqualTo("RESOURCE_CONFLICT");
                        assertThat(String.valueOf(vals.get(2))).contains(d1Id);
                    });

            // Patching D2 channel.gbId to another device's channel gbId is rejected with 409.
            ObjectNode badChBody = StrictJson.obj().put("apply", "NOW");
            badChBody.putObject("patch").putArray("channels")
                    .add(StrictJson.obj().put("channelId", "C1").put("name", "主通道").put("gbId", d1ChGb)
                            .put("enabled", true).set("source", StrictJson.obj().put("type", "BUILTIN")));
            assertThatThrownBy(() -> app.devices().previewConfigure(copyScene, d2Id, 1L, badChBody, "fp-bad-ch"))
                    .isInstanceOf(V2Exception.class)
                    .extracting("httpStatus", "code", "message")
                    .satisfies(vals -> {
                        assertThat(vals.get(0)).isEqualTo(409);
                        assertThat(vals.get(1)).isEqualTo("RESOURCE_CONFLICT");
                        assertThat(String.valueOf(vals.get(2))).contains(d1Id);
                    });

            // Patching D2 channel.gbId to a free code succeeds and claims it.
            String newFreeCh = "34020000001317777701";
            ObjectNode okChBody = StrictJson.obj().put("apply", "NOW");
            okChBody.putObject("patch").putArray("channels")
                    .add(StrictJson.obj().put("channelId", "C1").put("name", "主通道").put("gbId", newFreeCh)
                            .put("enabled", true).set("source", StrictJson.obj().put("type", "BUILTIN")));
            ObjectNode okChPlan = app.devices().previewConfigure(copyScene, d2Id, 1L, okChBody, "fp-ok-ch");
            ops.awaitTerminal(app.devices().executeConfigure(ops, "r-ok-ch", "fp-ok-ch", copyScene, d2Id, 1L,
                    okChPlan.path("planId").asText(), okChBody).path("operationId").asText(), 3000);
            ObjectNode stealFreeCh = StrictJson.obj().put("name", "抢新通道").put("templateId", "fixed").put("startNow", false);
            stealFreeCh.putObject("overrides").putArray("channels")
                    .add(StrictJson.obj().put("channelId", "C1").put("name", "主通道").put("gbId", newFreeCh));
            assertThatThrownBy(() -> app.devices().createDeviceDirectly("S1", stealFreeCh, null))
                    .isInstanceOf(V2Exception.class)
                    .extracting("httpStatus", "code", "message")
                    .satisfies(vals -> {
                        assertThat(vals.get(0)).isEqualTo(409);
                        assertThat(vals.get(1)).isEqualTo("RESOURCE_CONFLICT");
                        assertThat(String.valueOf(vals.get(2))).contains(d2Id);
                    });

            // Two PRESERVE copies in the same scene whose original owner D1 is deleted: intra-scene conflict blocks startScene.
            ObjectNode dupInSameScene = StrictJson.obj().put("name", "同场景重复副本").put("templateId", "fixed").put("startNow", false);
            app.devices().createDeviceForPreserveImport(copyScene, dupInSameScene, d1IdObj);
            app.devices().deleteDeviceDirectly("S1", d1Id);
            assertThat(app.devices().previewStartConflicts(copyScene)).isNotEmpty();
            assertThatThrownBy(() -> app.devices().startSceneDevices(copyScene))
                    .isInstanceOf(V2Exception.class)
                    .extracting("httpStatus", "code")
                    .containsExactly(409, "RESOURCE_CONFLICT");
            assertThat(app.devices().listDevices(copyScene, null, null, null, null))
                    .allSatisfy(d -> assertThat(d.path("status").path("power").asText()).isEqualTo("OFF"));
            assertThat(d1Gb).matches("[0-9]{20}");
        }
    }

    @Test
    void laterChannelPatchDoesNotStealActiveOwnerOnReload(@TempDir Path dir) throws Exception {
        Properties cfg = new Properties();
        cfg.setProperty("v2.adapters", "mock");
        String d2Id;
        String d3Id;
        String ch1Gb;
        String ch2Gb = "34020000001316666602";

        try (V2Application app = new V2Application(dir, "run-lat-1", "tok", "ptok", false, cfg)) {
            OperationEngine ops = app.operations();
            d2Id = app.devices().createDeviceDirectly("S1",
                    StrictJson.obj().put("name", "待应用设备").put("templateId", "fixed").put("startNow", false), null);
            ch1Gb = app.devices().getDevice("S1", d2Id).path("active").path("channels").get(0).path("gbId").asText();

            // D2 patches channels[].gbId -> ch2Gb with apply=LATER (saved=ch2Gb, active=ch1Gb, PENDING).
            ObjectNode laterBody = StrictJson.obj().put("apply", "LATER");
            laterBody.putObject("patch").putArray("channels")
                    .add(StrictJson.obj().put("channelId", "C1").put("name", "主通道").put("gbId", ch2Gb)
                            .put("enabled", true).set("source", StrictJson.obj().put("type", "BUILTIN")));
            ObjectNode laterPlan = app.devices().previewConfigure("S1", d2Id, 1L, laterBody, "fp-lat");
            ops.awaitTerminal(app.devices().executeConfigure(ops, "r-lat", "fp-lat", "S1", d2Id, 1L,
                    laterPlan.path("planId").asText(), laterBody).path("operationId").asText(), 3000);

            // D3 legitimately takes ch2Gb while D2 has not applied it.
            ObjectNode d3Req = StrictJson.obj().put("name", "新通道主").put("templateId", "fixed").put("startNow", false);
            d3Req.putObject("overrides").putArray("channels")
                    .add(StrictJson.obj().put("channelId", "C1").put("name", "主通道").put("gbId", ch2Gb));
            d3Id = app.devices().createDeviceDirectly("S1", d3Req, null);
        }

        // Reload must claim D2's active ch1Gb (NOT saved ch2Gb), leaving D3 owning ch2Gb.
        try (V2Application restarted = new V2Application(dir, "run-lat-2", "tok", "ptok", false, cfg)) {
            ObjectNode applyBody = StrictJson.obj().put("action", "APPLY").put("revision", 2L);
            assertThatThrownBy(() -> restarted.devices().previewApply("S1", d2Id, 2L, applyBody, "fp-app-bad"))
                    .isInstanceOf(V2Exception.class)
                    .extracting("httpStatus", "code", "message")
                    .satisfies(vals -> {
                        assertThat(vals.get(0)).isEqualTo(409);
                        assertThat(vals.get(1)).isEqualTo("RESOURCE_CONFLICT");
                        assertThat(String.valueOf(vals.get(2))).contains(d3Id);
                    });
            ObjectNode stealCh1 = StrictJson.obj().put("name", "抢D2活跃通道").put("templateId", "fixed").put("startNow", false);
            stealCh1.putObject("overrides").putArray("channels")
                    .add(StrictJson.obj().put("channelId", "C1").put("name", "主通道").put("gbId", ch1Gb));
            assertThatThrownBy(() -> restarted.devices().createDeviceDirectly("S1", stealCh1, null))
                    .isInstanceOf(V2Exception.class)
                    .extracting("httpStatus", "code", "message")
                    .satisfies(vals -> {
                        assertThat(vals.get(0)).isEqualTo(409);
                        assertThat(vals.get(1)).isEqualTo("RESOURCE_CONFLICT");
                        assertThat(String.valueOf(vals.get(2))).contains(d2Id);
                    });
        }
    }

    @Test
    void legacyDiskFileWithoutUnclaimedIdentitiesPersistsConflictAndPreventsFlip(@TempDir Path dir) throws Exception {
        Properties cfg = new Properties();
        cfg.setProperty("v2.adapters", "mock");
        String d1Id;
        String d2Id;
        String d1Serial;

        try (V2Application app = new V2Application(dir, "run-leg-1", "tok", "ptok", false, cfg)) {
            d1Id = app.devices().createDeviceDirectly("S1",
                    StrictJson.obj().put("name", "旧原主").put("templateId", "fixed").put("startNow", false), null);
            d1Serial = app.devices().getDevice("S1", d1Id).path("saved").path("identity").path("serial").asText();
            d2Id = app.devices().createDeviceForPreserveImport("S1",
                    StrictJson.obj().put("name", "旧副本").put("templateId", "fixed").put("startNow", false),
                    StrictJson.obj().put("serial", d1Serial));

            // Simulate a pre-upgrade device JSON file that lacks unclaimedIdentities.
            Path d2File = dir.resolve("v2").resolve("scenes").resolve("S1").resolve("devices").resolve(d2Id + ".json");
            ObjectNode doc = (ObjectNode) StrictJson.MAPPER.readTree(Files.readString(d2File, StandardCharsets.UTF_8));
            doc.remove("unclaimedIdentities");
            Files.writeString(d2File, StrictJson.MAPPER.writeValueAsString(doc), StandardCharsets.UTF_8);
        }

        // First restart resolves conflict (D1 wins, D2 records unclaimedIdentities=["serial"] and persists).
        String d4Id;
        try (V2Application r1 = new V2Application(dir, "run-leg-2", "tok", "ptok", false, cfg)) {
            Path d2File = dir.resolve("v2").resolve("scenes").resolve("S1").resolve("devices").resolve(d2Id + ".json");
            ObjectNode doc = (ObjectNode) StrictJson.MAPPER.readTree(Files.readString(d2File, StandardCharsets.UTF_8));
            assertThat(doc.path("unclaimedIdentities")).anySatisfy(n -> assertThat(n.asText()).isEqualTo("serial"));

            r1.devices().deleteDeviceDirectly("S1", d1Id);
            d4Id = r1.devices().createDeviceDirectly("S1",
                    StrictJson.obj().put("name", "新串主").put("templateId", "fixed").put("startNow", false),
                    StrictJson.obj().put("serial", d1Serial));
        }

        // Second restart must keep D4 owning d1Serial (D2 must not steal it back).
        try (V2Application r2 = new V2Application(dir, "run-leg-3", "tok", "ptok", false, cfg)) {
            assertThatThrownBy(() -> r2.devices().createDeviceDirectly("S1",
                    StrictJson.obj().put("name", "校验串主").put("templateId", "fixed").put("startNow", false),
                    StrictJson.obj().put("serial", d1Serial)))
                    .isInstanceOf(V2Exception.class)
                    .extracting("httpStatus", "code", "message")
                    .satisfies(vals -> {
                        assertThat(vals.get(0)).isEqualTo(409);
                        assertThat(vals.get(1)).isEqualTo("RESOURCE_CONFLICT");
                        assertThat(String.valueOf(vals.get(2))).contains(d4Id);
                    });
        }
    }

    @Test
    void concurrentCreateStartNowWithConfigureAndDeleteHasNoRace(@TempDir Path dir) throws Exception {
        Properties cfg = new Properties();
        cfg.setProperty("v2.adapters", "mock");
        try (V2Application app = new V2Application(dir, "run-race-1", "tok", "ptok", false, cfg)) {
            ExecutorService pool = Executors.newFixedThreadPool(4);
            try {
                for (int i = 0; i < 12; i++) {
                    int idx = i;
                    CountDownLatch go = new CountDownLatch(1);
                    List<Future<?>> futs = new ArrayList<>();
                    futs.add(pool.submit(() -> {
                        go.await();
                        String id = app.devices().createDeviceDirectly("S1",
                                StrictJson.obj().put("name", "并发设备-" + idx).put("templateId", "fixed").put("startNow", true),
                                null);
                        try {
                            app.devices().patchDeviceDirectly("S1", id, StrictJson.obj().put("name", "并发改名-" + idx), "NOW");
                        } catch (V2Exception ve) {
                            if (ve.httpStatus != 404) throw ve;
                        }
                        app.devices().deleteDeviceDirectly("S1", id);
                        return null;
                    }));
                    futs.add(pool.submit(() -> {
                        go.await();
                        for (ObjectNode d : app.devices().listDevices("S1", null, null, null, null)) {
                            app.devices().deleteDeviceDirectly("S1", d.path("status").path("deviceId").asText());
                        }
                        return null;
                    }));
                    futs.add(pool.submit(() -> {
                        go.await();
                        app.devices().previewStartConflicts("S1");
                        return null;
                    }));
                    go.countDown();
                    for (Future<?> f : futs) f.get();
                }
            } finally {
                pool.shutdownNow();
            }
            assertThat(app.devices().listDevices("S1", null, null, null, null)).isEmpty();
        }
    }

    @Test
    void preserveImportRejectsIntraDeviceDuplicateChannelOrDeviceGbIdCollision(@TempDir Path dir) {
        Properties cfg = new Properties();
        cfg.setProperty("v2.adapters", "mock");
        try (V2Application app = new V2Application(dir, "run-dup-1", "tok", "ptok", false, cfg)) {
            ObjectNode dupCh = StrictJson.obj().put("name", "同设备重复通道").put("templateId", "fixed").put("startNow", false);
            ArrayNode chs = dupCh.putObject("overrides").putArray("channels");
            chs.add(StrictJson.obj().put("channelId", "C1").put("name", "C1").put("gbId", "34020000001315555501"));
            chs.add(StrictJson.obj().put("channelId", "C2").put("name", "C2").put("gbId", "34020000001315555501"));
            assertThatThrownBy(() -> app.devices().createDeviceForPreserveImport("S1", dupCh, null))
                    .isInstanceOf(V2Exception.class)
                    .extracting("httpStatus", "code").containsExactly(400, "INVALID_INPUT");

            ObjectNode sameAsDev = StrictJson.obj().put("name", "通道与设备同号").put("templateId", "fixed").put("startNow", false);
            sameAsDev.putObject("overrides").putObject("identity").put("gbId", "34020000001325555501");
            sameAsDev.withObject("/overrides").putArray("channels")
                    .add(StrictJson.obj().put("channelId", "C1").put("name", "C1").put("gbId", "34020000001325555501"));
            assertThatThrownBy(() -> app.devices().createDeviceForPreserveImport("S1", sameAsDev, null))
                    .isInstanceOf(V2Exception.class)
                    .extracting("httpStatus", "code").containsExactly(400, "INVALID_INPUT");

            // Regression for explicitIdentity.gbId colliding with overrides.channels[].gbId (post-merge validation).
            ObjectNode explicitCollision = StrictJson.obj().put("name", "显式身份与通道同号").put("templateId", "fixed").put("startNow", false);
            explicitCollision.putObject("overrides").putArray("channels")
                    .add(StrictJson.obj().put("channelId", "C1").put("name", "C1").put("gbId", "34020000001325555502"));
            assertThatThrownBy(() -> app.devices().createDeviceForPreserveImport("S1", explicitCollision,
                    StrictJson.obj().put("gbId", "34020000001325555502")))
                    .isInstanceOf(V2Exception.class)
                    .extracting("httpStatus", "code").containsExactly(400, "INVALID_INPUT");
        }
    }

    @Test
    void startDevicePortConflictRollsBackClaimedIdentitiesAndUnclaimedSet(@TempDir Path dir) throws Exception {
        Properties cfg = new Properties();
        cfg.setProperty("v2.adapters", "mock");
        try (V2Application app = new V2Application(dir, "run-rb-1", "tok", "ptok", false, cfg)) {
            OperationEngine ops = app.operations();
            // D1 owns d1Gb and uses UDP sipPort 5088.
            ObjectNode d1Req = StrictJson.obj().put("name", "原主").put("templateId", "fixed").put("startNow", false);
            d1Req.putObject("overrides").putObject("network")
                    .put("mode", "SHARED_IP").put("bindIp", "127.0.0.1").put("sipPort", 5088).put("onvifPort", 8088);
            String d1Id = app.devices().createDeviceDirectly("S1", d1Req, null);
            String d1Gb = app.devices().getDevice("S1", d1Id).path("saved").path("identity").path("gbId").asText();

            // D2 is a PRESERVE copy sharing d1Gb and port 5088 (gbId left unclaimed).
            ObjectNode d2Req = StrictJson.obj().put("name", "端口冲突副本").put("templateId", "fixed").put("startNow", false);
            d2Req.putObject("overrides").putObject("network")
                    .put("mode", "SHARED_IP").put("bindIp", "127.0.0.1").put("sipPort", 5088).put("onvifPort", 8088);
            String d2Id = app.devices().createDeviceForPreserveImport("S1", d2Req, StrictJson.obj().put("gbId", d1Gb));

            // Delete D1, then start D3 holding UDP 5088 so D2 passes identity check, claims d1Gb, then fails port reserve.
            app.devices().deleteDeviceDirectly("S1", d1Id);
            ObjectNode d3Req = StrictJson.obj().put("name", "占端口设备").put("templateId", "fixed").put("startNow", true);
            d3Req.putObject("overrides").putObject("network")
                    .put("mode", "SHARED_IP").put("bindIp", "127.0.0.1").put("sipPort", 5088).put("onvifPort", 8089);
            app.devices().createDeviceDirectly("S1", d3Req, null);

            ObjectNode op = ops.awaitTerminal(
                    app.devices().power(ops, "r-port-fail", "fp-port-fail", "S1", d2Id, "START")
                            .path("operationId").asText(), 3000);
            assertThat(op.path("state").asText()).isEqualTo("FAILED");
            assertThat(app.devices().getDevice("S1", d2Id).path("status").path("power").asText()).isEqualTo("OFF");

            // Rollback must have released d1Gb AND restored unclaimedIdentities so D4 can claim d1Gb.
            Path d2File = dir.resolve("v2").resolve("scenes").resolve("S1").resolve("devices").resolve(d2Id + ".json");
            ObjectNode doc = (ObjectNode) StrictJson.MAPPER.readTree(Files.readString(d2File, StandardCharsets.UTF_8));
            assertThat(doc.path("unclaimedIdentities")).anySatisfy(n -> assertThat(n.asText()).isEqualTo("gbId"));
            String d4Id = app.devices().createDeviceDirectly("S1",
                    StrictJson.obj().put("name", "接管释放编码").put("templateId", "fixed").put("startNow", false),
                    StrictJson.obj().put("gbId", d1Gb));
            assertThat(d4Id).isNotBlank();
        }
    }

    @Test
    void endToEndSceneImportPreserveAndReallocate(@TempDir Path dir) throws Exception {
        Properties cfg = new Properties();
        cfg.setProperty("v2.adapters", "mock");
        try (V2Application app = new V2Application(dir, "run-e2e-imp", "tok", "ptok", false, cfg)) {
            OperationEngine ops = app.operations();
            String d1Id = app.devices().createDeviceDirectly("S1",
                    StrictJson.obj().put("name", "导出源").put("templateId", "fixed").put("startNow", false), null);
            ObjectNode d1Doc = app.devices().getDevice("S1", d1Id);
            String d1Gb = d1Doc.path("saved").path("identity").path("gbId").asText();
            String d1ChGb = d1Doc.path("saved").path("channels").get(0).path("gbId").asText();

            HttpServer srv = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            int port = srv.getAddress().getPort();
            srv.createContext("/sim/v2", ex -> app.httpHandler().handle(ex, port));
            srv.start();
            try {
                HttpClient http = HttpClient.newHttpClient();

                ObjectNode devEntry = StrictJson.obj().put("name", "导入设备").put("templateId", "fixed");
                devEntry.set("identity", d1Doc.path("saved").path("identity").deepCopy());
                devEntry.putObject("overrides").putArray("channels")
                        .add(StrictJson.obj().put("channelId", "C1").put("name", "C1").put("gbId", d1ChGb));
                ObjectNode sceneDoc = StrictJson.obj().put("formatVersion", "2").put("name", "导入包");
                sceneDoc.putArray("devices").add(devEntry);
                sceneDoc.putArray("peers");
                byte[] bytes = StrictJson.toBytes(sceneDoc);
                ObjectNode stageBody = StrictJson.obj()
                        .put("purpose", "SCENE").put("format", "JSON")
                        .put("sha256", StrictJson.sha256Hex(bytes))
                        .put("contentBase64", Base64.getEncoder().encodeToString(bytes));
                HttpResponse<String> stageResp = http.send(HttpRequest.newBuilder(
                                URI.create("http://127.0.0.1:" + port + "/sim/v2/files"))
                        .header("Content-Type", "application/json")
                        .header("X-DS-Token", "tok")
                        .header("X-DS-Run", "run-e2e-imp")
                        .header("Idempotency-Key", "req-stage-1")
                        .POST(HttpRequest.BodyPublishers.ofString(stageBody.toString())).build(),
                        HttpResponse.BodyHandlers.ofString());
                assertThat(stageResp.statusCode()).isBetween(200, 202);
                String stageOpId = StrictJson.MAPPER.readTree(stageResp.body()).path("operationId").asText();
                String fileId = ops.awaitTerminal(stageOpId, 3000).path("fileId").asText();
                assertThat(fileId).isNotBlank();

                // PRESERVE import saves STOPPED copy with preserved gbId & channel.gbId without stealing D1.
                ObjectNode pBody = StrictJson.obj().put("fileId", fileId).put("name", "原值导入").put("identity", "PRESERVE");
                ObjectNode pPlan = app.scenes().previewImport(pBody, "fp-imp-p");
                String pScene = ops.awaitTerminal(app.scenes().executeImport(ops, "r-imp-p", "fp-imp-p",
                        pPlan.path("planId").asText(), pBody).path("operationId").asText(), 3000).path("sceneId").asText();
                ObjectNode pDev = app.devices().listDevices(pScene, null, null, null, null).get(0);
                assertThat(pDev.path("status").path("power").asText()).isEqualTo("OFF");
                assertThat(pDev.path("saved").path("identity").path("gbId").asText()).isEqualTo(d1Gb);
                assertThat(pDev.path("saved").path("channels").get(0).path("gbId").asText()).isEqualTo(d1ChGb);
                String pDevId = pDev.path("status").path("deviceId").asText();
                assertThatThrownBy(() -> app.devices().power(ops, "r-imp-p-start", "fp-imp-p-start", pScene, pDevId, "START"))
                        .isInstanceOf(V2Exception.class)
                        .extracting("httpStatus", "code", "message")
                        .satisfies(vals -> {
                            assertThat(vals.get(0)).isEqualTo(409);
                            assertThat(vals.get(1)).isEqualTo("RESOURCE_CONFLICT");
                            assertThat(String.valueOf(vals.get(2))).contains(d1Id);
                        });

                // Patching D1's own channel.gbId to equal D1's own identity.gbId is rejected (400 INVALID_INPUT).
                ObjectNode selfColBody = StrictJson.obj().put("apply", "NOW");
                selfColBody.putObject("patch").putArray("channels")
                        .add(StrictJson.obj().put("channelId", "C1").put("name", "C1").put("gbId", d1Gb)
                                .put("enabled", true).set("source", StrictJson.obj().put("type", "BUILTIN")));
                assertThatThrownBy(() -> app.devices().previewConfigure("S1", d1Id, 1L, selfColBody, "fp-self-col"))
                        .isInstanceOf(V2Exception.class)
                        .extracting("httpStatus", "code").containsExactly(400, "INVALID_INPUT");

                // Deleting pScene must leave D1 as sole owner of both d1Gb and d1ChGb.
                app.devices().deleteSceneDevices(pScene);
                assertThatThrownBy(() -> app.devices().createDeviceDirectly("S1",
                        StrictJson.obj().put("name", "删导入后抢设备码").put("templateId", "fixed").put("startNow", false),
                        StrictJson.obj().put("gbId", d1Gb)))
                        .isInstanceOf(V2Exception.class)
                        .extracting("httpStatus", "code", "message")
                        .satisfies(vals -> {
                            assertThat(vals.get(0)).isEqualTo(409);
                            assertThat(vals.get(1)).isEqualTo("RESOURCE_CONFLICT");
                            assertThat(String.valueOf(vals.get(2))).contains(d1Id);
                        });
                ObjectNode stealD1Ch = StrictJson.obj().put("name", "删导入后抢通道码").put("templateId", "fixed").put("startNow", false);
                stealD1Ch.putObject("overrides").putArray("channels")
                        .add(StrictJson.obj().put("channelId", "C1").put("name", "C1").put("gbId", d1ChGb));
                assertThatThrownBy(() -> app.devices().createDeviceDirectly("S1", stealD1Ch, null))
                        .isInstanceOf(V2Exception.class)
                        .extracting("httpStatus", "code", "message")
                        .satisfies(vals -> {
                            assertThat(vals.get(0)).isEqualTo(409);
                            assertThat(vals.get(1)).isEqualTo("RESOURCE_CONFLICT");
                            assertThat(String.valueOf(vals.get(2))).contains(d1Id);
                        });

                // REALLOCATE import allocates fresh identities (no conflict with D1).
                ObjectNode rDevEntry = StrictJson.obj().put("name", "重分配设备").put("templateId", "fixed");
                ObjectNode rSceneDoc = StrictJson.obj().put("formatVersion", "2").put("name", "重分配包");
                rSceneDoc.putArray("devices").add(rDevEntry);
                rSceneDoc.putArray("peers");
                byte[] rBytes = StrictJson.toBytes(rSceneDoc);
                ObjectNode rStageBody = StrictJson.obj()
                        .put("purpose", "SCENE").put("format", "JSON")
                        .put("sha256", StrictJson.sha256Hex(rBytes))
                        .put("contentBase64", Base64.getEncoder().encodeToString(rBytes));
                HttpResponse<String> rStageResp = http.send(HttpRequest.newBuilder(
                                URI.create("http://127.0.0.1:" + port + "/sim/v2/files"))
                        .header("Content-Type", "application/json")
                        .header("X-DS-Token", "tok")
                        .header("X-DS-Run", "run-e2e-imp")
                        .header("Idempotency-Key", "req-stage-2")
                        .POST(HttpRequest.BodyPublishers.ofString(rStageBody.toString())).build(),
                        HttpResponse.BodyHandlers.ofString());
                assertThat(rStageResp.statusCode()).isBetween(200, 202);
                String rStageOpId = StrictJson.MAPPER.readTree(rStageResp.body()).path("operationId").asText();
                String rFileId = ops.awaitTerminal(rStageOpId, 3000).path("fileId").asText();
                assertThat(rFileId).isNotBlank();

                ObjectNode rBody = StrictJson.obj().put("fileId", rFileId).put("name", "重分配导入").put("identity", "REALLOCATE");
                ObjectNode rPlan = app.scenes().previewImport(rBody, "fp-imp-r");
                String rScene = ops.awaitTerminal(app.scenes().executeImport(ops, "r-imp-r", "fp-imp-r",
                        rPlan.path("planId").asText(), rBody).path("operationId").asText(), 3000).path("sceneId").asText();
                ObjectNode rDev = app.devices().listDevices(rScene, null, null, null, null).get(0);
                assertThat(rDev.path("saved").path("identity").path("gbId").asText()).isNotEqualTo(d1Gb);
                assertThat(rDev.path("saved").path("channels").get(0).path("gbId").asText()).isNotEqualTo(d1ChGb);
            } finally {
                srv.stop(0);
            }
        }
    }

    @Test
    void applyConfigRollbackPreservesManualOffBindingWithoutAutoReRegister(@TempDir Path dir) throws Exception {
        java.util.concurrent.atomic.AtomicBoolean failStart = new java.util.concurrent.atomic.AtomicBoolean();
        java.util.concurrent.atomic.AtomicInteger regCalls = new java.util.concurrent.atomic.AtomicInteger();
        DeviceProtocolGateway gw = new DeviceProtocolGateway() {
            @Override public void startProtocol(String deviceId, String protocol, ObjectNode activeConfig, long gen) {
                if (failStart.compareAndSet(true, false)) throw new IllegalStateException("simulated start failure");
            }
            @Override public void stopProtocol(String deviceId, String protocol, long gen) {}
            @Override public RegistrationResult registerBinding(String deviceId, String bindingId, ObjectNode upper, long gen) {
                regCalls.incrementAndGet();
                return new RegistrationResult("REGISTERED", "OK", null);
            }
            @Override public void unregisterBinding(String deviceId, String bindingId, long gen) {}
            @Override public List<ObjectNode> probeOnvifRtspSource(String nvrId, String channelId, String ipcId, long gen) {
                return List.of();
            }
        };

        V2FileStore store = new V2FileStore(dir);
        InstanceRuntime rt = new InstanceRuntime(store, "run-mo", new Properties());
        PlanEngine plans = new PlanEngine("run-mo");
        SettingsService settings = new SettingsService(store, rt, plans, c -> {});
        DeploymentPolicy policy = new DeploymentPolicy(new Properties());
        StagedFileStore files = new StagedFileStore(store);
        IdentityAllocator ids = new IdentityAllocator();
        ResourceRegistry ports = new ResourceRegistry(settings, policy);
        TemplateService templates = new TemplateService(store, rt, plans);
        SceneService scenes = new SceneService(store, rt, plans, settings, files);
        GroupService groups = new GroupService(store, rt, plans, scenes);
        DeviceService devices = new DeviceService(store, rt, plans, settings, templates, scenes, groups, ids, ports, gw);

        try (OperationEngine ops = new OperationEngine(store, rt.instanceId(), rt.runId())) {
            ObjectNode req = StrictJson.obj().put("name", "回滚保留手动注销").put("templateId", "fixed").put("startNow", true);
            req.putObject("overrides").putArray("uppers").add(StrictJson.obj().put("peerId", "P1"));
            String devId = devices.createDeviceDirectly("S1", req, null);
            String bindingId = devices.getDevice("S1", devId).path("status").path("bindings").get(0).path("bindingId").asText();
            assertThat(devices.getDevice("S1", devId).path("status").path("bindings").get(0).path("state").asText())
                    .isEqualTo("REGISTERED");

            // Unregister manually -> MANUAL_OFF
            ops.awaitTerminal(devices.registration(ops, "r-unreg", "fp-unreg", "S1", devId, bindingId,
                    StrictJson.obj().put("action", "UNREGISTER")).path("operationId").asText(), 3000);
            assertThat(devices.getDevice("S1", devId).path("status").path("bindings").get(0).path("state").asText())
                    .isEqualTo("MANUAL_OFF");
            int regBefore = regCalls.get();

            // Attempt NOW patch removing uppers, failing inside gateway.startProtocol -> ROLLED_BACK
            failStart.set(true);
            ObjectNode badPatch = StrictJson.obj().put("apply", "NOW");
            badPatch.putObject("patch").putArray("uppers");
            ObjectNode plan = devices.previewConfigure("S1", devId, 1L, badPatch, "fp-bad-up");
            ObjectNode op = ops.awaitTerminal(devices.executeConfigure(ops, "r-bad-up", "fp-bad-up", "S1", devId, 1L,
                    plan.path("planId").asText(), badPatch).path("operationId").asText(), 3000);
            assertThat(op.path("state").asText()).isEqualTo("FAILED");
            assertThat(op.path("effect").asText()).isEqualTo("ROLLED_BACK");

            failStart.set(false);
            ObjectNode after = devices.getDevice("S1", devId);
            assertThat(after.path("status").path("bindings").get(0).path("state").asText()).isEqualTo("MANUAL_OFF");
            assertThat(regCalls.get()).isEqualTo(regBefore);
        }
    }
}
