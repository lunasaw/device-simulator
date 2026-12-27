package io.github.lunasaw.devicesimulator.v2.http;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Locale;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;

/** Exercises the classpath catalog and validator without opening a listener or dispatching actions. */
class Ds2Rc4ContractConsumerTest {
    private static final Path CURRENT = Path.of("docs/contracts/product-v1");
    private static final Path ARCHIVE = Path.of("docs/contracts/product-v1-rc.3");
    private static final String VERSION = "2.0.0-rc.4";
    private static final String OAS_SHA = "12f882947b8269089319a9cedf057dbe00503d29e9b1824207a9e181e33793c6";
    private static final String MOCK_SHA = "6908fa8c451759743ea693d5aa351d99cc51f16aba9f4c21ad46d2111feb9939";
    private final OpenApiCatalog catalog = OpenApiCatalog.load();
    private final OpenApiSchemaValidator validator = new OpenApiSchemaValidator(catalog);

    @Test
    void classpathAndResourceMatchTheReviewedBytesAndVersion() throws IOException {
        byte[] spec = Files.readAllBytes(CURRENT.resolve("openapi.json"));
        assertThat(StrictJson.sha256Hex(spec)).isEqualTo(OAS_SHA);
        assertArrayEquals(spec, Files.readAllBytes(Path.of("src/main/resources/v2/openapi.json")));
        try (var resource = getClass().getResourceAsStream("/v2/openapi.json")) {
            assertThat(resource).isNotNull();
            assertArrayEquals(spec, resource.readAllBytes());
        }
        assertThat(catalog.contractVersion()).isEqualTo(VERSION);
        assertThat(catalog.root().at("/info/version").asText()).isEqualTo(VERSION);
        assertThat(StrictJson.sha256Hex(Files.readAllBytes(CURRENT.resolve("mock.json")))).isEqualTo(MOCK_SHA);
    }

    @Test
    void all404MockResponsesResolveByActionAndStatusAndCoverEveryOperation() throws IOException {
        var mocks = StrictJson.MAPPER.readTree(CURRENT.resolve("mock.json").toFile());
        assertThat(mocks.path("version").asText()).isEqualTo(VERSION);
        assertThat(mocks.path("header").asText()).isEqualTo("X-Voglander-Scenario");
        var covered = new HashSet<String>();
        var cases = mocks.path("cases").properties();
        assertThat(cases).hasSize(404);
        for (var entry : cases) {
            String id = entry.getKey();
            JsonNode mock = entry.getValue();
            String action = mock.required("action").asText();
            int status = mock.required("status").intValue();
            JsonNode body = mock.required("body");
            assertThat(id).startsWith("ds.v2." + action + ".");
            assertValid(id, catalog.responseSchema(action, status), body);
            var op = catalog.operation(action);
            var published = catalog.root().required("paths").required(op.pathTemplate())
                    .required(op.method().toLowerCase(Locale.ROOT)).required("responses").required(String.valueOf(status))
                    .requiredAt("/content/application~1json/examples").required(id).required("value");
            assertThat(published.equals(body)).as("%s OpenAPI and Mock differ", id).isTrue();
            assertThat(body.findValue("password") == null).as("%s exposes a password", id).isTrue();
            assertThat(body.findValue("clearPassword") == null).as("%s exposes a write instruction", id).isTrue();
            if ("instance".equals(action) && status == 200) {
                assertThat(body.path("contractVersion").asText()).as(id).isEqualTo(VERSION);
            }
            covered.add(action);
        }
        assertThat(covered).hasSize(138).containsExactlyInAnyOrderElementsOf(catalog.allOperationIds());
    }

    @Test
    void archivedRoutesParametersAndRequestsStillWorkInTheRunningCatalog() throws IOException {
        byte[] archived = Files.readAllBytes(ARCHIVE.resolve("openapi.json"));
        assertThat(StrictJson.sha256Hex(archived))
                .isEqualTo("18d5f7635fcad4dc33bfef1b77ddd3f96add1d4e613ae43cfd7d46c35e9b61db");
        assertThat(StrictJson.sha256Hex(Files.readAllBytes(ARCHIVE.resolve("mock.json"))))
                .isEqualTo("4d5911f50277682dbc5bafce134045d72605e21c2f6002625c045dacb5718395");
        replayInputs(StrictJson.MAPPER.readTree(archived), 738, 49);
    }

