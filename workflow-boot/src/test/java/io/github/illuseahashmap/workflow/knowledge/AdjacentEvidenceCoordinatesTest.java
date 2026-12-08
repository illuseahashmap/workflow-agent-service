package io.github.illuseahashmap.workflow.knowledge;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.illuseahashmap.knowledge.retrieval.domain.ChunkEvidence;
import io.github.illuseahashmap.knowledge.retrieval.domain.EvidenceReference;
import io.github.illuseahashmap.knowledge.retrieval.domain.EvidenceType;

import org.junit.jupiter.api.Test;

import java.util.List;

class AdjacentEvidenceCoordinatesTest {
    @Test
    void repeatedNativeTextUsesManifestOrdinalAndRejectsCorruption() throws Exception {
        var json = new com.fasterxml.jackson.databind.ObjectMapper();
        var blocks =
                List.of(
                        java.util.Map.of("text", "# Rules"),
                        java.util.Map.of("text", "允许😀"),
                        java.util.Map.of("text", "# Rules"),
                        java.util.Map.of("text", "例外"));
        String manifest = json.writeValueAsString(java.util.Map.of("blocks", blocks));
        String original = "# Rules\n允许😀\n# Rules\n例外";
        assertThat(PostgresAdjacentEvidenceAdapter.locate(original, "# Rules", 2, manifest))
                .isEqualTo(original.lastIndexOf("# Rules"));
        assertThat(PostgresAdjacentEvidenceAdapter.locate(original, "# Rules", 0, null))
                .isEqualTo(-1);
        assertThat(
                        PostgresAdjacentEvidenceAdapter.locate(
                                original + "corrupt", "# Rules", 2, manifest))
                .isEqualTo(-1);
        assertThat(PostgresAdjacentEvidenceAdapter.locate(original, "例外", 2, manifest))
                .isEqualTo(-1);
    }

    @Test
    void canonicalNewlinesAndBomHaveExactCoordinates() throws Exception {
        String manifest =
                new com.fasterxml.jackson.databind.ObjectMapper()
                        .writeValueAsString(
                                java.util.Map.of(
                                        "blocks",
                                        List.of(
                                                java.util.Map.of("text", "\uFEFFa\r\nb"),
                                                java.util.Map.of("text", "😀"))));
        assertThat(PostgresAdjacentEvidenceAdapter.locate("a\nb\n😀", "😀", 1, manifest))
                .isEqualTo(4);
    }

    @Test
    void deliveryOrderPreservesSeedRankAfterCoordinateDeduplication() {
        var later =
                ChunkEvidence.scored(
                        new EvidenceReference(EvidenceType.CHUNK, "z", "1", "late"),
                        "abcdef",
                        1,
                        "z",
                        "KEYWORD");
        var earlier =
                ChunkEvidence.scored(
                        new EvidenceReference(EvidenceType.CHUNK, "a", "1", "early"),
                        "hello",
                        .9,
                        "a",
                        "KEYWORD");
        var overlap =
                ChunkEvidence.scored(
                        new EvidenceReference(EvidenceType.CHUNK, "z", "1", "overlap"),
                        "defghi",
                        .8,
                        "z",
                        "KEYWORD");
        var slices =
                PostgresAdjacentEvidenceAdapter.mergeLocated(
                        List.of(
                                new PostgresAdjacentEvidenceAdapter.Located(
                                        later, "z:hash", 4, 10, 16, 1),
                                new PostgresAdjacentEvidenceAdapter.Located(
                                        earlier, "a:hash", 0, 0, 5, 2),
                                new PostgresAdjacentEvidenceAdapter.Located(
                                        overlap, "z:hash", 5, 13, 19, 3)));
        assertThat(slices.stream().map(s -> s.evidence().text()).toList())
                .containsExactly("abcdef", "hello", "ghi");
        assertThat(slices.get(2).start()).isEqualTo(16);
        assertThat(slices.get(2).seedRank()).isEqualTo(3);
    }
}
