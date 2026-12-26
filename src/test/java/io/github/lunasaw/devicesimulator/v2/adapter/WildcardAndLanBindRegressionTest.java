package io.github.lunasaw.devicesimulator.v2.adapter;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.devicesimulator.v2.V2Application;
import io.github.lunasaw.devicesimulator.v2.http.StrictJson;
import io.github.lunasaw.onvif.client.OnvifClient;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Regression tests ensuring wildcard (0.0.0.0) and LAN bindIp work for GB28181+ONVIF start, restart, and RTSP. */
class WildcardAndLanBindRegressionTest {

    private static ObjectNode awaitOp(V2Application app, ObjectNode receipt) throws InterruptedException {
        return app.operations().awaitTerminal(receipt.path("operationId").asText(), 5000);
    }

    private static String findLocalSiteLocalIpv4() throws Exception {
        var ifaces = NetworkInterface.getNetworkInterfaces();
        while (ifaces != null && ifaces.hasMoreElements()) {
            var ni = ifaces.nextElement();
            if (!ni.isUp() || ni.isLoopback()) continue;
            var addrs = ni.getInetAddresses();
            while (addrs.hasMoreElements()) {
                InetAddress a = addrs.nextElement();
                if (a instanceof Inet4Address && a.isSiteLocalAddress()) {
                    return a.getHostAddress();
                }
            }
        }
        return null;
    }

    @Test
    void gb28181QuickDemoDeviceWithWildcardBindIpStartsAndRestartsCleanly(@TempDir Path dir) throws Exception {
        try (V2Application app = V2Application.withLoopbackAdapters(dir, "run-demo-restart", "tok", "pg", false, new Properties())) {
            ObjectNode demoOp = awaitOp(app, app.scenes().startDemo(
                    app.operations(), "demo-req-1", "fp-demo-1", "GB28181", "view-demo"));
            assertThat(demoOp.path("state").asText()).isEqualTo("SUCCEEDED");

            String sceneId = demoOp.path("sceneId").asText();
            String deviceId = demoOp.path("deviceId").asText();
            String labId = demoOp.path("labId").asText();

            ObjectNode before = app.devices().getDevice(sceneId, deviceId);
            assertThat(before.path("active").path("network").path("bindIp").asText()).isEqualTo("0.0.0.0");
            assertThat(before.path("status").path("power").asText()).isEqualTo("ON");
            assertThat(before.path("status").path("gb").asText()).isEqualTo("READY");
            assertThat(before.path("status").path("onvif").asText()).isEqualTo("READY");
            assertThat(before.path("status").path("bindings").get(0).path("state").asText()).isEqualTo("REGISTERED");

            // Restart "演示国标球机" (previously failed with "Use loopback or explicitly isolated private IPv4")
            ObjectNode restartOp = awaitOp(app, app.devices().power(
                    app.operations(), "restart-req-1", "fp-restart-1", sceneId, deviceId, "RESTART"));
            assertThat(restartOp.path("state").asText())
                    .withFailMessage("restartOp=%s", restartOp)
                    .isEqualTo("SUCCEEDED");

            ObjectNode after = app.devices().getDevice(sceneId, deviceId);
            assertThat(after.path("status").path("power").asText()).isEqualTo("ON");
            assertThat(after.path("status").path("gb").asText()).isEqualTo("READY");
            assertThat(after.path("status").path("onvif").asText()).isEqualTo("READY");
            assertThat(after.path("status").path("bindings").get(0).path("state").asText()).isEqualTo("REGISTERED");

            // Verify live play still succeeds after restart
            ObjectNode playBody = StrictJson.obj().put("observationMs", 1500).put("transport", "UDP");
            playBody.set("media", StrictJson.obj().put("type", "LIVE").put("stream", "MAIN"));
            ObjectNode playOp = awaitOp(app, app.labs().play(app.operations(), "play-after-restart", "fp-play-1", sceneId, labId, playBody));
            assertThat(playOp.path("state").asText())
                    .withFailMessage("playOp=%s", playOp)
                    .isEqualTo("SUCCEEDED");
            awaitOp(app, app.labs().stopSession(app.operations(), "stop-after-restart", "fp-stop-1",
                    sceneId, playOp.path("sessionId").asText()));
        }
    }

    @Test
    void onvifDeviceWithLanBindIpStartsRestartsAndServesRtspOnLanIp(@TempDir Path dir) throws Exception {
        String lanIp = findLocalSiteLocalIpv4();
        assumeTrue(lanIp != null, "No local RFC1918 IPv4 interface available");

        try (V2Application app = V2Application.withLoopbackAdapters(dir, "run-lan-onvif", "tok", "pg", false, new Properties())) {
            ObjectNode devReq = StrictJson.obj()
                    .put("name", "LAN双协议球机")
                    .put("templateId", "ptz")
                    .put("startNow", true);
            devReq.putObject("overrides")
                    .set("network", StrictJson.obj().put("mode", "SHARED_IP").put("bindIp", lanIp));

            String deviceId = app.devices().createDeviceDirectly("S1", devReq, null);
            ObjectNode dev = app.devices().getDevice("S1", deviceId);
            assertThat(dev.path("status").path("power").asText()).isEqualTo("ON");
            assertThat(dev.path("status").path("gb").asText()).isEqualTo("READY");
            assertThat(dev.path("status").path("onvif").asText()).isEqualTo("READY");

            var ep = app.adapterBundle().registry().onvifDevice(deviceId);
            assertThat(ep).isNotNull();
            assertThat(ep.soapUri().getHost()).isEqualTo(lanIp);

            // Real ONVIF GetStreamUri + RTSP connect on LAN IP
            OnvifClient client = new OnvifClient(Duration.ofSeconds(2), ep.digestAuth());
            OnvifClient.Credentials creds = new OnvifClient.Credentials(ep.username(), ep.password());
            URI mediaUri = client.mediaService(ep.soapUri(), creds);
            var profiles = client.profiles(mediaUri, creds);
            assertThat(profiles).isNotEmpty();
            URI rtspUri = client.streamUri(mediaUri, profiles.get(0).token(), creds);
            assertThat(rtspUri.getHost()).isEqualTo(lanIp);

            var buf = new LoopbackProtocolRegistry.SessionMediaBuffer("lan-rtsp", deviceId, "C1", "ONVIF");
            try (var rtsp = new LoopbackSipSupport.RtspClientHandle(rtspUri, false, 1500)) {
                rtsp.setupAndPlay();
                assertThat(rtsp.receiveInto(buf, 1200)).isTrue();
                rtsp.teardown();
            }
            assertThat(buf.decodedFrames.get()).isGreaterThan(0);

            // Restart also succeeds cleanly on LAN IP
            ObjectNode restartOp = awaitOp(app, app.devices().power(
                    app.operations(), "lan-restart", "fp-lan-restart", "S1", deviceId, "RESTART"));
            assertThat(restartOp.path("state").asText()).isEqualTo("SUCCEEDED");
        }
    }
}
