package io.github.lunasaw.devicesimulator.v2;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.devicesimulator.v2.adapter.DeviceProtocolGateway;
import io.github.lunasaw.devicesimulator.v2.adapter.MediaSessionGateway;
import io.github.lunasaw.devicesimulator.v2.adapter.PeerProtocolGateway;
import io.github.lunasaw.devicesimulator.v2.adapter.PreviewStreamGateway;
import io.github.lunasaw.devicesimulator.v2.adapter.V2AdapterBundle;
import io.github.lunasaw.devicesimulator.v2.domain.DeviceService;
import io.github.lunasaw.devicesimulator.v2.domain.GroupService;
import io.github.lunasaw.devicesimulator.v2.domain.M2Routes;
import io.github.lunasaw.devicesimulator.v2.domain.M3Routes;
import io.github.lunasaw.devicesimulator.v2.domain.PhysicalStateService;
import io.github.lunasaw.devicesimulator.v2.domain.SceneService;
import io.github.lunasaw.devicesimulator.v2.domain.TemplateService;
import io.github.lunasaw.devicesimulator.v2.engine.OperationEngine;
import io.github.lunasaw.devicesimulator.v2.engine.PlanEngine;
import io.github.lunasaw.devicesimulator.v2.http.CursorCodec;
import io.github.lunasaw.devicesimulator.v2.http.OpenApiCatalog;
import io.github.lunasaw.devicesimulator.v2.http.StrictJson;
import io.github.lunasaw.devicesimulator.v2.http.V2HttpHandler;
import io.github.lunasaw.devicesimulator.v2.http.V2Router;
import io.github.lunasaw.devicesimulator.v2.lab.LabService;
import io.github.lunasaw.devicesimulator.v2.lab.M5Routes;
import io.github.lunasaw.devicesimulator.v2.lab.PreviewService;
import io.github.lunasaw.devicesimulator.v2.lab.TimelineService;
import io.github.lunasaw.devicesimulator.v2.peer.M4Routes;
import io.github.lunasaw.devicesimulator.v2.peer.PeerService;
import io.github.lunasaw.devicesimulator.v2.runtime.CapabilityCatalog;
import io.github.lunasaw.devicesimulator.v2.runtime.DeploymentPolicy;
import io.github.lunasaw.devicesimulator.v2.runtime.IdentityAllocator;
import io.github.lunasaw.devicesimulator.v2.runtime.InstanceRuntime;
import io.github.lunasaw.devicesimulator.v2.runtime.LogRingBuffer;
import io.github.lunasaw.devicesimulator.v2.runtime.M1Routes;
import io.github.lunasaw.devicesimulator.v2.runtime.M7Routes;
import io.github.lunasaw.devicesimulator.v2.runtime.ResourceRegistry;
import io.github.lunasaw.devicesimulator.v2.runtime.RuntimeCenterService;
import io.github.lunasaw.devicesimulator.v2.runtime.SettingsService;
import io.github.lunasaw.devicesimulator.v2.store.BackupManager;
import io.github.lunasaw.devicesimulator.v2.store.StagedFileStore;
import io.github.lunasaw.devicesimulator.v2.store.V2FileStore;
import io.github.lunasaw.devicesimulator.v2.task.M6Routes;
import io.github.lunasaw.devicesimulator.v2.task.RecipeService;
import io.github.lunasaw.devicesimulator.v2.task.ReportService;
import io.github.lunasaw.devicesimulator.v2.task.TestCenterService;

import java.nio.file.Path;
import java.time.Clock;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

