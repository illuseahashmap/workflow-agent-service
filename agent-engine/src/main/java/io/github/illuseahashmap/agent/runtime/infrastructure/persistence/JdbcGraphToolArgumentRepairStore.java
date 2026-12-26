package io.github.illuseahashmap.agent.runtime.infrastructure.persistence;

import static io.github.illuseahashmap.agent.runtime.application.graph.GraphGatewayContract.require;

import io.github.illuseahashmap.agent.provider.application.port.ModelProviderResponse;
import io.github.illuseahashmap.agent.runtime.application.graph.GraphGatewayCodec;
import io.github.illuseahashmap.agent.runtime.application.graph.GraphGatewayContract.Invocation;
import io.github.illuseahashmap.agent.runtime.application.graph.GraphToolArgumentRepair;
import io.github.illuseahashmap.agent.runtime.application.port.GraphRunAuthorityPort.AuthorizedRun;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import java.nio.charset.StandardCharsets;
import java.util.List;

/** Shares the single immutable Run correction grant; callers hold the current Run lock. */
final class JdbcGraphToolArgumentRepairStore {
    private final NamedParameterJdbcTemplate jdbc;
    private final GraphGatewayCodec codec;

    JdbcGraphToolArgumentRepairStore(NamedParameterJdbcTemplate jdbc, GraphGatewayCodec codec) {
        this.jdbc = jdbc;
        this.codec = codec;
    }

    private MapSqlParameterSource key(AuthorizedRun run) {
        return new MapSqlParameterSource("tenant", run.binding().tenantCode())
                .addValue("run", run.binding().runId());
    }

    boolean offer(AuthorizedRun run, Invocation request) {
        require("MODEL".equals(request.kind()));
        var p = key(run).addValue("trigger", request.operationId())
                .addValue("digest", codec.fingerprint(request));
        var grants = jdbc.query(
                "SELECT operation_id,trigger_operation_id,trigger_digest FROM agent_graph_correction"
                        + " WHERE tenant_code=:tenant AND run_id=:run", p,
                (rs, n) -> List.of(rs.getString(1), rs.getString(2), rs.getString(3)));
        if (!grants.isEmpty()) {
            var grant = grants.getFirst();
            return grant.get(0).startsWith(GraphToolArgumentRepair.PREFIX)
                    && grant.get(1).equals(request.operationId())
                    && grant.get(2).equals(codec.fingerprint(request));
        }
        if (request.operationId().startsWith(GraphToolArgumentRepair.PREFIX)) {
            return false;
        }
        var source = jdbc.query(
                "SELECT ordinal,response_json FROM agent_graph_v2_model_call"
                        + " WHERE tenant_code=:tenant AND run_id=:run AND operation_id=:trigger"
                        + " AND request_digest=:digest AND response_json IS NOT NULL AND receipt_json IS NULL", p,
                (rs, n) -> new Source(rs.getInt(1), read(rs.getString(2))));
        require(source.size() == 1);
        var envelope = GraphToolArgumentRepair.envelope(source.getFirst().response());
        int tools = "TOOL_CALLS".equals(envelope.path("action").asText())
                ? envelope.path("tools").size() : 1;
        boolean verify = Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT jsonb_exists(output_schema::jsonb, 'x-graph-verification')"
                        + " FROM agent_definition_version WHERE tenant_code=:tenant AND id=:version",
                p.addValue("version", run.binding().agentVersionId()), Boolean.class));
        if (!new JdbcGraphCorrectionStore(jdbc, codec).hasBudget(run, verify ? 3 : 2, tools)) {
            return false;
        }
        jdbc.update(
                "INSERT INTO agent_graph_correction(tenant_code,run_id,operation_id,trigger_operation_id,trigger_digest,source_ordinal,reason)"
                        + " VALUES(:tenant,:run,:repair,:trigger,:digest,:ordinal,'FORMAT_INVALID')",
                p.addValue("repair", GraphToolArgumentRepair.PREFIX
                                + codec.fingerprint(List.of(codec.fingerprint(run.binding()), codec.fingerprint(request))))
                        .addValue("ordinal", source.getFirst().ordinal()));
        return true;
    }

    GraphToolArgumentRepair.Context context(AuthorizedRun run, Invocation request) {
        if (!request.operationId().startsWith(GraphToolArgumentRepair.PREFIX)) {
            return null;
        }
        require("MODEL".equals(request.kind()));
        var rows = jdbc.query(
                "SELECT m.response_json FROM agent_graph_correction c JOIN agent_graph_v2_model_call m"
                        + " ON m.tenant_code=c.tenant_code AND m.run_id=c.run_id AND m.ordinal=c.source_ordinal"
                        + " WHERE c.tenant_code=:tenant AND c.run_id=:run AND c.operation_id=:op AND c.reason='FORMAT_INVALID'",
                key(run).addValue("op", request.operationId()),
                (rs, n) -> new GraphToolArgumentRepair.Context(read(rs.getString(1))));
        require(rows.size() == 1);
        return rows.getFirst();
    }

    boolean skippedSource(AuthorizedRun run, int ordinal) {
        return jdbc.queryForObject(
                "SELECT count(*) FROM agent_graph_correction WHERE tenant_code=:tenant AND run_id=:run"
                        + " AND source_ordinal=:ordinal AND operation_id LIKE 'tool:repair:%' AND reason='FORMAT_INVALID'",
                key(run).addValue("ordinal", ordinal), Integer.class) == 1;
    }

    private ModelProviderResponse read(String value) {
        return codec.read(value.getBytes(StandardCharsets.UTF_8), ModelProviderResponse.class);
    }

    private record Source(int ordinal, ModelProviderResponse response) {}
}
