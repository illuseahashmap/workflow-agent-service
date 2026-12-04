package io.github.illuseahashmap.workflow.knowledge;

import io.github.illuseahashmap.knowledge.retrieval.application.port.AdjacentEvidencePort;
import io.github.illuseahashmap.knowledge.retrieval.application.port.RunEvidenceStorePort;
import io.github.illuseahashmap.knowledge.retrieval.domain.ChunkEvidence;
import io.github.illuseahashmap.knowledge.retrieval.domain.Citation;
import io.github.illuseahashmap.knowledge.retrieval.domain.Evidence;
import io.github.illuseahashmap.knowledge.retrieval.domain.EvidenceReference;
import io.github.illuseahashmap.knowledge.retrieval.domain.EvidenceType;
import io.github.illuseahashmap.knowledge.retrieval.domain.KnowledgeNeighborRelation;
import io.github.illuseahashmap.knowledge.retrieval.domain.RetrievalRequest;
import io.github.illuseahashmap.knowledge.retrieval.domain.RetrievalResult;
import io.github.illuseahashmap.knowledge.retrieval.domain.RetrievalStatus;

import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Opt-in post-ranking expansion. Uses real document/index ordinals, never search-result order. */
public final class PostgresAdjacentEvidenceAdapter implements AdjacentEvidencePort {
    private final NamedParameterJdbcTemplate jdbc;
    private final int maxBytes;
    private final RunEvidenceStorePort snapshots;
    private final KnowledgeNeighborRelation.Policy relationPolicy;
    private final com.fasterxml.jackson.databind.ObjectMapper json =
            new com.fasterxml.jackson.databind.ObjectMapper();

    public PostgresAdjacentEvidenceAdapter(NamedParameterJdbcTemplate jdbc, int maxBytes) {
        this(jdbc, maxBytes, null, KnowledgeNeighborRelation.Policy.observe());
    }

    public PostgresAdjacentEvidenceAdapter(
            NamedParameterJdbcTemplate jdbc,
            int maxBytes,
            RunEvidenceStorePort snapshots,
            KnowledgeNeighborRelation.Policy relationPolicy) {
        if (maxBytes < 4096 || maxBytes > 131072) {
            throw new IllegalArgumentException("Invalid adjacency budget");
        }
        this.jdbc = jdbc;
        this.maxBytes = maxBytes;
        this.snapshots = snapshots;
        this.relationPolicy = relationPolicy;
    }

    record Located(
            ChunkEvidence evidence,
            String document,
            int ordinal,
            int start,
            int end,
            int seedRank) {
        Located(ChunkEvidence evidence, String document, int ordinal, int start, int end) {
            this(evidence, document, ordinal, start, end, 1);
        }
    }

    @Override
    public java.util.Optional<RetrievalResult> resume(String tenant, RetrievalRequest request) {
        if (snapshots == null || request.runEvidenceContext() == null) {
            return java.util.Optional.empty();
        }
        return snapshots
                .find(tenant, request)
                .map(
                        next ->
                                new RetrievalResult(
                                                RetrievalStatus.PARTIAL,
                                                List.of(),
                                                List.of(),
                                                next.snapshotRef()
                                                        .substring("knowledge-snapshot:".length()),
                                                "PERSISTED_CANDIDATES",
                                                List.of(
                                                        "Read the frozen continuation; original"
                                                                + " search is not rerun"),
                                                true,
                                                List.of(),
                                                new RetrievalResult.Provenance(
                                                        List.of(), List.of()))
                                        .withContinuation(next));
    }