    @Test
    void everyRc4RequestAndParameterExampleWorksInTheRunningCatalog() throws IOException {
        replayInputs(StrictJson.MAPPER.readTree(CURRENT.resolve("openapi.json").toFile()), 745, 67);
    }

    @Test
    void capabilityFiltersAreOptionalAndKeepSipSeparateFromMediaTransport() {
        var query = catalog.operation("capabilities").queryParams();
        for (String key : new String[]{"source", "managedPeerId", "leaseId", "profileToken",
                "mediaTransport", "sipTransport", "mediaEngine"}) {
            assertThat(query).containsKey(key);
            assertThat(query.get(key).required()).as(key).isFalse();
        }
        var active = StrictJson.MAPPER.getNodeFactory().textNode("TCP_ACTIVE");
        assertValid("mediaTransport", query.get("mediaTransport").schema(), active);
        assertThat(validator.validate(query.get("sipTransport").schema(), active)).isNotEmpty();
    }

    private void replayInputs(JsonNode document, int parameterCount, int alternateCount) {
        var router = new V2Router(catalog);
        var visited = new HashSet<String>();
        int params = 0, examples = 0, bodies = 0, alternates = 0;
        for (var route : document.required("paths").properties()) {
            for (var operation : route.getValue().properties()) {
                JsonNode fixture = operation.getValue();
                String id = fixture.required("operationId").asText();
                String method = operation.getKey().toUpperCase(Locale.ROOT);
                String path = route.getKey();
                assertThat(visited.add(id)).as("duplicate operation %s", id).isTrue();
                var current = catalog.operation(id);
                assertThat(current).as(id).isNotNull();
                assertThat(current.pathTemplate()).as(id).isEqualTo(path);
                assertThat(current.method()).as(id).isEqualTo(method);
                for (var p : fixture.required("parameters")) {
                    String name = p.required("name").asText();
                    var actual = switch (p.required("in").asText()) {
                        case "path" -> current.pathParams().get(name);
                        case "query" -> current.queryParams().get(name);
                        case "header" -> current.headerParams().get(name);
                        default -> throw new AssertionError("Unexpected parameter " + name);
                    };
                    assertThat(actual).as("%s %s", id, name).isNotNull();
                    assertThat(actual.required()).as("%s %s", id, name).isEqualTo(p.path("required").asBoolean());
                    assertThat(actual.schema()).as("%s %s", id, name).isEqualTo(p.required("schema"));
                    if (p.has("example")) {
                        assertValid(id + " " + name, actual.schema(), p.get("example"));
                        examples++;
                    }
                    if ("path".equals(actual.in())) {
                        path = path.replace("{" + name + "}", p.required("example").asText());
                    }
                    params++;
                }
                var match = router.match(method, path);
                assertThat(match).as("%s %s", method, path).isNotNull();
                assertThat(match.methodAllowed()).as(id).isTrue();
                assertThat(match.op().operationId()).as("%s %s", method, path).isEqualTo(id);
                assertThat(current.requestBodyRequired()).as(id).isEqualTo(fixture.at("/requestBody/required").asBoolean());
                if (fixture.has("requestBody")) {
                    assertValid(id, current.requestBodySchema(),
                            fixture.requiredAt("/requestBody/content/application~1json/example"));
                    bodies++;
                    for (var other : fixture.path("x-ds-request-examples").properties()) {
                        assertValid(id + "." + other.getKey(), current.requestBodySchema(), other.getValue());
                        alternates++;
                    }
                }
            }
        }
        assertThat(visited).hasSize(138).containsExactlyInAnyOrderElementsOf(catalog.allOperationIds());
        assertThat(params).isEqualTo(parameterCount);
        assertThat(examples).isEqualTo(478);
        assertThat(bodies).isEqualTo(82);
        assertThat(alternates).isEqualTo(alternateCount);
    }

    private void assertValid(String label, JsonNode schema, JsonNode sample) {
        assertThat(catalog.resolveRef(schema)).as("%s schema", label).isNotNull();
        assertThat(validator.validate(schema, sample)).as(label).isEmpty();
    }
}
