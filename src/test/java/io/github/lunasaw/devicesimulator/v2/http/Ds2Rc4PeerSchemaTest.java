package io.github.lunasaw.devicesimulator.v2.http;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Mutations stay in memory. Deployment policy, credentials and actual leases are checked by the service. */
class Ds2Rc4PeerSchemaTest {
    private static final String DEVICE_GB_ID = "34020000001320000007";
    private static final String MARKER = "synthetic-input-only";
    private final OpenApiCatalog catalog = OpenApiCatalog.load();
    private final OpenApiSchemaValidator validator = new OpenApiSchemaValidator(catalog);

    @Test
    void creationAndEditingSeparateKeepReplaceAndExplicitClear() {
        var upper = peer("LOCAL", "GB_UPPER").put("authMode", "DIGEST").put("registrationPolicy", "OPEN");
        accept("createPeer", upper);
        accept("configurePeer", edit(upper));
        var replacement = upper.deepCopy().put("password", MARKER);
        accept("createPeer", replacement);
        accept("configurePeer", edit(replacement));
        reject("createPeer", upper.deepCopy().put("clearPassword", true));
        reject("configurePeer", edit(replacement.put("clearPassword", true)));
        reject("configurePeer", edit(upper.deepCopy().put("clearPassword", false)));
        accept("configurePeer", edit(upper.deepCopy().put("clearPassword", true).put("credentialRef", "owner")));
        for (String status : new String[]{"passwordConfigured", "credentialReady"}) {
            reject("createPeer", upper.deepCopy().put(status, true));
            reject("configurePeer", edit(upper.deepCopy().put(status, true)));
        }
        for (String invalid : new String[]{"", "   ", "x".repeat(513)}) {
            reject("createPeer", upper.deepCopy().put("password", invalid));
            reject("configurePeer", edit(upper.deepCopy().put("password", invalid)));
        }
    }

    @ParameterizedTest
    @CsvSource({"peer,/active", "peer,/saved", "peer,/status", "peers,/items/0"})
    void readModelsAllowStatusButRejectBothWriteInstructions(String action, String pointer) {
        var payload = responseExample(action, "ok");
        var nested = (ObjectNode) payload.requiredAt(pointer);
        nested.put("passwordConfigured", true).put("credentialReady", true);
        JsonNode schema = catalog.responseSchema(action, 200);
        assertThat(validator.validate(schema, payload)).as(pointer).isEmpty();
        nested.put("password", MARKER);
        assertThat(validator.validate(schema, payload)).as(pointer + " password").isNotEmpty();
        nested.remove("password");
        nested.put("clearPassword", true);
        assertThat(validator.validate(schema, payload)).as(pointer + " clearPassword").isNotEmpty();
    }

    @Test
    void sceneImportsAllowAliasesButNeverDirectAddressesOrSecrets() {
        var imported = catalog.schema("DS2ImportedPeer");
        var alias = peer("EXTERNAL", "GB_UPPER").put("targetRef", "lab").put("credentialRef", "owner");
        assertThat(validator.validate(imported, alias)).isEmpty();
        assertThat(validator.validate(imported, alias.deepCopy().put("password", MARKER))).isNotEmpty();
        assertThat(validator.validate(imported, alias.deepCopy().put("clearPassword", true))).isNotEmpty();
        assertThat(validator.validate(imported, direct("GB_UPPER"))).isNotEmpty();
    }

