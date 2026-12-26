package io.github.illuseahashmap.agent.runtime.infrastructure.persistence;

import io.github.illuseahashmap.agent.runtime.application.graph.GraphGatewayCodec;
import io.github.illuseahashmap.workflow.shared.exception.BusinessException;
import io.github.illuseahashmap.workflow.shared.exception.ErrorCode;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Types;
import java.util.Map;
import java.util.Objects;

@Repository
public class JdbcAgentRuntimeBindingStore
        implements io.github.illuseahashmap.agent.runtime.application.port.AgentRuntimeBinding {
    private final NamedParameterJdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final boolean enabled;
    private final String artifact;
    private final JdbcGraphExecutionStore executions;

    public JdbcAgentRuntimeBindingStore(NamedParameterJdbcTemplate jdbc, boolean enabled, String artifact) {
        this(jdbc, enabled, artifact, null);
    }

    @Autowired
    public JdbcAgentRuntimeBindingStore(
            NamedParameterJdbcTemplate jdbc,
            @Value("${workflow.agent.graph.enabled:false}") boolean enabled,
            @Value("${workflow.agent.graph.artifact-digest:}") String artifact,
            GraphFamilyPrices prices) {
        this.jdbc = jdbc;
        this.enabled = enabled;
        this.artifact = artifact;
        this.tx =
                new TransactionTemplate(
                        new DataSourceTransactionManager(
                                Objects.requireNonNull(jdbc.getJdbcTemplate().getDataSource())));
        this.executions = prices == null
                ? new JdbcGraphExecutionStore(jdbc, new GraphGatewayCodec())
                : new JdbcGraphExecutionStore(jdbc, new GraphGatewayCodec(), prices);
    }

    public Configuration read(String tenant, long version) {
        requireVersion(tenant, version, false);
        var rows =
                jdbc.query(
                        "SELECT * FROM agent_version_runtime WHERE tenant_code=:tenant AND"
                                + " agent_version_id=:version",
                        Map.of("tenant", tenant, "version", version),
                        (rs, n) ->
                                new Configuration(
                                        rs.getString("backend"),
                                        rs.getString("artifact_digest"),
                                        rs.getInt("state_schema_version"),
                                        rs.getInt("max_model_calls"),
                                        rs.getInt("max_tool_calls"),
                                        rs.getObject("max_group_tokens") == null ? null
                                                : new FamilyBudget(true, rs.getLong("max_group_tokens"),
                                                        rs.getLong("max_group_cost_micros"))));
        return rows.isEmpty() ? Configuration.nativeRuntime() : rows.getFirst();
    }

    public Configuration configure(String tenant, long version, Configuration value, String actor) {
        value.validate();
        return tx.execute(
                s -> {
                    String status = requireVersion(tenant, version, true);
                    if (!"DRAFT".equals(status)) {
                        throw new BusinessException(
                                ErrorCode.CONFLICT,
                                "Create a new draft to change execution backend");
                    }
                    // Resolve omissions after locking the draft, so a stale client cannot clear a limit.
                    var budget = value.familyBudget() != null
                            ? value.familyBudget() : read(tenant, version).familyBudget();
                    var effective = value.withFamilyBudget(budget != null && budget.enabled() ? budget : null);
                    effective.validate();
                    if ("LANGGRAPH".equals(value.backend())) {
                        requireAvailable(value);
                        requireMemoryArtifact(tenant, version, value);
                    }
                    var params =
                            new MapSqlParameterSource("tenant", tenant)
                                    .addValue("version", version)
                                    .addValue("backend", value.backend())
                                    .addValue("artifact", value.artifactDigest())
                                    .addValue("schema", value.stateSchemaVersion())
                                    .addValue("models", value.maxModelCalls())
                                    .addValue("tools", value.maxToolCalls())
                                    .addValue("tokens", budget == null ? null : budget.maxTokens(), Types.BIGINT)
                                    .addValue("cost", budget == null ? null : budget.maxCostMicros(), Types.BIGINT);
                    jdbc.update(
                            """
                            INSERT INTO agent_version_runtime(tenant_code,agent_version_id,backend,artifact_digest,
                                state_schema_version,max_model_calls,max_tool_calls,max_group_tokens,max_group_cost_micros)
                            VALUES(:tenant,:version,:backend,:artifact,:schema,:models,:tools,:tokens,:cost)
                            ON CONFLICT(tenant_code,agent_version_id) DO UPDATE SET backend=excluded.backend,artifact_digest=excluded.artifact_digest,
                            state_schema_version=excluded.state_schema_version,max_model_calls=excluded.max_model_calls,max_tool_calls=excluded.max_tool_calls,
                            max_group_tokens=excluded.max_group_tokens,max_group_cost_micros=excluded.max_group_cost_micros
                            """,
                            params);
                    params.addValue("actor", actor)
                            .addValue(
                                    "body",
                                    new String(
                                            new GraphGatewayCodec().write(effective),
                                            java.nio.charset.StandardCharsets.UTF_8));
                    jdbc.update(
                            "INSERT INTO"
                                + " agent_version_runtime_audit(tenant_code,agent_version_id,actor,configuration)"
                                + " VALUES(:tenant,:version,:actor,CAST(:body AS jsonb))",
                            params);
                    return effective;
                });
    }

    @Override
    public void beforeSubmit(String tenant, long version) {
        var config = read(tenant, version);
        if ("LANGGRAPH".equals(config.backend())) {
            requireTransaction();
            requireAvailable(config);
            requireMemoryArtifact(tenant, version, config);
            GraphSubmissionAccess.execute(jdbc, () -> GraphCapacityLock.lock(jdbc));
        }
    }

    @Override
    public void route(String tenant, long version, long run) {
        var config = read(tenant, version);
        if ("LANGGRAPH".equals(config.backend())) {
            requireTransaction();
            requireAvailable(config);
            GraphSubmissionAccess.execute(
                    jdbc,
                    () -> {
                        executions.reserve(
                                tenant,
                                run,
                                config.artifactDigest(),
                                config.maxModelCalls(),
                                config.maxToolCalls(),
                                config.stateSchemaVersion());
                        return null;
                    });
        }
    }

    private void requireAvailable(Configuration config) {
        if (!enabled || !artifact.equals(config.artifactDigest())) {
            throw new BusinessException(
                    ErrorCode.CONFLICT, "Requested graph artifact is not available on this host");
        }
    }

    private void requireMemoryArtifact(String tenant, long version, Configuration config) {
        String schema =
                jdbc.queryForObject(
                        "SELECT output_schema FROM agent_definition_version WHERE"
                            + " tenant_code=:tenant AND id=:version",
                        Map.of("tenant", tenant, "version", version),
                        String.class);
        if (schema == null || schema.isBlank()) {
            return;
        }
        var codec = new GraphGatewayCodec();
        var node =
                codec.read(
                                schema.getBytes(java.nio.charset.StandardCharsets.UTF_8),
                                com.fasterxml.jackson.databind.JsonNode.class)
                        .get("x-graph-memory");
        if (node != null) {
            var policy =
                    codec.read(
                            codec.write(node),
                            io.github.illuseahashmap.agent.runtime.application.graph.GraphMemory
                                    .Policy.class);
            io.github.illuseahashmap.agent.runtime.application.graph.GraphMemoryDeployment
                    .requireArtifact(
                            config.artifactDigest(),
                            policy,
                            config.maxModelCalls(),
                            config.maxToolCalls());
        }
    }

    private void requireTransaction() {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Graph submission requires a business transaction");
        }
    }

    private String requireVersion(String tenant, long version, boolean lock) {
        var rows =
                jdbc.query(
                        "SELECT status FROM agent_definition_version WHERE tenant_code=:tenant AND"
                                + " id=:version"
                                + (lock ? " FOR UPDATE" : ""),
                        Map.of("tenant", tenant, "version", version),
                        (rs, n) -> rs.getString(1));
        if (rows.isEmpty()) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "Agent version does not exist");
        }
        return rows.getFirst();
    }
}
