package io.github.illuseahashmap.workflow.knowledge;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.illuseahashmap.knowledge.retrieval.application.port.RunEvidenceStorePort.Group;
import io.github.illuseahashmap.knowledge.retrieval.application.port.RunEvidenceStorePort.Part;
import io.github.illuseahashmap.knowledge.retrieval.domain.EvidenceReference;
import io.github.illuseahashmap.knowledge.retrieval.domain.EvidenceType;

import org.junit.jupiter.api.Test;

import java.util.List;

class RunEvidenceCanonicalTextTest {
    private Part part(String locator, String text, int start) {
        return new Part(
                new EvidenceReference(EvidenceType.CHUNK, "doc", "1", locator),
                "document-hash",
                "title",
                text,
                start,
                start + text.length());
    }

    private Group group(Part... parts) {
        return new Group(1, parts[0].reference(), List.of(parts), false, true);
    }

    @Test
    void overlappingAndContainedRangesAreMergedByCoordinatesWithoutLosingReferences() {
        var a = part("a", "abc😀def", 10);
        var b = part("b", "😀defghi", 13);
        var contained = part("inside", "def", 15);
        var g = group(b, contained, a);
        assertThat(PostgresRunEvidenceStore.groupText(g)).isEqualTo("abc😀defghi");
        assertThat(g.parts()).hasSize(3);
        String canonical = PostgresRunEvidenceStore.groupText(g);
        assertThat(canonical.codePointCount(0, canonical.length())).isEqualTo(10);
    }

    @Test
    void equalTextAtDifferentCoordinatesIsNotDeduplicated() {
        assertThat(
                        PostgresRunEvidenceStore.groupText(
                                group(part("a", "规则", 0), part("b", "规则", 5))))
                .isEqualTo("规则\n规则");
    }

    @Test
    void contiguousChunksDoNotInventNewlinesAcrossNegation() {
        assertThat(
                        PostgresRunEvidenceStore.groupText(
                                group(part("a", "不得", 0), part("b", "批准", 2))))
                .isEqualTo("不得批准");
    }

    @Test
    void conflictingOverlapIsRejectedEvenWhenOneRangeIsFullyContained() {
        assertThatThrownBy(
                        () ->
                                PostgresRunEvidenceStore.groupText(
                                        group(part("a", "abcdef", 0), part("b", "XX", 2))))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void differentDocumentVersionOrDigestCannotBeMerged() {
        var a = part("a", "abc", 0);
        var otherDoc =
                new Part(
                        new EvidenceReference(EvidenceType.CHUNK, "other", "1", "b"),
                        "document-hash",
                        "title",
                        "def",
                        3,
                        6);
        var otherVersion =
                new Part(
                        new EvidenceReference(EvidenceType.CHUNK, "doc", "2", "b"),
                        "document-hash",
                        "title",
                        "def",
                        3,
                        6);
        var otherDigest = new Part(a.reference(), "other-hash", "title", "abc", 0, 3);
        for (var other : List.of(otherDoc, otherVersion, otherDigest)) {
            assertThatThrownBy(() -> PostgresRunEvidenceStore.groupText(group(a, other)))
                    .isInstanceOf(IllegalStateException.class);
        }
    }

    @Test
    void badRangesAreRejected() {
        var a = part("a", "abc", 0);
        var malformed = new Part(a.reference(), "document-hash", "title", "abc", 0, 4);
        assertThatThrownBy(() -> PostgresRunEvidenceStore.groupText(group(malformed)))
                .isInstanceOf(IllegalStateException.class);
    }
}