/** Full DS2 v2 control plane application wiring all 138 OpenAPI operations across M1-M7. */
public final class V2Application implements AutoCloseable {
    private final OpenApiCatalog catalog;
    private final V2FileStore store;
    private final InstanceRuntime runtime;
    private final OperationEngine ops;
    private final PlanEngine plans;
    private final CursorCodec cursors;
    private final DeploymentPolicy policy;
    private final SettingsService settings;
    private final StagedFileStore files;
    private final CapabilityCatalog caps;
    private final IdentityAllocator ids;
    private final ResourceRegistry ports;
    private final LogRingBuffer logBuffer;
    private final V2AdapterBundle adapterBundle;
    private final TemplateService templates;
    private final SceneService scenes;
    private final GroupService groups;
    private final DeviceService devices;
    private final PhysicalStateService physical;
    private final PreviewService previews;
    private final PeerService peers;
    private final TimelineService timeline;
    private final LabService labs;
    private final RecipeService recipes;
    private final TestCenterService testCenter;
    private final ReportService reports;
    private final RuntimeCenterService runtimeCenter;
    private final BackupManager backups;
    private final V2Router router;
    private final V2HttpHandler httpHandler;
    private final AtomicBoolean closed = new AtomicBoolean();

    public V2Application(Path stateDir, String runId, String token, String pageToken, boolean web, Properties config) {
        this(stateDir, runId, token, pageToken, web, config,
                resolveModeFromConfig(config), null, Clock.systemUTC());
    }

    public static V2Application withLoopbackAdapters(Path stateDir, String runId, String token,
                                                     String pageToken, boolean web, Properties config) {
        return withLoopbackAdapters(stateDir, runId, token, pageToken, web, config, Clock.systemUTC());
    }

    public static V2Application withLoopbackAdapters(Path stateDir, String runId, String token,
                                                     String pageToken, boolean web, Properties config, Clock clock) {
        return new V2Application(stateDir, runId, token, pageToken, web, config,
                V2AdapterBundle.Mode.LOOPBACK, null, clock);
    }

    public V2Application(Path stateDir, String runId, String token, String pageToken, boolean web, Properties config,
                         DeviceProtocolGateway deviceGw, PeerProtocolGateway peerGw,
                         PreviewStreamGateway previewGw, MediaSessionGateway mediaGw, Clock clock) {
        this(stateDir, runId, token, pageToken, web, config, V2AdapterBundle.Mode.MOCK,
                V2AdapterBundle.custom(deviceGw, peerGw, previewGw, mediaGw), clock);
    }

    private static V2AdapterBundle.Mode resolveModeFromConfig(Properties config) {
        if (config != null) {
            String raw = config.getProperty("v2.adapters", "mock").strip();
            if ("loopback".equalsIgnoreCase(raw) || "real".equalsIgnoreCase(raw)) {
                return V2AdapterBundle.Mode.LOOPBACK;
            }
        }
        return V2AdapterBundle.Mode.MOCK;
    }

