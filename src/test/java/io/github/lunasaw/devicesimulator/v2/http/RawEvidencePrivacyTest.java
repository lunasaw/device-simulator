package io.github.lunasaw.devicesimulator.v2.http;

import io.github.lunasaw.devicesimulator.v2.runtime.LogRingBuffer;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;

class RawEvidencePrivacyTest {
    @ParameterizedTest
    @ValueSource(strings = {
            "rtsp://reader:private-password@127.0.0.1/private-path",
            "RTSPS://reader:private-password@[::1]:8554/private-path?stream=1",
            "sip:reader:private-password@127.0.0.1;private-param",
            "SIPS:reader:private-password@host;transport=tcp;private-param"
    })
    void rawCredentialsAndOpaqueUriSuffixAreRemovedBeforeRepeatedOutputFiltering(String uri) throws Exception {
        String visible = "To: <sip:34020000001320000007@host>\r\nCSeq: 10";
        var source = StrictJson.obj().put("raw", "Contact: <" + uri + ">\r\n" + visible);
        source.putObject("actor").put("id", "D7");
        source.putObject("recipient").put("id", "P1");
        var evidence = Redaction.clean(source);
        assertThat(evidence.required("raw").asText()).contains("Contact:", visible)
                .doesNotContain("reader", "private-");
        assertThat(evidence.at("/actor/id").asText()).isEqualTo("D7");
        assertThat(evidence.at("/recipient/id").asText()).isEqualTo("P1");
        assertThat(StrictJson.MAPPER.readTree(V2Router.Response.ok(evidence).body())).isEqualTo(evidence);
        assertThat(source.required("raw").asText()).contains(uri);

        // The SIP adapter scrubs the transcript before TimelineService sees it.
        String transcript = LogRingBuffer.redact(source.required("raw").asText());
        assertThat(transcript).contains(visible).doesNotContain("reader", "private-");
        assertThat(Redaction.clean(source.deepCopy().put("raw", transcript))).isEqualTo(evidence);
    }
}
