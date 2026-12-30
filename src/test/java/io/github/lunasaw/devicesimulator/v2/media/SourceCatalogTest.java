package io.github.lunasaw.devicesimulator.v2.media;

import io.github.lunasaw.devicesimulator.v2.http.V2Exception;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SourceCatalogTest {
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-29T00:00:00Z"), ZoneOffset.UTC);

    @Test
    void listsDeterministicPresentAndAbsentAssetsWithStableContent() {
        SourceCatalog first = new SourceCatalog(CLOCK);
        SourceCatalog second = new SourceCatalog(CLOCK);

        assertThat(first.list()).extracting(SourceCatalog.MediaAsset::id)
                .contains("person-absent", "person-present", "robot-north", "robot-studio", "robot-south",
                        "face-shape", "person-shape", "tianyan-a", "tianyan-fixture-c50").doesNotHaveDuplicates();
        assertThat(first.get("person-present").contentSha256())
                .isEqualTo(second.get("person-present").contentSha256());
        assertThat(first.get("person-present").contentSha256())
                .isNotEqualTo(first.get("person-absent").contentSha256());
        first.bind("S1", "D1", "C1", SourceCatalog.ROLE_SUB, "person-present");
        assertThat(first.snapshot("S1", "D1", "C1", SourceCatalog.ROLE_MAIN).bytes())
                .isNotEqualTo(first.snapshot("S1", "D1", "C1", SourceCatalog.ROLE_SUB).bytes());
    }

    @Test
    void packagedCameraMaterialsMatchTheCatalogAndBindIndependently() throws Exception {
        var catalog = new SourceCatalog(CLOCK);
        assertThat(catalog.list()).hasSize(27);
        assertThat(catalog.get("person-present").contentSha256())
                .isEqualTo("c02019c4979c191eb739ddd944445ef408dad5679acab6fd520ef9d434bfbc63");
        assertThat(catalog.get("person-absent").contentSha256())
                .isEqualTo("f81cc44945b6cd0edadd97be6fb3fa8535a2a6cb5b6b04be42494d117b436257");
        for (var actor : java.util.List.of("amber", "navy")) {
            for (var camera : java.util.List.of("north", "studio", "west", "plaza", "east")) {
                assertThat(catalog.get("route-" + actor + "-" + camera).type()).isEqualTo("plugin-frame");
            }
        }
        for (var asset : catalog.list()) {
            catalog.bind("S1", "D1", "C1", "main", asset.id());
            var frame = catalog.snapshot("S1", "D1", "C1", "main");
            assertThat(javax.imageio.ImageIO.read(new java.io.ByteArrayInputStream(frame.bytes()))).isNotNull();
            assertThat(frame.contentSha256()).isEqualTo(asset.contentSha256());
            assertThat(catalog.snapshot("S1", "D1", "C1", "sub").assetId()).isEqualTo("person-absent");
        }
        try (var input = getClass().getResourceAsStream("/media/vision/index.tsv")) {
            int movies = 0;
            for (var line : new String(input.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8).lines().toList()) {
                var fields = line.split("\t");
                if (fields[3].equals("-")) continue;
                try (var clip = getClass().getResourceAsStream("/media/vision/" + fields[0] + ".mp4")) {
                    assertThat(io.github.lunasaw.devicesimulator.v2.http.StrictJson.sha256Hex(clip.readAllBytes()))
                            .isEqualTo(fields[3]);
                    movies++;
                }
            }
            assertThat(movies).isEqualTo(23);
        }
    }

    @Test
    void failedBindingLeavesPreviousBindingAndRejectsPathOrUrl() {
        SourceCatalog catalog = new SourceCatalog(CLOCK);
        SourceCatalog.Binding initial = catalog.bind("S1", "D1", "C1", "main", "person-present");

        assertThatThrownBy(() -> catalog.bind("S1", "D1", "C1", "main", "/tmp/secret.jpg"))
                .isInstanceOf(V2Exception.class)
                .extracting("code").isEqualTo("INVALID_INPUT");
        assertThatThrownBy(() -> catalog.bind("S1", "D1", "C1", "main", "https://example.test/p.jpg"))
                .isInstanceOf(V2Exception.class);
        assertThat(catalog.currentBinding("S1", "D1", "C1", "main")).isEqualTo(initial);
    }

    @Test
    void acquiredSessionKeepsOldMaterialAfterRebind() {
        SourceCatalog catalog = new SourceCatalog(CLOCK);
        SourceCatalog.AssetSession old = catalog.openSession("S1", "D1", "C1", "main");
        catalog.bind("S1", "D1", "C1", "main", "person-present");
        SourceCatalog.AssetSession current = catalog.openSession("S1", "D1", "C1", "main");

        assertThat(old.assetId()).isEqualTo("person-absent");
        assertThat(current.assetId()).isEqualTo("person-present");
        assertThat(catalog.snapshot(old).assetId()).isEqualTo("person-absent");
        assertThat(catalog.snapshot(current).assetId()).isEqualTo("person-present");
        assertThat(current.generation()).isGreaterThan(old.generation());
    }

    @Test
    void registeredJpegIsImmutableAndKeepsTheOriginalBindingOnBadInput() {
        SourceCatalog catalog = new SourceCatalog(CLOCK);
        int builtins = catalog.list().size();
        byte[] jpeg = catalog.snapshot("S1", "D1", "C1", "main").bytes();
        var asset = catalog.registerJpeg("person-present", jpeg);
        assertThat(catalog.registerJpeg("person-present", jpeg)).isEqualTo(asset);
        var binding = catalog.bind("S1", "D1", "C1", "main", asset.id());
        jpeg[0] = 0;
        assertThatThrownBy(() -> catalog.registerJpeg("person-present", jpeg))
                .isInstanceOf(V2Exception.class);
        assertThatThrownBy(() -> catalog.registerJpeg("person-present", new byte[]{-1, -40, -1, -39}))
                .isInstanceOf(V2Exception.class);
        assertThatThrownBy(() -> catalog.registerJpeg("video", jpeg)).isInstanceOf(V2Exception.class);
        assertThat(catalog.currentBinding("S1", "D1", "C1", "main")).isEqualTo(binding);
        assertThat(catalog.snapshot("S1", "D1", "C1", "main").bytes()[0]).isEqualTo((byte) 0xff);
        assertThat(catalog.list()).hasSize(builtins + 1);
        assertThat(new SourceCatalog(CLOCK).list()).hasSize(builtins);
    }

    @Test
    void roleAndTypeValidationAreStable() {
        SourceCatalog catalog = new SourceCatalog(CLOCK);
        assertThatThrownBy(() -> catalog.bind("S1", "D1", "C1", "audio", "person-present"))
                .isInstanceOf(V2Exception.class)
                .extracting("code").isEqualTo("INVALID_INPUT");
        assertThat(catalog.validate("person-present", "D1", "C1", "sub").id())
                .isEqualTo("person-present");
    }
}
