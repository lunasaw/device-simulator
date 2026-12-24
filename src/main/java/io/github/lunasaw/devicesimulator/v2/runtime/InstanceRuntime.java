package io.github.lunasaw.devicesimulator.v2.runtime;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.devicesimulator.v2.http.OpenApiCatalog;
import io.github.lunasaw.devicesimulator.v2.http.StrictJson;
import io.github.lunasaw.devicesimulator.v2.store.V2FileStore;

import java.nio.file.Path;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/** Persistent instance identity, run generation, manifest revision, and global restore write-fence. */
public final class InstanceRuntime {
    private final V2FileStore store;
    private final Path manifestFile;
    private final String instanceId;
    private final String runId;
    private final String startedAt;
    private final Properties deploymentProps;
    private final AtomicLong instanceRevision = new AtomicLong(1);
    private volatile String defaultSceneId;
    private volatile int requestRetentionSeconds = 86400;
    private final ReentrantReadWriteLock restoreFence = new ReentrantReadWriteLock(true);

    public InstanceRuntime(V2FileStore store, String runId, Properties deploymentProps) {
        this.store = store;
        this.manifestFile = store.resolve("manifest.json");
        this.runId = runId;
        this.startedAt = StrictJson.nowUtc();
        this.deploymentProps = deploymentProps == null ? new Properties() : deploymentProps;

        ObjectNode manifest = store.readObject(manifestFile);
        if (manifest == null) {
            this.instanceId = this.deploymentProps.getProperty("v2.instanceId",
                    "ds-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12));
            this.defaultSceneId = "S1";
            this.instanceRevision.set(1L);
            persistManifest();
        } else {
            this.instanceId = manifest.path("instanceId").asText();
            this.defaultSceneId = manifest.path("defaultSceneId").asText("S1");
            this.instanceRevision.set(manifest.path("instanceRevision").asLong(1L));
            this.requestRetentionSeconds = manifest.path("requestRetentionSeconds").asInt(86400);
        }
    }

    public String instanceId() { return instanceId; }
    public String runId() { return runId; }
    public String startedAt() { return startedAt; }
    public String defaultSceneId() { return defaultSceneId; }
    public long instanceRevision() { return instanceRevision.get(); }
    public int requestRetentionSeconds() { return requestRetentionSeconds; }
    public Properties deploymentProps() { return deploymentProps; }
    public ReentrantReadWriteLock restoreFence() { return restoreFence; }

    public synchronized void setDefaultSceneId(String sceneId) {
        this.defaultSceneId = sceneId;
        this.instanceRevision.incrementAndGet();
        persistManifest();
    }

    public synchronized long bumpInstanceRevision() {
        long next = instanceRevision.incrementAndGet();
        persistManifest();
        return next;
    }

    public synchronized void reloadManifest() {
        ObjectNode manifest = store.readObject(manifestFile);
        if (manifest != null) {
            this.defaultSceneId = manifest.path("defaultSceneId").asText("S1");
            this.instanceRevision.set(manifest.path("instanceRevision").asLong(instanceRevision.get() + 1));
            this.requestRetentionSeconds = manifest.path("requestRetentionSeconds").asInt(86400);
        }
    }

    private void persistManifest() {
        ObjectNode m = StrictJson.obj()
                .put("schemaVersion", "2")
                .put("instanceId", instanceId)
                .put("defaultSceneId", defaultSceneId)
                .put("instanceRevision", instanceRevision.get())
                .put("requestRetentionSeconds", requestRetentionSeconds)
                .put("updatedAt", StrictJson.nowUtc());
        store.writeAtomic(manifestFile, m);
    }

    public ObjectNode instanceView(OpenApiCatalog catalog) {
        ObjectNode out = StrictJson.obj()
                .put("instanceId", instanceId)
                .put("runId", runId)
                .put("version", "0.1.0-SNAPSHOT")
                .put("contractVersion", catalog.contractVersion())
                .put("startedAt", startedAt)
                .put("defaultSceneId", defaultSceneId)
                .put("historyFrom", startedAt)
                .put("requestRetentionSeconds", requestRetentionSeconds);
        ArrayNode actions = out.putArray("supportedActions");
        for (String opId : catalog.allOperationIds()) actions.add(opId);
        return out;
    }
}