    @Override
    public RetrievalResult expand(String tenant, RetrievalRequest request, RetrievalResult raw) {
        if (raw.status() != RetrievalStatus.SUCCESS) {
            return raw;
        }
        if (request.knowledgeScopes().isEmpty()) {
            throw new IllegalArgumentException("Authorized scopes required");
        }
        var selected = new LinkedHashMap<EvidenceReference, Located>();
        var warnings = new ArrayList<>(raw.warnings());
        int omitted = 0;
        int unavailable = 0;
        int seedRank = 0;
        long candidateBytes = 0;
        var memberships = new HashMap<EvidenceReference, List<Integer>>();
        var authorizedSeeds = new ArrayList<RetrievalResult.Seed>();
        var candidates = new ArrayList<RunEvidenceStorePort.Group>();
        var relations = new KnowledgeNeighborRelation.Session(relationPolicy);
        var relationCounts =
                new java.util.EnumMap<KnowledgeNeighborRelation.Classification, Integer>(
                        KnowledgeNeighborRelation.Classification.class);
        int filtered = 0;
        int filterFallbacks = 0;
        long relationNanos = 0;
        var context = request.runEvidenceContext();
        boolean canPersist =
                snapshots != null
                        && context != null
                        && snapshots.available(
                                new RunEvidenceStorePort.Access(
                                        tenant,
                                        context.runId(),
                                        context.agentVersionId(),
                                        context.principalId()));
        var requiredRefs =
                raw.requiredEvidenceGroups().stream()
                        .flatMap(List::stream)
                        .collect(java.util.stream.Collectors.toSet());
        for (var evidence : raw.evidence()) {
            seedRank++;
            if (!(evidence instanceof ChunkEvidence hit)) {
                unavailable++;
                continue;
            }
            var group = load(tenant, request, hit, seedRank);
            if (group.isEmpty()) {
                unavailable++;
                continue;
            }
            for (var row : group) {
                candidateBytes +=
                        row.evidence()
                                .text()
                                .getBytes(java.nio.charset.StandardCharsets.UTF_8)
                                .length;
                if (candidateBytes > 8L * 1024 * 1024) {
                    throw new IllegalStateException("KNOWLEDGE_SNAPSHOT_CAPACITY_EXCEEDED");
                }
            }
            authorizedSeeds.add(new RetrievalResult.Seed(hit.reference(), seedRank));
            var decisions = new ArrayList<KnowledgeNeighborRelation.Decision>();
            var retained = new ArrayList<Located>();
            boolean groupFiltered = false;
            for (var row : group) {
                if (row.evidence().reference().equals(hit.reference())) {
                    retained.add(row);
                    continue;
                }
                var decision = relations.evaluate(request.query(), hit, row.evidence());
                decisions.add(decision);
                relationCounts.merge(decision.classification(), 1, Integer::sum);
                relationNanos += decision.elapsedNanos();
                if (decision.keep()
                        || requiredRefs.contains(row.evidence().reference())
                        || !canPersist) {
                    retained.add(row);
                    if (!decision.keep()) {
                        filterFallbacks++;
                    }
                } else {
                    filtered++;
                    groupFiltered = true;
                }
            }
            var parts =
                    group.stream()
                            .map(
                                    row ->
                                            new RunEvidenceStorePort.Part(
                                                    row.evidence().reference(),
                                                    row.document()
                                                            .substring(
                                                                    row.document().indexOf(':')
                                                                            + 1),
                                                    row.evidence().title(),
                                                    row.evidence().text(),
                                                    row.start(),
                                                    row.end()))
                            .toList();
            boolean required =
                    group.stream()
                            .anyMatch(row -> requiredRefs.contains(row.evidence().reference()));
            var trial = new LinkedHashMap<>(selected);
            for (var row : retained) {
                trial.putIfAbsent(row.evidence().reference(), row);
            }
            var merged = merge(trial.values());
            if (bytes(merged) > maxBytes || merged.size() > 100) {
                candidates.add(
                        new RunEvidenceStorePort.Group(
                                seedRank, hit.reference(), parts, false, required, decisions));
                omitted++;
                continue;
            }
            candidates.add(
                    new RunEvidenceStorePort.Group(
                            seedRank, hit.reference(), parts, !groupFiltered, required, decisions));
            selected = trial;
            for (var row : retained) {
                memberships
                        .computeIfAbsent(row.evidence().reference(), key -> new ArrayList<>())
                        .add(seedRank);
            }
        }
        if (unavailable > 0) {
            // A source may have been revoked after ranking. Even seed IDs and obligations
            // are protected metadata; do not return them through a partial result.
            return new RetrievalResult(
                    RetrievalStatus.PARTIAL,
                    List.of(),
                    List.of(),
                    raw.retrievalTraceId(),
                    raw.strategy(),
                    List.of("ADJACENT_METADATA_OR_VISIBILITY_UNAVAILABLE"),
                    true,
                    List.of(),
                    new RetrievalResult.Provenance(List.of(), List.of()));
        }
        var slices = mergeLocated(selected.values());
        var evidence = slices.stream().map(Located::evidence).toList();
        var deliveries = new ArrayList<RetrievalResult.Delivery>();
        for (var slice : slices) {
            var original = selected.get(slice.evidence().reference());
            deliveries.add(
                    new RetrievalResult.Delivery(
                            slice.evidence().reference(),
                            deliveries.size() + 1,
                            memberships.get(slice.evidence().reference()),
                            slice.start(),
                            slice.end(),
                            slice.start() - original.start()));
        }
        warnings.add(
                "NEIGHBOR_RELATION_V1 mode="
                        + relationPolicy.mode()
                        + " policy="
                        + KnowledgeNeighborRelation.VERSION
                        + " counts="
                        + relationCounts
                        + " filtered="
                        + filtered
                        + " keepOverrides="
                        + filterFallbacks
                        + " elapsedNanos="
                        + relationNanos
                        + " modelCalls=0 inputTokens=0 outputTokens=0");
        warnings.add(
                "ADJACENT_V1: automatic +/-1 original chunk; if adjacent is a heading include one"
                        + " following body chunk (max +/-2); shared ranges deduplicated; distant"
                        + " exceptions may be absent");
        if (omitted > 0) {
            warnings.add("ADJACENT_BUDGET_OMITTED_GROUPS=" + omitted);
        }
        if (unavailable > 0) {
            warnings.add("ADJACENT_METADATA_OR_VISIBILITY_UNAVAILABLE=" + unavailable);
        }
        var status =
                evidence.isEmpty() || unavailable > 0
                        ? RetrievalStatus.PARTIAL
                        : RetrievalStatus.SUCCESS;
        var citations =
                evidence.stream()
                        .map(
                                e ->
                                        new Citation(
                                                "citation-" + e.reference().locator(),
                                                e.reference(),
                                                e.text()))
                        .toList();
        // Existing business coverage constraints survive candidate selection; omitted required
        // groups abstain.
        var result =
                new RetrievalResult(
                                status,
                                new ArrayList<Evidence>(evidence),
                                citations,
                                raw.retrievalTraceId(),
                                raw.strategy(),
                                warnings,
                                status != RetrievalStatus.SUCCESS,
                                raw.requiredEvidenceGroups(),
                                new RetrievalResult.Provenance(authorizedSeeds, deliveries))
                        .requireCoverage();
        if (canPersist && (omitted > 0 || filtered > 0) && !candidates.isEmpty()) {
            result =
                    result.withContinuation(
                            snapshots.save(
                                    tenant, request, candidates, raw.requiredEvidenceGroups()));
        }
        return result;
    }

