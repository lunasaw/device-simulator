package io.github.lunasaw.devicesimulator.v2.adapter;

import io.github.lunasaw.devicesimulator.v2.http.OpenApiCatalog;
import io.github.lunasaw.devicesimulator.v2.http.OpenApiSchemaValidator;
import io.github.lunasaw.sip.common.utils.SipRequestUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import javax.sip.header.AuthorizationHeader;
import javax.sip.header.ContactHeader;
import javax.sip.header.ToHeader;
import javax.sip.header.ViaHeader;
import javax.sip.header.WWWAuthenticateHeader;
import javax.sip.message.Request;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;

import static io.github.lunasaw.devicesimulator.v2.adapter.UpperSipFixture.*;
import static org.assertj.core.api.Assertions.assertThat;

class UpperLeaseLifecycleTest {
    private static final InetSocketAddress OTHER_SOURCE = new InetSocketAddress("127.0.0.1", 5111);
    private UpperSipFixture f;

    @BeforeEach void setup() throws Exception { f = new UpperSipFixture(); }
    @AfterEach void cleanup() { f.close(); }

    private Request wire(String file) throws Exception {
        String text = Files.readString(Path.of("docs/contracts/product-v1/wire", file + ".sip"));
        if (!text.contains("\n\n")) text = text.stripTrailing() + "\n\n";
        byte[] bytes = text.replace("\n", "\r\n").getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        return (Request) LoopbackSipSupport.parseSip(bytes, bytes.length);
    }

    @Test void frozenUdpRegisterHeartbeatAndLogoutMatchOneLease() throws Exception {
        f.startNone();
        assertThat(f.udp.reply(wire("register-01-initial")).getStatusCode()).isEqualTo(200);
        var first = f.event();
        var registered = f.gateway.registrations("U1", 3).get(0);
        assertThat(f.udp.reply(wire("keepalive")).getStatusCode()).isEqualTo(200);
        var heartbeat = f.event();
        assertThat(heartbeat.method()).isEqualTo("KEEPALIVE");
        assertThat(heartbeat.leaseId()).isEqualTo(first.leaseId());
        var active = f.gateway.registrations("U1", 3).get(0);
        assertThat(active.at("/state/heartbeat").asText()).isEqualTo("FRESH");
        assertThat(active.path("lastHeartbeatAt").asText()).isEqualTo(heartbeat.occurredAt());
        assertThat(active.path("expiresAt")).isEqualTo(registered.path("expiresAt"));
        assertThat(f.udp.reply(wire("register-04-unregister")).getStatusCode()).isEqualTo(200);
        var logout = f.event();
        assertThat(logout.method()).isEqualTo("UNREGISTER");
        assertThat(logout.leaseId()).isEqualTo(first.leaseId());
        var terminal = f.gateway.registrations("U1", 3).get(0);
        assertThat(terminal.at("/state/state").asText()).isEqualTo("MANUAL_OFF");
        assertThat(terminal.at("/state/heartbeat").asText()).isEqualTo("NONE");
        assertThat(f.registry.upperController("U1").isDeviceRegistered(DEVICE)).isFalse();
        assertThat(f.gateway.upperRegisteredCount("U1")).isZero();
        var catalog = OpenApiCatalog.load();
        assertThat(new OpenApiSchemaValidator(catalog).validate(catalog.schema("DS2Registration"), terminal)).isEmpty();
    }

    @Test void retransmissionsReturnTheOriginalChallengeAndSuccessWithoutReplayingEvents() throws Exception {
        f.start(config(), launch(SECRET));
        var initial = register(1, 60);
        var challenge = f.udp.reply(initial);
        assertThat(f.udp.reply(initial).getHeader(WWWAuthenticateHeader.NAME).toString()
                .equals(challenge.getHeader(WWWAuthenticateHeader.NAME).toString())).isTrue();
        var second = authorize(register(2, 60), challenge, DEVICE, SECRET);
        assertThat(f.udp.reply(second).getStatusCode()).isEqualTo(200);
        assertThat(f.udp.reply(second).getStatusCode()).isEqualTo(200);
        assertThat(f.gateway.upperRegisteredCount("U1")).isOne();
        assertThat(f.event().sipStatus()).isEqualTo(401);
        assertThat(f.event().sipStatus()).isEqualTo(200);
        assertThat(f.events).isEmpty();
    }

    @ParameterizedTest @ValueSource(strings = {"username", "source", "call", "password", "branch", "sequence", "uri"})
    void challengeIsScopedToTheOriginalIdentityAndTransaction(String mismatch) throws Exception {
        String secret = LoopbackProtocolRegistry.DEFAULT_LOCAL_GB_PASSWORD;
        f.start(config(), launch(secret));
        var initial = register(1, 60);
        var challenge = f.udp.reply(initial);
        Request retry = register(DEVICE, SERVER, "sequence".equals(mismatch) ? 1 : 2, 60,
                "call".equals(mismatch) ? "wrong@127.0.0.1" : CALL);
        authorize(retry, challenge, "username".equals(mismatch) ? OTHER : DEVICE,
                "password".equals(mismatch) ? "wrong" : secret);
        if ("branch".equals(mismatch)) {
            ((ViaHeader) retry.getHeader(ViaHeader.NAME)).setBranch(((ViaHeader) initial.getHeader(ViaHeader.NAME)).getBranch());
        }
        if ("uri".equals(mismatch)) {
            ((AuthorizationHeader) retry.getHeader(AuthorizationHeader.NAME)).setURI(
                    SipRequestUtils.createAddress(OTHER, "127.0.0.1:5060").getURI());
        }
        assertThat(f.udp.reply(retry, "source".equals(mismatch) ? OTHER_SOURCE : SOURCE).getStatusCode()).isEqualTo(403);
        assertThat(f.gateway.upperRegisteredCount("U1")).isZero();
        assertThat(f.event().sipStatus()).isEqualTo(401);
        assertThat(f.event().sipStatus()).isEqualTo(403);
    }

