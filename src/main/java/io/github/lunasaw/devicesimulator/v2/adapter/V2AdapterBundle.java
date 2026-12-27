package io.github.lunasaw.devicesimulator.v2.adapter;

import io.github.lunasaw.devicesimulator.v2.runtime.DeploymentPolicy;
import io.github.lunasaw.devicesimulator.v2.runtime.LogRingBuffer;

import java.time.Clock;
import java.util.Properties;

/**
 * Bundles the 4 V2 protocol/media SPI gateways together with deterministic lifecycle shutdown.
 * Supports isolated mock mode (default for unit tests) and real 127.0.0.1 loopback mode.
 */
public final class V2AdapterBundle implements AutoCloseable {
    public enum Mode { MOCK, LOOPBACK }

    private final Mode mode;
    private final LoopbackProtocolRegistry registry;
    private final DeviceProtocolGateway deviceGateway;
    private final PeerProtocolGateway peerGateway;
    private final PreviewStreamGateway previewGateway;
    private final MediaSessionGateway mediaGateway;

    private V2AdapterBundle(Mode mode, LoopbackProtocolRegistry registry,
                            DeviceProtocolGateway deviceGateway, PeerProtocolGateway peerGateway,
                            PreviewStreamGateway previewGateway, MediaSessionGateway mediaGateway) {
        this.mode = mode;
        this.registry = registry;
        this.deviceGateway = deviceGateway;
        this.peerGateway = peerGateway;
        this.previewGateway = previewGateway;
        this.mediaGateway = mediaGateway;
    }

    public static V2AdapterBundle mock() {
        return new V2AdapterBundle(Mode.MOCK, null,
                DeviceProtocolGateway.defaultLocalGateway(),
                PeerProtocolGateway.defaultLocalGateway(),
                PreviewStreamGateway.defaultSyntheticGateway(),
                MediaSessionGateway.defaultLocalGateway());
    }

    public static V2AdapterBundle loopback(DeploymentPolicy policy, Properties props, LogRingBuffer logBuffer) {
        return loopback(policy, props, logBuffer, Clock.systemUTC());
    }

    public static V2AdapterBundle loopback(DeploymentPolicy policy, Properties props, LogRingBuffer logBuffer, Clock clock) {
        return loopback(policy, props, logBuffer, clock, null, null);
    }

    public static V2AdapterBundle loopback(DeploymentPolicy policy, Properties props, LogRingBuffer logBuffer,
                                           Clock clock, String instanceId, String runId) {
        LoopbackProtocolRegistry reg = new LoopbackProtocolRegistry(policy, props, logBuffer, instanceId, runId);
        LoopbackMediaSessionGateway mediaGw = new LoopbackMediaSessionGateway(reg);
        MediaSessionGateway.DecoderObserver decoder = FfmpegDecoderObserver.createFromProperties(props);
        if (decoder != null) {
            mediaGw.setDecoderObserver(decoder);
        }
        return new V2AdapterBundle(Mode.LOOPBACK, reg,
                new LoopbackDeviceProtocolGateway(reg),
                new LoopbackPeerProtocolGateway(reg, clock == null ? Clock.systemUTC() : clock),
                new LoopbackPreviewStreamGateway(reg),
                mediaGw);
    }

    public static V2AdapterBundle custom(DeviceProtocolGateway deviceGw, PeerProtocolGateway peerGw,
                                         PreviewStreamGateway previewGw, MediaSessionGateway mediaGw) {
        return new V2AdapterBundle(Mode.MOCK, null,
                deviceGw == null ? DeviceProtocolGateway.defaultLocalGateway() : deviceGw,
                peerGw == null ? PeerProtocolGateway.defaultLocalGateway() : peerGw,
                previewGw == null ? PreviewStreamGateway.defaultSyntheticGateway() : previewGw,
                mediaGw == null ? MediaSessionGateway.defaultLocalGateway() : mediaGw);
    }

    public Mode mode() { return mode; }
    public LoopbackProtocolRegistry registry() { return registry; }
    public DeviceProtocolGateway deviceGateway() { return deviceGateway; }
    public PeerProtocolGateway peerGateway() { return peerGateway; }
    public PreviewStreamGateway previewGateway() { return previewGateway; }
    public MediaSessionGateway mediaGateway() { return mediaGateway; }

    @Override
    public void close() {
        try { mediaGateway.close(); } catch (RuntimeException ignored) {}
        try { deviceGateway.close(); } catch (RuntimeException ignored) {}
        try { peerGateway.close(); } catch (RuntimeException ignored) {}
        try { previewGateway.close(); } catch (RuntimeException ignored) {}
        if (registry != null) registry.clearAll();
    }
}
