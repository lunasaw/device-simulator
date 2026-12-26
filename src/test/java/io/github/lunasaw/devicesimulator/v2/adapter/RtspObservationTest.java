package io.github.lunasaw.devicesimulator.v2.adapter;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.devicesimulator.v2.V2Application;
import io.github.lunasaw.devicesimulator.v2.http.StrictJson;
import io.github.lunasaw.devicesimulator.v2.runtime.DeploymentPolicy;
import io.github.lunasaw.onvif.client.Discovery;
import io.github.lunasaw.onvif.client.OnvifClient;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

class RtspObservationTest {
    private static final URI SOAP = URI.create("http://127.0.0.1:9080/onvif/device_service");
    private static final URI STREAM = URI.create("rtsp://127.0.0.1:8554/D1/C1/main");
    private final Properties props = new Properties();
    private final DeploymentPolicy policy = new DeploymentPolicy(props);

    @ParameterizedTest
    @ValueSource(ints = {96, 97})
    void interleavedReaderChecksNegotiatedTrackAndCountsReceiptOnly(int payloadType) throws Exception {
        // Socket is replaced before the handle is constructed. 'x' is an opaque token for a stub RTP parser.
        byte[] input = rtspReplies("RTP/AVP/TCP;unicast;interleaved=0-1", "$\0\0\1x");
        var buffer = new LoopbackProtocolRegistry.SessionMediaBuffer("M1", "D1", "C1", "ONVIF");
        var codedUnit = new SyntheticMediaCodec.DecodedFrame(null, 3, true, true, true, new byte[]{42});
        try (var sockets = mockConstruction(Socket.class, (socket, ctx) -> {
                 when(socket.getInputStream()).thenReturn(new ByteArrayInputStream(input));
                 when(socket.getOutputStream()).thenReturn(new ByteArrayOutputStream());
             });
             var parser = mockStatic(SyntheticMediaCodec.class);
             var depacketizer = mockConstruction(SyntheticMediaCodec.H264RtpDepacketizer.class, (decoder, ctx) ->
                     when(decoder.feed(any(), any(), anyInt())).thenReturn(codedUnit));
             var handle = new LoopbackSipSupport.RtspClientHandle(STREAM, false, 800, policy)) {
            parser.when(() -> SyntheticMediaCodec.parseRtpHeader(any(), anyInt()))
                    .thenReturn(new SyntheticMediaCodec.RtpHeader(payloadType, true, 1, 2, 3, 0));
            handle.setupAndPlay();
            handle.receiveInto(buffer, 200);
            assertThat(buffer.recvPackets.get()).isEqualTo(payloadType == 96 ? 1 : 0);
            assertThat(buffer.sentPackets.get()).isZero();
            assertThat(buffer.sentBytes.get()).isZero();
            assertThat(buffer.decodedFrames.get()).isZero();
            if (payloadType == 96) assertThat(buffer.recentDecodedVideoFrames()).hasSize(1);
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {8050, 8051})
    void udpReaderOnlyCountsTheNegotiatedSourcePort(int port) throws Exception {
        var address = InetAddress.getByAddress(new byte[]{127, 0, 0, 1});
        byte[] input = rtspReplies("RTP/AVP/UDP;unicast;client_port=9000-9001;server_port=8050-8051", "");
        var buffer = new LoopbackProtocolRegistry.SessionMediaBuffer("M1", "D1", "C1", "ONVIF");
        try (var sockets = mockConstruction(Socket.class, (socket, ctx) -> {
                 when(socket.getInetAddress()).thenReturn(address);
                 when(socket.getLocalAddress()).thenReturn(address);
                 when(socket.getInputStream()).thenReturn(new ByteArrayInputStream(input));
                 when(socket.getOutputStream()).thenReturn(new ByteArrayOutputStream());
             });
             var datagrams = mockConstruction(DatagramSocket.class, (socket, ctx) -> {
                 when(socket.getLocalPort()).thenReturn(9000);
                 doAnswer(call -> {
                     DatagramPacket packet = call.getArgument(0);
                     packet.setAddress(address);
                     packet.setPort(port);
                     packet.setLength(1);
                     return null;
                 }).doThrow(new IOException("reader ended")).when(socket).receive(any());
             });
             var parser = mockStatic(SyntheticMediaCodec.class);
             var depacketizer = mockConstruction(SyntheticMediaCodec.H264RtpDepacketizer.class);
             var handle = new LoopbackSipSupport.RtspClientHandle(STREAM, true, 800, policy)) {
            parser.when(() -> SyntheticMediaCodec.parseRtpHeader(any(), anyInt()))
                    .thenReturn(new SyntheticMediaCodec.RtpHeader(96, true, 1, 2, 3, 0));
            handle.setupAndPlay();
            handle.receiveInto(buffer, 200);
            assertThat(buffer.recvPackets.get()).isEqualTo(port == 8050 ? 1 : 0);
            assertThat(buffer.sentPackets.get()).isZero();
            assertThat(buffer.decodedFrames.get()).isZero();
            assertThat(buffer.observedEmptyWindow()).isFalse();
            assertThat(buffer.readerInterrupted()).isTrue();
        }
    }

    private static byte[] rtspReplies(String transport, String opaqueData) {
        String sdp = "v=0\r\nm=video 0 RTP/AVP 96\r\na=rtpmap:96 H264/90000\r\na=control:trackID=0\r\n";
        String ok = "RTSP/1.0 200 OK\r\n";
        String replies = ok + "CSeq: 1\r\n\r\n"
                + ok + "CSeq: 2\r\nContent-Length: " + sdp.length() + "\r\n\r\n" + sdp
                + ok + "CSeq: 3\r\nTransport: " + transport + "\r\nSession: M1\r\n\r\n"
                + ok + "CSeq: 4\r\nSession: M1\r\n\r\n";
        return (replies + opaqueData).getBytes(StandardCharsets.US_ASCII);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void nvrProbeDistinguishesUnobservedDecoderAndEarlyReaderExit(boolean hasPackets) {
        var registry = new LoopbackProtocolRegistry(policy, props, null);
        registry.registerOnvifDevice(new LoopbackProtocolRegistry.OnvifDeviceEndpoint(
                "IPC", "IPC", "entry", SOAP, new InetSocketAddress("127.0.0.1", 3702),
                "test", "", false, Map.of("C1", STREAM), Map.of(), 1));
        var device = new LoopbackDeviceProtocolGateway(registry);
        var camera = mock(Discovery.Camera.class);
        when(camera.deviceService()).thenReturn(SOAP);
        var info = mock(OnvifClient.DeviceInfo.class);
        when(info.serial()).thenReturn("fixture");
        try (var discovery = mockConstruction(Discovery.class, (stub, ctx) ->
                     when(stub.unicast(any(), any())).thenReturn(List.of(camera)));
             var client = mockConstruction(OnvifClient.class, (stub, ctx) -> {
                 when(stub.deviceInformation(eq(SOAP), any())).thenReturn(info);
                 when(stub.mediaService(eq(SOAP), any())).thenReturn(SOAP);
                 when(stub.profiles(eq(SOAP), any())).thenReturn(List.of(
                         new OnvifClient.Profile("main", "C1", "H264", "640", "480", "25")));
                 when(stub.streamUri(eq(SOAP), eq("main"), any())).thenReturn(STREAM);
             });
             var handles = mockConstruction(LoopbackSipSupport.RtspClientHandle.class, (stub, ctx) ->
                     when(stub.receiveInto(any(), anyInt())).thenAnswer(call -> {
                         LoopbackProtocolRegistry.SessionMediaBuffer buf = call.getArgument(0);
                         if (hasPackets) {
                             buf.recvPackets.set(1);
                             buf.recvBytes.set(1024);
                             buf.decodedFrames.set(1);
                         }
                         return hasPackets;
                     }))) {
            var stages = device.probeOnvifRtspSource("NVR", "C3", "IPC", 1);
            assertThat(stages).hasSize(7);
            assertThat(stages.get(5).path("state").asText()).isEqualTo(hasPackets ? "SUCCEEDED" : "UNCONFIRMED");
            assertThat(stages.get(6).path("state").asText()).isEqualTo("UNCONFIRMED");
            assertThat(stages.get(hasPackets ? 6 : 5).at("/issue/code").asText()).isEqualTo("OBSERVATION_MISSING");
        } finally {
            device.close();
        }
    }

    @Test
    void defaultDeviceProbeCannotMarkTheNvrOnlineWithoutMeasurements(@TempDir Path dir) {
        try (var app = new V2Application(dir, "run", "control", "preview", false, props)) {
            String nvr = linkedNvr(app);
            var channel = app.devices().getChannel("S1", nvr, "C1");
            assertThat(channel.path("online").asBoolean()).isFalse();
            assertThat(channel.has("lastFrameAt")).isFalse();
            assertThat(channel.at("/issue/code").asText()).isEqualTo("OBSERVATION_MISSING");
            assertThat(channel.path("sourceStages")).noneMatch(s -> "SUCCEEDED".equals(s.path("state").asText()));
        }
    }

    @Test
    void nvrDoesNotReuseEarlierFramesOrReplaceProbeErrorsWithSetupFailure(@TempDir Path dir) {
        var provider = mock(DeviceProtocolGateway.class);
        var good = List.of(stage("SETUP", "SUCCEEDED"), stage("FIRST_PACKET", "SUCCEEDED"), stage("DECODE", "SUCCEEDED"));
        var missing = stage("DECODE", "UNCONFIRMED");
        missing.putObject("issue").put("code", "OBSERVATION_MISSING").put("phase", "DECODE")
                .put("message", "未观测解码").put("retryable", false).put("next", "核对观测能力");
        when(provider.probeOnvifRtspSource(anyString(), anyString(), anyString(), anyLong())).thenReturn(good);
        try (var app = new V2Application(dir, "run", "control", "preview", false, props,
                provider, PeerProtocolGateway.defaultLocalGateway(), PreviewStreamGateway.defaultSyntheticGateway(),
                MediaSessionGateway.defaultLocalGateway(), Clock.systemUTC())) {
            String nvr = linkedNvr(app);
            var observed = app.devices().getChannel("S1", nvr, "C1");
            assertThat(observed.path("online").asBoolean()).isTrue();
            when(provider.probeOnvifRtspSource(anyString(), anyString(), anyString(), anyLong()))
                    .thenReturn(List.of(good.get(0), good.get(1), missing));
            var unavailable = app.devices().getChannel("S1", nvr, "C1");
            assertThat(unavailable.path("online").asBoolean()).isFalse();
            assertThat(unavailable.has("lastFrameAt")).isFalse();
            assertThat(unavailable.at("/issue/code").asText()).isEqualTo("OBSERVATION_MISSING");
            assertThat(unavailable.at("/issue/phase").asText()).isEqualTo("DECODE");
            when(provider.probeOnvifRtspSource(anyString(), anyString(), anyString(), anyLong())).thenReturn(List.of());
            assertThat(app.devices().getChannel("S1", nvr, "C1").path("online").asBoolean()).isFalse();
            when(provider.probeOnvifRtspSource(anyString(), anyString(), anyString(), anyLong())).thenReturn(good);
            assertThat(app.devices().getChannel("S1", nvr, "C1").has("issue")).isFalse();
        }
    }

    private static ObjectNode stage(String phase, String state) {
        return StrictJson.obj().put("phase", phase).put("state", state);
    }

    private static String linkedNvr(V2Application app) {
        var devices = app.devices();
        String ipc = devices.createDeviceDirectly("S1", StrictJson.obj().put("templateId", "ptz").put("startNow", true), null);
        String nvr = devices.createDeviceDirectly("S1", StrictJson.obj().put("templateId", "nvr-4").put("startNow", true), null);
        devices.linkNvrChannelDirectly("S1", nvr, "C1", ipc, "ONVIF_RTSP");
        return nvr;
    }
}