    private V2Application(Path stateDir, String runId, String token, String pageToken, boolean web, Properties config,
                          V2AdapterBundle.Mode mode, V2AdapterBundle customBundle, Clock clock) {
        Properties safeCfg = config == null ? new Properties() : config;
        String safeRunId = (runId == null || runId.isBlank()) ? UUID.randomUUID().toString() : runId;
        String safePageToken = (pageToken == null || pageToken.isBlank()) ? UUID.randomUUID().toString() : pageToken;
        Clock safeClock = clock == null ? Clock.systemUTC() : clock;

        this.catalog = OpenApiCatalog.load();
        this.store = new V2FileStore(stateDir);
        this.runtime = new InstanceRuntime(store, safeRunId, safeCfg);
        this.ops = new OperationEngine(store, runtime.instanceId(), runtime.runId());
        this.plans = new PlanEngine(runtime.runId());
        this.cursors = new CursorCodec();
        this.policy = new DeploymentPolicy(safeCfg);
        this.settings = new SettingsService(store, runtime, plans, c -> {});
        this.files = new StagedFileStore(store, safeClock);
        this.caps = new CapabilityCatalog(catalog);
        this.ids = new IdentityAllocator();
        this.ports = new ResourceRegistry(settings, policy);
        this.logBuffer = new LogRingBuffer(1000);
        this.adapterBundle = customBundle != null
                ? customBundle
                : (mode == V2AdapterBundle.Mode.LOOPBACK
                ? V2AdapterBundle.loopback(policy, safeCfg, logBuffer)
                : V2AdapterBundle.mock());

        this.templates = new TemplateService(store, runtime, plans);
        this.scenes = new SceneService(store, runtime, plans, settings, files);
        this.groups = new GroupService(store, runtime, plans, scenes);
        this.devices = new DeviceService(store, runtime, plans, settings, templates, scenes, groups, ids, ports,
                adapterBundle.deviceGateway());
        this.physical = new PhysicalStateService(devices, files, safeClock);
        this.physical.setPlanEngine(plans);
        this.previews = new PreviewService(scenes, devices, adapterBundle.previewGateway(), safeClock);
        this.peers = new PeerService(store, runtime, plans, settings, policy, scenes, devices, ports,
                adapterBundle.peerGateway());
        this.timeline = new TimelineService(runtime.runId(), scenes);
        this.labs = new LabService(runtime, plans, scenes, devices, physical, peers, previews, timeline, files,
                adapterBundle.mediaGateway());
        this.recipes = new RecipeService(store, runtime, plans, scenes, templates, ids);
        this.testCenter = new TestCenterService(store, runtime, plans, settings, files, scenes, templates, groups,
                devices, peers, ids, recipes);
        this.reports = new ReportService(store, runtime, plans, settings, files, scenes, devices, labs, timeline, testCenter);
        this.runtimeCenter = new RuntimeCenterService(runtime, ports, devices, peers, labs, logBuffer);
        this.backups = new BackupManager(store, runtime, plans, this::reloadAllAfterRestore);

        wireCrossServiceHooks();
        wireAdapterBridges();

        this.router = new V2Router(catalog);
        M1Routes.register(router, catalog, runtime, ops, plans, cursors, settings, policy, files, backups, caps);
        M2Routes.register(router, ops, cursors, scenes, templates, groups, labs::countActiveStreams);
        M3Routes.register(router, ops, cursors, devices, physical, previews, files);
        M4Routes.register(router, ops, cursors, peers);
        M5Routes.register(router, ops, cursors, labs, timeline);
        M6Routes.register(router, ops, cursors, recipes, testCenter);
        M7Routes.register(router, ops, cursors, reports, runtimeCenter);

        this.httpHandler = new V2HttpHandler(router, catalog, runtime.runId(), token, safePageToken, web);
        this.logBuffer.append("INFO", "DS2 v2 control plane initialized (" + router.registered().size()
                + " operations, adapters=" + adapterBundle.mode() + ")", null, null, null);
    }

    private void wireAdapterBridges() {
        adapterBundle.deviceGateway().attachStateBridge(new DeviceProtocolGateway.DeviceStateBridge() {
            @Override
            public ObjectNode deviceView(String deviceId) {
                return devices.deviceViewById(deviceId);
            }

            @Override
            public void applyProtocolPtz(String deviceId, String channelId, ObjectNode command) {
                String sid = devices.findSceneIdForDevice(deviceId);
                if (sid != null) {
                    physical.applyPtzCommand(sid, deviceId, channelId, command);
                }
            }

            @Override
            public void applyProtocolReboot(String deviceId) {
                String sid = devices.findSceneIdForDevice(deviceId);
                if (sid != null) {
                    devices.setPowerDirectly(sid, deviceId, "RESTART");
                }
            }

            @Override
            public void applyProtocolClock(String deviceId, String isoUtc) {
                // Device clock offset mutation kept isolated to device active clock
            }

            @Override
            public List<ObjectNode> grantedChannels(String deviceId, String peerId) {
                return devices.grantedChannelsByDeviceId(deviceId, peerId);
            }

            @Override
            public boolean isChannelGranted(String deviceId, String peerId, String channelId) {
                return devices.isChannelGrantedByDeviceId(deviceId, peerId, channelId);
            }

            @Override
            public List<ObjectNode> archiveSegments(String deviceId, String channelId, String fromIso, String toIso) {
                String sid = devices.findSceneIdForDevice(deviceId);
                if (sid == null) return List.of();
                try {
                    return physical.segments(sid, deviceId, channelId, fromIso, toIso);
                } catch (RuntimeException ignored) {
                    return List.of();
                }
            }

            @Override
            public boolean isFaultActive(String deviceId, String channelId, String faultType) {
                return physical.isFaultActiveByDeviceId(deviceId, channelId, faultType);
            }
        });
        if (adapterBundle.registry() != null) {
            adapterBundle.registry().setPeerConfigLookup(peers::peerActiveConfigById);
        }
    }