    @Test
    void allowlistRequiresItsOwnReferenceAndOpenForbidsIt() {
        var upper = peer("LOCAL", "GB_UPPER").put("registrationPolicy", "ALLOWLIST");
        reject("createPeer", upper);
        reject("createPeer", upper.put("allowlistRef", ""));
        accept("createPeer", upper.put("allowlistRef", "office"));
        reject("createPeer", upper.put("registrationPolicy", "OPEN"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"GB_UPPER", "GB_LOWER", "GB_DEVICE"})
    void directAndAliasedGbTargetsAreExclusive(String role) {
        var ref = peer("EXTERNAL", role).put("targetRef", "lab");
        accept("createPeer", ref);
        var gb = direct(role);
        accept("createPeer", gb);
        accept("configurePeer", edit(gb));
        reject("createPeer", gb.deepCopy().put("targetRef", "lab"));
        reject("createPeer", gb.deepCopy().put("upperPeerId", "P1").put("gbId", DEVICE_GB_ID));
        reject("createPeer", ref.put("upperPeerId", "P1").put("gbId", DEVICE_GB_ID));
        gb.withObject("/address").put("port", 65536);
        reject("createPeer", gb);
    }

    @Test
    void onlyPassiveManagedRolesMaySaveACompleteRegistrationReference() {
        var passive = peer("EXTERNAL", "GB_DEVICE").put("upperPeerId", "P1");
        reject("createPeer", passive);
        accept("createPeer", passive.put("gbId", DEVICE_GB_ID));
        var registration = passive.putObject("registrationRef").put("runId", "run1").put("upperGeneration", 3);
        registration.putObject("target").put("kind", "PEER").put("id", "temp3").put("sceneId", "S1");
        reject("createPeer", passive);
        registration.put("leaseId", "lease3");
        accept("createPeer", passive);
        reject("configurePeer", edit(passive));
        accept("createPeer", passive.put("role", "GB_LOWER"));
        reject("createPeer", passive.deepCopy().put("role", "GB_UPPER"));
        registration.put("upperGeneration", 0);
        reject("createPeer", passive);
    }

    @Test
    void lowerChannelCodesAreTwentyDigitsAndAnEmptyGrantListIsValid() {
        var lower = peer("LOCAL", "GB_LOWER");
        var source = lower.putArray("sharedSources").addObject().put("channelId", "hall")
                .put("deviceId", "D7").put("sourceChannelId", "C1").put("gbId", DEVICE_GB_ID);
        var uppers = lower.putArray("uppers");
        uppers.addObject().put("peerId", "P1");
        uppers.addObject().put("peerId", "P2").putArray("grants");
        accept("createPeer", lower);
        source.put("gbId", "12");
        reject("createPeer", lower);
    }

    @Test
    void openLabOnlyAcceptsManagedGbRolesOrProfileTokensInTheirDeclaredTypes() {
        var input = StrictJson.obj().put("viewId", "V1");
        var pair = input.putObject("pair").put("protocol", "GB28181").put("managedRole", "GB_DEVICE").put("leaseId", "L3");
        pair.putObject("initiator").put("kind", "PEER").put("id", "temp3").put("sceneId", "S1");
        pair.putObject("responder").put("kind", "PEER").put("id", "P1").put("sceneId", "S1");
        accept("openLab", input);
        pair.put("managedRole", "GB_UPPER");
        reject("openLab", input);
        pair.remove("managedRole");
        pair.remove("leaseId");
        pair.put("protocol", "ONVIF").put("profileToken", "main");
        accept("openLab", input);
        pair.put("profileToken", 1);
        reject("openLab", input);
    }

    @ParameterizedTest
    @ValueSource(strings = {"TCP_PASSIVE", "TCP_ACTIVE"})
    void directionalTcpRequestsKeepLegacyTcpOnReadback(String mode) {
        var play = StrictJson.obj().put("mediaEngine", "ZLM").put("transport", mode);
        play.putObject("media").put("type", "LIVE");
        accept("play", play);
        accept("play", play.put("transport", "TCP").put("tcpMode", mode));
        reject("play", play.deepCopy().put("tcpMode", "TCP"));
        reject("play", play.deepCopy().put("initiatedBy", "EXTERNAL_INBOUND"));
        JsonNode schema = catalog.responseSchema("session", 200);
        var session = responseExample("session", "ok").put("transport", "TCP").put("tcpMode", mode).put("mediaEngine", "ZLM");
        assertThat(validator.validate(schema, session)).isEmpty();
        assertThat(validator.validate(schema, session.put("transport", mode))).isNotEmpty();
    }

    @Test
    void inboundSessionsMayOmitLabButRequireAnOperationAndKeepDemuxOutsidePhase() {
        var session = responseExample("session", "inbound");
        assertThat(session.has("labId")).isFalse();
        assertThat(session.path("initiatedBy").asText()).isEqualTo("EXTERNAL_INBOUND");
        assertThat(session.path("receiverObservation").asText()).isEqualTo("UNAVAILABLE");
        assertThat(session.has("receiver")).isFalse();
        var operation = responseExample("operation", "inbound");
        assertThat(operation).isEqualTo(responseExample("byRequest", "inbound"));
        assertThat(operation.required("operationId")).isEqualTo(session.required("operationId"));
        assertThat(operation.required("sessionId")).isEqualTo(session.required("sessionId"));
        var schema = catalog.responseSchema("session", 200);
        assertThat(validator.validate(schema, session)).isEmpty();
        var noOperation = session.deepCopy();
        noOperation.remove("operationId");
        assertThat(validator.validate(schema, noOperation)).isNotEmpty();
        ((ObjectNode) session.requiredAt("/stages/2")).put("phase", "DEMUX");
        assertThat(validator.validate(schema, session)).isNotEmpty();
    }

    private ObjectNode responseExample(String action, String scenario) {
        var op = catalog.operation(action);
        var response = catalog.root().required("paths").required(op.pathTemplate()).required("get");
        String id = "ds.v2." + action + "." + scenario;
        var value = response.at("/responses/200/content/application~1json/examples").path(id).path("value");
        assertThat(value.isObject()).as(id).isTrue();
        return (ObjectNode) value.deepCopy();
    }

    private static ObjectNode peer(String source, String role) {
        return StrictJson.obj().put("name", "fixture").put("source", source).put("role", role);
    }

    private static ObjectNode direct(String role) {
        var gb = peer("EXTERNAL", role);
        gb.putObject("address").put("ip", "127.0.0.1").put("port", 5061);
        return gb;
    }

    private static ObjectNode edit(ObjectNode peer) {
        return StrictJson.obj().put("apply", "LATER").set("config", peer);
    }

    private void accept(String action, ObjectNode input) {
        var schema = catalog.operation(action).requestBodySchema();
        assertThat(validator.validate(schema, input)).as(action).isEmpty();
    }

    private void reject(String action, ObjectNode input) {
        var schema = catalog.operation(action).requestBodySchema();
        var error = assertThrows(V2Exception.class, () -> validator.validateOrThrow(schema, input), action);
        assertThat(error.httpStatus).isEqualTo(400);
        assertThat(error.code).isEqualTo("INVALID_INPUT");
        assertThat(error.toErrorBody("run1", "req1", StrictJson.nowUtc()).toString().contains(MARKER))
                .as("%s error must not contain the submitted password", action).isFalse();
    }
}
