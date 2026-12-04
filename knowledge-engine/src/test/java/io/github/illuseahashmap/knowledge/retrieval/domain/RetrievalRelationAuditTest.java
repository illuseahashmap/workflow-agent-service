package io.github.illuseahashmap.knowledge.retrieval.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;

class RetrievalRelationAuditTest {
    @Test
    void missingCoverageKeepsRelationAuditAndMarksPartial() {
        var ref = new EvidenceReference(EvidenceType.CHUNK, "doc", "1", "hit");
        var missing = new EvidenceReference(EvidenceType.CHUNK, "doc", "1", "missing");
        String audit = "NEIGHBOR_RELATION_V1 mode=OBSERVE modelCalls=0";
        var result =
                new RetrievalResult(
                        RetrievalStatus.SUCCESS,
                        List.of(new ChunkEvidence(ref, "evidence", 1, "title")),
                        List.of(),
                        "trace",
                        "KEYWORD",
                        List.of(audit),
                        false,
                        List.of(List.of(missing)),
                        new RetrievalResult.Provenance(List.of(), List.of()));
        assertThat(result.requireCoverage().status()).isEqualTo(RetrievalStatus.PARTIAL);
        assertThat(result.requireCoverage().warnings()).contains(audit);
    }

    @Test
    void legacyTraceHasEmptyAuditAndNewAuditIsBounded() {
        var legacy =
                new RetrievalTrace(
                        "trace",
                        "tenant",
                        "fingerprint",
                        List.of(),
                        RetrievalStatus.EMPTY,
                        "KEYWORD",
                        0,
                        Instant.now());
        assertThat(legacy.relationAudit()).isEmpty();
        assertThatThrownBy(
                        () ->
                                new RetrievalTrace(
                                        "trace",
                                        "tenant",
                                        "fingerprint",
                                        List.of(),
                                        RetrievalStatus.EMPTY,
                                        "KEYWORD",
                                        0,
                                        Instant.now(),
                                        null,
                                        null,
                                        List.of(),
                                        0,
                                        List.of(),
                                        null,
                                        "NEIGHBOR_RELATION_V1 " + "x".repeat(2048)))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