    private void wireCrossServiceHooks() {
        devices.setFaultAndSessionHooks(physical::findActivePowerLossFault, labs::activeSessionIdsForDevice);
        testCenter.setReportHook(reports::createReportFromTask);

        scenes.setHooks(new SceneService.SceneHooks() {
            @Override public int deviceCount(String sceneId) { return devices.countDevices(sceneId); }
            @Override public int runningDeviceCount(String sceneId) { return devices.countRunningDevices(sceneId); }
            @Override public int peerCount(String sceneId) { return peers.countPeers(sceneId); }
            @Override public List<String> activeSessions(String sceneId) { return labs.activeSessionIdsForScene(sceneId); }
            @Override public List<ObjectNode> previewStartIssues(String sceneId) { return devices.previewStartConflicts(sceneId); }

            @Override public void startSceneObjects(String sceneId) {
                peers.startScenePeers(sceneId);
                devices.startSceneDevices(sceneId);
            }

            @Override public void stopSceneObjects(String sceneId) {
                labs.stopSceneSessions(sceneId);
                devices.stopSceneDevices(sceneId);
                peers.stopScenePeers(sceneId);
            }

            @Override public void deleteSceneObjects(String sceneId) {
                labs.stopSceneSessions(sceneId);
                devices.deleteSceneDevices(sceneId);
                peers.deleteScenePeers(sceneId);
                groups.deleteSceneGroups(sceneId);
                recipes.deleteSceneRecipes(sceneId);
                testCenter.deleteSceneTasks(sceneId);
                // Instance-level reports are intentionally preserved after scene deletion
            }

            @Override public void copySceneObjects(String sourceSceneId, String targetSceneId, String identityMode) {
                Map<String, String> peerMap = peers.copyScenePeers(sourceSceneId, targetSceneId);
                Map<String, String> devMap = devices.copySceneDevices(sourceSceneId, targetSceneId, identityMode, peerMap);
                peers.remapLowerPeerReferences(targetSceneId, peerMap, devMap);
                recipes.copySceneRecipes(sourceSceneId, targetSceneId);
            }

            @Override public void importSceneObjects(String targetSceneId, ObjectNode sceneDocument, String identityMode) {
                if (sceneDocument == null) return;
                if (sceneDocument.path("peers").isArray()) {
                    for (var p : sceneDocument.path("peers")) {
                        if (p.isObject()) peers.createPeerDirectly(targetSceneId, (ObjectNode) p.deepCopy(), false);
                    }
                }
                if (sceneDocument.path("devices").isArray()) {
                    for (var d : sceneDocument.path("devices")) {
                        if (d.isObject()) {
                            ObjectNode req = (ObjectNode) d.deepCopy();
                            req.put("startNow", false);
                            if (!req.has("templateId")) req.put("templateId", "ipc-hd");
                            devices.createDeviceDirectly(targetSceneId, req,
                                    "PRESERVE".equals(identityMode) && req.has("identity") ? (ObjectNode) req.path("identity") : null);
                        }
                    }
                }
            }

            @Override public Map<String, String> provisionDemoObjects(String sceneId, String protocol, String viewId) {
                boolean isOnvif = "ONVIF".equals(protocol);
                String devId = devices.createDeviceDirectly(sceneId, StrictJson.obj()
                        .put("name", isOnvif ? "演示ONVIF球机" : "演示国标球机")
                        .put("templateId", "ptz")
                        .put("startNow", true), null);
                String peerRole = isOnvif ? "ONVIF_CLIENT" : "GB_UPPER";
                String peerId = peers.createPeerDirectly(sceneId, StrictJson.obj()
                        .put("name", isOnvif ? "演示ONVIF客户端" : "演示国标上级")
                        .put("source", "LOCAL")
                        .put("role", peerRole), true);
                Map<String, String> out = new LinkedHashMap<>();
                out.put("deviceId", devId);
                out.put("peerId", peerId);
                return out;
            }

            @Override public List<ObjectNode> resolveCandidates(String kind, String name, String sceneId) {
                List<ObjectNode> out = new ArrayList<>();
                if (kind == null || "DEVICE".equals(kind)) out.addAll(devices.resolveDevices(name, sceneId));
                if (kind == null || "PEER".equals(kind)) out.addAll(peers.resolvePeers(name, sceneId));
                if (kind == null || "GROUP".equals(kind)) {
                    for (ObjectNode sc : scenes.listScenes(null, null, null)) {
                        String sid = sc.path("sceneId").asText();
                        if (sceneId != null && !sceneId.equals(sid)) continue;
                        for (ObjectNode g : groups.list(sid)) {
                            String gn = g.path("name").asText();
                            if (name != null && !gn.contains(name) && !g.path("groupId").asText().equals(name)) continue;
                            ObjectNode c = StrictJson.obj().put("name", gn).put("sceneName", sc.path("name").asText());
                            c.set("target", StrictJson.obj().put("kind", "GROUP").put("id", g.path("groupId").asText()).put("sceneId", sid));
                            out.add(c);
                        }
                    }
                }
                if (kind == null || "TEMPLATE".equals(kind)) {
                    for (ObjectNode t : templates.list(null, null)) {
                        String tn = t.path("name").asText();
                        if (name != null && !tn.contains(name) && !t.path("templateId").asText().equals(name)) continue;
                        ObjectNode c = StrictJson.obj().put("name", tn);
                        c.set("target", StrictJson.obj().put("kind", "TEMPLATE").put("id", t.path("templateId").asText()));
                        out.add(c);
                    }
                }
                return out;
            }
        });

        backups.setHooks(
                () -> {
                    for (ObjectNode sc : scenes.listScenes(null, null, null)) {
                        String sid = sc.path("sceneId").asText();
                        labs.stopSceneSessions(sid);
                        devices.stopSceneDevices(sid);
                        peers.stopScenePeers(sid);
                    }
                },
                () -> {
                    List<ObjectNode> inv = new ArrayList<>();
                    inv.addAll(devices.allDeviceTargets());
                    inv.addAll(peers.allPeerTargets());
                    return inv;
                },
                labs::allActiveSessionIds
        );
    }

