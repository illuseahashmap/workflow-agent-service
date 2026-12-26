package io.github.illuseahashmap.workflow.knowledge;

import com.fasterxml.jackson.databind.ObjectMapper;

import io.github.illuseahashmap.knowledge.retrieval.application.port.AgentRetrievalProfileBinding;
import io.github.illuseahashmap.knowledge.retrieval.application.port.EvidenceVisibilityPort;
import io.github.illuseahashmap.knowledge.retrieval.application.port.KnowledgeAccessPolicy;
import io.github.illuseahashmap.knowledge.retrieval.application.port.RetrievalProfileRepository;
import io.github.illuseahashmap.knowledge.retrieval.application.port.RunEvidenceStorePort;
import io.github.illuseahashmap.knowledge.retrieval.domain.EvidenceReference;
import io.github.illuseahashmap.knowledge.retrieval.domain.RetrievalRequest;
import io.github.illuseahashmap.knowledge.retrieval.domain.RunEvidenceContext;
import io.github.illuseahashmap.knowledge.retrieval.domain.SourceIndexBinding;

import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Immutable Run-bound originals. Graph admission, deadlines and read quotas remain authoritative.
 */
@Component
public final class PostgresRunEvidenceStore implements RunEvidenceStorePort {
    static final int MAX_RUN_BYTES = 8 * 1024 * 1024;
    static final long MAX_TENANT_BYTES = 128L * 1024 * 1024;
    static final int PAGE_CP = 1024;
    static final String PREFIX = "knowledge-snapshot:";
    private final NamedParameterJdbcTemplate jdbc;
    private final ObjectMapper json;
    private final AgentRetrievalProfileBinding bindings;
    private final RetrievalProfileRepository profiles;
    private final KnowledgeAccessPolicy accessPolicy;
    private final EvidenceVisibilityPort visibility;
    private final TransactionTemplate tx;

    public PostgresRunEvidenceStore(
            NamedParameterJdbcTemplate jdbc,
            ObjectMapper json,
            AgentRetrievalProfileBinding bindings,
            RetrievalProfileRepository profiles,
            KnowledgeAccessPolicy accessPolicy,
            EvidenceVisibilityPort visibility) {
        this.jdbc = jdbc;
        this.json =
                json.copy()
                        .configure(
                                com.fasterxml.jackson.databind.SerializationFeature
                                        .ORDER_MAP_ENTRIES_BY_KEYS,
                                true);
        this.bindings = bindings;
        this.profiles = profiles;
        this.accessPolicy = accessPolicy;
        this.visibility = visibility;
        this.tx =
                new TransactionTemplate(
                        new DataSourceTransactionManager(
                                Objects.requireNonNull(jdbc.getJdbcTemplate().getDataSource())));
    }

    record Frozen(
            RunEvidenceContext context,
            List<String> scopes,
            List<Long> indexes,
            long profileId,
            List<Group> groups,
            List<List<EvidenceReference>> requiredEvidenceGroups,
            int textCodecVersion,
            String nonce) {}

    record Stored(String id, String digest, String requestDigest, Frozen frozen, Instant expires) {}

    private Map<String, Object> keys(Access a) {
        return new HashMap<>(Map.of("tenant", a.tenantCode(), "run", a.runId()));
    }

    private Access access(String tenant, RetrievalRequest request) {
        var c = Objects.requireNonNull(request.runEvidenceContext(), "Run context required");
        return new Access(tenant, c.runId(), c.agentVersionId(), c.principalId());
    }

    private static void require(boolean ok) {
        if (!ok) {
            throw new IllegalStateException("KNOWLEDGE_SNAPSHOT_UNAVAILABLE");
        }
    }

    private String encode(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (Exception failure) {
            throw new IllegalStateException("Snapshot encoding failed", failure);
        }
    }

