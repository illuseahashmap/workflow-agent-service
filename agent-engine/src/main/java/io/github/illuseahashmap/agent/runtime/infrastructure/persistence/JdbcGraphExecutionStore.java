package io.github.illuseahashmap.agent.runtime.infrastructure.persistence;

import static io.github.illuseahashmap.agent.runtime.application.graph.GraphGatewayContract.digest;
import static io.github.illuseahashmap.agent.runtime.application.graph.GraphGatewayContract.reference;
import static io.github.illuseahashmap.agent.runtime.application.graph.GraphGatewayContract.require;
import static io.github.illuseahashmap.agent.runtime.application.graph.GraphGatewayException.Code.AUTHORITY_DENIED;

import io.github.illuseahashmap.agent.runtime.application.graph.GraphGatewayCodec;
import io.github.illuseahashmap.agent.runtime.application.graph.GraphGatewayContract.Binding;
import io.github.illuseahashmap.agent.runtime.application.graph.GraphGatewayContract.Invocation;
import io.github.illuseahashmap.agent.runtime.application.graph.GraphGatewayException;
import io.github.illuseahashmap.agent.runtime.application.graph.GraphLoopPolicy;
import io.github.illuseahashmap.agent.runtime.application.port.GraphDispatchPort;
import io.github.illuseahashmap.agent.runtime.application.port.GraphRunAuthorityPort;
import io.github.illuseahashmap.agent.runtime.application.port.GraphRunBudgetPort;

import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.HexFormat;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;

