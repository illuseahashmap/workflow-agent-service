package io.github.illuseahashmap.workflow.knowledge;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;

import io.github.illuseahashmap.knowledge.ingestion.application.DocumentIngestionService;
import io.github.illuseahashmap.knowledge.ingestion.domain.TextChunker;
import io.github.illuseahashmap.knowledge.retrieval.domain.ChunkEvidence;
import io.github.illuseahashmap.knowledge.retrieval.domain.Citation;
import io.github.illuseahashmap.knowledge.retrieval.domain.Evidence;
import io.github.illuseahashmap.knowledge.retrieval.domain.EvidenceReference;
import io.github.illuseahashmap.knowledge.retrieval.domain.EvidenceType;
import io.github.illuseahashmap.knowledge.retrieval.domain.RetrievalRequest;
import io.github.illuseahashmap.knowledge.retrieval.domain.RetrievalResult;
import io.github.illuseahashmap.knowledge.retrieval.domain.RetrievalStatus;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.nio.charset.StandardCharsets;
import java.util.List;

class AdjacentEvidenceIntegrationTest extends KnowledgeDatabaseFixture {
    @Test
    void neighborsComeFromTheSameAuthorizedDocumentVersionAndAreRevocationSensitive()
            throws Exception {
        withScratchDatabase(
                url -> {
                    Flyway.configure()
                            .dataSource(url, databaseUser, databasePassword)
                            .locations(
                                    "classpath:db/migration/platform",
                                    "classpath:db/migration/vector")
                            .load()
                            .migrate();
                    var jdbc =
                            new NamedParameterJdbcTemplate(
                                    new DriverManagerDataSource(
                                            url, databaseUser, databasePassword));
                    var store =
                            new NativeEvidenceStore(
                                    jdbc,
                                    new PostgresKnowledgeManagementAdapter(jdbc),
                                    new ObjectMapper());
                    String text =
                            "# 客户服务\n\n"
                                    + "## 适用规则\n"
                                    + "客户套餐允许上门。\n\n"
                                    + "## 例外\n"
                                    + "偏远地区必须人工确认。\n\n"
                                    + "## 适用规则\n"
                                    + "需提供设备型号。";
                    var intake =
                            store.ingest(
                                    "default",
                                    "knowledge/adjacent-test",
                                    "ADJ-1",
                                    1,
                                    "MD",
                                    text.getBytes(StandardCharsets.UTF_8));
                    var indexes = new PostgresKnowledgeIndexAdapter(jdbc);
                    var result =
                            new DocumentIngestionService(
                                            new PostgresKnowledgeDocumentStore(jdbc),
                                            indexes,
                                            new TextChunker(1200, 120))
                                    .ingest(
                                            "default",
                                            "knowledge/adjacent-test",
                                            intake.documentVersionId());
                    indexes.activate(result.indexVersion());
                    var chunk =
                            result.chunks().stream()
                                    .filter(c -> c.text().contains("客户套餐允许上门"))
                                    .findFirst()
                                    .orElseThrow();
                    var reference =
                            new EvidenceReference(
                                    EvidenceType.CHUNK, "ADJ-1", "1", chunk.chunkId());
                    var evidence =
                            ChunkEvidence.scored(reference, chunk.text(), 1, "ADJ-1", "KEYWORD");
                    var raw =
                            new RetrievalResult(
                                    RetrievalStatus.SUCCESS,
                                    List.of(evidence),
                                    List.of(new Citation("c1", reference, chunk.text())),
                                    "trace",
                                    "KEYWORD",
                                    List.of(),
                                    false);
                    var request =
                            new RetrievalRequest(
                                    "客户套餐",
                                    List.of("knowledge/adjacent-test"),
                                    List.of(),
                                    null,
                                    5,
                                    RetrievalRequest.StrategyHint.KEYWORD,
                                    0,
                                    List.of(),
                                    result.indexVersion().id());
                    var adapter = new PostgresAdjacentEvidenceAdapter(jdbc, 32768);
                    var expanded = adapter.expand("default", request, raw);
                    assertThat(expanded.status()).isEqualTo(RetrievalStatus.SUCCESS);
                    var relationAudit =
                            expanded.warnings().stream()
                                    .filter(w -> w.startsWith("NEIGHBOR_RELATION_V1 "))
                                    .findFirst()
                                    .orElseThrow();
                    assertThat(relationAudit)
                            .contains("mode=OBSERVE", "modelCalls=0")
                            .hasSizeLessThan(2048);
                    var traceRepository =
                            new PostgresRetrievalTraceRepository(jdbc, new ObjectMapper());
                    traceRepository.save(
                            new io.github.illuseahashmap.knowledge.retrieval.domain.RetrievalTrace(
                                    "relation-audit-test",
                                    "default",
                                    "query-fingerprint",
                                    List.of("knowledge/adjacent-test"),
                                    expanded.status(),
                                    expanded.strategy(),
                                    expanded.evidence().size(),
                                    java.time.Instant.now(),
                                    null,
                                    null,
                                    List.of(),
                                    0,
                                    List.of(),
                                    null,
                                    relationAudit));
                    assertThat(
                                    traceRepository
                                            .find("default", "relation-audit-test")
                                            .orElseThrow()
                                            .relationAudit())
                            .isEqualTo(relationAudit);
                    assertThat(expanded.provenance().seeds())
                            .containsExactly(new RetrievalResult.Seed(reference, 1));
                    assertThat(expanded.provenance().deliveries())
                            .hasSize(expanded.evidence().size());
                    assertThat(expanded.provenance().deliveries())
                            .allSatisfy(
                                    d -> {
                                        assertThat(d.seedRanks()).containsExactly(1);
                                        assertThat(d.endUtf16()).isGreaterThan(d.startUtf16());
                                    });
                    assertThat(
                                    expanded.evidence().stream()
                                            .map(e -> ((ChunkEvidence) e).text())
                                            .toList())
                            .anyMatch(s -> s.contains("偏远地区"));
                    assertThat(
                                    expanded.evidence().stream()
                                            .map(Evidence::reference)
                                            .distinct()
                                            .count())
                            .isEqualTo(expanded.evidence().size());
                    var denied = adapter.expand("foreign", request, raw);
                    assertThat(denied.evidence()).isEmpty();
                    assertThat(denied.citations()).isEmpty();
                    assertThat(denied.provenance().seeds()).isEmpty();
                    assertThat(denied.provenance().deliveries()).isEmpty();
                    assertThat(denied.requiredEvidenceGroups()).isEmpty();
                    jdbc.getJdbcTemplate()
                            .update(
                                    "UPDATE knowledge_source SET enabled=false WHERE"
                                            + " source_code='knowledge/adjacent-test'");
                    assertThat(adapter.expand("default", request, raw).status())
                            .isEqualTo(RetrievalStatus.PARTIAL);
                    assertThat(adapter.expand("default", request, raw).evidence()).isEmpty();
                    assertThat(adapter.expand("default", request, raw).provenance().seeds())
                            .isEmpty();
                });
    }

