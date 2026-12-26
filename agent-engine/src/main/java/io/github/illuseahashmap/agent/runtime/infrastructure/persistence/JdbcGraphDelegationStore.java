package io.github.illuseahashmap.agent.runtime.infrastructure.persistence;

import static io.github.illuseahashmap.agent.runtime.application.graph.GraphDelegationPolicy.TOOL;
import static io.github.illuseahashmap.agent.runtime.application.graph.GraphGatewayException.Code.AUTHORITY_DENIED;
import static io.github.illuseahashmap.agent.runtime.application.graph.GraphGatewayException.Code.BINDING_MISMATCH;
import static io.github.illuseahashmap.agent.runtime.application.graph.GraphGatewayException.Code.DEADLINE_EXPIRED;
import static io.github.illuseahashmap.agent.runtime.application.graph.GraphGatewayException.Code.REFERENCE_DENIED;
import static io.github.illuseahashmap.agent.runtime.application.graph.GraphGatewayException.Code.TOOL_BUDGET_EXHAUSTED;
import static io.github.illuseahashmap.agent.runtime.application.graph.GraphGatewayException.Code.TOOL_OUTCOME_UNKNOWN;
import static io.github.illuseahashmap.agent.runtime.application.graph.GraphGatewayException.Code.TOOL_REJECTED;

import com.fasterxml.jackson.databind.JsonNode;

import io.github.illuseahashmap.agent.runtime.application.graph.GraphDelegationPolicy;
import io.github.illuseahashmap.agent.runtime.application.graph.GraphGatewayCodec;
import io.github.illuseahashmap.agent.runtime.application.graph.GraphGatewayContract.Invocation;
import io.github.illuseahashmap.agent.runtime.application.graph.GraphGatewayException;
import io.github.illuseahashmap.agent.runtime.application.port.AgentTool;
import io.github.illuseahashmap.agent.runtime.application.port.AgentTool.ResultAccessContext;
import io.github.illuseahashmap.agent.runtime.application.port.GraphDelegationPort;
import io.github.illuseahashmap.agent.runtime.application.port.GraphRunAuthorityPort.AuthorizedRun;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** A durable, serial, single-level delegation. No provider or workflow IO in this transaction. */
public final class JdbcGraphDelegationStore implements GraphDelegationPort {
    private final NamedParameterJdbcTemplate jdbc;
    private final JdbcGraphExecutionStore executions;
    private final JdbcGraphReferenceStore references;
    private final GraphGatewayCodec codec;
    private final TransactionTemplate transaction;

    public JdbcGraphDelegationStore(
            NamedParameterJdbcTemplate jdbc, JdbcGraphExecutionStore executions, GraphGatewayCodec codec) {
        executions.requireSameDataSource(jdbc);
        this.jdbc = jdbc;
        this.executions = executions;
        this.codec = codec;
        this.references = new JdbcGraphReferenceStore(jdbc, executions, codec);
        this.transaction = new TransactionTemplate(new DataSourceTransactionManager(
                Objects.requireNonNull(jdbc.getJdbcTemplate().getDataSource())));
        transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        transaction.setTimeout(5);
    }

    @Override
    public Outcome delegate(AuthorizedRun parent, Invocation request, String expert) {
        check(parent.binding().stateSchemaVersion() == 2 && "TOOL".equals(request.kind())
                && TOOL.equals(request.tool().toolCode()) && expert != null);
        var context = context(parent);
        var key = key(context).addValue("op", request.operationId())
                .addValue("digest", codec.fingerprint(request)).addValue("expert", expert);
        return transaction.execute(tx -> {
            // Admission -> root -> child. Reserve joins this transaction. A crash before the
            // checkpoint handoff leaves one inert child that the same tool intent can rediscover.
            GraphCapacityLock.lock(jdbc);
            var root = root(context, key, true);
            executions.verifyCurrent(parent);
            if (Boolean.TRUE.equals(jdbc.queryForObject("""
                    SELECT EXISTS (SELECT 1 FROM agent_graph_call_permit
                        WHERE tenant_code=:tenant AND run_id=:run AND state<>'RELEASED')
                    """, key, Boolean.class))) {
                throw new GraphGatewayException(TOOL_OUTCOME_UNKNOWN);
            }
            var args = references.readArguments(parent, request);
            check(GraphGatewayCodec.sha256(args.json()).equals(args.argumentsDigest())
                    && Map.of("expert", expert).equals(codec.arguments(args.json())));
            var target = target(root, expert, key);
            var children = children(key);
            Outcome result = resolve(root, target, expert, request, key, children);
            executions.verifyCurrent(parent);
            return result;
        });
    }

