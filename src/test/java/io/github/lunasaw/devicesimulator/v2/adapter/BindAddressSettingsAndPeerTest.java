package io.github.lunasaw.devicesimulator.v2.adapter;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.devicesimulator.v2.V2Application;
import io.github.lunasaw.devicesimulator.v2.http.StrictJson;
import io.github.lunasaw.devicesimulator.v2.http.V2Exception;
import io.github.lunasaw.devicesimulator.v2.http.V2Router;
import io.github.lunasaw.devicesimulator.v2.runtime.DeploymentPolicy;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class BindAddressSettingsAndPeerTest {
    private static final ObjectMapper JSON = new ObjectMapper();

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

    private static int freeUdpPort(String ip) throws Exception {
        try (var s = new DatagramSocket(new InetSocketAddress(InetAddress.getByName(ip), 0))) {
            return s.getLocalPort();
        }
    }

    private static ObjectNode call(V2Application app, String opId, String method, String path,
                                   Map<String, String> pathParams, ObjectNode body,
                                   String reqId, Long ifMatch, String mode, String planId) throws Exception {
        var ctx = new V2Router.RequestContext(
                app.catalog().operation(opId), method, path, path,
                pathParams, Map.of(), Map.of(), body, app.runtime().runId(),
                reqId, ifMatch == null ? null : "\"" + ifMatch + "\"", mode, planId, false);
        io.github.lunasaw.devicesimulator.v2.engine.PlanEngine.setHttpBodyFingerprint(
                io.github.lunasaw.devicesimulator.v2.runtime.M1Routes.bodyFp(ctx));
        try {
            var resp = app.router().handler(opId).handle(ctx);
            return (ObjectNode) JSON.readTree(resp.body());
        } finally {
            io.github.lunasaw.devicesimulator.v2.engine.PlanEngine.clearHttpBodyFingerprint();
        }
    }

    private static ObjectNode awaitOp(V2Application app, ObjectNode receipt) throws InterruptedException {
        return app.operations().awaitTerminal(receipt.path("operationId").asText(), 5000);
    }

    @Test
    void enablesPrivateByDefaultAndAllowsExplicitOptOut(@TempDir Path dir) throws Exception {
        DeploymentPolicy defaultPolicy = new DeploymentPolicy(new Properties());
        assertThat(defaultPolicy.isBindAddressAllowed("127.0.0.1")).isTrue();
        assertThat(defaultPolicy.isBindAddressAllowed("0.0.0.0")).isTrue();
        assertThat(defaultPolicy.isHostAllowed("0.0.0.0")).isFalse();
        assertThat(defaultPolicy.isHostAllowed("192.168.1.102")).isTrue();
        assertThat(defaultPolicy.isHostAllowed("192.0.2.10")).isFalse();
        assertThat(defaultPolicy.resolveAdvertisedIp("0.0.0.0", StrictJson.obj().put("mode", "SHARED_IP")))
                .isEqualTo("127.0.0.1");
        assertThatThrownBy(() -> defaultPolicy.validateBindAddress("192.0.2.10", "/config/network/bindIp"))
                .isInstanceOf(V2Exception.class)
                .extracting("httpStatus", "code").containsExactly(403, "TARGET_DENIED");
        assertThatThrownBy(() -> defaultPolicy.validateOnvifAddress("192.0.2.10", 8080, "HTTP", "/onvif/device_service"))
                .isInstanceOf(V2Exception.class)
                .extracting("httpStatus", "code").containsExactly(403, "TARGET_DENIED");
        defaultPolicy.validateOnvifAddress("192.168.1.102", 8080, "HTTP", "/onvif/device_service");

        try (V2Application app = V2Application.withLoopbackAdapters(dir.resolve("def"), "run-def", "tok", "pg", false, new Properties())) {
            ObjectNode initial = call(app, "settings", "GET", "/sim/v2/settings", Map.of(), null, "r0", null, "EXECUTE", null);
            assertThat(initial.path("active").path("network").path("bindIp").asText()).isEqualTo("127.0.0.1");
            ObjectNode wildcardCfg = (ObjectNode) initial.path("saved").deepCopy();
            ((ObjectNode) wildcardCfg.path("network")).put("bindIp", "0.0.0.0");
            ObjectNode plan = call(app, "configureSettings", "PUT", "/sim/v2/settings", Map.of(),
                    StrictJson.obj().put("apply", "NOW").set("config", wildcardCfg), "r1", 1L, "PREVIEW", null);
            assertThat(plan.path("executable").asBoolean()).isTrue();
        }

        Properties denyPriv = new Properties();
        denyPriv.setProperty("v2.allowPrivate", "false");
        DeploymentPolicy denyPolicy = new DeploymentPolicy(denyPriv);
        assertThat(denyPolicy.isBindAddressAllowed("127.0.0.1")).isTrue();
        assertThat(denyPolicy.isBindAddressAllowed("0.0.0.0")).isFalse();
        assertThat(denyPolicy.isBindAddressAllowed("192.168.1.102")).isFalse();
        assertThat(denyPolicy.isHostAllowed("0.0.0.0")).isFalse();
        assertThat(denyPolicy.isHostAllowed("192.168.1.102")).isFalse();
        assertThatThrownBy(() -> denyPolicy.validateBindAddress("192.168.1.102", "/config/network/bindIp"))
                .isInstanceOf(V2Exception.class)
                .extracting("httpStatus", "code").containsExactly(403, "TARGET_DENIED");
        assertThatThrownBy(() -> denyPolicy.validateBindAddress("0.0.0.0", "/config/network/bindIp"))
                .isInstanceOf(V2Exception.class)
                .extracting("httpStatus", "code").containsExactly(403, "TARGET_DENIED");

        try (V2Application app = V2Application.withLoopbackAdapters(dir.resolve("deny"), "run-deny", "tok", "pg", false, denyPriv)) {
            ObjectNode initial = call(app, "settings", "GET", "/sim/v2/settings", Map.of(), null, "d0", null, "EXECUTE", null);
            ObjectNode badCfg = (ObjectNode) initial.path("saved").deepCopy();
            ((ObjectNode) badCfg.path("network")).put("bindIp", "0.0.0.0");
            ObjectNode plan = call(app, "configureSettings", "PUT", "/sim/v2/settings", Map.of(),
                    StrictJson.obj().put("apply", "NOW").set("config", badCfg), "d1", 1L, "PREVIEW", null);
            assertThat(plan.path("executable").asBoolean()).isFalse();
            assertThat(plan.path("issues").get(0).path("code").asText()).isEqualTo("TARGET_DENIED");
        }
    }

    @Test
    void settingsBindIpAppliesPersistsRebindsInheritingPeersAndAllowsCrossInstanceLanSip(@TempDir Path dir) throws Exception {
        String lanIp = findLocalSiteLocalIpv4();
        assumeTrue(lanIp != null, "No local RFC1918 IPv4 interface available");

        Path pwFile = dir.resolve("synth.pass");
        Files.writeString(pwFile, "SYNTH-BIND-TEST-ONLY\n");

        Properties upperProps = new Properties();
        upperProps.setProperty("v2.adapters", "loopback");
        upperProps.setProperty("v2.allowPrivate", "true");
        upperProps.setProperty("v2.credential.lan-cred.alias", "Synth LAN Cred");
        upperProps.setProperty("v2.credential.lan-cred.protocol", "GB28181");
        upperProps.setProperty("v2.credential.lan-cred.scope", "LOCAL");
        upperProps.setProperty("v2.credential.lan-cred.passwordFile", pwFile.toString());

        Path upperState = dir.resolve("upper");
        int explicitPort = freeUdpPort(lanIp);
        int inheritPort = freeUdpPort(lanIp);
        int loopbackExplicitPort = freeUdpPort("127.0.0.1");
        String upperServerId = "34020000002000008888";

        try (V2Application upperApp = V2Application.withLoopbackAdapters(upperState, "run-u1", "tok", "pg", false, upperProps)) {
            String sid = "S1";
            var peerGw = (LoopbackPeerProtocolGateway) upperApp.adapterBundle().peerGateway();

            // 1. Default peer inherits 127.0.0.1 from settings
            String inheritPeer = upperApp.peers().createPeerDirectly(sid, StrictJson.obj()
                    .put("name", "继承默认地址上级")
                    .put("source", "LOCAL")
                    .put("role", "GB_UPPER")
                    .put("gbId", upperServerId)
                    .put("credentialRef", "lan-cred")
                    .set("network", StrictJson.obj().put("mode", "SHARED_IP").put("sipPort", inheritPort).put("transport", "UDP")), true);
            // 2. Explicit 127.0.0.1 peer must stay on 127.0.0.1 after settings change
            String pinnedPeer = upperApp.peers().createPeerDirectly(sid, StrictJson.obj()
                    .put("name", "固定回环上级")
                    .put("source", "LOCAL")
                    .put("role", "GB_UPPER")
                    .put("gbId", "34020000002000008887")
                    .set("network", StrictJson.obj().put("mode", "SHARED_IP").put("bindIp", "127.0.0.1").put("sipPort", loopbackExplicitPort)), true);

            assertThat(upperApp.adapterBundle().registry().peer(inheritPeer).bindIp()).isEqualTo("127.0.0.1");
            assertThat(upperApp.ports().listPorts(null, inheritPort, "UDP"))
                    .singleElement().satisfies(n -> assertThat(n.path("ip").asText()).isEqualTo("127.0.0.1"));

            // 3. Configure settings bindIp = lanIp with LATER -> active stays 127.0.0.1
            ObjectNode initialCfg = (ObjectNode) call(upperApp, "settings", "GET", "/sim/v2/settings",
                    Map.of(), null, "s0", null, "EXECUTE", null).path("active").deepCopy();
            ObjectNode nextCfg = initialCfg.deepCopy();
            ((ObjectNode) nextCfg.path("network")).put("bindIp", lanIp);
            ObjectNode laterBody = StrictJson.obj().put("apply", "LATER").set("config", nextCfg);
            ObjectNode laterPlan = call(upperApp, "configureSettings", "PUT", "/sim/v2/settings",
                    Map.of(), laterBody, "s1", 1L, "PREVIEW", null);
            assertThat(laterPlan.path("executable").asBoolean()).isTrue();
            ObjectNode laterOp = awaitOp(upperApp, call(upperApp, "configureSettings", "PUT", "/sim/v2/settings",
                    Map.of(), laterBody, "s1", 1L, "EXECUTE", laterPlan.path("planId").asText()));
            assertThat(laterOp.path("effect").asText()).isEqualTo("PENDING");
            assertThat(upperApp.adapterBundle().registry().peer(inheritPeer).bindIp()).isEqualTo("127.0.0.1");

            // 4. Apply pending settings -> inheriting peer rebinds to lanIp, pinned peer stays on 127.0.0.1
            ObjectNode applyBody = StrictJson.obj().put("revision", 2).put("action", "APPLY");
            ObjectNode applyPlan = call(upperApp, "applySettings", "POST", "/sim/v2/settings/pending",
                    Map.of(), applyBody, "s2", 2L, "PREVIEW", null);
            ObjectNode applyOp = awaitOp(upperApp, call(upperApp, "applySettings", "POST", "/sim/v2/settings/pending",
                    Map.of(), applyBody, "s2", 2L, "EXECUTE", applyPlan.path("planId").asText()));
            assertThat(applyOp.path("state").asText()).isEqualTo("SUCCEEDED");
            assertThat(upperApp.adapterBundle().registry().peer(inheritPeer).bindIp()).isEqualTo(lanIp);
            assertThat(upperApp.adapterBundle().registry().peer(pinnedPeer).bindIp()).isEqualTo("127.0.0.1");
            assertThat(upperApp.ports().listPorts(null, inheritPort, "UDP"))
                    .singleElement().satisfies(n -> assertThat(n.path("ip").asText()).isEqualTo(lanIp));

            // 5. Explicit SHARED_IP peer with bindIp=lanIp binds lanIp:explicitPort
            String explicitPeer = upperApp.peers().createPeerDirectly(sid, StrictJson.obj()
                    .put("name", "显式LAN上级")
                    .put("source", "LOCAL")
                    .put("role", "GB_UPPER")
                    .put("gbId", upperServerId)
                    .put("credentialRef", "lan-cred")
                    .set("network", StrictJson.obj().put("mode", "SHARED_IP").put("bindIp", lanIp).put("sipPort", explicitPort)), true);
            assertThat(upperApp.adapterBundle().registry().peer(explicitPeer).bindIp()).isEqualTo(lanIp);
            assertThat(peerGw.boundSipPort(explicitPeer)).isEqualTo(explicitPort);
            assertThat(upperApp.ports().listPorts(null, explicitPort, "UDP"))
                    .singleElement().satisfies(n -> assertThat(n.path("ip").asText()).isEqualTo(lanIp));

            // 6. Real cross-instance SIP REGISTER (401 Digest -> 200 OK) over lanIp from a second V2Application
            Properties lowerProps = new Properties();
            lowerProps.setProperty("v2.adapters", "loopback");
            lowerProps.setProperty("v2.allowPrivate", "true");
            lowerProps.setProperty("gb.extupper.host", lanIp);
            lowerProps.setProperty("gb.extupper.port", String.valueOf(explicitPort));
            lowerProps.setProperty("gb.extupper.serverId", upperServerId);
            lowerProps.setProperty("gb.extupper.passwordFile", pwFile.toString());

            try (V2Application lowerApp = V2Application.withLoopbackAdapters(dir.resolve("lower"), "run-l1", "tok", "pg", false, lowerProps)) {
                String lsid = "S1";
                String extRef = lowerApp.peers().createPeerDirectly(lsid, StrictJson.obj()
                        .put("name", "远端LAN上级")
                        .put("source", "EXTERNAL")
                        .put("role", "GB_UPPER")
                        .put("targetRef", "extupper")
                        .put("gbId", upperServerId)
                        .put("credentialRef", "gb-extupper"), false);

                ObjectNode devReq = StrictJson.obj().put("name", "LAN下级设备").put("templateId", "fixed").put("startNow", true);
                ObjectNode ov = devReq.putObject("overrides");
                ov.putArray("protocols").add("GB28181");
                ov.putArray("uppers").add(StrictJson.obj().put("peerId", extRef));
                ov.set("network", StrictJson.obj().put("mode", "SHARED_IP").put("bindIp", lanIp));

                String devId = lowerApp.devices().createDeviceDirectly(lsid, devReq, null);
                ObjectNode dev = lowerApp.devices().getDevice(lsid, devId);
                assertThat(dev.path("status").path("bindings").get(0).path("state").asText())
                        .withFailMessage("binding=%s", dev.path("status").path("bindings").get(0))
                        .isEqualTo("REGISTERED");
                assertThat(dev.path("status").path("bindings").get(0).path("heartbeat").asText()).isEqualTo("FRESH");
                assertThat(peerGw.upperRegisteredCount(explicitPeer)).isEqualTo(1);
            }
        }

        // 7. Persistence check: reopen fresh V2Application on same stateDir -> active settings retain lanIp
        try (V2Application reopened = V2Application.withLoopbackAdapters(upperState, "run-u2", "tok", "pg", false, upperProps)) {
            ObjectNode reloaded = call(reopened, "settings", "GET", "/sim/v2/settings",
                    Map.of(), null, "rr", null, "EXECUTE", null);
            assertThat(reloaded.path("active").path("network").path("bindIp").asText()).isEqualTo(lanIp);
            String pid = reopened.peers().createPeerDirectly("S1", StrictJson.obj()
                    .put("name", "重启后继承LAN上级")
                    .put("source", "LOCAL")
                    .put("role", "GB_UPPER")
                    .set("network", StrictJson.obj().put("mode", "SHARED_IP")), true);
            assertThat(reopened.adapterBundle().registry().peer(pid).bindIp()).isEqualTo(lanIp);
        }
    }
}