    static String digest(String value) {
        try {
            return HexFormat.of()
                    .formatHex(
                            MessageDigest.getInstance("SHA-256")
                                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private void requireRun(Access a) {
        require(available(a));
    }

    @Override
    public boolean available(Access a) {
        if (a == null
                || a.tenantCode() == null
                || a.principalId() == null
                || a.runId() < 1
                || a.agentVersionId() < 1) {
            return false;
        }
        var p = keys(a);
        p.put("version", a.agentVersionId());
        p.put("principal", a.principalId());
        return Boolean.TRUE.equals(
                jdbc.queryForObject(
                        """
                        SELECT EXISTS(SELECT 1 FROM agent_run r JOIN agent_graph_execution e
                         ON e.tenant_code=r.tenant_code AND e.run_id=r.id
                         JOIN agent_graph_memory_policy m ON m.tenant_code=r.tenant_code AND m.run_id=r.id
                         WHERE r.tenant_code=:tenant AND r.id=:run AND r.agent_version_id=:version
                           AND e.principal_id=:principal AND e.state='ACTIVE' AND r.status='RUNNING'
                           AND m.policy_json::jsonb->>'version'='2'
                           AND NOT EXISTS(SELECT 1 FROM agent_graph_run_stop stop WHERE stop.tenant_code=r.tenant_code AND stop.run_id=r.id)
                           AND r.deadline_at>clock_timestamp())
                        """,
                        p,
                        Boolean.class));
    }

    private void authorize(Access a, Frozen f) {
        requireRun(a);
        authorizeSources(a, f);
    }

    private void authorizeSources(Access a, Frozen f) {
        require(f.textCodecVersion() == 1);
        require(
                f.context().runId() == a.runId()
                        && f.context().agentVersionId() == a.agentVersionId()
                        && Objects.equals(f.context().principalId(), a.principalId()));
        var profileId =
                bindings.findProfileVersionId(a.tenantCode(), a.agentVersionId()).orElseThrow();
        require(profileId == f.profileId());
        var profile = profiles.findPublished(a.tenantCode(), profileId).orElseThrow();
        var scopes =
                accessPolicy.authorize(
                        a.tenantCode(), a.principalId(), profile.knowledgeScopes(), f.scopes());
        require(scopes.containsAll(f.scopes()));
        var indexes =
                profile.indexBindings().isEmpty()
                        ? List.of(profile.indexVersionId())
                        : profile.indexBindings().stream()
                                .map(SourceIndexBinding::indexVersionId)
                                .toList();
        require(indexes.containsAll(f.indexes()));
        var refs =
                f.groups().stream()
                        .flatMap(g -> g.parts().stream())
                        .map(Part::reference)
                        .distinct()
                        .toList();
        for (int from = 0; from < refs.size(); from += 100) {
            require(
                    visibility.visible(
                            a.tenantCode(),
                            scopes,
                            refs.subList(from, Math.min(refs.size(), from + 100)),
                            f.indexes()));
        }
    }

    private Stored decode(
            String id, String contentDigest, String requestDigest, String body, Instant expires) {
        require(digest(body).equals(contentDigest));
        try {
            return new Stored(
                    id, contentDigest, requestDigest, json.readValue(body, Frozen.class), expires);
        } catch (Exception failure) {
            throw new IllegalStateException("Invalid stored snapshot", failure);
        }
    }

    private Stored load(Access a, String snapshotRef) {
        requireRun(a);
        var stored = storedSnapshot(a, snapshotRef);
        authorize(a, stored.frozen());
        return stored;
    }

    private Stored storedSnapshot(Access a, String snapshotRef) {
        require(snapshotRef != null && snapshotRef.startsWith(PREFIX));
        UUID id;
        try {
            id = UUID.fromString(snapshotRef.substring(PREFIX.length()));
        } catch (Exception invalid) {
            throw new IllegalStateException("KNOWLEDGE_SNAPSHOT_UNAVAILABLE");
        }
        var p = keys(a);
        p.put("id", id);
        var found =
                jdbc.query(
                        """
                        SELECT snapshot_id,content_digest,request_digest,body,expires_at FROM knowledge_run_evidence_snapshot
                        WHERE tenant_code=:tenant AND run_id=:run AND snapshot_id=:id AND expires_at>clock_timestamp()
                        """,
                        p,
                        (r, n) ->
                                decode(
                                        r.getString(1),
                                        r.getString(2),
                                        r.getString(3),
                                        r.getString(4),
                                        r.getTimestamp(5).toInstant()));
        require(found.size() == 1);
        return found.getFirst();
    }

    private Continuation continuation(Stored s) {
        var groups = s.frozen().groups();
        return new Continuation(
                PREFIX + s.id(),
                s.digest(),
                cursor(s, "d:0"),
                groups.size(),
                (int) groups.stream().filter(g -> !g.delivered()).count(),
                !s.frozen().requiredEvidenceGroups().isEmpty(),
                s.expires().toString());
    }

    @Override
    public Optional<Continuation> find(String tenant, RetrievalRequest request) {
        Access a = access(tenant, request);
        var p = keys(a);
        p.put("op", request.runEvidenceContext().operationId());
        var ids =
                jdbc.query(
                        "SELECT snapshot_id FROM knowledge_run_evidence_snapshot WHERE"
                                + " tenant_code=:tenant AND run_id=:run AND operation_id=:op",
                        p,
                        (r, n) -> r.getString(1));
        if (ids.isEmpty()) {
            return Optional.empty();
        }
        var s = load(a, PREFIX + ids.getFirst());
        require(s.requestDigest().equals(digest(encode(request))));
        return Optional.of(continuation(s));
    }

    @Override
    public Continuation save(String tenant, RetrievalRequest request, List<Group> groups) {
        return save(
                tenant,
                request,
                groups,
                groups.stream().filter(Group::required).map(g -> List.of(g.seed())).toList());
    }

    @Override
    public Continuation save(
            String tenant,
            RetrievalRequest request,
            List<Group> groups,
            List<List<EvidenceReference>> requiredEvidenceGroups) {
        Access a = access(tenant, request);
        return tx.execute(
                status -> {
                    requireRun(a);
                    // One bounded tenant quota lock serializes all snapshot allocations, across
                    // Runs.
                    jdbc.getJdbcTemplate()
                            .queryForObject(
                                    "SELECT pg_advisory_xact_lock(hashtextextended(?,0))",
                                    Object.class,
                                    "knowledge-snapshots:" + tenant);
                    var prior = find(tenant, request);
                    if (prior.isPresent()) {
                        return prior.get();
                    }
                    require(
                            !groups.isEmpty()
                                    && groups.size() <= 50
                                    && groups.stream()
                                            .allMatch(
                                                    g ->
                                                            g.seedRank() > 0
                                                                    && !g.parts().isEmpty()
                                                                    && g.parts().size() <= 5));
                    long profile =
                            bindings.findProfileVersionId(tenant, a.agentVersionId()).orElseThrow();
                    var frozen =
                            new Frozen(
                                    request.runEvidenceContext(),
                                    request.knowledgeScopes(),
                                    request.frozenIndexIds(),
                                    profile,
                                    List.copyOf(groups),
                                    requiredEvidenceGroups.stream().map(List::copyOf).toList(),
                                    1,
                                    UUID.randomUUID().toString());
                    authorize(a, frozen);
                    long candidateBytes = 0;
                    for (var group : groups) {
                        for (var part : group.parts()) {
                            require(
                                    part.text() != null
                                            && !part.text().isEmpty()
                                            && part.startUtf16() >= 0
                                            && part.endUtf16() - part.startUtf16()
                                                    == part.text().length());
                            candidateBytes += part.text().getBytes(StandardCharsets.UTF_8).length;
                            if (candidateBytes > MAX_RUN_BYTES) {
                                throw new IllegalStateException(
                                        "KNOWLEDGE_SNAPSHOT_CAPACITY_EXCEEDED");
                            }
                        }
                    }
                    String body = encode(frozen);
                    int bytes = body.getBytes(StandardCharsets.UTF_8).length;
                    var p = keys(a);
                    // Cleanup is limited and never removes active Runs; no expired cursor can be
                    // revived.
                    jdbc.update(
                            """
                            DELETE FROM knowledge_run_evidence_snapshot WHERE (tenant_code,run_id,snapshot_id) IN (
                              SELECT s.tenant_code,s.run_id,s.snapshot_id FROM knowledge_run_evidence_snapshot s
                              JOIN agent_run r ON r.tenant_code=s.tenant_code AND r.id=s.run_id
                              WHERE s.tenant_code=:tenant AND s.expires_at<=clock_timestamp()
                               AND r.status NOT IN ('QUEUED','RUNNING') ORDER BY s.expires_at LIMIT 128)
                            """,
                            p);
                    long runBytes =
                            jdbc.queryForObject(
                                    "SELECT COALESCE(sum(octet_length(body)),0) FROM"
                                            + " knowledge_run_evidence_snapshot WHERE"
                                            + " tenant_code=:tenant AND run_id=:run",
                                    p,
                                    Long.class);
                    long count =
                            jdbc.queryForObject(
                                    "SELECT count(*) FROM knowledge_run_evidence_snapshot WHERE"
                                            + " tenant_code=:tenant AND run_id=:run",
                                    p,
                                    Long.class);
                    long tenantBytes =
                            jdbc.queryForObject(
                                    "SELECT COALESCE(sum(octet_length(body)),0) FROM"
                                            + " knowledge_run_evidence_snapshot WHERE"
                                            + " tenant_code=:tenant",
                                    p,
                                    Long.class);
                    if (bytes > MAX_RUN_BYTES
                            || runBytes + bytes > MAX_RUN_BYTES
                            || count >= 32
                            || tenantBytes + bytes > MAX_TENANT_BYTES) {
                        throw new IllegalStateException("KNOWLEDGE_SNAPSHOT_CAPACITY_EXCEEDED");
                    }
                    String id = UUID.randomUUID().toString();
                    String hash = digest(body);
                    var preview =
                            new Stored(
                                    id,
                                    hash,
                                    digest(encode(request)),
                                    frozen,
                                    Instant.now().plusSeconds(7 * 86400));
                    // Every directory page must be serializable within its fixed wire budget before
                    // publishing.
                    for (int g = 0; g < groups.size(); g++) {
                        require(
                                encode(directoryEntry(preview, g))
                                                .getBytes(StandardCharsets.UTF_8)
                                                .length
                                        <= 16000);
                    }
                    p.put("id", UUID.fromString(id));
                    p.put("op", request.runEvidenceContext().operationId());
                    p.put("request", preview.requestDigest());
                    p.put("digest", hash);
                    p.put("body", body);
                    jdbc.update(
                            """
                            INSERT INTO knowledge_run_evidence_snapshot(tenant_code,run_id,snapshot_id,operation_id,request_digest,content_digest,body)
                            VALUES(:tenant,:run,:id,:op,:request,:digest,:body)
                            """,
                            p);
                    return continuation(load(a, PREFIX + id));
                });
    }

    static String groupText(Group group) {
        require(!group.parts().isEmpty());
        var parts = new ArrayList<>(group.parts());
        parts.sort(
                java.util.Comparator.comparingInt(Part::startUtf16)
                        .thenComparingInt(Part::endUtf16));
        var first = parts.getFirst();
        var source = first.reference();
        require(
                source.sourceType() == group.seed().sourceType()
                        && source.sourceId().equals(group.seed().sourceId())
                        && source.sourceVersion().equals(group.seed().sourceVersion()));
        var result = new StringBuilder();
        int coveredEnd = -1;
        int componentStart = 0;
        int componentOutput = 0;
        for (var part : parts) {
            require(
                    part.reference().sourceType() == source.sourceType()
                            && part.reference().sourceId().equals(source.sourceId())
                            && part.reference().sourceVersion().equals(source.sourceVersion())
                            && Objects.equals(part.documentDigest(), first.documentDigest())
                            && part.startUtf16() >= 0
                            && part.endUtf16() > part.startUtf16()
                            && part.text() != null
                            && part.endUtf16() - part.startUtf16() == part.text().length());
            if (part.startUtf16() > coveredEnd) {
                // Disjoint source intervals remain separate excerpts; the separator is not a
                // claim that omitted source characters were read. Abutting intervals need none.
                if (!result.isEmpty()) {
                    result.append('\n');
                }
                componentStart = part.startUtf16();
                componentOutput = result.length();
                result.append(part.text());
                coveredEnd = part.endUtf16();
                continue;
            }
            int overlap = Math.min(coveredEnd, part.endUtf16()) - part.startUtf16();
            int outputOffset = componentOutput + part.startUtf16() - componentStart;
            for (int i = 0; i < overlap; i++) {
                require(result.charAt(outputOffset + i) == part.text().charAt(i));
            }
            if (part.endUtf16() > coveredEnd) {
                result.append(part.text(), coveredEnd - part.startUtf16(), part.text().length());
                coveredEnd = part.endUtf16();
            }
        }
        return result.toString();
    }

    private int groupIndex(Stored s, String group) {
        int i;
        try {
            i = Integer.parseInt(group);
        } catch (Exception invalid) {
            throw new IllegalStateException("Invalid group");
        }
        require(i >= 0 && i < s.frozen().groups().size() && Integer.toString(i).equals(group));
        return i;
    }

    private static String bounded(String s, int cp) {
        if (s == null) {
            return "";
        }
        return s.substring(
                0, s.offsetByCodePoints(0, Math.min(cp, s.codePointCount(0, s.length()))));
    }

    private Map<String, Object> directoryEntry(Stored s, int index) {
        var g = s.frozen().groups().get(index);
        var parts =
                g.parts().stream()
                        .map(
                                part ->
                                        Map.of(
                                                "reference",
                                                part.reference(),
                                                "citationId",
                                                "citation-" + part.reference().locator(),
                                                "documentDigest",
                                                part.documentDigest(),
                                                "title",
                                                bounded(part.title(), 64),
                                                "preview",
                                                bounded(part.text(), 96),
                                                "startUtf16",
                                                part.startUtf16(),
                                                "endUtf16",
                                                part.endUtf16()))
                        .toList();
        String text = groupText(g);
        var entry =
                new LinkedHashMap<String, Object>(
                        Map.of(
                                "groupId",
                                Integer.toString(index),
                                "seedRank",
                                g.seedRank(),
                                "seed",
                                g.seed(),
                                "parts",
                                parts,
                                "required",
                                g.required(),
                                "delivery",
                                g.delivered()
                                        ? "INLINE_AVAILABLE_NOT_VERIFIED"
                                        : g.relations().stream().anyMatch(d -> !d.keep())
                                                ? "OMITTED_RELATION_FILTER_OR_BUDGET"
                                                : "OMITTED_OUTPUT_BUDGET",
                                "lengthCodePoints",
                                text.codePointCount(0, text.length()),
                                "textCursor",
                                cursor(s, "t:" + index + ":0"),
                                "pointer",
                                "/_continuation/" + PREFIX + s.id() + "/" + index,
                                "readDoesNotProveUnderstanding",
                                true));
        entry.put("relations", g.relations());
        return entry;
    }

    @Override
    public String text(Access a, String ref, String group) {
        var s = load(a, ref);
        if ("directory".equals(group)) {
            var items = new ArrayList<Map<String, Object>>();
            for (int i = 0; i < s.frozen().groups().size(); i++) {
                items.add(directoryEntry(s, i));
            }
            return encode(Map.of("snapshotRef", ref, "groups", items));
        }
        return groupText(s.frozen().groups().get(groupIndex(s, group)));
    }

    private static String cursorMac(Stored s, String plain) {
        try {
            var mac = javax.crypto.Mac.getInstance("HmacSHA256");
            mac.init(
                    new javax.crypto.spec.SecretKeySpec(
                            s.frozen().nonce().getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(plain.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.GeneralSecurityException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private String cursor(Stored s, String route) {
        String plain = s.id() + "|" + route;
        return Base64.getUrlEncoder()
                        .withoutPadding()
                        .encodeToString(plain.getBytes(StandardCharsets.UTF_8))
                + "."
                + cursorMac(s, plain);
    }

    private String route(Stored s, String token) {
        require(token != null && token.length() < 512);
        try {
            String[] parts = token.split("\\.", -1);
            require(parts.length == 2);
            String plain =
                    new String(Base64.getUrlDecoder().decode(parts[0]), StandardCharsets.UTF_8);
            require(plain.startsWith(s.id() + "|"));
            require(
                    MessageDigest.isEqual(
                            parts[1].getBytes(StandardCharsets.US_ASCII),
                            cursorMac(s, plain).getBytes(StandardCharsets.US_ASCII)));
            return plain.substring(s.id().length() + 1);
        } catch (RuntimeException invalid) {
            throw new IllegalStateException("Invalid snapshot cursor");
        }
    }

    @Override
    public Page read(Access a, String ref, String token) {
        var s = load(a, ref);
        String[] parts = route(s, token).split(":");
        if (parts.length == 2 && parts[0].equals("d")) {
            int g = groupIndex(s, parts[1]);
            return new Page(
                    ref,
                    s.digest(),
                    token,
                    g + 1 < s.frozen().groups().size() ? cursor(s, "d:" + (g + 1)) : null,
                    "DIRECTORY",
                    encode(directoryEntry(s, g)));
        }
        require(parts.length == 3 && parts[0].equals("t"));
        int g = groupIndex(s, parts[1]);
        int start = Integer.parseInt(parts[2]);
        String text = groupText(s.frozen().groups().get(g));
        int length = text.codePointCount(0, text.length());
        require(start >= 0 && start < length && start % PAGE_CP == 0);
        int end = Math.min(length, start + PAGE_CP);
        String page =
                text.substring(text.offsetByCodePoints(0, start), text.offsetByCodePoints(0, end));
        return new Page(
                ref,
                s.digest(),
                token,
                end < length ? cursor(s, "t:" + g + ":" + end) : null,
                "TEXT",
                encode(
                        Map.of(
                                "groupId",
                                parts[1],
                                "startCodePoint",
                                start,
                                "endCodePoint",
                                end,
                                "lengthCodePoints",
                                length,
                                "content",
                                page,
                                "groupDigest",
                                digest(text))));
    }

    @Override
    public List<Group> verificationGroups(Access access, String snapshotRef) {
        return load(access, snapshotRef).frozen().groups();
    }

    @Override
    public void validate(Access a, String ref) {
        load(a, ref);
    }

    @Override
    public void validateDelegated(Access child, long parentRunId, String ref) {
        // A committed child no longer has a read lease. Only the live parent may recheck
        // the evidence behind its opinion. The child's deadline cannot extend the parent's.
        require(child != null && child.runId() > 0 && child.agentVersionId() > 0
                && child.tenantCode() != null && child.principalId() != null
                && parentRunId > 0 && parentRunId != child.runId());
        var p = keys(child);
        p.put("parent", parentRunId);
        p.put("version", child.agentVersionId());
        p.put("principal", child.principalId());
        require(Boolean.TRUE.equals(jdbc.queryForObject(
                """
                SELECT EXISTS (
                    SELECT 1 FROM agent_run c
                    JOIN agent_run r ON r.tenant_code=c.tenant_code AND r.id=c.parent_run_id
                    JOIN agent_graph_execution ce ON ce.tenant_code=c.tenant_code AND ce.run_id=c.id
                    JOIN agent_graph_execution pe ON pe.tenant_code=r.tenant_code AND pe.run_id=r.id
                    JOIN agent_graph_dispatch d ON d.tenant_code=c.tenant_code AND d.run_id=c.id
                    JOIN agent_graph_memory_policy m ON m.tenant_code=c.tenant_code AND m.run_id=c.id
                    JOIN agent_graph_budget_operation b ON b.tenant_code=r.tenant_code AND b.run_id=r.id
                        AND b.operation_id=c.delegation_operation AND b.request_digest=c.delegation_digest
                    WHERE c.tenant_code=:tenant AND c.id=:run AND c.agent_version_id=:version
                      AND c.trigger_type='DELEGATED' AND c.delegation_active AND b.kind='TOOL'
                      AND c.status='SUCCEEDED' AND c.result_status='SUCCESS' AND d.completion_status='COMMITTED'
                      AND c.execution_backend='LANGGRAPH' AND r.execution_backend='LANGGRAPH'
                      AND r.id=:parent AND r.parent_run_id IS NULL AND r.status='RUNNING'
                      AND r.deadline_at>clock_timestamp() AND ce.state='ACTIVE' AND pe.state='ACTIVE'
                      AND c.requested_by=:principal AND r.requested_by=:principal
                      AND ce.principal_id=:principal AND pe.principal_id=:principal
                      AND ce.version_tools_json::jsonb='["knowledge_search"]'::jsonb
                      AND ce.node_tools_json::jsonb=ce.version_tools_json::jsonb
                      AND pe.version_tools_json::jsonb @> '["delegate_agent","knowledge_search"]'::jsonb
                      AND (pe.node_tools_json IS NULL
                           OR pe.node_tools_json::jsonb @> '["delegate_agent","knowledge_search"]'::jsonb)
                      AND m.policy_json::jsonb->>'version'='2'
                      AND NOT EXISTS (SELECT 1 FROM agent_graph_run_stop s
                          WHERE s.tenant_code=r.tenant_code AND s.run_id IN (r.id,c.id)))
                """, p, Boolean.class)));
        authorizeSources(child, storedSnapshot(child, ref).frozen());
    }

    @Override
    public void recordDelivered(Access a, String ref, String group, int start, int end, String op) {
        var s = load(a, ref);
        int g = groupIndex(s, group);
        String text = groupText(s.frozen().groups().get(g));
        require(
                start >= 0
                        && end > start
                        && end <= text.codePointCount(0, text.length())
                        && op != null
                        && !op.isBlank()
                        && op.length() <= 256);
        var p = keys(a);
        p.put("id", UUID.fromString(s.id()));
        p.put("group", g);
        p.put("op", op);
        p.put("start", start);
        p.put("end", end);
        jdbc.update(
                """
                INSERT INTO knowledge_run_evidence_delivery(tenant_code,run_id,snapshot_id,group_id,operation_id,start_cp,end_cp)
                VALUES(:tenant,:run,:id,:group,:op,:start,:end) ON CONFLICT DO NOTHING
                """,
                p);
        var range =
                jdbc.queryForObject(
                        "SELECT start_cp::text||':'||end_cp::text FROM"
                                + " knowledge_run_evidence_delivery WHERE tenant_code=:tenant AND"
                                + " run_id=:run AND snapshot_id=:id AND group_id=:group AND"
                                + " operation_id=:op",
                        p,
                        String.class);
        require((start + ":" + end).equals(range));
    }

    @Override
    public Coverage coverage(Access a, String ref) {
        var s = load(a, ref);
        var p = keys(a);
        p.put("id", UUID.fromString(s.id()));
        var ranges =
                jdbc.query(
                        """
                        SELECT group_id,start_cp,end_cp FROM knowledge_run_evidence_delivery
                        WHERE tenant_code=:tenant AND run_id=:run AND snapshot_id=:id
                        ORDER BY group_id,start_cp,end_cp
                        """,
                        p,
                        (r, n) -> new int[] {r.getInt(1), r.getInt(2), r.getInt(3)});
        int count = s.frozen().groups().size();
        int[] ends = new int[count];
        boolean[] gaps = new boolean[count];
        for (var range : ranges) {
            int g = range[0];
            require(g >= 0 && g < count);
            if (range[1] > ends[g]) {
                gaps[g] = true;
            }
            ends[g] = Math.max(ends[g], range[2]);
        }
        var refs = new LinkedHashSet<EvidenceReference>();
        for (int g = 0; g < count; g++) {
            var group = s.frozen().groups().get(g);
            String canonical = groupText(group);
            int length = canonical.codePointCount(0, canonical.length());
            if (!gaps[g] && ends[g] >= length) {
                group.parts().forEach(part -> refs.add(part.reference()));
            }
        }
        boolean required =
                s.frozen().requiredEvidenceGroups().stream()
                        .allMatch(alternatives -> alternatives.stream().anyMatch(refs::contains));
        return new Coverage(List.copyOf(refs), required);
    }

    @Override
    public void assertRequiredCovered(Access a, String ref) {
        if (!coverage(a, ref).requiredCovered()) {
            throw new IllegalStateException("KNOWLEDGE_REQUIRED_EVIDENCE_UNREAD");
        }
    }

    @Override
    public List<EvidenceReference> coveredReferences(Access a, String ref) {
        return coverage(a, ref).references();
    }
}
