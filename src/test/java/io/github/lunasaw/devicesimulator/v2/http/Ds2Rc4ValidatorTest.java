package io.github.lunasaw.devicesimulator.v2.http;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Consumer-side checks for differences between the OpenAPI constraints and Java validation. */
class Ds2Rc4ValidatorTest {
    private final OpenApiCatalog catalog = OpenApiCatalog.load();
    private final OpenApiSchemaValidator validator = new OpenApiSchemaValidator(catalog);

    @ParameterizedTest
    @ValueSource(strings = {"GB_UPPER", "ONVIF_DEVICE"})
    void directAddressMustBeAnIpv4LiteralWithoutResolvingNames(String role) {
        var schema = catalog.operation("createPeer").requestBodySchema();
        var input = StrictJson.obj().put("name", "direct").put("role", role).put("source", "EXTERNAL");
        var address = input.putObject("address").put("ip", "127.0.0.1").put("port", 8080);
        if ("ONVIF_DEVICE".equals(role)) address.put("scheme", "HTTP");
        assertThat(validator.validate(schema, input)).as(role).isEmpty();
        assertAll(role, Stream.of("256.0.0.1", "localhost", "127.1", "::1", "127.0.0.1\n").map(malformed -> () -> {
            var invalid = input.deepCopy();
            invalid.withObject("/address").put("ip", malformed);
            var error = assertThrows(V2Exception.class, () -> validator.validateOrThrow(schema, invalid), malformed);
            assertThat(error.field).isEqualTo("/address/ip");
            assertThat(error.code).isEqualTo("INVALID_INPUT");
        }));
    }

    @Test
    void errorEnvelopeMustNotEchoASecretPastedIntoAnEnumField() {
        String marker = "synthetic-credential";
        var schema = catalog.operation("createPeer").requestBodySchema();
        var input = StrictJson.obj().put("source", "LOCAL").put("role", "GB_UPPER")
                .put("name", "upper").put("password", marker).put("authMode", marker);
        var error = assertThrows(V2Exception.class, () -> validator.validateOrThrow(schema, input));
        assertThat(error.field).isEqualTo("/authMode");
        assertThat(error.toErrorBody("run1", "req1", StrictJson.nowUtc()).toString().contains(marker))
                .as("the error envelope must not include the rejected value").isFalse();
    }

    @Test
    void passwordMaxLengthCountsUnicodeCodePoints() {
        var schema = catalog.operation("createPeer").requestBodySchema();
        var input = StrictJson.obj().put("name", "upper").put("source", "LOCAL").put("role", "GB_UPPER");
        String atLimit = "x".repeat(511) + "\uD801\uDC00";
        assertThat(validator.validate(schema, input.put("password", atLimit))).isEmpty();
        assertThat(validator.validate(schema, input.put("password", atLimit + "x"))).isNotEmpty();
    }
}