    private List<Located> load(
            String tenant, RetrievalRequest request, ChunkEvidence hit, int seedRank) {
        var params = new HashMap<String, Object>();
        params.put("tenant", tenant);
        params.put("scopes", request.knowledgeScopes());
        params.put("locator", hit.reference().locator());
        params.put("document", hit.reference().sourceId());
        params.put("version", hit.reference().sourceVersion());
        params.put("frozen", !request.frozenIndexIds().isEmpty());
        params.put(
                "indexes",
                request.frozenIndexIds().isEmpty() ? List.of(-1L) : request.frozenIndexIds());
        var rows =
                jdbc.query(
                        """
                        WITH eligible AS (
                          SELECT c.*,d.external_document_id,d.version,d.content_hash
                          FROM knowledge_chunk c
                          JOIN knowledge_document_version d ON d.tenant_code=c.tenant_code AND d.id=c.document_version_id AND d.source_code=c.source_code
                          JOIN knowledge_source s ON s.tenant_code=c.tenant_code AND s.source_code=c.source_code AND s.enabled
                          JOIN knowledge_index_version iv ON iv.tenant_code=c.tenant_code AND iv.id=c.index_version_id AND iv.source_code=c.source_code
                          WHERE c.tenant_code=:tenant AND c.source_code IN (:scopes) AND d.status IN ('READY','ACTIVE')
                            AND ((NOT :frozen AND iv.status='ACTIVE') OR (iv.id IN (:indexes) AND iv.status IN ('ACTIVE','RETIRED')))
                        ), seed AS (
                          SELECT * FROM eligible WHERE chunk_id=:locator AND external_document_id=:document AND version::text=:version
                        )
                        SELECT c.*,o.content AS original,n.manifest::text AS native_manifest,seed.ordinal AS seed_ordinal,
                            (SELECT max(x.ordinal) FROM eligible x WHERE x.document_version_id=seed.document_version_id AND x.index_version_id=seed.index_version_id)
                                AS last_ordinal
                        FROM seed JOIN eligible c ON c.document_version_id=seed.document_version_id AND c.index_version_id=seed.index_version_id
                           AND c.ordinal BETWEEN seed.ordinal-2 AND seed.ordinal+2
                        JOIN knowledge_document_content o ON o.document_version_id=c.document_version_id
                        LEFT JOIN knowledge_native_derivation n ON n.tenant_code=c.tenant_code
                          AND n.document_version_id=c.document_version_id
                        WHERE octet_length(o.content)<=8388608 AND octet_length(c.content)<=8388608
                        ORDER BY c.ordinal LIMIT 6
                        """,
                        params,
                        (rs, n) -> {
                            var ref =
                                    new EvidenceReference(
                                            EvidenceType.CHUNK,
                                            rs.getString("external_document_id"),
                                            rs.getString("version"),
                                            rs.getString("chunk_id"));
                            String text = rs.getString("content");
                            String original = rs.getString("original");
                            int start =
                                    locate(
                                            original,
                                            text,
                                            rs.getInt("ordinal"),
                                            rs.getString("native_manifest"));
                            var value =
                                    new Located(
                                            new ChunkEvidence(
                                                    ref,
                                                    text,
                                                    hit.score(),
                                                    hit.title(),
                                                    hit.scoreKind(),
                                                    hit.scoreVersion()),
                                            rs.getLong("document_version_id")
                                                    + ":"
                                                    + rs.getString("content_hash"),
                                            rs.getInt("ordinal"),
                                            start,
                                            start < 0 ? -1 : start + text.length(),
                                            seedRank);
                            return new Object[] {
                                value, rs.getInt("seed_ordinal"), rs.getInt("last_ordinal")
                            };
                        });
        if (rows.isEmpty() || rows.size() > 5) {
            return List.of();
        }
        int seed = (int) rows.getFirst()[1];
        int last = (int) rows.getFirst()[2];
        int expected = 1 + Math.min(seed, 2) + Math.min(last - seed, 2);
        if (rows.size() != expected) {
            return List.of();
        }
        var result = new ArrayList<Located>();
        boolean previousHeading =
                rows.stream()
                        .map(r -> (Located) r[0])
                        .anyMatch(
                                r ->
                                        r.ordinal() == seed - 1
                                                && r.evidence()
                                                        .text()
                                                        .stripLeading()
                                                        .startsWith("#"));
        boolean nextHeading =
                rows.stream()
                        .map(r -> (Located) r[0])
                        .anyMatch(
                                r ->
                                        r.ordinal() == seed + 1
                                                && r.evidence()
                                                        .text()
                                                        .stripLeading()
                                                        .startsWith("#"));
        for (var row : rows) {
            var located = (Located) row[0];
            if (Math.abs(located.ordinal() - seed) <= 1
                    || (previousHeading && located.ordinal() == seed - 2)
                    || (nextHeading && located.ordinal() == seed + 2)) {
                if (located.start() < 0) {
                    return List.of();
                }
                result.add(located);
            }
        }
        if (result.stream()
                .noneMatch(
                        r ->
                                r.evidence().reference().equals(hit.reference())
                                        && r.evidence().text().equals(hit.text()))) {
            return List.of();
        }
        return result;
    }

