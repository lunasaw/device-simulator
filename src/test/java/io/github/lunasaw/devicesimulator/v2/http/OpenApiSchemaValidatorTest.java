package io.github.lunasaw.devicesimulator.v2.http;

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Regression checks using fields already present in the rc.3 contract. */
class OpenApiSchemaValidatorTest {
    private final OpenApiCatalog catalog = OpenApiCatalog.load();
    private final OpenApiSchemaValidator validator = new OpenApiSchemaValidator(catalog);

    @ParameterizedTest
    @ValueSource(strings = {"", "127.00.0.1", "１２７.0.0.1", "127.0.0.256", "localhost", "127.0.0.1\n"})
    void invalidIpv4PointsToTheAddressInsideTheMatchingPeerBranch(String ip) {
        var peer = StrictJson.obj().put("name", "camera").put("source", "EXTERNAL").put("role", "ONVIF_DEVICE");
        peer.set("address", address(ip));
        var schema = catalog.operation("createPeer").requestBodySchema();
        var error = assertThrows(V2Exception.class, () -> validator.validateOrThrow(schema, peer));
        assertThat(error.code).isEqualTo("INVALID_INPUT");
        assertThat(error.field).isEqualTo("/address/ip");
    }

    @Test
    void ipv4FormatChecksOctetsWithoutApplyingDeploymentPolicy() {
        var network = StrictJson.obj().put("mode", "SHARED_IP").put("bindIp", "0.0.0.0");
        assertThat(validator.validate(catalog.schema("DS2Network"), network)).isEmpty();
        assertThat(validator.validate(catalog.schema("DS2OnvifAddress"), address("1.99.200.255"))).isEmpty();
    }

    @Test
    void invalidEnumIdentifiesTheFieldWithoutRepeatingUntrustedText() {
        String marker = "synthetic-input";
        var input = address("127.0.0.1").put("scheme", marker);
        var error = assertThrows(V2Exception.class,
                () -> validator.validateOrThrow(catalog.schema("DS2OnvifAddress"), input));
        assertThat(error.field).isEqualTo("/scheme");
        assertThat(error.toErrorBody("run1", "req1", StrictJson.nowUtc()).toString().contains(marker)).isFalse();
    }

    @Test
    void peerNameLimitCountsSupplementaryCharactersOnce() {
        var schema = catalog.operation("createPeer").requestBodySchema();
        var peer = StrictJson.obj().put("source", "LOCAL").put("role", "GB_UPPER");
        String atLimit = "x".repeat(95) + "\uD801\uDC00";
        assertThat(validator.validate(schema, peer.put("name", atLimit))).isEmpty();
        assertThat(validator.validate(schema, peer.put("name", atLimit + "x"))).isNotEmpty();
    }

    private static ObjectNode address(String ip) {
        return StrictJson.obj().put("ip", ip).put("port", 8080).put("scheme", "HTTP");
    }
}