    @Test
    void coordinateMergeRemovesOnlySameVersionOverlapAndKeepsDistantRanges() {
        var a = new EvidenceReference(EvidenceType.CHUNK, "doc", "1", "a");
        var b = new EvidenceReference(EvidenceType.CHUNK, "doc", "1", "b");
        var c = new EvidenceReference(EvidenceType.CHUNK, "doc", "2", "c");
        var output =
                PostgresAdjacentEvidenceAdapter.merge(
                        List.of(
                                new PostgresAdjacentEvidenceAdapter.Located(
                                        ChunkEvidence.scored(a, "abcdef", 1, "doc", "KEYWORD"),
                                        "doc:hash1",
                                        0,
                                        0,
                                        6),
                                new PostgresAdjacentEvidenceAdapter.Located(
                                        ChunkEvidence.scored(b, "defghi", 1, "doc", "KEYWORD"),
                                        "doc:hash1",
                                        1,
                                        3,
                                        9),
                                new PostgresAdjacentEvidenceAdapter.Located(
                                        ChunkEvidence.scored(c, "abcdef", 1, "doc", "KEYWORD"),
                                        "doc:hash2",
                                        0,
                                        0,
                                        6)));
        assertThat(output.stream().map(ChunkEvidence::text).toList())
                .containsExactly("abcdef", "ghi", "abcdef");
    }
}
