package io.github.illuseahashmap.workflow.knowledge;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;

import io.github.illuseahashmap.knowledge.ingestion.application.DocumentIngestionService;
import io.github.illuseahashmap.knowledge.ingestion.domain.TextChunker;
import io.github.illuseahashmap.knowledge.retrieval.application.port.RunEvidenceStorePort;
import io.github.illuseahashmap.knowledge.retrieval.domain.ChunkEvidence;
import io.github.illuseahashmap.knowledge.retrieval.domain.Citation;
import io.github.illuseahashmap.knowledge.retrieval.domain.EvidenceReference;
import io.github.illuseahashmap.knowledge.retrieval.domain.EvidenceType;
import io.github.illuseahashmap.knowledge.retrieval.domain.KnowledgeNeighborRelation;
import io.github.illuseahashmap.knowledge.retrieval.domain.RetrievalProfileVersion;
import io.github.illuseahashmap.knowledge.retrieval.domain.RetrievalRequest;
import io.github.illuseahashmap.knowledge.retrieval.domain.RetrievalResult;
import io.github.illuseahashmap.knowledge.retrieval.domain.RetrievalStatus;
import io.github.illuseahashmap.knowledge.retrieval.domain.RunEvidenceContext;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

class RunEvidenceSnapshotIntegrationTest extends KnowledgeDatabaseFixture {
    @Test
    void oversizedCandidatesRemainDiscoverableAcrossReplayAndAuthorizationChanges()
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
                    var ds = new DriverManagerDataSource(url, databaseUser, databasePassword);
                    var jdbc = new NamedParameterJdbcTemplate(ds);
                    var sql = jdbc.getJdbcTemplate();
                    var json = new ObjectMapper();
                    var nativeStore =
                            new NativeEvidenceStore(
                                    jdbc, new PostgresKnowledgeManagementAdapter(jdbc), json);
                    String body = "适用😀".repeat(1100) + "。但偏远地区禁止自动承诺。";
                    var doc =
                            nativeStore.ingest(
                                    "default",
                                    "knowledge/snapshot",
                                    "SNAPSHOT",
                                    1,
                                    "MD",
                                    ("# 适用\n" + body + "\n# 例外\n必须人工确认。")
                                            .getBytes(StandardCharsets.UTF_8));
                    var indexes = new PostgresKnowledgeIndexAdapter(jdbc);
                    var ingestion =
                            new DocumentIngestionService(
                                            new PostgresKnowledgeDocumentStore(jdbc),
                                            indexes,
                                            new TextChunker(1200, 120))
                                    .ingest(
                                            "default",
                                            "knowledge/snapshot",
                                            doc.documentVersionId());
                    indexes.activate(ingestion.indexVersion());
                    long definition =
                            sql.queryForObject(
                                    "INSERT INTO"
                                        + " agent_definition(tenant_code,agent_code,agent_name)"
                                        + " VALUES('default','snapshot','snapshot') RETURNING id",
                                    Long.class);
                    long version =
                            sql.queryForObject(
                                    "INSERT INTO"
                                        + " agent_definition_version(tenant_code,definition_id,version)"
                                        + " VALUES('default',?,1) RETURNING id",
                                    Long.class,
                                    definition);
                    long run =
                            sql.queryForObject(
                                    "INSERT INTO"
                                        + " agent_run(tenant_code,idempotency_key,agent_version_id,status,deadline_at,execution_backend,requested_by,input_snapshot_json)"
                                        + " VALUES('default','snapshot-run',?,'RUNNING',clock_timestamp()+interval"
                                        + " '1 hour','LANGGRAPH','alice','{\"input\":{}}') RETURNING id",
                                    Long.class,
                                    version);
                    sql.update(
                            "INSERT INTO"
                                + " agent_graph_execution(tenant_code,run_id,binding_json,binding_digest,input_json,principal_id,version_tools_json)"
                                + " VALUES('default',?,'{}','digest','{}','alice','[\"knowledge_search\",\"delegate_agent\"]')",
                            run);
                    sql.update(
                            "INSERT INTO"
                                + " agent_graph_run_budget(tenant_code,run_id,logical_limit,physical_limit,validation_limit)"
                                + " VALUES('default',?,100,100,10)",
                            run);
                    sql.update(
                            "INSERT INTO agent_graph_memory_policy(tenant_code,run_id,policy_json)"
                                    + " VALUES('default',?,'{\"version\":2}')",
                            run);
                    sql.update(
                            "INSERT INTO"
                                + " knowledge_principal_scope_grant(tenant_code,principal_id,scope_code)"
                                + " VALUES('default','alice','knowledge/snapshot')");
                    var profile =
                            new RetrievalProfileVersion(
                                    1,
                                    "default",
                                    "snapshot",
                                    1,
                                    RetrievalRequest.StrategyHint.KEYWORD,
                                    10,
                                    0,
                                    ingestion.indexVersion().id(),
                                    "PUBLISHED",
                                    List.of("knowledge/snapshot"),
                                    Instant.now());
                    var store =
                            new PostgresRunEvidenceStore(
                                    jdbc,
                                    json,
                                    (t, v) -> Optional.of(1L),
                                    (t, p) -> Optional.of(profile),
                                    new PostgresKnowledgeAccessPolicy(jdbc),
                                    new PostgresEvidenceVisibilityAdapter(jdbc));
                    var access = new RunEvidenceStorePort.Access("default", run, version, "alice");
                    assertThat(store.available(access)).isTrue();
                    assertThat(
                                    store.available(
                                            new RunEvidenceStorePort.Access(
                                                    "default", run, version, "bob")))
                            .isFalse();
                    var request =
                            new RetrievalRequest(
                                            "偏远地区条件",
                                            List.of("knowledge/snapshot"),
                                            List.of(),
                                            null,
                                            10,
                                            RetrievalRequest.StrategyHint.KEYWORD,
                                            0,
                                            List.of(),
                                            ingestion.indexVersion().id())
                                    .withRunEvidenceContext(
                                            new RunEvidenceContext(
                                                    run, version, "alice", "tool-1"));
                    var chunk =
                            ingestion.chunks().stream()
                                    .filter(c -> c.text().contains("适用😀"))
                                    .findFirst()
                                    .orElseThrow();
                    var ref =
                            new EvidenceReference(
                                    EvidenceType.CHUNK, "SNAPSHOT", "1", chunk.chunkId());
                    var evidence =
                            ChunkEvidence.scored(ref, chunk.text(), 1, "snapshot", "KEYWORD");
                    var raw =
                            new RetrievalResult(
                                    RetrievalStatus.SUCCESS,
                                    List.of(evidence),
                                    List.of(new Citation("c", ref, chunk.text())),
                                    "snapshot-trace",
                                    "KEYWORD",
                                    List.of(),
                                    false,
                                    List.of(List.of(ref)));
                    var adapter =
                            new PostgresAdjacentEvidenceAdapter(
                                    jdbc, 4096, store, KnowledgeNeighborRelation.Policy.observe());
                    var expanded = adapter.expand("default", request, raw);
                    assertThat(expanded.evidence()).isEmpty();
                    assertThat(expanded.continuation()).isNotNull();
                    assertThat(json.writeValueAsString(expanded)).doesNotContain(body);
                    var next = expanded.continuation();
                    assertThat(next.omittedGroups()).isEqualTo(1);
                    assertThat(next.requiredIncomplete()).isTrue();
                    assertThat(store.find("default", request)).contains(next);
                    var resumed = adapter.resume("default", request).orElseThrow();
                    assertThat(resumed.continuation()).isEqualTo(next);
                    var frozen = store.verificationGroups(access, next.snapshotRef());
                    assertThat(frozen).hasSize(1);
                    assertThat(frozen.getFirst().parts())
                            .anyMatch(part -> part.text().contains("禁止自动承诺"));
                    assertThat(store.coveredReferences(access, next.snapshotRef())).isEmpty();
                    var first = store.read(access, next.snapshotRef(), next.directoryCursor());
                    assertThat(store.read(access, next.snapshotRef(), next.directoryCursor()))
                            .isEqualTo(first);
                    var entry = json.readTree(first.contentJson());
                    assertThat(entry.path("pointer").asText()).endsWith("/0");
                    assertThat(entry.path("parts")).isNotEmpty();
                    assertThatThrownBy(
                                    () -> store.assertRequiredCovered(access, next.snapshotRef()))
                            .hasMessageContaining("KNOWLEDGE_REQUIRED_EVIDENCE_UNREAD");
                    String cursor = entry.path("textCursor").asText();
                    var assembled = new StringBuilder();
                    int pageNumber = 0;
                    var tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
                    while (cursor != null) {
                        var page = store.read(access, next.snapshotRef(), cursor);
                        var content = json.readTree(page.contentJson());
                        assembled.append(content.path("content").asText());
                        int start = content.path("startCodePoint").asInt();
                        int end = content.path("endCodePoint").asInt();
                        String op = "page-" + pageNumber++;
                        if (start == 0) {
                            assertThatThrownBy(
                                            () ->
                                                    tx.execute(
                                                            status -> {
                                                                store.recordDelivered(
                                                                        access,
                                                                        next.snapshotRef(),
                                                                        "0",
                                                                        start,
                                                                        end,
                                                                        "rolled-back");
                                                                throw new IllegalStateException(
                                                                        "rollback");
                                                            }))
                                    .hasMessage("rollback");
                            assertThat(store.coveredReferences(access, next.snapshotRef()))
                                    .isEmpty();
                        }
                        tx.executeWithoutResult(
                                status ->
                                        store.recordDelivered(
                                                access, next.snapshotRef(), "0", start, end, op));
                        tx.executeWithoutResult(
                                status ->
                                        store.recordDelivered(
                                                access, next.snapshotRef(), "0", start, end, op));
                        cursor = page.nextCursor();
                    }
                    assertThat(assembled.toString())
                            .isEqualTo(store.text(access, next.snapshotRef(), "0"))
                            .contains("禁止自动承诺");
                    assertThat(pageNumber).isGreaterThan(2);
                    store.assertRequiredCovered(access, next.snapshotRef());
                    assertThat(store.coveredReferences(access, next.snapshotRef())).contains(ref);
                    assertThat(
                                    sql.queryForObject(
                                            "SELECT count(*) FROM knowledge_run_evidence_delivery",
                                            Integer.class))
                            .isEqualTo(pageNumber);
                    var alternativeChunk =
                            ingestion.chunks().stream()
                                    .filter(c -> !c.chunkId().equals(chunk.chunkId()))
                                    .findFirst()
                                    .orElseThrow();
                    var alternativeRef =
                            new EvidenceReference(
                                    EvidenceType.CHUNK,
                                    "SNAPSHOT",
                                    "1",
                                    alternativeChunk.chunkId());
                    var candidateA =
                            new RunEvidenceStorePort.Group(
                                    1,
                                    ref,
                                    List.of(
                                            new RunEvidenceStorePort.Part(
                                                    ref,
                                                    "digest",
                                                    "A",
                                                    chunk.text(),
                                                    0,
                                                    chunk.text().length())),
                                    false,
                                    true);
                    var candidateB =
                            new RunEvidenceStorePort.Group(
                                    2,
                                    alternativeRef,
                                    List.of(
                                            new RunEvidenceStorePort.Part(
                                                    alternativeRef,
                                                    "digest",
                                                    "B",
                                                    alternativeChunk.text(),
                                                    0,
                                                    alternativeChunk.text().length())),
                                    false,
                                    true);
                    var orRequest =
                            request.withRunEvidenceContext(
                                    new RunEvidenceContext(
                                            run, version, "alice", "or-alternatives"));
                    var orSnapshot =
                            store.save(
                                    "default",
                                    orRequest,
                                    List.of(candidateA, candidateB),
                                    List.of(List.of(ref, alternativeRef)));
                    String bText = store.text(access, orSnapshot.snapshotRef(), "1");
                    store.recordDelivered(
                            access,
                            orSnapshot.snapshotRef(),
                            "1",
                            0,
                            bText.codePointCount(0, bText.length()),
                            "read-alternative");
                    store.assertRequiredCovered(access, orSnapshot.snapshotRef());
                    assertThat(store.coveredReferences(access, orSnapshot.snapshotRef()))
                            .containsExactly(alternativeRef);
                    var andRequest =
                            request.withRunEvidenceContext(
                                    new RunEvidenceContext(
                                            run, version, "alice", "and-obligations"));
                    var andSnapshot =
                            store.save(
                                    "default",
                                    andRequest,
                                    List.of(candidateA, candidateB),
                                    List.of(List.of(ref), List.of(alternativeRef)));
                    store.recordDelivered(
                            access,
                            andSnapshot.snapshotRef(),
                            "1",
                            0,
                            bText.codePointCount(0, bText.length()),
                            "read-one");
                    assertThatThrownBy(
                                    () ->
                                            store.assertRequiredCovered(
                                                    access, andSnapshot.snapshotRef()))
                            .hasMessageContaining("UNREAD");
                    var optionalRequest =
                            request.withRunEvidenceContext(
                                    new RunEvidenceContext(
                                            run, version, "alice", "no-obligations"));
                    var optionalSnapshot =
                            store.save(
                                    "default",
                                    optionalRequest,
                                    List.of(candidateA, candidateB),
                                    List.of());
                    store.assertRequiredCovered(access, optionalSnapshot.snapshotRef());
                    sql.update(
                            "UPDATE agent_graph_execution SET generation=generation+1 WHERE"
                                    + " run_id=?",
                            run);
                    assertThat(store.read(access, next.snapshotRef(), next.directoryCursor()))
                            .isEqualTo(first);
                    assertThatThrownBy(
                                    () ->
                                            store.read(
                                                    access,
                                                    next.snapshotRef(),
                                                    next.directoryCursor() + "x"))
                            .isInstanceOf(IllegalStateException.class);
                    assertThatThrownBy(
                                    () ->
                                            store.read(
                                                    new RunEvidenceStorePort.Access(
                                                            "foreign", run, version, "alice"),
                                                    next.snapshotRef(),
                                                    next.directoryCursor()))
                            .isInstanceOf(IllegalStateException.class);
                    var child = reserveChild(sql, tx, run);
                    var childSnapshot = store.save(
                            "default",
                            request.withRunEvidenceContext(new RunEvidenceContext(
                                    child.runId(), child.agentVersionId(), "alice", "child-search")),
                            frozen,
                            List.of());
                    String childRef = childSnapshot.snapshotRef();
                    store.validate(child, childRef);
                    assertThatThrownBy(() -> store.validateDelegated(child, run, childRef))
                            .isInstanceOf(IllegalStateException.class);
                    sql.update("""
                            UPDATE agent_run SET status='SUCCEEDED',result_status='SUCCESS',completed_at=clock_timestamp()
                            WHERE id=?
                            """, child.runId());
                    assertThatThrownBy(() -> store.validateDelegated(child, run, childRef))
                            .isInstanceOf(IllegalStateException.class);
                    sql.update("""
                            UPDATE agent_graph_dispatch SET status='ACKNOWLEDGED',completion_status='COMMITTED',
                                completed_at=clock_timestamp(),completion_reason='ACCEPTED' WHERE run_id=?
                            """, child.runId());
                    store.validateDelegated(child, run, childRef);
                    assertThat(store.available(child)).isFalse();
                    assertThatThrownBy(() -> store.validate(child, childRef)).isInstanceOf(IllegalStateException.class);
                    assertThatThrownBy(() -> store.read(child, childRef, childSnapshot.directoryCursor()))
                            .isInstanceOf(IllegalStateException.class);
                    assertThatThrownBy(() -> store.verificationGroups(child, childRef))
                            .isInstanceOf(IllegalStateException.class);
                    assertThatThrownBy(() -> store.validateDelegated(child, run + 1000, childRef))
                            .isInstanceOf(IllegalStateException.class);
                    assertThatThrownBy(() -> store.validateDelegated(child, run, next.snapshotRef()))
                            .isInstanceOf(IllegalStateException.class);
                    var other = new RunEvidenceStorePort.Access("default", child.runId(), child.agentVersionId(), "bob");
                    assertThatThrownBy(() -> store.validateDelegated(other, run, childRef))
                            .isInstanceOf(IllegalStateException.class);
                    sql.update(
                            "DELETE FROM knowledge_principal_scope_grant WHERE"
                                    + " principal_id='alice'");
                    assertThatThrownBy(() -> store.validateDelegated(child, run, childRef))
                            .isInstanceOf(RuntimeException.class);
                    assertThatThrownBy(() -> store.validate(access, next.snapshotRef()))
                            .isInstanceOf(IllegalStateException.class);
                    assertThatThrownBy(
                                    () ->
                                            store.read(
                                                    access,
                                                    next.snapshotRef(),
                                                    next.directoryCursor()))
                            .isInstanceOf(IllegalStateException.class);
                    sql.update(
                            "INSERT INTO"
                                + " knowledge_principal_scope_grant(tenant_code,principal_id,scope_code)"
                                + " VALUES('default','alice','knowledge/snapshot')");
                    sql.update(
                            "UPDATE knowledge_source SET enabled=false WHERE"
                                    + " source_code='knowledge/snapshot'");
                    assertThatThrownBy(() -> store.validateDelegated(child, run, childRef))
                            .isInstanceOf(IllegalStateException.class);
                    assertThatThrownBy(() -> store.coveredReferences(access, next.snapshotRef()))
                            .isInstanceOf(IllegalStateException.class);
                    sql.update(
                            "UPDATE knowledge_source SET enabled=true WHERE"
                                    + " source_code='knowledge/snapshot'");
                    assertThatThrownBy(
                                    () ->
                                            sql.update(
                                                    "UPDATE knowledge_run_evidence_snapshot SET"
                                                            + " body='{}'"))
                            .hasMessageContaining("immutable");
                    assertThatThrownBy(
                                    () -> sql.update("DELETE FROM knowledge_run_evidence_snapshot"))
                            .hasMessageContaining("expired terminal");
                    String expired = java.util.UUID.randomUUID().toString();
                    sql.update(
                            "INSERT INTO knowledge_run_evidence_snapshot SELECT"
                                + " tenant_code,run_id,?::uuid,'expired',request_digest,content_digest,body,created_at,clock_timestamp()-interval"
                                + " '1 second' FROM knowledge_run_evidence_snapshot LIMIT 1",
                            expired);
                    assertThatThrownBy(
                                    () -> store.validate(access, "knowledge-snapshot:" + expired))
                            .isInstanceOf(IllegalStateException.class);
                    String huge = "x".repeat(PostgresRunEvidenceStore.MAX_RUN_BYTES);
                    var oversize =
                            new RunEvidenceStorePort.Group(
                                    1,
                                    ref,
                                    List.of(
                                            new RunEvidenceStorePort.Part(
                                                    ref,
                                                    "digest",
                                                    "too-large",
                                                    huge,
                                                    0,
                                                    huge.length())),
                                    false,
                                    true);
                    var capacityRequest =
                            request.withRunEvidenceContext(
                                    new RunEvidenceContext(run, version, "alice", "capacity"));
                    assertThatThrownBy(
                                    () -> store.save("default", capacityRequest, List.of(oversize)))
                            .hasMessageContaining("KNOWLEDGE_SNAPSHOT_CAPACITY_EXCEEDED");
                    assertThat(store.find("default", capacityRequest)).isEmpty();
                    store.validateDelegated(child, run, childRef);
                    sql.update("UPDATE agent_run SET status='PAUSED' WHERE id=?", run);
                    assertThatThrownBy(() -> store.validateDelegated(child, run, childRef))
                            .isInstanceOf(IllegalStateException.class);
                });
    }

    private static RunEvidenceStorePort.Access reserveChild(JdbcTemplate sql, TransactionTemplate tx, long parent) {
        return tx.execute(status -> {
            sql.update("""
                    UPDATE agent_graph_execution SET capability_hash='hash',lease_owner='worker',
                        lease_expires_at=clock_timestamp()+interval '10 minutes' WHERE run_id=?
                    """, parent);
            sql.update("""
                    INSERT INTO agent_graph_dispatch(tenant_code,run_id,command_id,status)
                    VALUES('default',?,gen_random_uuid(),'RUNNING')
                    """, parent);
            sql.update("""
                    INSERT INTO agent_graph_budget_operation(tenant_code,run_id,operation_id,kind,request_digest)
                    VALUES('default',?,'intent:1','TOOL',repeat('a',64))
                    """, parent);
            long version = sql.queryForObject("""
                    WITH expert AS (
                        INSERT INTO agent_definition(tenant_code,agent_code,agent_name)
                        VALUES('default','expert','expert') RETURNING id)
                    INSERT INTO agent_definition_version(tenant_code,definition_id,version)
                    SELECT 'default',id,1 FROM expert RETURNING id
                    """, Long.class);
            long child = sql.queryForObject("""
                    INSERT INTO agent_run(tenant_code,idempotency_key,agent_version_id,status,deadline_at,
                        execution_backend,requested_by,input_snapshot_json,trigger_type,parent_run_id,
                        delegation_operation,delegation_digest,delegation_expert,delegation_wait_id)
                    VALUES('default','snapshot-child',?,'QUEUED',clock_timestamp()+interval '5 minutes',
                        'LANGGRAPH','alice','{"input":{}}','DELEGATED',?,'intent:1',repeat('a',64),'expert',
                        'child:' || repeat('b',64)) RETURNING id
                    """, Long.class, version, parent);
            sql.update("""
                    INSERT INTO agent_graph_execution(tenant_code,run_id,binding_json,binding_digest,input_json,
                        principal_id,version_tools_json,node_tools_json)
                    VALUES('default',?,'{}','child-digest','{}','alice','["knowledge_search"]','["knowledge_search"]')
                    """, child);
            sql.update("""
                    INSERT INTO agent_graph_run_budget(tenant_code,run_id,logical_limit,physical_limit,validation_limit)
                    VALUES('default',?,100,100,10)
                    """, child);
            sql.update("""
                    INSERT INTO agent_graph_memory_policy(tenant_code,run_id,policy_json)
                    VALUES('default',?,'{"version":2}')
                    """, child);
            sql.update("""
                    INSERT INTO agent_graph_dispatch(tenant_code,run_id,command_id,status)
                    VALUES('default',?,gen_random_uuid(),'RUNNING')
                    """, child);
            sql.update("UPDATE agent_run SET status='RUNNING',delegation_active=true WHERE id=?", child);
            return new RunEvidenceStorePort.Access("default", child, version, "alice");
        });
    }
}