    private Outcome resolve(Root root, Target target, String expert, Invocation request,
            MapSqlParameterSource key, List<Child> children) {
        for (var child : children) {
            if (request.operationId().equals(child.operation())) {
                if (!child.digest().equals(key.getValue("digest")) || !expert.equals(child.expert())
                        || target.version() != child.run().binding().agentVersionId()) {
                    throw new GraphGatewayException(BINDING_MISMATCH);
                }
                return outcome(child);
            }
        }
        if (children.size() >= root.policy().maxChildren()) {
            throw new GraphGatewayException(TOOL_BUDGET_EXHAUSTED);
        }
        for (var child : children) {
            var previous = outcome(child);
            if (expert.equals(child.expert())
                    || !List.of("NOT_APPLICABLE", "FAILED", "TIMED_OUT").contains(previous.status())) {
                throw new GraphGatewayException(TOOL_REJECTED);
            }
        }
        var parent = root.run().binding();
        var hash = GraphGatewayCodec.sha256(request.operationId());
        key.addValue("idempotency", "delegated:" + parent.runId() + ":" + hash)
                .addValue("wait", "child:" + hash)
                .addValue("timeout", Math.min(target.timeout(), root.policy().timeoutSeconds()))
                .addValue("reserve", root.policy().reserveSeconds())
                .addValue("tools", target.tools());
        var ids = jdbc.query("""
                INSERT INTO agent_run(tenant_code,idempotency_key,agent_version_id,status,trigger_type,
                    input_snapshot_json,requested_by,deadline_at,parent_run_id,delegation_operation,
                    delegation_digest,delegation_expert,delegation_wait_id)
                SELECT r.tenant_code,:idempotency,:version,'QUEUED','DELEGATED',
                    jsonb_build_object('input',r.input_snapshot_json->'input','nodeToolSet',CAST(:tools AS jsonb)),
                    r.requested_by,LEAST(r.deadline_at - :reserve * interval '1 second',
                        clock_timestamp() + :timeout * interval '1 second'),
                    r.id,:op,:digest,:expert,:wait
                FROM agent_run r
                WHERE r.id=:run AND r.tenant_code=:tenant
                  AND r.deadline_at > clock_timestamp() + (:reserve + 1) * interval '1 second'
                RETURNING id
                """, key, (rs, n) -> rs.getLong(1));
        if (ids.isEmpty()) {
            throw new GraphGatewayException(DEADLINE_EXPIRED);
        }
        var id = ids.getFirst();
        executions.reserve(parent.tenantCode(), id, parent.graphArtifactDigest(),
                target.modelBudget(), target.toolBudget(), 2);
        return new Outcome(id, expert, "WAITING", null);
    }

    @Override
    public ResultAccessContext childContext(ResultAccessContext parent, long childRunId,
            String operation, String expert, String status, String content) {
        // Also used inside finalization. Do not acquire another lease or start a nested transaction.
        var key = key(parent);
        var root = root(parent, key, false);
        var target = target(root, expert, key);
        for (var child : children(key)) {
            var binding = child.run().binding();
            if (binding.runId() == childRunId && child.operation().equals(operation)
                    && child.expert().equals(expert) && binding.agentVersionId() == target.version()) {
                var committed = outcome(child);
                check(!"WAITING".equals(committed.status()) && committed.status().equals(status));
                // A receipt may have re-serialized the JSON. Compare typed JSON values independently
                // of field order and whitespace. Non-success must never supply business evidence.
                check(committed.content() == null ? content == null
                        : content != null && codec.read(committed.content().getBytes(StandardCharsets.UTF_8),
                                JsonNode.class).equals(codec.read(content.getBytes(StandardCharsets.UTF_8), JsonNode.class)));
                return context(child.run());
            }
        }
        throw new GraphGatewayException(REFERENCE_DENIED);
    }