/** Explicitly composed by the opt-in graph host. No permissive identity or lease fallback. */
public final class JdbcGraphExecutionStore
        implements GraphDispatchPort, GraphRunAuthorityPort, GraphRunBudgetPort {
    private static final SecureRandom RANDOM = new SecureRandom();
    // Pending children cannot run before the parent has durably yielded its turn. An inactive
    // child does not prevent recovery of a parent that crashed before committing defer().
    private static final String HAS_TURN =
            """
            AND ((r.parent_run_id IS NULL AND NOT EXISTS (
                  SELECT 1 FROM agent_run c WHERE c.tenant_code=r.tenant_code AND c.parent_run_id=r.id
                    AND c.delegation_active AND c.status IN ('QUEUED','RUNNING','PAUSED')))
              OR (r.parent_run_id IS NOT NULL AND r.delegation_active AND EXISTS (
                  SELECT 1 FROM agent_run p
                  JOIN agent_graph_execution pe ON pe.tenant_code=p.tenant_code AND pe.run_id=p.id
                  JOIN agent_graph_dispatch pd ON pd.tenant_code=p.tenant_code AND pd.run_id=p.id
                  WHERE p.tenant_code=r.tenant_code AND p.id=r.parent_run_id AND p.status='RUNNING'
                    AND p.deadline_at>clock_timestamp() AND pe.state='ACTIVE' AND pd.status='READY'
                    AND pd.wait_id=r.delegation_wait_id AND pe.lease_expires_at IS NULL
                    AND NOT EXISTS (SELECT 1 FROM agent_graph_run_stop ps
                                    WHERE ps.tenant_code=p.tenant_code AND ps.run_id=p.id))))
            """;
    private static final String LIVE =
            """
            FROM agent_run r JOIN agent_graph_execution e ON e.tenant_code=r.tenant_code AND e.run_id=r.id
            JOIN agent_graph_dispatch d ON d.tenant_code=e.tenant_code AND d.run_id=e.run_id
            WHERE r.tenant_code=:tenant AND r.id=:run AND r.execution_backend='LANGGRAPH'
              AND r.status IN ('QUEUED','RUNNING') AND r.deadline_at>clock_timestamp()
              AND e.state='ACTIVE' AND d.status='RUNNING'
              AND e.lease_expires_at>clock_timestamp() AND e.generation=:generation
              AND r.requested_by=e.principal_id AND r.input_snapshot_json::text=e.input_json
              AND r.process_instance_id IS NOT DISTINCT FROM e.process_instance_id
              AND r.current_attempt_id=e.attempt_id
            """
                    + HAS_TURN + " AND e.business_identity=" + GraphRunPersistence.IDENTITY;
    private final NamedParameterJdbcTemplate jdbc;
    private final GraphGatewayCodec codec;
    private final TransactionTemplate transaction;

    private final JdbcGraphFamilySpending spending;

    public JdbcGraphExecutionStore(NamedParameterJdbcTemplate jdbc, GraphGatewayCodec codec) {
        this(jdbc, codec, GraphFamilyPrices.disabled());
    }

    public JdbcGraphExecutionStore(NamedParameterJdbcTemplate jdbc, GraphGatewayCodec codec, GraphFamilyPrices prices) {
        this.spending = new JdbcGraphFamilySpending(jdbc, Objects.requireNonNull(prices));
        this.jdbc = Objects.requireNonNull(jdbc);
        this.codec = Objects.requireNonNull(codec);
        this.transaction =
                new TransactionTemplate(
                        new DataSourceTransactionManager(
                                Objects.requireNonNull(jdbc.getJdbcTemplate().getDataSource())));
        transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        transaction.setTimeout(5);
    }

    @Override
    public Binding reserve(
            String tenant, long run, String artifact, int modelBudget, int toolBudget) {
        return reserve(tenant, run, artifact, modelBudget, toolBudget, 1);
    }

    /** Explicit opt-in; existing bindings cannot change their frozen contract version. */
    public Binding reserve(
            String tenant,
            long run,
            String artifact,
            int modelBudget,
            int toolBudget,
            int schemaVersion) {
        require(modelBudget > 0 && modelBudget <= 100 && toolBudget >= 0 && toolBudget <= 200);
        return reserve(
                tenant,
                run,
                artifact,
                modelBudget,
                toolBudget,
                schemaVersion,
                new Policy(modelBudget + toolBudget, modelBudget + toolBudget, modelBudget));
    }

    public Binding reserve(
            String tenant,
            long run,
            String artifact,
            int modelBudget,
            int toolBudget,
            int schemaVersion,
            Policy budget) {
        return reserve(
                tenant,
                run,
                artifact,
                modelBudget,
                toolBudget,
                schemaVersion,
                budget,
                GraphLoopPolicy.defaults());
    }

    public Binding reserve(
            String tenant,
            long run,
            String artifact,
            int modelBudget,
            int toolBudget,
            int schemaVersion,
            Policy budget,
            GraphLoopPolicy loopPolicy) {
        return new JdbcGraphReservationStore(jdbc, codec, spending)
                .reserve(
                        tenant,
                        run,
                        artifact,
                        modelBudget,
                        toolBudget,
                        schemaVersion,
                        budget,
                        loopPolicy);
    }

    @Override
    public Optional<Claim> claim(String tenant, String worker, int seconds) {
        reference(tenant);
        return claimEligible(tenant, worker, seconds);
    }

    @Override
    public Optional<Claim> claimNext(String worker, int seconds) {
        return claimEligible(null, worker, seconds);
    }

    public Optional<Claim> claimNext(String worker, int seconds, String artifact) {
        digest(artifact);
        return claimEligible(null, worker, seconds, artifact);
    }

    private Optional<Claim> claimEligible(String requestedTenant, String worker, int seconds) {
        return claimEligible(requestedTenant, worker, seconds, null);
    }

    private Optional<Claim> claimEligible(
            String requestedTenant, String worker, int seconds, String artifact) {
        require(worker != null && worker.matches("[A-Za-z0-9_.:-]{1,128}"));
        lease(seconds);
        return atomic(
                () -> {
                    var policy = GraphCapacityLock.lock(jdbc);
                    long active =
                            jdbc.queryForObject(
                                    """
                                    SELECT count(*) FROM agent_graph_execution e JOIN agent_graph_dispatch d USING(tenant_code,run_id)
                                    WHERE d.status='RUNNING' AND e.state='ACTIVE' AND e.lease_expires_at>clock_timestamp()
                                    """,
                                    Map.of(),
                                    Long.class);
                    if (active >= policy.active()) {
                        return Optional.empty();
                    }
                    var eligible =
                            jdbc.query(
                                    """
                                    SELECT t.tenant_code FROM agent_graph_tenant_turn t
                                    WHERE (:target IS NULL OR t.tenant_code=:target)
                                      AND (SELECT count(*) FROM agent_graph_execution e JOIN agent_graph_dispatch d USING(tenant_code,run_id)
                                           WHERE e.tenant_code=t.tenant_code AND e.state='ACTIVE' AND d.status='RUNNING'
                                             AND e.lease_expires_at>clock_timestamp()) < LEAST(:globalActive,COALESCE(
                                           (SELECT active FROM agent_graph_tenant_capacity c WHERE c.tenant_code=t.tenant_code),:limit))
                                      AND EXISTS (SELECT 1 FROM agent_run r JOIN agent_graph_execution e ON e.tenant_code=r.tenant_code AND e.run_id=r.id
                                          JOIN agent_graph_dispatch d ON d.tenant_code=e.tenant_code AND d.run_id=e.run_id
                                          WHERE r.tenant_code=t.tenant_code AND r.execution_backend='LANGGRAPH' AND r.status IN ('QUEUED','RUNNING')
                                            AND NOT EXISTS (SELECT 1 FROM agent_graph_run_stop s WHERE s.tenant_code=r.tenant_code AND s.run_id=r.id)
                                            AND r.deadline_at>clock_timestamp() AND e.state='ACTIVE' AND e.business_identity IS NOT NULL AND d.available_at<=clock_timestamp()
                                            %s
                                            AND (:artifact IS NULL OR e.binding_json::jsonb->>'graph_artifact_digest'=:artifact)
                                            AND (d.status='READY' OR (d.status='RUNNING' AND e.lease_expires_at<=clock_timestamp())))
                                    ORDER BY t.last_dispatch,t.tenant_code LIMIT 1
                                    """.formatted(HAS_TURN),
                                    new org.springframework.jdbc.core.namedparam
                                                    .MapSqlParameterSource()
                                            .addValue(
                                                    "target",
                                                    requestedTenant,
                                                    java.sql.Types.VARCHAR)
                                            .addValue("limit", policy.tenantActive())
                                            .addValue("globalActive", policy.active())
                                            .addValue("artifact", artifact, java.sql.Types.VARCHAR),
                                    (rs, n) -> rs.getString(1));
                    if (eligible.isEmpty()) {
                        return Optional.empty();
                    }
                    String tenant = eligible.getFirst();
                    var candidates =
                            jdbc.query(
                                    """
                                    SELECT r.id FROM agent_run r
                                    JOIN agent_graph_execution e ON e.tenant_code=r.tenant_code AND e.run_id=r.id
                                    JOIN agent_graph_dispatch d ON d.tenant_code=e.tenant_code AND d.run_id=e.run_id
                                    WHERE r.tenant_code=:tenant AND r.execution_backend='LANGGRAPH' AND r.status IN ('QUEUED','RUNNING')
                                      AND NOT EXISTS (SELECT 1 FROM agent_graph_run_stop s WHERE s.tenant_code=r.tenant_code AND s.run_id=r.id)
                                            AND r.deadline_at>clock_timestamp() AND e.state='ACTIVE' AND e.business_identity IS NOT NULL AND d.available_at<=clock_timestamp()
                                      %s
                                      AND (:artifact IS NULL OR e.binding_json::jsonb->>'graph_artifact_digest'=:artifact)
                                      AND (d.status='READY' OR (d.status='RUNNING' AND e.lease_expires_at<=clock_timestamp()))
                                    ORDER BY d.available_at,r.id LIMIT 1 FOR UPDATE OF r SKIP LOCKED
                                    """.formatted(HAS_TURN),
                                    new org.springframework.jdbc.core.namedparam
                                                    .MapSqlParameterSource("tenant", tenant)
                                            .addValue("artifact", artifact, java.sql.Types.VARCHAR),
                                    (rs, n) -> rs.getLong(1));
                    // Rotate even if this tenant's Run rows are transiently locked. A busy
                    // tenant must not monopolize successive bounded scans of the dispatcher.
                    jdbc.update(
                            "UPDATE agent_graph_capacity_policy SET"
                                    + " dispatch_sequence=dispatch_sequence+1 WHERE id=1",
                            Map.of());
                    jdbc.update(
                            """
                            UPDATE agent_graph_tenant_turn SET last_dispatch=(SELECT dispatch_sequence FROM agent_graph_capacity_policy WHERE id=1)
                            WHERE tenant_code=:tenant
                            """,
                            Map.of("tenant", tenant));
                    if (candidates.isEmpty()) {
                        return Optional.empty();
                    }
                    long run = candidates.getFirst();
                    startBusinessAttempt(tenant, run);
                    byte[] entropy = new byte[32];
                    RANDOM.nextBytes(entropy);
                    String capability = "graph." + HexFormat.of().formatHex(entropy);
                    var params =
                            Map.of(
                                    "tenant",
                                    tenant,
                                    "run",
                                    run,
                                    "worker",
                                    worker,
                                    "seconds",
                                    seconds,
                                    "hash",
                                    GraphGatewayCodec.sha256(capability));
                    jdbc.update(
                            """
                            UPDATE agent_graph_execution e SET generation=generation+1, capability_hash=:hash,lease_owner=:worker,
                                lease_expires_at=LEAST(clock_timestamp()+:seconds*interval '1 second',r.deadline_at)
                            FROM agent_run r WHERE e.tenant_code=:tenant AND e.run_id=:run AND r.id=e.run_id AND r.tenant_code=e.tenant_code
                            """,
                            params);
                    jdbc.update(
                            "UPDATE agent_graph_dispatch SET status='RUNNING' WHERE"
                                    + " tenant_code=:tenant AND run_id=:run",
                            params);
                    return jdbc
                            .query(
                                    """
                                    SELECT e.*,d.command_id,d.checkpoint_id,d.wait_id FROM agent_graph_execution e
                                    JOIN agent_graph_dispatch d USING(tenant_code,run_id) WHERE tenant_code=:tenant AND run_id=:run
                                    """,
                                    params,
                                    (rs, n) ->
                                            new Claim(
                                                    rs.getString("command_id"),
                                                    decode(rs.getString("binding_json")),
                                                    rs.getLong("generation"),
                                                    capability,
                                                    worker,
                                                    rs.getObject(
                                                                    "lease_expires_at",
                                                                    OffsetDateTime.class)
                                                            .toInstant(),
                                                    rs.getString("checkpoint_id"),
                                                    rs.getString("wait_id")))
                            .stream()
                            .findFirst();
                });
    }

    @Override
    public AuthorizedRun authorize(String token, Binding submitted, long generation) {
        if (token == null || !token.matches("graph\\.[0-9a-f]{64}")) {
            throw denied();
        }
        var params =
                Map.of(
                        "tenant",
                        submitted.tenantCode(),
                        "run",
                        submitted.runId(),
                        "generation",
                        generation,
                        "hash",
                        GraphGatewayCodec.sha256(token));
        var result =
                jdbc.query(
                        "SELECT e.*,r.agent_version_id,r.deadline_at,r.parent_run_id "
                                + LIVE
                                + " AND e.capability_hash=:hash",
                        params,
                        (rs, n) -> current(rs));
        if (result.size() != 1 || !submitted.equals(result.getFirst().run().binding())) {
            throw denied();
        }
        checkStopped(submitted);
        var current = result.getFirst();
        if (current.child() && !JdbcGraphDelegationStore.originAllowed(jdbc, current.run())) {
            atomic(() -> {
                lockRun(submitted.tenantCode(), submitted.runId());
                verifyCurrent(current.run());
                stopRevokedChild(current.run());
                return null;
            });
            throw new GraphGatewayException(GraphGatewayException.Code.RUN_STOPPED);
        }
        return current.run();
    }

    @Override
    public boolean renew(Claim claim, int seconds) {
        lease(seconds);
        return atomic(
                () -> {
                    if (!lockClaim(claim)) {
                        return false;
                    }
                    int updated =
                            jdbc.update(
                                    """
                                    UPDATE agent_graph_execution e SET lease_expires_at=LEAST(clock_timestamp()+:seconds*interval '1 second',r.deadline_at)
                                    FROM agent_run r WHERE e.tenant_code=:tenant AND e.run_id=:run AND r.id=e.run_id AND r.tenant_code=e.tenant_code
                                      AND e.lease_expires_at>clock_timestamp() AND r.deadline_at>clock_timestamp()
                                    """,
                                    Map.of(
                                            "tenant",
                                            claim.binding().tenantCode(),
                                            "run",
                                            claim.binding().runId(),
                                            "seconds",
                                            seconds));
                    return updated == 1;
                });
    }

    @Override
    public boolean defer(Claim claim, String checkpoint, String wait, Instant available) {
        reference(checkpoint);
        reference(wait);
        require(available != null && available.toEpochMilli() < claim.binding().deadlineEpochMs());
        return atomic(
                () -> {
                    if (!lockClaim(claim)) {
                        return false;
                    }
                    var pending = pendingChild(claim.binding());
                    if (pending != null && !pending.equals(wait)) {
                        return false;
                    }
                    int updated =
                            jdbc.update(
                                    """
                                    UPDATE agent_graph_dispatch d SET status='READY',command_id=:command,checkpoint_id=:checkpoint,wait_id=:wait,
                                        available_at=:available WHERE tenant_code=:tenant AND run_id=:run
                                        AND EXISTS (SELECT 1 FROM agent_graph_execution e WHERE e.tenant_code=d.tenant_code AND e.run_id=d.run_id
                                            AND e.lease_expires_at>clock_timestamp())
                                    """,
                                    Map.of(
                                            "tenant",
                                            claim.binding().tenantCode(),
                                            "run",
                                            claim.binding().runId(),
                                            "command",
                                            UUID.randomUUID(),
                                            "checkpoint",
                                            checkpoint,
                                            "wait",
                                            wait,
                                            "available",
                                            OffsetDateTime.ofInstant(
                                                    available, java.time.ZoneOffset.UTC)));
                    if (updated != 1) {
                        return false;
                    }
                    clearCapability(claim.binding());
                    if (pending != null) {
                        // The parent's lease release and the child's activation commit together.
                        require(jdbc.update(
                                """
                                UPDATE agent_run SET delegation_active=true
                                WHERE tenant_code=:tenant AND parent_run_id=:run AND delegation_wait_id=:wait
                                  AND NOT delegation_active AND status='QUEUED'
                                """,
                                Map.of("tenant", claim.binding().tenantCode(), "run", claim.binding().runId(),
                                        "wait", wait)) == 1);
                    }
                    return true;
                });
    }

    private String pendingChild(Binding binding) {
        var rows = jdbc.query(
                """
                SELECT delegation_wait_id FROM agent_run WHERE tenant_code=:tenant AND parent_run_id=:run
                  AND status IN ('QUEUED','RUNNING','PAUSED') FOR UPDATE
                """,
                Map.of("tenant", binding.tenantCode(), "run", binding.runId()), (rs, n) -> rs.getString(1));
        return rows.isEmpty() ? null : rows.getFirst();
    }

    @Override
    public boolean acknowledge(Claim claim, Observation observation) {
        require(
                observation != null
                        && ("CANDIDATE_READY".equals(observation.status())
                                || "REJECTED".equals(observation.status())));
        reference(observation.checkpointId());
        reference(observation.candidateRef());
        reference(observation.validationReceiptRef());
        String payload = json(observation);
        return atomic(
                () -> {
                    if (!lockClaim(claim) || pendingChild(claim.binding()) != null) {
                        return false;
                    }
                    if (Boolean.TRUE.equals(
                            jdbc.queryForObject(
                                    """
                                    SELECT EXISTS(SELECT 1 FROM agent_graph_correction c WHERE c.tenant_code=:tenant AND c.run_id=:run
                                      AND NOT EXISTS(SELECT 1 FROM agent_graph_correction_result r WHERE r.tenant_code=c.tenant_code AND r.run_id=c.run_id))
                                    """,
                                    Map.of(
                                            "tenant",
                                            claim.binding().tenantCode(),
                                            "run",
                                            claim.binding().runId()),
                                    Boolean.class))) {
                        return false;
                    }
                    if (Boolean.TRUE.equals(
                            jdbc.queryForObject(
                                    """
                                    SELECT EXISTS(SELECT 1 FROM agent_graph_plan_verdict p JOIN agent_graph_v2_validation v USING(tenant_code,run_id,operation_id)
                                      WHERE p.tenant_code=:tenant AND p.run_id=:run AND p.accepted AND v.receipt_json::jsonb->>'receipt_ref'=:receipt)
                                    OR EXISTS(SELECT 1 FROM agent_graph_route_verdict p JOIN agent_graph_v2_validation v USING(tenant_code,run_id,operation_id)
                                      WHERE p.tenant_code=:tenant AND p.run_id=:run AND p.accepted AND v.receipt_json::jsonb->>'receipt_ref'=:receipt)
                                    """,
                                    Map.of(
                                            "tenant",
                                            claim.binding().tenantCode(),
                                            "run",
                                            claim.binding().runId(),
                                            "receipt",
                                            observation.validationReceiptRef()),
                                    Boolean.class))) {
                        return false;
                    }
                    int updated =
                            jdbc.update(
                                    """
                                    UPDATE agent_graph_dispatch d SET status='ACKNOWLEDGED',observation_json=:body WHERE tenant_code=:tenant AND run_id=:run
                                        AND EXISTS (SELECT 1 FROM agent_graph_execution e WHERE e.tenant_code=d.tenant_code AND e.run_id=d.run_id
                                            AND e.lease_expires_at>clock_timestamp())
                                    """,
                                    Map.of(
                                            "tenant",
                                            claim.binding().tenantCode(),
                                            "run",
                                            claim.binding().runId(),
                                            "body",
                                            payload));
                    if (updated != 1) {
                        return false;
                    }
                    clearCapability(claim.binding());
                    return true;
                });
    }

    @Override
    public void revoke(String tenant, long run) {
        atomic(
                () -> {
                    lockRun(tenant, run);
                    jdbc.update(
                            """
                            UPDATE agent_graph_execution SET state='REVOKED',capability_hash=NULL,lease_owner=NULL,lease_expires_at=NULL
                            WHERE tenant_code=:tenant AND run_id=:run
                            """,
                            Map.of("tenant", tenant, "run", run));
                    // A revoked family member can no longer be claimed. Give it to the durable
                    // stop finalizer immediately so neither a waiting parent nor its slot is stranded.
                    jdbc.update(
                            """
                            INSERT INTO agent_graph_run_stop(tenant_code,run_id,reason)
                            SELECT r.tenant_code,r.id,'GRAPH_DELEGATION_REVOKED'
                            FROM agent_run r JOIN agent_graph_run_budget b
                              ON b.tenant_code=r.tenant_code AND b.run_id=r.id
                            WHERE r.tenant_code=:tenant AND r.id=:run AND r.status IN ('QUEUED','RUNNING','PAUSED')
                              AND (r.parent_run_id IS NOT NULL OR EXISTS (
                                    SELECT 1 FROM agent_run c WHERE c.tenant_code=r.tenant_code AND c.parent_run_id=r.id)
                                OR EXISTS (SELECT 1 FROM agent_definition_version v WHERE v.tenant_code=r.tenant_code
                                    AND v.id=r.agent_version_id AND v.tool_policy_json->'delegation' IS NOT NULL))
                            ON CONFLICT DO NOTHING
                            """,
                            Map.of("tenant", tenant, "run", run));
                    return null;
                });
    }

    @Override
    public Optional<DispatchView> inspect(String tenant, long run) {
        return jdbc
                .query(
                        """
                        SELECT d.command_id,d.status,e.state,e.generation,d.available_at,d.observation_json,
                            d.completion_status,d.completion_reason,d.completed_at
                        FROM agent_graph_dispatch d JOIN agent_graph_execution e USING(tenant_code,run_id)
                        WHERE d.tenant_code=:tenant AND d.run_id=:run
                        """,
                        Map.of("tenant", tenant, "run", run),
                        (rs, n) -> {
                            String observation = rs.getString("observation_json");
                            return new DispatchView(
                                    rs.getString("command_id"),
                                    rs.getString("status"),
                                    rs.getString("state"),
                                    rs.getLong("generation"),
                                    rs.getObject("available_at", OffsetDateTime.class).toInstant(),
                                    observation == null
                                            ? null
                                            : codec.read(
                                                    observation.getBytes(StandardCharsets.UTF_8),
                                                    Observation.class),
                                    rs.getString("completion_status"),
                                    rs.getString("completion_reason"),
                                    GraphRunPersistence.instant(rs, "completed_at"));
                        })
                .stream()
                .findFirst();
    }

    void requireSameDataSource(NamedParameterJdbcTemplate other) {
        if (jdbc.getJdbcTemplate().getDataSource() != other.getJdbcTemplate().getDataSource()) {
            throw new IllegalArgumentException(
                    "Graph references and execution fencing must share one transactional"
                            + " DataSource");
        }
    }

    /** Same lock order as dispatch/cancellation: Run row first, no remote IO while held. */
    <T> T withCurrentRun(AuthorizedRun expected, Supplier<T> work) {
        return atomic(
                () -> {
                    lockRun(expected.binding().tenantCode(), expected.binding().runId());
                    verifyCurrent(expected);
                    T result = work.get();
                    // Time can expire while SQL is blocked even though the Run lock excludes a new
                    // owner.
                    // Reject the entire reference transaction rather than commit a late successful
                    // write.
                    verifyCurrent(expected);
                    return result;
                });
    }

    private record Current(AuthorizedRun run, boolean child) {}

    private Current current(ResultSet rs) throws SQLException {
        return new Current(authority(rs), rs.getObject("parent_run_id") != null);
    }

    void verifyCurrent(AuthorizedRun expected) {
        checkedCurrent(expected);
    }

    private Current checkedCurrent(AuthorizedRun expected) {
        var rows =
                jdbc.query(
                        "SELECT e.*,r.agent_version_id,r.deadline_at,r.parent_run_id " + LIVE,
                        Map.of(
                                "tenant",
                                expected.binding().tenantCode(),
                                "run",
                                expected.binding().runId(),
                                "generation",
                                expected.generation()),
                        (rs, n) -> current(rs));
        if (rows.size() != 1 || !expected.equals(rows.getFirst().run())) {
            throw denied();
        }
        checkStopped(expected.binding());
        return rows.getFirst();
    }

    // Called under the current Run lock. False means the stop must COMMIT before reporting it.
    boolean verifyPhysicalTurn(AuthorizedRun run) {
        var current = checkedCurrent(run);
        if (run.binding().stateSchemaVersion() == 2 && pendingChild(run.binding()) != null) {
            throw denied();
        }
        return retainGrant(current);
    }

    private boolean retainGrant(Current current) {
        if (!current.child() || JdbcGraphDelegationStore.originAllowed(jdbc, current.run())) {
            return true;
        }
        stopRevokedChild(current.run());
        return false;
    }

    private void stopRevokedChild(AuthorizedRun child) {
        var key = new org.springframework.jdbc.core.namedparam.MapSqlParameterSource(
                "tenant", child.binding().tenantCode()).addValue("run", child.binding().runId());
        recordStop(key, "AGENT_TOOL_NOT_AUTHORIZED");
    }

    private Policy budgetPolicy(String tenant, long run) {
        return jdbc.queryForObject(
                "SELECT * FROM agent_graph_run_budget WHERE tenant_code=:tenant AND run_id=:run",
                Map.of("tenant", tenant, "run", run),
                (rs, n) ->
                        new Policy(
                                rs.getInt("logical_limit"),
                                rs.getInt("physical_limit"),
                                rs.getInt("validation_limit")));
    }

    private boolean stopped(Binding binding) {
        return binding.stateSchemaVersion() == 2
                && Boolean.TRUE.equals(
                        jdbc.queryForObject(
                                "SELECT EXISTS(SELECT 1 FROM agent_graph_run_stop WHERE"
                                        + " tenant_code=:tenant AND run_id=:run)",
                                Map.of("tenant", binding.tenantCode(), "run", binding.runId()),
                                Boolean.class));
    }

    private void checkStopped(Binding binding) {
        if (stopped(binding)) {
            throw new GraphGatewayException(GraphGatewayException.Code.RUN_STOPPED);
        }
    }

    @Override
    public void admit(AuthorizedRun run, Invocation request) {
        budgetAdmission(run, request, false);
    }

    JdbcGraphFamilySpending spending() {
        return spending;
    }

    @Override
    public Integer modelOutputLimit(AuthorizedRun run, long providerId, String model, String baseUrl, boolean eligible) {
        if (run.binding().stateSchemaVersion() != 2 || !spending.limited(run)) {
            return null;
        }
        // Eligibility, including a governed scope, must be checked before adapter preflight.
        // Dispatch repeats all mutable checks in the transaction that places the actual hold.
        Integer limit = atomic(() -> {
            GraphCapacityLock.lock(jdbc);
            var family = spending.lock(run);
            require(family != null);
            lockRun(run.binding().tenantCode(), run.binding().runId());
            if (!verifyPhysicalTurn(run)) {
                return null;
            }
            return spending.outputLimit(family, providerId, model, baseUrl, eligible);
        });
        if (limit == null) {
            throw new GraphGatewayException(GraphGatewayException.Code.RUN_STOPPED);
        }
        return limit;
    }

    @Override
    public String reserveCall(AuthorizedRun run, Invocation request) {
        return budgetAdmission(run, request, true);
    }

    private String budgetAdmission(AuthorizedRun run, Invocation request, boolean physical) {
        if (run.binding().stateSchemaVersion() == 1) {
            return null;
        }
        String result =
                atomic(
                        () -> {
                            lockRun(run.binding().tenantCode(), run.binding().runId());
                            verifyCurrent(run);
                            var key =
                                    new org.springframework.jdbc.core.namedparam
                                                    .MapSqlParameterSource(
                                                    "tenant", run.binding().tenantCode())
                                            .addValue("run", run.binding().runId())
                                            .addValue("op", request.operationId())
                                            .addValue("kind", request.kind())
                                            .addValue("digest", codec.fingerprint(request));
                            var old =
                                    jdbc.query(
                                            "SELECT request_digest FROM"
                                                    + " agent_graph_budget_operation WHERE"
                                                    + " tenant_code=:tenant AND run_id=:run AND"
                                                    + " operation_id=:op",
                                            key,
                                            (rs, n) -> rs.getString(1));
                            if (!old.isEmpty()
                                    && !old.getFirst().equals(codec.fingerprint(request))) {
                                throw new GraphGatewayException(
                                        GraphGatewayException.Code.BINDING_MISMATCH);
                            }
                            var family = JdbcGraphFamilyBudget.load(jdbc, key);
                            // Crash recovery may replay already-admitted operations through the
                            // checkpoint leading to delegate_agent. Never start fresh work in
                            // parallel with a child, including an additional physical attempt.
                            if (family.pendingChild() && (physical || old.isEmpty())) {
                                throw denied();
                            }
                            var corrections = new JdbcGraphCorrectionStore(jdbc, codec);
                            String redirect = corrections.guard(run, request);
                            if (redirect != null) {
                                return redirect;
                            }
                            String routeRedirect =
                                    new JdbcGraphRouteStore(jdbc, codec).guard(run, request);
                            if (routeRedirect != null) {
                                return routeRedirect;
                            }
                            String planRedirect =
                                    new JdbcGraphPlanStore(jdbc, this, codec).guard(run, request);
                            if (planRedirect != null) {
                                return planRedirect;
                            }
                            if (new JdbcGraphLoopStore(jdbc, this, codec)
                                    .checkInTransaction(run, request)) {
                                if (corrections.offer(run, request)) {
                                    return corrections.redirect(run);
                                }
                                recordStop(key, "LOOP_DETECTED");
                                return "STOP";
                            }
                            var policy =
                                    budgetPolicy(run.binding().tenantCode(), run.binding().runId());
                            var memoryPolicy = new JdbcGraphMemoryStore(jdbc, codec).policy(run);
                            boolean memoryV2 = memoryPolicy != null && memoryPolicy.version() == 2;
                            key.addValue("memoryV2", memoryV2);
                            if (old.isEmpty()) {
                                long kindCount =
                                        jdbc.queryForObject(
                                                "SELECT count(*) FROM agent_graph_budget_operation"
                                                    + " WHERE tenant_code=:tenant AND run_id=:run"
                                                    + " AND (kind=:kind OR (NOT :memoryV2 AND :kind"
                                                    + " IN ('VALIDATE','READ_RESULT') AND kind IN"
                                                    + " ('VALIDATE','READ_RESULT')))",
                                                key,
                                                Long.class);
                                long total =
                                        jdbc.queryForObject(
                                                "SELECT count(*) FROM agent_graph_budget_operation"
                                                    + " WHERE tenant_code=:tenant AND run_id=:run"
                                                    + " AND kind<>'VALIDATE'",
                                                key,
                                                Long.class);
                                int limit =
                                        switch (request.kind()) {
                                            case "MODEL" -> run.binding().maxModelCalls();
                                            case "TOOL" -> run.binding().maxToolCalls();
                                            case "READ_RESULT" ->
                                                    memoryV2
                                                            ? policy.logicalCalls()
                                                            : policy.validationCalls();
                                            case "VALIDATE" -> policy.validationCalls();
                                            default ->
                                                    throw new GraphGatewayException(
                                                            GraphGatewayException.Code
                                                                    .INVALID_REQUEST);
                                        };
                                if (kindCount >= limit
                                        || (!"VALIDATE".equals(request.kind())
                                                && total >= policy.logicalCalls())
                                        || !family.allows(jdbc, key, request.kind(), false)) {
                                    recordStop(key, "GRAPH_LOGICAL_BUDGET_EXHAUSTED");
                                    return "STOP";
                                }
                                jdbc.update(
                                        "INSERT INTO agent_graph_budget_operation"
                                                + " VALUES(:tenant,:run,:op,:kind,:digest)",
                                        key);
                            }
                            if (memoryV2
                                    && !new JdbcGraphMemoryOperations(jdbc, codec)
                                            .admit(run, request, memoryPolicy)) {
                                recordStop(key, "GRAPH_MEMORY_BUDGET_EXHAUSTED");
                                return "STOP";
                            }
                            if (!physical) {
                                return "ADMITTED";
                            }
                            require(
                                    "MODEL".equals(request.kind())
                                            || "TOOL".equals(request.kind()));
                            long total =
                                    jdbc.queryForObject(
                                            "SELECT count(*) FROM agent_graph_budget_call WHERE"
                                                    + " tenant_code=:tenant AND run_id=:run",
                                            key,
                                            Long.class);
                            long kindCount =
                                    jdbc.queryForObject(
                                            """
                                            SELECT count(*) FROM agent_graph_budget_call c JOIN agent_graph_budget_operation o USING(tenant_code,run_id,operation_id)
                                            WHERE c.tenant_code=:tenant AND c.run_id=:run AND o.kind=:kind
                                            """,
                                            key,
                                            Long.class);
                            int limit =
                                    "MODEL".equals(request.kind())
                                            ? run.binding().maxModelCalls()
                                            : run.binding().maxToolCalls();
                            if (total >= policy.physicalCalls()
                                    || kindCount >= limit
                                    || !family.allows(jdbc, key, request.kind(), true)) {
                                recordStop(key, "GRAPH_PHYSICAL_BUDGET_EXHAUSTED");
                                return "STOP";
                            }
                            if ("TOOL".equals(request.kind())
                                    && toolAttempts(key) >= toolAttemptLimit(key)) {
                                recordStop(key, "GRAPH_TOOL_RETRY_EXHAUSTED");
                                return "STOP";
                            }
                            String id = UUID.randomUUID().toString();
                            jdbc.update(
                                    """
                                    INSERT INTO agent_graph_budget_call(tenant_code,run_id,call_attempt_id,operation_id,generation)
                                    VALUES(:tenant,:run,CAST(:id AS uuid),:op,:generation)
                                    """,
                                    key.addValue("id", id)
                                            .addValue("generation", run.generation()));
                            verifyCurrent(run);
                            return id;
                        });
        // Throw AFTER commit. Throwing in the callback would roll back the stop verdict.
        if ("PLAN".equals(result)) {
            throw new GraphGatewayException(GraphGatewayException.Code.PLAN_REQUIRED);
        }
        if ("REPLAN".equals(result)) {
            throw new GraphGatewayException(GraphGatewayException.Code.REPLAN_REQUIRED);
        }
        if ("ROUTE".equals(result)) {
            throw new GraphGatewayException(GraphGatewayException.Code.ROUTE_REQUIRED);
        }
        if ("ROUTE_REPAIR".equals(result)) {
            throw new GraphGatewayException(GraphGatewayException.Code.ROUTE_REPAIR_REQUIRED);
        }
        if ("REPAIR".equals(result)) {
            throw new GraphGatewayException(GraphGatewayException.Code.FORMAT_REPAIR_REQUIRED);
        }
        if ("CORRECT".equals(result)) {
            throw new GraphGatewayException(GraphGatewayException.Code.CORRECTION_REQUIRED);
        }
        if ("STOP".equals(result)) {
            throw new GraphGatewayException(GraphGatewayException.Code.RUN_STOPPED);
        }
        return result;
    }

    @Override
    public void settleCall(AuthorizedRun run, String id, long inputTokens, long outputTokens) {
        if (run.binding().stateSchemaVersion() == 1) {
            return;
        }
        require(inputTokens >= 0 && outputTokens >= 0);
        // Trusted late facts remain auditable after fencing. They never restore budget or authorize
        // output.
        boolean conflict = atomic(() -> {
            JdbcGraphFamilySpending.Family family = null;
            if (spending.limited(run)) {
                GraphCapacityLock.lock(jdbc);
                family = spending.lock(run);
                require(family != null);
                lockRun(run.binding().tenantCode(), run.binding().runId());
            }
            JdbcGraphWireFacts.usage(jdbc, run, UUID.fromString(id), inputTokens, outputTokens);
            return family != null && spending.stopIfInconsistent(family);
        });
        if (conflict) {
            throw new GraphGatewayException(GraphGatewayException.Code.RUN_STOPPED);
        }
    }

    private int toolAttemptLimit(
            org.springframework.jdbc.core.namedparam.MapSqlParameterSource key) {
        return jdbc.queryForObject(
                "SELECT attempt_limit FROM agent_graph_tool_retry_policy WHERE tenant_code=:tenant"
                        + " AND run_id=:run",
                key,
                Integer.class);
    }

    private int toolAttempts(org.springframework.jdbc.core.namedparam.MapSqlParameterSource key) {
        return jdbc.queryForObject(
                "SELECT count(*) FROM agent_graph_budget_call WHERE tenant_code=:tenant AND"
                        + " run_id=:run AND operation_id=:op",
                key,
                Integer.class);
    }

    @Override
    public boolean toolFailed(
            AuthorizedRun run,
            Invocation request,
            String callAttempt,
            String errorCode,
            boolean retryable) {
        if (run.binding().stateSchemaVersion() == 1) {
            return false;
        }
        require(errorCode != null && errorCode.matches("[A-Z][A-Z0-9_]{0,63}"));
        return atomic(
                () -> {
                    lockRun(run.binding().tenantCode(), run.binding().runId());
                    // Fenced callers cannot stop a successor, even if their external call failed.
                    verifyCurrent(run);
                    var key =
                            new org.springframework.jdbc.core.namedparam.MapSqlParameterSource(
                                            "tenant", run.binding().tenantCode())
                                    .addValue("run", run.binding().runId())
                                    .addValue("op", request.operationId())
                                    .addValue("id", callAttempt)
                                    .addValue("code", errorCode)
                                    .addValue("retryable", retryable);
                    if (callAttempt != null) {
                        require("TOOL".equals(request.kind()));
                        require(
                                jdbc.queryForObject(
                                                """
                                                SELECT count(*) FROM agent_graph_budget_call c JOIN agent_graph_budget_operation o
                                                USING(tenant_code,run_id,operation_id) WHERE c.tenant_code=:tenant AND c.run_id=:run AND c.operation_id=:op
                                                AND c.call_attempt_id=CAST(:id AS uuid) AND c.generation=:generation AND o.request_digest=:digest AND
                                                o.kind='TOOL'
                                                """,
                                                key.addValue("generation", run.generation())
                                                        .addValue(
                                                                "digest",
                                                                codec.fingerprint(request)),
                                                Integer.class)
                                        == 1);
                        int inserted =
                                jdbc.update(
                                        """
                                        INSERT INTO agent_graph_tool_failure(tenant_code,run_id,call_attempt_id,error_code,retryable)
                                        VALUES(:tenant,:run,CAST(:id AS uuid),:code,:retryable) ON CONFLICT DO NOTHING
                                        """,
                                        key);
                        require(
                                jdbc.queryForObject(
                                        """
                                        SELECT error_code=:code AND retryable=:retryable FROM agent_graph_tool_failure WHERE tenant_code=:tenant AND
                                        run_id=:run AND call_attempt_id=CAST(:id AS uuid)
                                        """,
                                        key,
                                        Boolean.class));
                        if (inserted == 0) {
                            return false;
                        }
                    }
                    if (!retryable
                            || (callAttempt != null
                                    && toolAttempts(key) >= toolAttemptLimit(key))) {
                        recordStop(key, errorCode);
                        return true;
                    }
                    return false;
                });
    }

    @Override
    public void stop(AuthorizedRun run, String reason) {
        if (run.binding().stateSchemaVersion() == 1) {
            return;
        }
        require(
                java.util.Set.of(
                                "GRAPH_DELEGATION_EXHAUSTED",
                                "AGENT_DELEGATION_OUTCOME_BLOCKED",
                                "GRAPH_MODEL_BUDGET_EXHAUSTED",
                                "GRAPH_MODEL_REJECTED",
                                "AGENT_INPUT_SCHEMA_INVALID",
                                "AGENT_INPUT_NOT_JSON",
                                "GRAPH_TOOL_ARGUMENT_REPAIR_REJECTED",
                                "GRAPH_TOOL_ARGUMENT_REPAIR_UNKNOWN",
                                "VERIFICATION_UNKNOWN",
                                "GRAPH_CONTEXT_DENIED",
                                "GRAPH_MEMORY_SUMMARY_REJECTED",
                                "GRAPH_TOOL_BUDGET_EXHAUSTED",
                                "KNOWLEDGE_RESULT_ACCESS_REVOKED",
                                "AGENT_TOOL_NOT_AUTHORIZED",
                                "AGENT_TOOL_NOT_BOUND_TO_VERSION",
                                "AGENT_TOOL_POLICY_INVALID")
                        .contains(reason));
        atomic(
                () -> {
                    lockRun(run.binding().tenantCode(), run.binding().runId());
                    if (stopped(run.binding())) {
                        return null;
                    }
                    verifyCurrent(run);
                    recordStop(
                            new org.springframework.jdbc.core.namedparam.MapSqlParameterSource(
                                            "tenant", run.binding().tenantCode())
                                    .addValue("run", run.binding().runId()),
                            reason);
                    return null;
                });
    }

    private void recordStop(
            org.springframework.jdbc.core.namedparam.MapSqlParameterSource key, String reason) {
        jdbc.update(
                "INSERT INTO agent_graph_run_stop(tenant_code,run_id,reason)"
                        + " VALUES(:tenant,:run,:reason) ON CONFLICT DO NOTHING",
                key.addValue("reason", reason));
    }

    AuthorizedRun authority(ResultSet rs) throws SQLException {
        Binding binding = decode(rs.getString("binding_json"));
        if (binding.agentVersionId() != rs.getLong("agent_version_id")
                || binding.deadlineEpochMs()
                        != rs.getObject("deadline_at", OffsetDateTime.class)
                                .toInstant()
                                .toEpochMilli()
                || !codec.fingerprint(binding).equals(rs.getString("binding_digest"))) {
            throw denied();
        }
        return new AuthorizedRun(
                binding,
                rs.getLong("generation"),
                rs.getString("principal_id"),
                rs.getString("process_instance_id"),
                rs.getString("version_tools_json"),
                rs.getString("node_tools_json"));
    }

    private boolean lockClaim(Claim claim) {
        lockRun(claim.binding().tenantCode(), claim.binding().runId());
        var rows =
                jdbc.query(
                        "SELECT e.*,r.agent_version_id,r.deadline_at,r.parent_run_id "
                                + LIVE
                                + " AND e.capability_hash=:hash AND e.lease_owner=:owner AND"
                                + " d.command_id=CAST(:command AS uuid)",
                        Map.of(
                                "tenant",
                                claim.binding().tenantCode(),
                                "run",
                                claim.binding().runId(),
                                "generation",
                                claim.generation(),
                                "hash",
                                GraphGatewayCodec.sha256(claim.capability()),
                                "owner",
                                claim.workerId(),
                                "command",
                                claim.commandId()),
                        (rs, n) -> current(rs));
        return rows.size() == 1
                && rows.getFirst().run().binding().equals(claim.binding())
                && !stopped(claim.binding())
                && retainGrant(rows.getFirst());
    }

    private void clearCapability(Binding binding) {
        jdbc.update(
                "UPDATE agent_graph_execution SET"
                        + " capability_hash=NULL,lease_owner=NULL,lease_expires_at=NULL WHERE"
                        + " tenant_code=:tenant AND run_id=:run",
                Map.of("tenant", binding.tenantCode(), "run", binding.runId()));
    }

    private void lockRun(String tenant, long run) {
        var found =
                jdbc.query(
                        "SELECT id FROM agent_run WHERE tenant_code=:tenant AND id=:run FOR UPDATE",
                        Map.of("tenant", tenant, "run", run),
                        (rs, n) -> rs.getLong(1));
        if (found.isEmpty()) {
            throw denied();
        }
    }

    private void startBusinessAttempt(String tenant, long id) {
        var key = Map.of("tenant", tenant, "run", id);
        var run =
                jdbc.queryForObject(
                        "SELECT * FROM agent_run WHERE tenant_code=:tenant AND id=:run",
                        key,
                        (rs, n) -> GraphRunPersistence.read(rs));
        if (run.currentAttemptId() != null) {
            return;
        }
        Instant now =
                jdbc.queryForObject("SELECT clock_timestamp()", Map.of(), OffsetDateTime.class)
                        .toInstant();
        long attempt =
                jdbc.queryForObject(
                        """
                        INSERT INTO agent_run_attempt(tenant_code,agent_run_id,attempt_no,status,started_at)
                        VALUES(:tenant,:run,1,'RUNNING',clock_timestamp()) RETURNING id
                        """,
                        key,
                        Long.class);
        var context =
                new io.github.illuseahashmap.agent.runtime.domain.AgentRunTransitionContext(
                        attempt,
                        "GRAPH_STARTED",
                        io.github.illuseahashmap.agent.runtime.domain.AgentRunOperatorType.SYSTEM,
                        "graph-dispatch",
                        UUID.randomUUID().toString(),
                        now);
        new io.github.illuseahashmap.agent.runtime.domain.AgentRunStateMachine()
                .startDelegated(run, context);
        var params =
                new org.springframework.jdbc.core.namedparam.MapSqlParameterSource(key)
                        .addValue("attempt", attempt)
                        .addValue("now", GraphRunPersistence.timestamp(now));
        jdbc.update(
                "UPDATE agent_run SET"
                    + " status='RUNNING',current_attempt_id=:attempt,started_at=:now,updated_at=:now"
                    + " WHERE tenant_code=:tenant AND id=:run",
                params);
        jdbc.update(
                "UPDATE agent_graph_execution SET attempt_id=:attempt WHERE tenant_code=:tenant AND"
                        + " run_id=:run",
                params);
        GraphRunPersistence.history(jdbc, run.stateHistory().getLast());
    }

    private <T> T atomic(Supplier<T> work) {
        return transaction.execute(status -> work.get());
    }

    private Binding decode(String json) {
        return codec.read(json.getBytes(StandardCharsets.UTF_8), Binding.class);
    }

    private String json(Object value) {
        return new String(codec.write(value), StandardCharsets.UTF_8);
    }

    private static void lease(int seconds) {
        require(seconds >= 1 && seconds <= 120);
    }

    private static GraphGatewayException denied() {
        return new GraphGatewayException(AUTHORITY_DENIED);
    }
}