    private void reloadAllAfterRestore() {
        plans.clearAll();
        cursors.invalidateAll();
        ports.clearAll();
        labs.clearAll();
        previews.clearAll();
        timeline.clearAll();
        physical.clearAll();
        settings.reloadFromDisk();
        templates.reloadFromDisk();
        scenes.reloadFromDisk();
        groups.reloadFromDisk();
        devices.reloadFromDisk();
        peers.reloadFromDisk();
        recipes.reloadFromDisk();
        testCenter.reloadFromDisk();
        reports.reloadFromDisk();
    }

    public OpenApiCatalog catalog() { return catalog; }
    public InstanceRuntime runtime() { return runtime; }
    public OperationEngine operations() { return ops; }
    public V2Router router() { return router; }
    public V2HttpHandler httpHandler() { return httpHandler; }
    public SceneService scenes() { return scenes; }
    public DeviceService devices() { return devices; }
    public PeerService peers() { return peers; }
    public LabService labs() { return labs; }
    public TestCenterService testCenter() { return testCenter; }
    public ReportService reports() { return reports; }
    public LogRingBuffer logBuffer() { return logBuffer; }
    public V2AdapterBundle adapterBundle() { return adapterBundle; }
    public ResourceRegistry ports() { return ports; }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) return;
        try {
            for (ObjectNode sc : scenes.listScenes(null, null, null)) {
                String sid = sc.path("sceneId").asText();
                try { labs.stopSceneSessions(sid); } catch (RuntimeException ignored) {}
                try { devices.stopSceneDevices(sid); } catch (RuntimeException ignored) {}
                try { peers.stopScenePeers(sid); } catch (RuntimeException ignored) {}
            }
        } catch (RuntimeException ignored) {}
        try { previews.clearAll(); } catch (RuntimeException ignored) {}
        try { adapterBundle.close(); } catch (RuntimeException ignored) {}
        try { ports.clearAll(); } catch (RuntimeException ignored) {}
        ops.close();
    }
}