    static List<ChunkEvidence> merge(Collection<Located> values) {
        return mergeLocated(values).stream().map(Located::evidence).toList();
    }

    static List<Located> mergeLocated(Collection<Located> values) {
        var rows = new ArrayList<>(values);
        rows.sort(
                Comparator.comparing(Located::document)
                        .thenComparingInt(Located::start)
                        .thenComparingInt(Located::ordinal));
        var ends = new HashMap<String, Integer>();
        var output = new ArrayList<Located>();
        for (var row : rows) {
            int start = Math.max(row.start(), ends.getOrDefault(row.document(), row.start()));
            if (start >= row.end()) {
                continue;
            }
            var e = row.evidence();
            output.add(
                    new Located(
                            new ChunkEvidence(
                                    e.reference(),
                                    e.text().substring(start - row.start()),
                                    e.score(),
                                    e.title(),
                                    e.scoreKind(),
                                    e.scoreVersion()),
                            row.document(),
                            row.ordinal(),
                            start,
                            row.end(),
                            row.seedRank()));
            ends.put(row.document(), row.end());
        }
        output.sort(
                Comparator.comparingInt(Located::seedRank)
                        .thenComparing(Located::document)
                        .thenComparingInt(Located::start));
        return List.copyOf(output);
    }

    // Native ordinals are authoritative only when the complete immutable derivation reproduces
    // the stored original. A repeated heading must not be resolved by guessing its first match.
    static int locate(String original, String text, int ordinal, String manifest) {
        if (manifest != null) {
            try {
                var blocks =
                        new com.fasterxml.jackson.databind.ObjectMapper()
                                .readTree(manifest)
                                .path("blocks");
                if (!blocks.isArray() || ordinal < 0 || ordinal >= blocks.size()) {
                    return -1;
                }
                var parts = new ArrayList<String>();
                for (var block : blocks) {
                    if (!block.path("text").isTextual()) {
                        return -1;
                    }
                    parts.add(block.path("text").asText());
                }
                String joined = String.join("\n", parts);
                String canonical =
                        io.github.illuseahashmap.knowledge.catalog.domain.DocumentContent.from(
                                        joined)
                                .text();
                if (!canonical.equals(original)) {
                    return -1;
                }
                int prefix = 0;
                for (int i = 0; i < ordinal; i++) {
                    prefix += parts.get(i).length() + 1;
                }
                String before =
                        joined.substring(0, prefix).replace("\r\n", "\n").replace('\r', '\n');
                int start = before.length() - (before.startsWith("\uFEFF") ? 1 : 0);
                String block = parts.get(ordinal).replace("\r\n", "\n").replace('\r', '\n');
                if (ordinal == 0 && block.startsWith("\uFEFF")) {
                    block = block.substring(1);
                }
                return block.equals(text) && original.startsWith(text, start) ? start : -1;
            } catch (Exception invalid) {
                return -1;
            }
        }
        int start = original.indexOf(text);
        return start >= 0 && original.indexOf(text, start + 1) < 0 ? start : -1;
    }

    private int bytes(List<ChunkEvidence> evidence) {
        try {
            return json.writeValueAsBytes(
                            Map.of(
                                    "evidence",
                                    evidence,
                                    "citations",
                                    evidence.stream()
                                            .map(
                                                    e ->
                                                            new Citation(
                                                                    "citation-"
                                                                            + e.reference()
                                                                                    .locator(),
                                                                    e.reference(),
                                                                    e.text()))
                                            .toList()))
                    .length;
        } catch (Exception failure) {
            throw new IllegalStateException(failure);
        }
    }
}
