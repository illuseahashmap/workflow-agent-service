package io.github.illuseahashmap.knowledge.ingestion.domain;

import io.github.illuseahashmap.knowledge.catalog.domain.DocumentVersion;
import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

class TextChunkerTest {
    private static final DocumentVersion VERSION = new DocumentVersion(
            1L, "tenant-a", "policies", "leave.md", 1, "document-hash", "READY", Instant.EPOCH);

    @Test
    void normalizesMarkdownAndUsesStableChunkIdentity() {
        DocumentSnapshot snapshot = new DocumentSnapshot(VERSION, "alpha\r\n\r\nbeta\r\ngamma");
        TextChunker chunker = new TextChunker(128, 16);

        var first = chunker.chunk(snapshot);
        var second = chunker.chunk(snapshot);

        assertThat(first).hasSize(1);
        assertThat(first.get(0).text()).isEqualTo("alpha\n\nbeta\ngamma");
        assertThat(first).isEqualTo(second);
        assertThat(first.get(0).documentVersion()).isEqualTo(VERSION);
    }

    @Test
    void movesAWholeSupplementaryCharacterToTheNextChunkAtAHardLimit() {
        String prefix = "甲".repeat(127);
        String suffix = "\uD840\uDC00乙";
        var chunks = new TextChunker(128, 0).chunk(new DocumentSnapshot(VERSION, prefix + suffix));

        assertThat(chunks).containsExactly(Chunk.of(VERSION, 0, prefix), Chunk.of(VERSION, 1, suffix));
    }

    @Test
    void shortensOverlapByOneCodeUnitInsteadOfStartingWithAnUnpairedSurrogate() {
        String prefix = "a".repeat(111) + "\uD83D\uDE80";
        String tail = "b".repeat(24);
        var chunks = new TextChunker(128, 16).chunk(new DocumentSnapshot(VERSION, prefix + tail));

        assertThat(chunks).extracting(Chunk::text).containsExactly(prefix + "b".repeat(15), tail);
    }

    @Test
    void advancesByAWholeCharacterWhenParagraphIsShorterThanOverlap() {
        String first = "\uD83D\uDE80" + "a".repeat(42);
        var chunks = new TextChunker(128, 63).chunk(new DocumentSnapshot(VERSION, first + "\n\n" + "b".repeat(98)));

        assertThat(chunks.get(0).text()).isEqualTo(first);
        assertThat(chunks.get(1).text()).startsWith("a".repeat(42));
    }

    @Test
    void preservesExistingBmpBoundariesAndFingerprints() {
        String content = "甲".repeat(120) + "乙".repeat(30);
        var chunks = new TextChunker(128, 16).chunk(new DocumentSnapshot(VERSION, content));

        assertThat(chunks).containsExactly(Chunk.of(VERSION, 0, content.substring(0, 128)),
                Chunk.of(VERSION, 1, content.substring(112)));
    }

    @Test
    void splitsLongTextWithBoundedChunkSizeAndOrderedOrdinals() {
        String content = "a".repeat(140) + "\n" + "b".repeat(140);
        var chunks = new TextChunker(128, 16).chunk(new DocumentSnapshot(VERSION, content));

        assertThat(chunks).hasSizeGreaterThan(1);
        assertThat(chunks).allSatisfy(chunk -> assertThat(chunk.text().length()).isLessThanOrEqualTo(128));
        assertThat(chunks).extracting(Chunk::ordinal).containsExactly(0, 1, 2);
    }
}