    private Root root(ResultAccessContext context, MapSqlParameterSource key, boolean lock) {
        var rows = jdbc.query("""
                SELECT e.*,r.agent_version_id,r.deadline_at,v.tool_policy_json::text AS policy
                FROM agent_run r
                JOIN agent_graph_execution e ON e.tenant_code=r.tenant_code AND e.run_id=r.id
                JOIN agent_definition_version v ON v.tenant_code=r.tenant_code AND v.id=r.agent_version_id
                JOIN agent_definition a ON a.tenant_code=v.tenant_code AND a.id=v.definition_id
                JOIN agent_provider p ON p.tenant_code=v.tenant_code AND p.id=v.provider_id
                WHERE r.id=:run AND r.tenant_code=:tenant AND r.parent_run_id IS NULL
                  AND r.execution_backend='LANGGRAPH' AND e.state='ACTIVE'
                  AND v.status='PUBLISHED' AND v.execution_mode='PLATFORM_AGENT' AND a.enabled=1 AND p.enabled=1
                  AND r.requested_by=e.principal_id AND r.input_snapshot_json->'input' IS NOT NULL
                  AND v.tool_set_json=e.version_tools_json::jsonb AND v.tool_set_json @> '["delegate_agent"]'::jsonb
                  AND (e.node_tools_json IS NULL OR e.node_tools_json::jsonb @> '["delegate_agent"]'::jsonb)
                  AND e.business_identity=
                """ + GraphRunPersistence.IDENTITY + (lock ? """
                  AND r.status='RUNNING' AND EXISTS (
                      SELECT 1 FROM agent_graph_budget_operation b
                      WHERE b.tenant_code=r.tenant_code AND b.run_id=r.id AND b.operation_id=:op
                        AND b.kind='TOOL' AND b.request_digest=:digest)
                FOR UPDATE OF r
                """ : ""), key, (rs, n) -> new Root(executions.authority(rs),
                        GraphDelegationPolicy.parse(rs.getString("policy"), codec)));
        check(rows.size() == 1);
        var root = rows.getFirst();
        check(root.policy() != null && root.run().binding().stateSchemaVersion() == 2
                && context.equals(context(root.run())));
        return root;
    }

