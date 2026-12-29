package io.github.lunasaw.devicesimulator.v2;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.devicesimulator.v2.adapter.DeviceProtocolGateway;
import io.github.lunasaw.devicesimulator.v2.adapter.MediaSessionGateway;
import io.github.lunasaw.devicesimulator.v2.adapter.PeerProtocolGateway;
import io.github.lunasaw.devicesimulator.v2.adapter.PreviewStreamGateway;
import io.github.lunasaw.devicesimulator.v2.adapter.V2AdapterBundle;
import io.github.lunasaw.devicesimulator.v2.domain.AuthorityChange;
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
import io.github.lunasaw.devicesimulator.v2.media.SourceCatalog;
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
    private final SourceCatalog sourceCatalog;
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
        this.settings = new SettingsService(store, runtime, plans, c -> {}, policy.listenerRange());
        this.files = new StagedFileStore(store, safeClock);
        this.ids = new IdentityAllocator();
        this.ports = new ResourceRegistry(settings, policy);
        this.logBuffer = new LogRingBuffer(1000);
        this.adapterBundle = customBundle != null
                ? customBundle
                : (mode == V2AdapterBundle.Mode.LOOPBACK
                ? V2AdapterBundle.loopback(policy, safeCfg, logBuffer, safeClock, runtime.instanceId(), runtime.runId())
                : V2AdapterBundle.mock());

        this.templates = new TemplateService(store, runtime, plans);
        this.scenes = new SceneService(store, runtime, plans, settings, files);
        this.groups = new GroupService(store, runtime, plans, scenes);
        this.devices = new DeviceService(store, runtime, plans, settings, templates, scenes, groups, ids, ports,
                adapterBundle.deviceGateway());
        this.physical = new PhysicalStateService(devices, files, safeClock);
        this.sourceCatalog = new SourceCatalog(safeClock, devices::getChannel, customBundle == null);
        this.physical.setPlanEngine(plans);
        this.previews = new PreviewService(scenes, devices, adapterBundle.previewGateway(), safeClock, sourceCatalog);
        this.peers = new PeerService(store, runtime, plans, settings, policy, scenes, devices, ports,
                adapterBundle.peerGateway());
        this.timeline = new TimelineService(runtime.runId(), scenes);
        this.labs = new LabService(runtime, plans, scenes, devices, physical, peers, previews, timeline, files,
                adapterBundle.mediaGateway(), safeClock, policy);
        this.caps = new CapabilityCatalog(catalog, labs::checkCapability);
        this.recipes = new RecipeService(store, runtime, plans, scenes, templates, ids);
        this.testCenter = new TestCenterService(store, runtime, plans, settings, files, scenes, templates, groups,
                devices, peers, ids, recipes);
        this.testCenter.bindAdapters(adapterBundle);
        this.reports = new ReportService(store, runtime, plans, settings, files, scenes, devices, labs, timeline, testCenter);
        this.runtimeCenter = new RuntimeCenterService(runtime, ports, devices, peers, labs, logBuffer);
        this.backups = new BackupManager(store, runtime, plans, this::reloadAllAfterRestore);

        wireCrossServiceHooks();
        wireAdapterBridges();
        peers.startConfiguredPeers();
        settings.setSettingsValidator(cfg -> {
            List<ObjectNode> issues = new ArrayList<>();
            String ip = cfg.path("network").path("bindIp").asText("").strip();
            if (!ip.isBlank() || cfg.path("network").has("advertisedIp")) {
                try {
                    policy.validateBindAddress(ip, "/config/network/bindIp");
                    policy.resolveAdvertisedIp(ip, cfg.path("network"));
                } catch (io.github.lunasaw.devicesimulator.v2.http.V2Exception ex) {
                    issues.add(ex.toIssueNode());
                }
            }
            return issues;
        });
        settings.setRuntimeApplier(peers::rebindInheritingPeers);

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

    /** Safe synthetic media catalog used by device/channel snapshots and runtime tests. */
    public SourceCatalog sourceCatalog() {
        return sourceCatalog;
    }

    private void wireAdapterBridges() {
        adapterBundle.peerGateway().onUpperEvent(event -> {
            if (!peers.accepts(event)) return;
            if (event.leaseId() != null && ("EXPIRED".equals(event.method())
                    || "UNREGISTER".equals(event.method()) && event.sipStatus() == 200)) {
                labs.revoke(AuthorityChange.lease(event.sceneId(), event.upperPeerId(), event.leaseId()), ops);
            }
            timeline.recordUpper(event, peers.registrations(event.sceneId(), event.upperPeerId()));
        });
        adapterBundle.deviceGateway().attachStateBridge(new DeviceProtocolGateway.DeviceStateBridge() {
            @Override
            public ObjectNode deviceView(String deviceId) {
                return devices.deviceViewById(deviceId);
            }

            @Override
            public void retryRegistration(String deviceId, String peerId, long generation,
                                          java.util.function.BooleanSupplier pending) {
                devices.retryRegistration(deviceId, peerId, generation, pending);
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
            public boolean applyProtocolRecording(String deviceId, String channelId, boolean start) {
                String sid = devices.findSceneIdForDevice(deviceId);
                return sid != null && physical.record(sid, deviceId, channelId, start);
            }

            @Override
            public List<ObjectNode> channelAlarms(String deviceId, String channelId) {
                String sid = devices.findSceneIdForDevice(deviceId);
                return sid == null ? List.of() : physical.alarmHistory(sid, deviceId, channelId);
            }

            @Override
            public boolean resetAlarms(String deviceId, String channelId, java.util.Set<String> ids) {
                String sid = devices.findSceneIdForDevice(deviceId);
                if (sid == null) return false;
                physical.resetAlarms(sid, deviceId, channelId, ids);
                return true;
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

            @Override
            public void onInboundInvite(DeviceProtocolGateway.InboundInviteEvent event) {
                testCenter.observeInbound(event.deviceId(), event.deviceGeneration(), event.peerId(), true, event.channelId(), false);
                labs.onInboundInvite(event, ops);
            }

            @Override
            public void onInboundAck(DeviceProtocolGateway.InboundAckEvent event) {
                testCenter.observeStream(event.deviceId(), event.deviceGeneration(), event.peerId(), event.dialogKey(), 0, -1);
                labs.onInboundAck(event, ops);
            }

            @Override
            public void onInboundSenderProgress(DeviceProtocolGateway.InboundSenderStats stats) {
                testCenter.observeStream(stats.deviceId(), stats.deviceGeneration(), null, stats.dialogKey(), stats.sentBytes(), stats.elapsedMs());
                labs.onInboundSenderProgress(stats, ops);
            }

            @Override
            public void onInboundAudio(DeviceProtocolGateway.InboundAudioStats stats) {
                labs.onInboundAudio(stats, ops);
            }

            @Override
            public void onInboundCancel(DeviceProtocolGateway.InboundCancelEvent event) {
                labs.onInboundCancel(event, ops);
            }

            @Override
            public void onInboundBye(DeviceProtocolGateway.InboundByeEvent event) {
                testCenter.observeStream(event.deviceId(), event.deviceGeneration(), event.peerId(), event.dialogKey(), -1, 0);
                labs.onInboundBye(event, ops);
            }

            @Override
            public void onInboundMessage(DeviceProtocolGateway.InboundMessageEvent event) {
                testCenter.observeInbound(event.deviceId(), event.deviceGeneration(), event.peerId(), event.sipStatus() / 100 == 2,
                        event.channelId(), "Catalog".equals(event.cmdType()));
                labs.onInboundMessage(event);
            }

            @Override
            public void onInboundSubscribe(DeviceProtocolGateway.InboundSubscribeEvent event) {
                testCenter.observeInbound(event.deviceId(), event.deviceGeneration(), event.peerId(), event.sipStatus() / 100 == 2);
                labs.onInboundSubscribe(event);
            }

            @Override
            public void onInboundOnvifSoap(DeviceProtocolGateway.InboundOnvifSoapEvent event) {
                testCenter.observeInbound(event.deviceId(), event.deviceGeneration(), null, event.success());
                labs.onInboundOnvifSoap(event);
            }

            @Override
            public void onInboundRtspEvent(DeviceProtocolGateway.InboundRtspEvent event) {
                testCenter.observeInbound(event.deviceId(), event.deviceGeneration(), null, event.rtspStatus() / 100 == 2);
                labs.onInboundRtspEvent(event);
            }

            @Override
            public void onInboundRtspPlay(DeviceProtocolGateway.InboundRtspPlayEvent event) {
                testCenter.observeStream(event.deviceId(), event.deviceGeneration(), null, event.rtspSession(), 0, -1);
                labs.onInboundRtspPlay(event, ops);
            }

            @Override
            public void onInboundRtspSenderProgress(DeviceProtocolGateway.InboundRtspSenderStats stats) {
                testCenter.observeStream(stats.deviceId(), stats.deviceGeneration(), null, stats.rtspSession(), stats.sentBytes(), stats.elapsedMs());
                labs.onInboundRtspSenderProgress(stats, ops);
            }

            @Override
            public void onInboundRtspRelease(DeviceProtocolGateway.InboundRtspReleaseEvent event) {
                testCenter.observeStream(event.deviceId(), event.deviceGeneration(), null, event.rtspSession(), -1, 0);
                labs.onInboundRtspRelease(event, ops);
            }
        });
        if (adapterBundle.registry() != null) {
            adapterBundle.registry().setPeerConfigLookup(peers::peerActiveConfigById);
            adapterBundle.registry().setSceneGbUpperResolver(peers::resolveGbUpper);
            adapterBundle.registry().setGbUpperResolver((deviceId, peerId, credentialRef) -> {
                String sid = devices.findSceneIdForDevice(deviceId);
                if (sid == null) sid = peers.findSceneIdForPeer(deviceId);
                return peers.resolveGbUpper(sid, peerId, credentialRef);
            });
            adapterBundle.registry().setExternalOnvifResolver(peers::resolveExternalOnvif);
        }
    }

    private void wireCrossServiceHooks() {
        devices.setAuthorityHooks(change -> {
            labs.revoke(change, ops);
            adapterBundle.peerGateway().onAuthorityChange(change);
        }, labs::guardRegistration);
        devices.setLocalChannelObserver(previews::releaseLocal);
        devices.setUpperTransportLookup(peers::sipTransport);
        peers.setAuthorityObserver(change -> {
            labs.revoke(change, ops);
            adapterBundle.peerGateway().onAuthorityChange(change);
        });
        devices.setFaultAndSessionHooks(physical::findActivePowerLossFault, labs::activeSessionIdsForDevice);
        devices.setRegistrationObserver((sceneId, labId, opId, devId, peerId, bindingId, action,
                                         observation, msg, phase, elapsedMs, fields, rawRedacted, stageState, issue) -> {
            ObjectNode devTarget = StrictJson.obj().put("kind", "DEVICE").put("id", devId).put("sceneId", sceneId);
            ObjectNode peerTarget = StrictJson.obj().put("kind", "PEER").put("id", peerId).put("sceneId", sceneId);
            String evId = timeline.append(sceneId, devTarget, peerTarget,
                    observation, "SIP", msg, phase, opId, labId, null, bindingId, null, null,
                    "reg-" + opId, rawRedacted, elapsedMs, fields);
            if (labId != null && !labId.isBlank()) {
                ObjectNode st = StrictJson.obj().put("phase", phase).put("state", stageState).put("elapsedMs", elapsedMs);
                if (issue != null) st.set("issue", issue.deepCopy());
                List<ObjectNode> params = List.of(
                        StrictJson.obj().put("key", "/action").put("value", action).put("type", "STRING").put("location", "BODY"),
                        StrictJson.obj().put("key", "/bindingId").put("value", bindingId).put("type", "STRING").put("location", "PATH"));
                labs.recordExternalAction(sceneId, labId, opId, "registration", devTarget, peerTarget,
                        params, List.of(st), List.of("核对 binding.state、sipStatus 与 upperRegistered"), evId);
            }
        });
        physical.setAlarmObserver((sceneId, labId, opId, devId, channelId, alarmId, action, type, deliveries) -> {
            ObjectNode devTarget = StrictJson.obj().put("kind", "DEVICE").put("id", devId).put("sceneId", sceneId);
            List<ObjectNode> params = List.of(
                    StrictJson.obj().put("key", "/action").put("value", action).put("type", "STRING").put("location", "BODY"),
                    StrictJson.obj().put("key", "/channelId").put("value", channelId).put("type", "STRING").put("location", "PATH"));
            if (deliveries != null && !deliveries.isEmpty()) {
                for (var d : deliveries) {
                    ObjectNode peerTarget = StrictJson.obj().put("kind", "PEER").put("id", d.peerId()).put("sceneId", sceneId);
                    String observation = switch (d.state()) {
                        case "CONFIRMED" -> "CONFIRMED";
                        case "SENT", "UNCONFIRMED" -> "SENT";
                        default -> d.sipStatus() == null ? "LOCAL" : "RECEIVED";
                    };
                    List<ObjectNode> fields = new ArrayList<>();
                    fields.add(StrictJson.obj().put("key", "alarmId").put("value", alarmId));
                    if (type != null && !type.isBlank()) fields.add(StrictJson.obj().put("key", "alarmType").put("value", type));
                    fields.add(StrictJson.obj().put("key", "action").put("value", action));
                    fields.add(StrictJson.obj().put("key", "channelId").put("value", channelId));
                    fields.add(StrictJson.obj().put("key", "deliveryState").put("value", d.state()));
                    if (d.sipStatus() != null) fields.add(StrictJson.obj().put("key", "sipStatus").put("value", String.valueOf(d.sipStatus())));
                    String msg = "Alarm " + (type == null || type.isBlank() ? alarmId : type)
                            + " -> " + d.state() + (d.sipStatus() != null ? " (SIP " + d.sipStatus() + ")" : "");
                    String evId = timeline.append(sceneId, devTarget, peerTarget,
                            observation, "GB28181".equals(d.protocol()) ? "SIP" : "CONTROL", msg,
                            "NOTIFY", opId, labId, null, d.bindingId().isBlank() ? null : d.bindingId(), null, null,
                            "alarm-" + alarmId, d.rawRedacted(), d.elapsedMs(), fields);
                    if (labId != null && !labId.isBlank()) {
                        String stState = "CONFIRMED".equals(d.state()) ? "SUCCEEDED"
                                : ("UNCONFIRMED".equals(d.state()) ? "UNCONFIRMED" : "FAILED");
                        labs.recordExternalAction(sceneId, labId, opId, "alarm", devTarget, peerTarget, params,
                                List.of(StrictJson.obj().put("phase", "NOTIFY").put("state", stState)),
                                List.of("核对 alarm.deliveries[].state 与上级实际收到通知"), evId);
                    }
                }
            } else {
                List<ObjectNode> fields = new ArrayList<>();
                fields.add(StrictJson.obj().put("key", "alarmId").put("value", alarmId));
                if (type != null && !type.isBlank()) fields.add(StrictJson.obj().put("key", "alarmType").put("value", type));
                fields.add(StrictJson.obj().put("key", "action").put("value", action));
                fields.add(StrictJson.obj().put("key", "channelId").put("value", channelId));
                fields.add(StrictJson.obj().put("key", "deliveryCount").put("value", "0"));
                String msg = "CLEAR".equals(action)
                        ? "Alarm " + alarmId + " cleared (local)"
                        : "Alarm " + (type == null || type.isBlank() ? alarmId : type) + " (no delivery evidence)";
                String evId = timeline.append(sceneId, devTarget, devTarget,
                        "LOCAL", "CONTROL", msg, "TRIGGER", opId, labId, null, null, null, null,
                        "alarm-" + alarmId, null, 0L, fields);
                if (labId != null && !labId.isBlank()) {
                    labs.recordExternalAction(sceneId, labId, opId, "alarm", devTarget, devTarget, params,
                            List.of(StrictJson.obj().put("phase", "TRIGGER").put("state", "UNCONFIRMED")),
                            List.of("当前没有协议投递证据，请核对报警目标与授权"), evId);
                }
            }
        });
        physical.setLowerAlarmForwarder((sceneId, labId, opId, devId, channelId, alarmId, type, alarm) -> {
            var forwarded = peers.forwardLowerAlarm(sceneId, devId, channelId, alarm);
            for (var f : forwarded) {
                var d = f.evidence();
                ObjectNode lowerTarget = StrictJson.obj().put("kind", "PEER").put("id", f.lowerPeerId()).put("sceneId", sceneId);
                ObjectNode upperTarget = StrictJson.obj().put("kind", "PEER").put("id", d.peerId()).put("sceneId", sceneId);
                String observation = switch (d.state()) {
                    case "CONFIRMED" -> "CONFIRMED";
                    case "SENT", "UNCONFIRMED" -> "SENT";
                    default -> d.sipStatus() == null ? "LOCAL" : "RECEIVED";
                };
                List<ObjectNode> fields = new ArrayList<>();
                fields.add(StrictJson.obj().put("key", "alarmId").put("value", alarmId));
                if (type != null && !type.isBlank()) fields.add(StrictJson.obj().put("key", "alarmType").put("value", type));
                fields.add(StrictJson.obj().put("key", "sourceDeviceId").put("value", f.sourceDeviceId()));
                fields.add(StrictJson.obj().put("key", "sourceChannelId").put("value", f.sourceChannelId()));
                fields.add(StrictJson.obj().put("key", "channelId").put("value", f.lowerChannelId()));
                fields.add(StrictJson.obj().put("key", "deliveryState").put("value", d.state()));
                if (d.sipStatus() != null) fields.add(StrictJson.obj().put("key", "sipStatus").put("value", String.valueOf(d.sipStatus())));
                String msg = "Cascade Alarm " + (type == null || type.isBlank() ? alarmId : type)
                        + " -> " + d.state() + (d.sipStatus() != null ? " (SIP " + d.sipStatus() + ")" : "");
                timeline.append(sceneId, lowerTarget, upperTarget, observation, "SIP", msg,
                        "NOTIFY", opId, null, null, d.bindingId().isBlank() ? null : d.bindingId(), null, null,
                        "alarm-" + alarmId + "-" + f.lowerPeerId(), d.rawRedacted(), d.elapsedMs(), fields);
            }
        });
        testCenter.setReportHook(reports::createReportFromTask);

        scenes.setHooks(new SceneService.SceneHooks() {
            @Override public int deviceCount(String sceneId) { return devices.countDevices(sceneId); }
            @Override public int runningDeviceCount(String sceneId) { return devices.countRunningDevices(sceneId); }
            @Override public int peerCount(String sceneId) { return peers.countPeers(sceneId); }
            @Override public List<String> activeSessions(String sceneId) { return labs.activeSessionIdsForScene(sceneId); }
            @Override public List<ObjectNode> previewStartIssues(String sceneId) { return devices.previewStartConflicts(sceneId); }

            @Override public void checkStartPorts(String sceneId) {
                var preview = new SceneService.StartPorts();
                peers.planScenePorts(sceneId, preview);
                devices.planScenePorts(sceneId, preview);
                preview.check(sceneId, ports);
            }

            @Override public void startSceneObjects(String sceneId) {
                peers.startScenePeers(sceneId, () -> devices.startSceneDevices(sceneId));
            }

            @Override public void stopSceneObjects(String sceneId) {
                labs.drainScene(sceneId);
                devices.stopSceneDevices(sceneId);
                peers.stopScenePeers(sceneId);
            }

            @Override public void deleteSceneObjects(String sceneId) {
                labs.drainScene(sceneId);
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

            @Override public void validateImportedPeers(com.fasterxml.jackson.databind.JsonNode configs) {
                peers.validateImport(configs);
            }

            @Override public void importSceneObjects(String targetSceneId, ObjectNode sceneDocument, String identityMode) {
                if (sceneDocument == null) return;
                List<ObjectNode> deferredLowers = new ArrayList<>();
                if (sceneDocument.path("peers").isArray()) {
                    for (var p : sceneDocument.path("peers")) {
                        if (p.isObject()) {
                            ObjectNode copy = (ObjectNode) p.deepCopy();
                            if ("LOCAL".equals(copy.path("source").asText()) && "GB_LOWER".equals(copy.path("role").asText())) {
                                deferredLowers.add(copy);
                            } else {
                                peers.createPeerDirectly(targetSceneId, copy, false);
                            }
                        }
                    }
                }
                if (sceneDocument.path("devices").isArray()) {
                    for (var d : sceneDocument.path("devices")) {
                        if (d.isObject()) {
                            ObjectNode req = (ObjectNode) d.deepCopy();
                            req.put("startNow", false);
                            if (!req.has("templateId")) req.put("templateId", "ipc-hd");
                            ObjectNode explicitId = "PRESERVE".equals(identityMode) && req.has("identity")
                                    ? (ObjectNode) req.path("identity") : null;
                            if ("PRESERVE".equals(identityMode)) {
                                devices.createDeviceForPreserveImport(targetSceneId, req, explicitId);
                            } else {
                                devices.createDeviceDirectly(targetSceneId, req, null);
                            }
                        }
                    }
                }
                for (ObjectNode lower : deferredLowers) {
                    peers.createPeerDirectly(targetSceneId, lower, false);
                }
            }

            @Override public Map<String, String> provisionDemoObjects(String sceneId, String protocol, String viewId) {
                boolean isOnvif = "ONVIF".equals(protocol);
                String peerRole = isOnvif ? "ONVIF_CLIENT" : "GB_UPPER";
                // Start the local peer BEFORE the device so GB28181 demo devices bind and register on startup.
                String peerId = peers.createPeerDirectly(sceneId, StrictJson.obj()
                        .put("name", isOnvif ? "演示ONVIF客户端" : "演示国标上级")
                        .put("source", "LOCAL")
                        .put("role", peerRole), true);
                ObjectNode devReq = StrictJson.obj()
                        .put("name", isOnvif ? "演示ONVIF球机" : "演示国标球机")
                        .put("templateId", "ptz")
                        .put("startNow", true);
                if (!isOnvif) {
                    devReq.putObject("overrides").putArray("uppers")
                            .add(StrictJson.obj().put("peerId", peerId));
                }
                String devId = devices.createDeviceDirectly(sceneId, devReq, null);
                Map<String, String> out = new LinkedHashMap<>();
                out.put("deviceId", devId);
                out.put("peerId", peerId);
                if (viewId != null && !viewId.isBlank()) {
                    ObjectNode devTarget = StrictJson.obj().put("kind", "DEVICE").put("id", devId).put("sceneId", sceneId);
                    ObjectNode peerTarget = StrictJson.obj().put("kind", "PEER").put("id", peerId).put("sceneId", sceneId);
                    ObjectNode pair = StrictJson.obj().put("protocol", isOnvif ? "ONVIF" : "GB28181").put("channelId", "C1");
                    if (isOnvif) {
                        pair.set("initiator", peerTarget);
                        pair.set("responder", devTarget);
                    } else {
                        pair.set("initiator", devTarget);
                        pair.set("responder", peerTarget);
                    }
                    out.put("labId", labs.openLabDirectly(sceneId, viewId, pair));
                }
                return out;
            }

            @Override public void provisionTemplateObjects(String sceneId, String template) {
                provisionSceneTemplate(sceneId, template);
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
                        labs.drainScene(sid);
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

    /**
     * Provisions stopped, schema-compliant objects/rules/recipes matching each built-in DS2CreateSceneInput.template.
     * No ports are reserved and no external traffic or load tasks are started at scene creation time.
     */
    private void provisionSceneTemplate(String sceneId, String template) {
        switch (template) {
            case "EMPTY" -> { /* Intentionally zero objects. */ }
            case "DEMO" -> {
                String upperId = createLocalPeer(sceneId, "本地国标上级", "GB_UPPER", null);
                createLocalPeer(sceneId, "本地 ONVIF 客户端", "ONVIF_CLIENT", "S");
                createTemplateDevice(sceneId, "示例双协议云台球机", "ptz",
                        List.of("GB28181", "ONVIF"), List.of("S"), List.of(upperId), null);
            }
            case "GB28181" -> {
                String upperId = createLocalPeer(sceneId, "本地国标上级", "GB_UPPER", null);
                createTemplateDevice(sceneId, "国标模拟枪机", "fixed",
                        List.of("GB28181"), List.of(), List.of(upperId), null);
            }
            case "ONVIF" -> {
                createLocalPeer(sceneId, "本地 ONVIF 客户端", "ONVIF_CLIENT", "S");
                createTemplateDevice(sceneId, "ONVIF 模拟枪机", "fixed",
                        List.of("ONVIF"), List.of("S"), List.of(), null);
            }
            case "DUAL" -> {
                String upperId = createLocalPeer(sceneId, "本地国标上级", "GB_UPPER", null);
                createLocalPeer(sceneId, "本地 ONVIF 客户端", "ONVIF_CLIENT", "S");
                createTemplateDevice(sceneId, "双协议模拟 IPC", "fixed",
                        List.of("GB28181", "ONVIF"), List.of("S"), List.of(upperId), null);
            }
            case "NVR" -> {
                String upperId = createLocalPeer(sceneId, "本地国标上级", "GB_UPPER", null);
                createLocalPeer(sceneId, "本地 ONVIF 客户端", "ONVIF_CLIENT", "S");
                String ipcId = createTemplateDevice(sceneId, "关联模拟 IPC", "fixed",
                        List.of("GB28181", "ONVIF"), List.of("S"), List.of(upperId), null);
                ArrayNode channels = StrictJson.arr();
                channels.add(nvrChannel("C1", "内置通道 1", StrictJson.obj().put("type", "BUILTIN")));
                channels.add(nvrChannel("C2", "关联 IPC 直连",
                        StrictJson.obj().put("type", "IPC").put("ipcId", ipcId).put("access", "DIRECT")));
                channels.add(nvrChannel("C3", "关联 IPC ONVIF/RTSP",
                        StrictJson.obj().put("type", "IPC").put("ipcId", ipcId).put("access", "ONVIF_RTSP")));
                channels.add(nvrChannel("C4", "内置通道 2", StrictJson.obj().put("type", "BUILTIN")));
                ObjectNode ov = StrictJson.obj();
                ov.set("channels", channels);
                ObjectNode extra = StrictJson.obj().put("channelCount", 4);
                extra.set("overrides", ov);
                createTemplateDevice(sceneId, "混合通道 NVR", "nvr-4",
                        List.of("GB28181", "ONVIF"), List.of("S"), List.of(upperId), extra);
            }
            case "CASCADE" -> {
                String upperId = createLocalPeer(sceneId, "本地国标上级", "GB_UPPER", null);
                String ipcId = createTemplateDevice(sceneId, "下级国标 IPC", "fixed",
                        List.of("GB28181"), List.of(), List.of(), null);
                ObjectNode lowerCfg = StrictJson.obj()
                        .put("name", "本地模拟下级")
                        .put("source", "LOCAL")
                        .put("role", "GB_LOWER")
                        .put("version", "2022")
                        .put("autoStart", false);
                lowerCfg.putArray("uppers").add(StrictJson.obj().put("peerId", upperId));
                lowerCfg.putArray("sharedSources").add(StrictJson.obj()
                        .put("channelId", "C1")
                        .put("deviceId", ipcId)
                        .put("sourceChannelId", "C1"));
                peers.createPeerDirectly(sceneId, lowerCfg, false);
            }
            case "MOBILE" -> {
                String upperId = createLocalPeer(sceneId, "本地国标上级", "GB_UPPER", null);
                createLocalPeer(sceneId, "本地 ONVIF 客户端", "ONVIF_CLIENT", "S");
                ObjectNode track = StrictJson.obj().put("mode", "ROUTE").put("speedMps", 5.0).put("repeat", "LOOP");
                ArrayNode pts = track.putArray("points");
                pts.add(StrictJson.obj().put("longitude", 120.1551).put("latitude", 30.2741)
                        .put("altitudeM", 15).put("dwellSeconds", 2));
                pts.add(StrictJson.obj().put("longitude", 120.1651).put("latitude", 30.2841)
                        .put("altitudeM", 15).put("dwellSeconds", 2));
                ObjectNode ov = StrictJson.obj();
                ov.set("track", track);
                createTemplateDevice(sceneId, "移动轨迹终端", "mobile",
                        List.of("GB28181", "ONVIF"), List.of("S"), List.of(upperId),
                        StrictJson.obj().set("overrides", ov));
            }
            case "ALARM" -> {
                String upperId = createLocalPeer(sceneId, "本地国标上级", "GB_UPPER", null);
                createLocalPeer(sceneId, "本地 ONVIF 客户端", "ONVIF_CLIENT", "S");
                ArrayNode alarmRules = StrictJson.arr();
                alarmRules.add(StrictJson.obj()
                        .put("type", "MOTION")
                        .put("clearAfterSeconds", 30)
                        .put("channelId", "C1")
                        .set("schedule", StrictJson.obj().put("trigger", "MANUAL")));
                alarmRules.add(StrictJson.obj()
                        .put("type", "TAMPER")
                        .put("clearAfterSeconds", 60)
                        .put("channelId", "C1")
                        .set("schedule", StrictJson.obj().put("trigger", "SCENE").put("event", "START")));
                ObjectNode ov = StrictJson.obj();
                ov.set("alarmRules", alarmRules);
                createTemplateDevice(sceneId, "报警模拟 IPC", "fixed",
                        List.of("GB28181", "ONVIF"), List.of("S"), List.of(upperId),
                        StrictJson.obj().set("overrides", ov));
            }
            case "FAULT" -> {
                String upperId = createLocalPeer(sceneId, "本地国标上级", "GB_UPPER", null);
                createLocalPeer(sceneId, "本地 ONVIF 客户端", "ONVIF_CLIENT", "S");
                ArrayNode faultRules = StrictJson.arr();
                ObjectNode devFault = StrictJson.obj();
                devFault.set("target", StrictJson.obj().put("scope", "DEVICE"));
                devFault.set("rule", StrictJson.obj().put("type", "NETWORK_LOSS").put("durationSeconds", 30)
                        .set("schedule", StrictJson.obj().put("trigger", "MANUAL")));
                faultRules.add(devFault);
                ObjectNode protoFault = StrictJson.obj();
                protoFault.set("target", StrictJson.obj().put("scope", "PROTOCOL").put("protocol", "GB28181"));
                protoFault.set("rule", StrictJson.obj().put("type", "NETWORK_LOSS").put("durationSeconds", 30)
                        .set("schedule", StrictJson.obj().put("trigger", "MANUAL")));
                faultRules.add(protoFault);
                ObjectNode ov = StrictJson.obj();
                ov.set("faultRules", faultRules);
                createTemplateDevice(sceneId, "故障模拟 IPC", "fixed",
                        List.of("GB28181", "ONVIF"), List.of("S"), List.of(upperId),
                        StrictJson.obj().set("overrides", ov));
            }
            case "LOAD" -> {
                String upperId = createLocalPeer(sceneId, "压测本地上级", "GB_UPPER", null);
                ObjectNode gen = StrictJson.obj();
                gen.set("rule", StrictJson.obj()
                        .put("startGbId", "34020000001320002001")
                        .put("increment", 1)
                        .put("prefix", "压测IPC")
                        .put("seed", "load-" + sceneId));
                gen.putArray("populations").add(StrictJson.obj()
                        .put("templateId", "fixed")
                        .put("count", 10)
                        .put("initialPower", "OFF"));
                recipes.saveRecipeDirectly(sceneId, "批量生成规则（10 台国标枪机）",
                        StrictJson.obj().put("type", "GENERATION").set("generation", gen.deepCopy()));

                ObjectNode pressure = StrictJson.obj()
                        .put("peerId", upperId)
                        .put("protocol", "GB28181")
                        .put("role", "GB_DEVICE")
                        .put("version", "2022");
                pressure.set("devices", StrictJson.obj()
                        .put("source", "TEMPORARY")
                        .put("identityPolicy", "FIXED")
                        .set("generation", gen));
                pressure.set("load", StrictJson.obj()
                        .put("mode", "ACTIVE")
                        .put("action", "REGISTER")
                        .put("concurrency", 5)
                        .put("ratePerSecond", 5)
                        .put("durationSeconds", 30));
                recipes.saveRecipeDirectly(sceneId, "注册压测参数（默认不启动）",
                        StrictJson.obj().put("type", "PRESSURE").set("pressure", pressure));
            }
            default -> throw io.github.lunasaw.devicesimulator.v2.http.V2Exception
                    .invalidInput("不支持的场景模板: " + template, "/template");
        }
    }

    private String createLocalPeer(String sceneId, String name, String role, String onvifProfile) {
        ObjectNode cfg = StrictJson.obj()
                .put("name", name)
                .put("source", "LOCAL")
                .put("role", role)
                .put("autoStart", false);
        if ("GB_UPPER".equals(role)) cfg.put("version", "2022");
        if (onvifProfile != null) cfg.putArray("profiles").add(onvifProfile);
        return peers.createPeerDirectly(sceneId, cfg, false);
    }

    private String createTemplateDevice(String sceneId, String name, String templateId,
                                        List<String> protocols, List<String> profiles,
                                        List<String> upperPeerIds, ObjectNode extra) {
        ObjectNode req = extra == null ? StrictJson.obj() : extra.deepCopy();
        req.put("name", name).put("templateId", templateId).put("startNow", false);
        ObjectNode ov = req.has("overrides") && req.get("overrides").isObject()
                ? (ObjectNode) req.get("overrides")
                : req.putObject("overrides");
        ov.put("name", name).put("autoStart", false);
        ArrayNode protoArr = ov.putArray("protocols");
        protocols.forEach(protoArr::add);
        ArrayNode profArr = ov.putArray("profiles");
        profiles.forEach(profArr::add);
        ArrayNode upperArr = ov.putArray("uppers");
        upperPeerIds.forEach(pid -> upperArr.add(StrictJson.obj().put("peerId", pid)));
        return devices.createDeviceDirectly(sceneId, req, null);
    }

    private static ObjectNode nvrChannel(String channelId, String name, ObjectNode source) {
        ObjectNode ch = StrictJson.obj()
                .put("channelId", channelId)
                .put("name", name)
                .put("enabled", true);
        ch.set("source", source);
        ch.putArray("capabilities").add("AUDIO").add("EVENTS").add("REPLAY");
        return ch;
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
