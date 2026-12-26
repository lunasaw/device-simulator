package io.github.lunasaw.devicesimulator.v2.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.devicesimulator.v2.engine.OperationEngine;
import io.github.lunasaw.devicesimulator.v2.engine.PlanEngine;
import io.github.lunasaw.devicesimulator.v2.http.*;
import io.github.lunasaw.devicesimulator.v2.store.BackupManager;
import io.github.lunasaw.devicesimulator.v2.store.StagedFileStore;
import io.github.lunasaw.devicesimulator.v2.store.V2FileStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SettingsAndBackupTest {

    @Test
    void supportsSettingsPreviewDeferredApplyRollbackAndHeaderBodyRevisionCheck(@TempDir Path dir) throws Exception {
        V2FileStore store = new V2FileStore(dir);
        InstanceRuntime runtime = new InstanceRuntime(store, "run-1", new Properties());
        PlanEngine plans = new PlanEngine("run-1");
        AtomicBoolean failNextApply = new AtomicBoolean(false);
        SettingsService settings = new SettingsService(store, runtime, plans, cfg -> {
            if (failNextApply.getAndSet(false)) throw new IllegalStateException("simulated port bind failure");
        });

        try (OperationEngine ops = new OperationEngine(store, runtime.instanceId(), runtime.runId())) {
            ObjectNode initial = settings.getState();
            assertThat(initial.path("revision").asLong()).isEqualTo(1L);
            assertThat(initial.path("applyState").asText()).isEqualTo("ACTIVE");

            ObjectNode nextCfg = (ObjectNode) initial.path("active").deepCopy();
            nextCfg.put("maxDevices", 80);
            ObjectNode body = StrictJson.obj().set("config", nextCfg);
            body.put("apply", "LATER");

            // Preview
            ObjectNode plan = settings.previewConfigure(1L, body, "fp-1");
            assertThat(plan.path("executable").asBoolean()).isTrue();
            String planId = plan.path("planId").asText();

            // Execute LATER -> saved revision 2, active stays 1
            ObjectNode rcpt = settings.executeConfigure(ops, "req-set-1", "fp-1", 1L, planId, body);
            ObjectNode done = ops.awaitTerminal(rcpt.path("operationId").asText(), 3000);
            assertThat(done.path("state").asText()).isEqualTo("SUCCEEDED");
            assertThat(done.path("effect").asText()).isEqualTo("PENDING");
            ObjectNode afterLater = settings.getState();
            assertThat(afterLater.path("revision").asLong()).isEqualTo(2L);
            assertThat(afterLater.path("activeRevision").asLong()).isEqualTo(1L);
            assertThat(afterLater.path("applyState").asText()).isEqualTo("PENDING");

            // applySettings rejects mismatched If-Match vs body revision (400 INVALID_INPUT)
            ObjectNode badApply = StrictJson.obj().put("revision", 2).put("action", "APPLY");
            assertThatThrownBy(() -> settings.previewApply(1L, badApply, "fp-bad"))
                    .isInstanceOf(V2Exception.class)
                    .extracting("httpStatus", "code").containsExactly(400, "INVALID_INPUT");

            // Simulate apply failure -> rolls back active, bumps revision to 3 so stale rev 2 is rejected
            failNextApply.set(true);
            ObjectNode applyBody = StrictJson.obj().put("revision", 2).put("action", "APPLY");
            ObjectNode applyPlan = settings.previewApply(2L, applyBody, "fp-apply-1");
            ObjectNode applyRcpt = settings.executeApply(ops, "req-apply-1", "fp-apply-1", 2L,
                    applyPlan.path("planId").asText(), applyBody);
            ObjectNode applyDone = ops.awaitTerminal(applyRcpt.path("operationId").asText(), 3000);
            assertThat(applyDone.path("state").asText()).isEqualTo("FAILED");
            assertThat(applyDone.path("effect").asText()).isEqualTo("ROLLED_BACK");

            ObjectNode afterRollback = settings.getState();
            assertThat(afterRollback.path("revision").asLong()).isEqualTo(3L);
            assertThat(afterRollback.path("activeRevision").asLong()).isEqualTo(3L);
            assertThat(afterRollback.path("active").path("maxDevices").asInt()).isEqualTo(50);

            // Stale client with revision 2 gets 412 STALE_REVISION
            assertThatThrownBy(() -> settings.previewConfigure(2L, body, "fp-stale"))
                    .isInstanceOf(V2Exception.class)
                    .extracting("httpStatus", "code").containsExactly(412, "STALE_REVISION");
        }
    }

    @Test
    void staleRevisionReturnsSavedVsCandidateRedactedDiffEvenAfterImmediateApply(@TempDir Path dir) throws Exception {
        V2FileStore store = new V2FileStore(dir);
        InstanceRuntime runtime = new InstanceRuntime(store, "run-1", new Properties());
        PlanEngine plans = new PlanEngine("run-1");
        SettingsService settings = new SettingsService(store, runtime, plans, cfg -> {});

        try (OperationEngine ops = new OperationEngine(store, runtime.instanceId(), runtime.runId())) {
            // Prior writer saves with apply=NOW -> active == saved, revision == 2.
            ObjectNode initial = settings.getState();
            ObjectNode v2Cfg = (ObjectNode) initial.path("saved").deepCopy();
            v2Cfg.put("maxDevices", 80).put("logDays", 14);
            ObjectNode v2Body = StrictJson.obj().set("config", v2Cfg);
            v2Body.put("apply", "NOW");
            String v2Plan = settings.previewConfigure(1L, v2Body, "fp-v2").path("planId").asText();
            ObjectNode v2Done = ops.awaitTerminal(
                    settings.executeConfigure(ops, "req-v2", "fp-v2", 1L, v2Plan, v2Body).path("operationId").asText(), 3000);
            assertThat(v2Done.path("state").asText()).isEqualTo("SUCCEEDED");
            assertThat(settings.getState().path("applyState").asText()).isEqualTo("ACTIVE");

            // Stale caller based on rev 1 submits maxDevices=90 plus a sensitive field -> 412 with redacted diff vs saved.
            ObjectNode staleCfg = (ObjectNode) initial.path("saved").deepCopy();
            staleCfg.put("maxDevices", 90).put("password", "top-secret-value");
            ObjectNode staleBody = StrictJson.obj().set("config", staleCfg);
            staleBody.put("apply", "NOW");

            assertThatThrownBy(() -> settings.previewConfigure(1L, staleBody, "fp-stale-prev"))
                    .isInstanceOf(V2Exception.class)
                    .satisfies(ex -> {
                        V2Exception v2e = (V2Exception) ex;
                        assertThat(v2e.httpStatus).isEqualTo(412);
                        assertThat(v2e.code).isEqualTo("STALE_REVISION");
                        JsonNode changes = v2e.toErrorBody(runtime.runId(), "req-x", StrictJson.nowUtc()).path("error").path("changes");
                        assertThat(changes).isNotEmpty();
                        assertThat(changes).anySatisfy(c -> {
                            assertThat(c.path("path").asText()).isEqualTo("/maxDevices");
                            assertThat(c.path("before").asText()).isEqualTo("80");
                            assertThat(c.path("after").asText()).isEqualTo("90");
                        });
                        assertThat(changes).anySatisfy(c -> {
                            assertThat(c.path("path").asText()).isEqualTo("/password");
                            assertThat(c.path("after").asText()).isEqualTo("***");
                        });
                        assertThat(changes.toString()).doesNotContain("top-secret-value");
                    });

            assertThatThrownBy(() -> settings.executeConfigure(ops, "req-stale-exec", "fp-stale-exec", 1L, "plan-old", staleBody))
                    .isInstanceOf(V2Exception.class)
                    .satisfies(ex -> {
                        V2Exception v2e = (V2Exception) ex;
                        assertThat(v2e.httpStatus).isEqualTo(412);
                        assertThat(v2e.code).isEqualTo("STALE_REVISION");
                        JsonNode changes = v2e.toErrorBody(runtime.runId(), "req-y", StrictJson.nowUtc()).path("error").path("changes");
                        assertThat(changes).anySatisfy(c -> {
                            assertThat(c.path("path").asText()).isEqualTo("/maxDevices");
                            assertThat(c.path("before").asText()).isEqualTo("80");
                            assertThat(c.path("after").asText()).isEqualTo("90");
                        });
                    });

            // Malformed stale body (missing/non-object config) still preserves 412 STALE_REVISION.
            ObjectNode malformed = StrictJson.obj().put("config", "not-an-object").put("apply", "NOW");
            assertThatThrownBy(() -> settings.previewConfigure(1L, malformed, "fp-malformed"))
                    .isInstanceOf(V2Exception.class)
                    .extracting("httpStatus", "code").containsExactly(412, "STALE_REVISION");

            // Stale applySettings still raises 412 STALE_REVISION (no candidate config -> active vs saved fallback).
            ObjectNode staleApply = StrictJson.obj().put("revision", 1).put("action", "APPLY");
            assertThatThrownBy(() -> settings.previewApply(1L, staleApply, "fp-stale-apply"))
                    .isInstanceOf(V2Exception.class)
                    .extracting("httpStatus", "code").containsExactly(412, "STALE_REVISION");
        }
    }

    @Test
    void enforcesBackupRestoreStalePlanAndAtomicRollback(@TempDir Path dir) throws Exception {
        V2FileStore store = new V2FileStore(dir);
        InstanceRuntime runtime = new InstanceRuntime(store, "run-1", new Properties());
        PlanEngine plans = new PlanEngine("run-1");
        SettingsService settings = new SettingsService(store, runtime, plans, cfg -> {});
        BackupManager backups = new BackupManager(store, runtime, plans, settings::reloadFromDisk);

        try (OperationEngine ops = new OperationEngine(store, runtime.instanceId(), runtime.runId())) {
            // Create backup at maxDevices=50
            ObjectNode bkRcpt = backups.createBackup(ops, "req-bk-1", "fp-bk-1", "before-change");
            ObjectNode bkDone = ops.awaitTerminal(bkRcpt.path("operationId").asText(), 3000);
            assertThat(bkDone.path("state").asText()).isEqualTo("SUCCEEDED");
            var list = backups.listBackups();
            assertThat(list).hasSize(1);
            String backupId = list.get(0).path("backupId").asText();

            // Modify settings to maxDevices=77 (NOW)
            ObjectNode cfg = (ObjectNode) settings.getState().path("active").deepCopy();
            cfg.put("maxDevices", 77);
            ObjectNode cfgBody = StrictJson.obj().set("config", cfg);
            cfgBody.put("apply", "NOW");
            String p1 = settings.previewConfigure(1L, cfgBody, "fp-c1").path("planId").asText();
            ops.awaitTerminal(settings.executeConfigure(ops, "req-c1", "fp-c1", 1L, p1, cfgBody).path("operationId").asText(), 3000);
            assertThat(settings.getState().path("active").path("maxDevices").asInt()).isEqualTo(77);

            // Preview restore (no If-Match required per P2/P3)
            ObjectNode restoreBody = StrictJson.obj().put("confirm", "RESTORE");
            ObjectNode restorePlan = backups.previewRestore(backupId, restoreBody, "fp-res-1");
            assertThat(restorePlan.path("executable").asBoolean()).isTrue();
            assertThat(restorePlan.path("requiresConfirmation").asBoolean()).isTrue();
            String restorePlanId = restorePlan.path("planId").asText();

            // Missing X-DS-Confirm -> 428 PLAN_REQUIRED
            assertThatThrownBy(() -> backups.executeRestore(ops, "req-res-noconf", "fp-res-1",
                    backupId, restorePlanId, false, restoreBody))
                    .isInstanceOf(V2Exception.class)
                    .extracting("httpStatus", "code").containsExactly(428, "PLAN_REQUIRED");

            // Mutate instance revision after preview -> original plan becomes 409 STALE_PLAN (Review Focus #2)
            runtime.bumpInstanceRevision();
            assertThatThrownBy(() -> backups.executeRestore(ops, "req-res-stale", "fp-res-1",
                    backupId, restorePlanId, true, restoreBody))
                    .isInstanceOf(V2Exception.class)
                    .extracting("httpStatus", "code").containsExactly(409, "STALE_PLAN");

            // Fresh preview + confirm succeeds and restores maxDevices back to 50
            ObjectNode freshPlan = backups.previewRestore(backupId, restoreBody, "fp-res-2");
            ObjectNode resRcpt = backups.executeRestore(ops, "req-res-ok", "fp-res-2",
                    backupId, freshPlan.path("planId").asText(), true, restoreBody);
            ObjectNode resDone = ops.awaitTerminal(resRcpt.path("operationId").asText(), 3000);
            assertThat(resDone.path("state").asText()).isEqualTo("SUCCEEDED");
            assertThat(settings.getState().path("active").path("maxDevices").asInt()).isEqualTo(50);
        }
    }

    @Test
    void capabilityCatalogListsAllActionsWithHonestSupportLevels() {
        OpenApiCatalog catalog = OpenApiCatalog.load();
        CapabilityCatalog caps = new CapabilityCatalog(catalog);
        var all = caps.query(null, null, null, null, null, null);
        assertThat(all).hasSize(138);
        var gb2011 = caps.query(null, null, null, "play", "2011", null);
        assertThat(gb2011).allSatisfy(c -> assertThat(c.path("support").asText()).isEqualTo("UNVERIFIED"));
    }
}