    /**
     * The parent's permission can be withdrawn after it yields. Verify it again before using
     * a child capability, including at the physical dispatch boundary. Only read the parent here:
     * cancellation locks parent then child, never the reverse.
     */
    static boolean originAllowed(NamedParameterJdbcTemplate jdbc, AuthorizedRun child) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (
                  SELECT 1 FROM agent_run c
                  JOIN agent_run r ON r.tenant_code=c.tenant_code AND r.id=c.parent_run_id
                  JOIN agent_graph_execution e ON e.tenant_code=r.tenant_code AND e.run_id=r.id
                  JOIN agent_definition_version p ON p.tenant_code=r.tenant_code AND p.id=r.agent_version_id
                  JOIN agent_definition_version v ON v.tenant_code=c.tenant_code AND v.id=c.agent_version_id
                  JOIN agent_definition pa ON pa.tenant_code=p.tenant_code AND pa.id=p.definition_id
                  JOIN agent_definition ca ON ca.tenant_code=v.tenant_code AND ca.id=v.definition_id
                  JOIN agent_provider provider ON provider.tenant_code=v.tenant_code AND provider.id=v.provider_id
                  JOIN agent_tool_tenant_grant g ON g.tenant_code=r.tenant_code AND g.tool_code='delegate_agent'
                  JOIN agent_tool_definition d ON d.tool_code=g.tool_code
                  WHERE c.tenant_code=:tenant AND c.id=:child AND c.requested_by=r.requested_by
                    AND p.status='PUBLISHED' AND v.status='PUBLISHED' AND pa.enabled=1 AND ca.enabled=1
                    AND provider.id=p.provider_id AND provider.enabled=1 AND p.model_name=v.model_name
                    AND d.enabled AND d.read_only AND NOT d.side_effect AND g.enabled
                    AND e.version_tools_json::jsonb @> '["delegate_agent"]'::jsonb
                    AND (e.node_tools_json IS NULL OR e.node_tools_json::jsonb @> '["delegate_agent"]'::jsonb)
                    AND e.business_identity=
                """ + GraphRunPersistence.IDENTITY + ")",
                Map.of("tenant", child.binding().tenantCode(), "child", child.binding().runId()),
                Boolean.class));
    }

    /** Recheck publication, effective node scope, input contract and model on every delivery. */
    private Target target(Root root, String expert, MapSqlParameterSource key) {
        var version = root.policy().expert(expert).versionId();
        var parent = root.run().binding();
        key.addValue("version", version).addValue("parentVersion", parent.agentVersionId())
                .addValue("artifact", parent.graphArtifactDigest())
                .addValue("nodeTools", root.run().nodeToolSetJson());
        var rows = jdbc.query("""
                SELECT v.timeout_seconds,v.tool_set_json::text AS tools,t.max_model_calls,t.max_tool_calls
                FROM agent_definition_version v
                JOIN agent_definition a ON a.tenant_code=v.tenant_code AND a.id=v.definition_id
                JOIN agent_version_runtime t ON t.tenant_code=v.tenant_code AND t.agent_version_id=v.id
                JOIN agent_definition_version p ON p.tenant_code=v.tenant_code AND p.id=:parentVersion
                WHERE v.tenant_code=:tenant AND v.id=:version AND v.id<>p.id AND a.enabled=1
                  AND v.status='PUBLISHED' AND v.execution_mode='PLATFORM_AGENT'
                  AND t.backend='LANGGRAPH' AND t.state_schema_version=2 AND t.artifact_digest=:artifact
                  AND p.definition_id<>v.definition_id AND p.provider_id=v.provider_id
                  AND p.model_name=v.model_name AND trim(v.model_name)<>''
                  AND NULLIF(trim(p.input_schema),'')::jsonb IS NOT DISTINCT FROM NULLIF(trim(v.input_schema),'')::jsonb
                  AND v.tool_policy_json->'delegation' IS NULL
                  AND (v.tool_set_json='[]'::jsonb OR (
                       v.tool_set_json='["knowledge_search"]'::jsonb
                       AND v.retrieval_profile_version_id=p.retrieval_profile_version_id
                       AND p.tool_set_json @> v.tool_set_json
                       AND p.tool_policy_json->'required_tools' @> v.tool_set_json
                       AND COALESCE(CAST(:nodeTools AS jsonb),p.tool_set_json) @> v.tool_set_json))
                """, key, (rs, n) -> new Target(version, rs.getInt("timeout_seconds"), rs.getString("tools"),
                        rs.getInt("max_model_calls"), rs.getInt("max_tool_calls")));
        check(rows.size() == 1);
        return rows.getFirst();
    }

    private List<Child> children(MapSqlParameterSource key) {
        return jdbc.query("""
                SELECT e.*,r.agent_version_id,r.deadline_at,r.delegation_expert,r.delegation_operation,
                       r.delegation_digest,r.status,r.error_code,r.result_status,
                       r.output_snapshot_json->>'content' AS content,
                       d.completion_status='COMMITTED' AS completed,s.outcome='COMMITTED' AS stopped,
                       EXISTS (SELECT 1 FROM agent_graph_call_permit l WHERE l.tenant_code=r.tenant_code
                           AND l.run_id=r.id AND l.state<>'RELEASED') AS uncertain,
                       r.execution_backend='LANGGRAPH' AND r.trigger_type='DELEGATED'
                       AND r.requested_by=e.principal_id AND e.principal_id=:principal
                       AND e.process_instance_id IS NULL AND e.state='ACTIVE'
                       AND e.version_tools_json::jsonb=e.node_tools_json::jsonb
                       AND e.version_tools_json::jsonb IN ('[]'::jsonb,'["knowledge_search"]'::jsonb)
                       AND e.business_identity=
                """ + GraphRunPersistence.IDENTITY + """
                       AS valid
                FROM agent_run r
                LEFT JOIN agent_graph_execution e ON e.tenant_code=r.tenant_code AND e.run_id=r.id
                LEFT JOIN agent_graph_dispatch d ON d.tenant_code=r.tenant_code AND d.run_id=r.id
                LEFT JOIN agent_graph_stop_completion s ON s.tenant_code=r.tenant_code AND s.run_id=r.id
                WHERE r.tenant_code=:tenant AND r.parent_run_id=:run ORDER BY r.id
                """, key, (rs, n) -> {
            check(rs.getBoolean("valid"));
            var run = executions.authority(rs);
            check(run.binding().stateSchemaVersion() == 2
                    && run.binding().graphArtifactDigest().equals(key.getValue("artifact")));
            return new Child(run, rs.getString("delegation_expert"), rs.getString("delegation_operation"),
                    rs.getString("delegation_digest"), rs.getString("status"), rs.getString("error_code"),
                    rs.getString("result_status"), rs.getString("content"),
                    rs.getBoolean("completed"), rs.getBoolean("stopped"), rs.getBoolean("uncertain"));
        });
    }

    private Outcome outcome(Child child) {
        long id = child.run().binding().runId();
        if (List.of("QUEUED", "RUNNING", "PAUSED").contains(child.status())) {
            return new Outcome(id, child.expert(), "WAITING", null);
        }
        if (child.uncertain()) {
            throw new GraphGatewayException(TOOL_OUTCOME_UNKNOWN);
        }
        check(child.completed() || child.stopped());
        if ("SUCCEEDED".equals(child.status())) {
            check(child.completed() && !child.stopped() && "SUCCESS".equals(child.result())
                    && child.content() != null && child.content().length() <= AgentTool.MAX_OUTPUT_CHARS);
            var content = codec.read(child.content().getBytes(StandardCharsets.UTF_8), JsonNode.class);
            check(content.isObject() && !content.isEmpty());
            if ("NOT_APPLICABLE".equals(content.path("delegationStatus").textValue())) {
                return new Outcome(id, child.expert(), "NOT_APPLICABLE", null);
            }
            return new Outcome(id, child.expert(), child.status(), child.content());
        }
        // Cancellation, a revoked permission and uncertain outcomes must not become invitations
        // to try another expert. Only settled failures may reach the parent's replanning step.
        check("TIMED_OUT".equals(child.status()) || "FAILED".equals(child.status()));
        String reason = Objects.toString(child.error(), "");
        check(!reason.contains("DENIED") && !reason.contains("REVOKED") && !reason.contains("UNKNOWN")
                && !reason.contains("NOT_AUTHORIZED") && !reason.contains("NOT_BOUND")
                && !reason.contains("POLICY_INVALID") && !reason.contains("CANCELLED"));
        return new Outcome(id, child.expert(), child.status(), null);
    }

    private static MapSqlParameterSource key(ResultAccessContext context) {
        return new MapSqlParameterSource("tenant", context.tenantCode()).addValue("run", context.runId())
                .addValue("principal", context.principalId());
    }

    private static ResultAccessContext context(AuthorizedRun run) {
        var binding = run.binding();
        return new ResultAccessContext(binding.tenantCode(), binding.agentVersionId(), run.principalId(),
                run.versionToolSetJson(), run.nodeToolSetJson(), binding.runId());
    }

    private static void check(boolean valid) {
        if (!valid) {
            throw new GraphGatewayException(AUTHORITY_DENIED);
        }
    }

    private record Root(AuthorizedRun run, GraphDelegationPolicy policy) {}
    private record Target(long version, int timeout, String tools, int modelBudget, int toolBudget) {}
    private record Child(AuthorizedRun run, String expert, String operation, String digest,
                         String status, String error, String result, String content, boolean completed,
                         boolean stopped, boolean uncertain) {}
}