    @Test void activeLeaseCannotBeStolenOrCancelledFromAnotherEndpointOrRegistration() throws Exception {
        f.startNone();
        assertThat(f.udp.reply(register(1, 60)).getStatusCode()).isEqualTo(200);
        var initial = f.gateway.registrations("U1", 3);
        assertThat(f.udp.reply(register(2, 90), OTHER_SOURCE).getStatusCode()).isEqualTo(403);
        assertThat(f.udp.reply(register(3, 0), OTHER_SOURCE).getStatusCode()).isEqualTo(403);
        assertThat(f.udp.reply(register(DEVICE, SERVER, 4, 90, "other@127.0.0.1")).getStatusCode()).isEqualTo(403);
        assertThat(f.gateway.registrations("U1", 3)).isEqualTo(initial);
        assertThat(f.gateway.upperRegisteredCount("U1")).isOne();
    }

    @Test void renewalPreservesReferencesAndNewRegistrationCannotReviveTheOldTarget() throws Exception {
        f.startNone();
        assertThat(f.udp.reply(register(1, 60)).getStatusCode()).isEqualTo(200);
        var initial = f.gateway.registrations("U1", 3).get(0);
        assertThat(f.udp.reply(register(3, 120)).getStatusCode()).isEqualTo(200);
        var renewed = f.gateway.registrations("U1", 3).get(0);
        assertThat(renewed.path("target")).isEqualTo(initial.path("target"));
        assertThat(renewed.path("leaseId")).isEqualTo(initial.path("leaseId"));
        assertThat(renewed.path("expiresAt")).isNotEqualTo(initial.path("expiresAt"));
        assertThat(f.udp.reply(register(2, 0)).getStatusCode()).isEqualTo(403);
        assertThat(f.gateway.upperRegisteredCount("U1")).isOne();
        assertThat(f.udp.reply(register(4, 0)).getStatusCode()).isEqualTo(200);
        assertThat(f.udp.reply(register(5, 60)).getStatusCode()).isEqualTo(200);
        assertThat(f.gateway.registrations("U1", 3)).singleElement().satisfies(newLease -> {
            assertThat(newLease.path("target")).isNotEqualTo(initial.path("target"));
            assertThat(newLease.path("leaseId")).isNotEqualTo(initial.path("leaseId"));
        });
    }

    @ParameterizedTest @ValueSource(strings = {"to", "contact", "tcp", "wildcard"})
    void incompatibleSipHeadersCannotEstablishALease(String condition) throws Exception {
        f.startNone();
        var reg = register(1, 60);
        switch (condition) {
            case "to" -> ((ToHeader) reg.getHeader(ToHeader.NAME)).setAddress(SipRequestUtils.createAddress(OTHER, "127.0.0.1"));
            case "contact" -> ((ContactHeader) reg.getHeader(ContactHeader.NAME))
                    .setAddress(SipRequestUtils.createAddress(OTHER, "127.0.0.1:5062"));
            case "tcp" -> ((ViaHeader) reg.getHeader(ViaHeader.NAME)).setTransport("TCP");
            case "wildcard" -> ((ContactHeader) reg.getHeader(ContactHeader.NAME))
                    .setAddress(SipRequestUtils.createAddress(DEVICE, "0.0.0.0:5062"));
        }
        assertThat(f.udp.reply(reg).getStatusCode()).isEqualTo(403);
        assertThat(f.gateway.upperRegisteredCount("U1")).isZero();
    }

    @Test void oldRequestsDoNotBecomeValidAfterAnUpperRestart() throws Exception {
        f.start(config(), launch(SECRET));
        var challenge = f.udp.reply(register(1, 60));
        var old = f.registry.upperController("U1");
        var replacement = f.useSocket(5066);
        f.gateway.startPeer("U1", ROLE, config(), 4, launch(SECRET));
        f.gateway.stopPeer("U1", ROLE, 3);
        assertThat(f.gateway.boundSipPort("U1")).isEqualTo(5066);
        assertThat(old.isDeviceRegistered(DEVICE)).isFalse();
        assertThat(replacement.reply(authorize(register(2, 60), challenge, DEVICE, SECRET)).getStatusCode()).isEqualTo(403);
        assertThat(f.gateway.registrations("U1", 3)).isEmpty();
        assertThat(f.registry.openSocketCount()).isOne();
        f.gateway.close();
        assertThat(f.registry.activePeerCount()).isZero();
        assertThat(f.registry.openSocketCount()).isZero();
    }

    @Test void equalDeviceIdAndCallIdAreIndependentUnderDifferentUppers() throws Exception {
        f.startNone();
        var second = f.useSocket(5068);
        f.gateway.startPeer("U2", ROLE, config().put("authMode", "NONE"), 4, launch(null));
        assertThat(f.udp.reply(register(1, 60)).getStatusCode()).isEqualTo(200);
        assertThat(second.reply(register(1, 60)).getStatusCode()).isEqualTo(200);
        var a = f.gateway.registrations("U1", 3).get(0);
        var b = f.gateway.registrations("U2", 4).get(0);
        assertThat(a.path("leaseId")).isNotEqualTo(b.path("leaseId"));
        assertThat(a.path("target")).isNotEqualTo(b.path("target"));
        assertThat(f.udp.reply(register(2, 0)).getStatusCode()).isEqualTo(200);
        assertThat(f.gateway.upperRegisteredCount("U1")).isZero();
        assertThat(f.gateway.upperRegisteredCount("U2")).isOne();
    }
}
