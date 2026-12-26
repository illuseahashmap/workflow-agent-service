package io.github.illuseahashmap.agent.runtime.infrastructure.persistence;

import static io.github.illuseahashmap.agent.runtime.application.graph.GraphGatewayContract.require;

import io.github.illuseahashmap.agent.runtime.application.graph.GraphGatewayCodec;
import io.github.illuseahashmap.agent.runtime.application.port.GraphRunAuthorityPort.AuthorizedRun;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Physical observations share the same capacity lock and attempt fence as receipt imports. */
final class JdbcGraphWireFacts {
    private JdbcGraphWireFacts() {}

    /** Caller owns the capacity, Run and permit locks, in that order. */
    static UUID bind(
            NamedParameterJdbcTemplate jdbc,
            UUID token,
            AuthorizedRun run,
            UUID attempt,
            long provider,
            String digest,
            String audience) {
        UUID requestId = UUID.randomUUID();
        var params = new MapSqlParameterSource("token", token)
                .addValue("request", requestId)
                .addValue("attempt", attempt)
                .addValue("tenant", run.binding().tenantCode())
                .addValue("run", run.binding().runId())
                .addValue("version", run.binding().agentVersionId())
                .addValue("provider", provider)
                .addValue("body", digest)
                .addValue("audience", audience);
        // Bind the original allocation. A caller-supplied or subsequently rebound account cannot
        // serve as the proof of which shared Provider actually owned this physical request.
        require(jdbc.update("""
                INSERT INTO agent_graph_call_wire(token,client_request_id,attempt_id,resource_key,
                                                  provider_id,body_sha256,audience)
                SELECT d.token,:request,d.budget_call_attempt,a.resource_key,v.provider_id,:body,:audience
                FROM agent_graph_call_dispatch d
                JOIN agent_graph_call_allocation a USING(token)
                JOIN agent_definition_version v ON v.tenant_code=d.tenant_code AND v.id=:version
                     AND v.status='PUBLISHED' AND v.provider_id=:provider
                JOIN agent_provider p ON p.tenant_code=v.tenant_code AND p.id=v.provider_id AND p.enabled=1
                JOIN agent_graph_resource_binding b ON b.tenant_code=v.tenant_code AND b.kind='PROVIDER'
                     AND b.target_id=v.provider_id::text AND b.resource_key=a.resource_key
                WHERE d.token=:token AND d.tenant_code=:tenant AND d.run_id=:run
                  AND d.budget_call_attempt=:attempt
                  AND 1=(SELECT count(*) FROM agent_graph_call_allocation x WHERE x.token=d.token)
                  AND NOT EXISTS (SELECT 1 FROM agent_graph_call_wire w WHERE w.token=d.token)
                """, params) == 1);
        return requestId;
    }

    /** Called under the permit lock, even after lease expiry or external settlement. */
    static void returned(NamedParameterJdbcTemplate jdbc, UUID token, String observed) {
        var key = new MapSqlParameterSource("token", token).addValue("outcome", observed);
        jdbc.update("""
                INSERT INTO agent_graph_call_local(token,outcome)
                SELECT token,:outcome FROM agent_graph_call_wire WHERE token=:token
                ON CONFLICT DO NOTHING
                """, key);
        boolean conflict = Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM agent_graph_call_local
                              WHERE token=:token AND outcome<>:outcome)
                    OR EXISTS(SELECT 1 FROM agent_graph_call_receipt
                              WHERE token=:token AND outcome<>:outcome)
                """, key, Boolean.class));
        if (conflict) {
            dispute(jdbc, token, "LATE_OUTCOME_CONFLICT", observed);
        }
    }

    /** May run after fencing. Preserve disagreements rather than overwriting the accepted bill. */
    static void usage(NamedParameterJdbcTemplate jdbc, AuthorizedRun run, UUID attempt,
            long input, long output) {
        var key = new MapSqlParameterSource("tenant", run.binding().tenantCode())
                .addValue("run", run.binding().runId())
                .addValue("generation", run.generation())
                .addValue("id", attempt)
                .addValue("input", input)
                .addValue("output", output);
        // Read only the immutable attempt mapping before the global lock. No row lock is
        // taken here. A bound response is never available before its mapping commits.
        List<UUID> wires = jdbc.query("""
                SELECT token FROM agent_graph_call_wire WHERE attempt_id=:id
                """, key, (rs, n) -> rs.getObject(1, UUID.class));
        if (wires.isEmpty()) {
            // V1 has no settlement; unbound v2, tool and historic accounting retain V71 semantics.
            insertUsage(jdbc, key);
            return;
        }
        GraphCapacityLock.lock(jdbc);
        UUID token = wires.getFirst();
        key.addValue("token", token);
        require(jdbc.query("""
                SELECT p.token FROM agent_graph_call_permit p JOIN agent_graph_call_wire w USING(token)
                WHERE p.token=:token AND p.tenant_code=:tenant AND p.run_id=:run
                  AND p.generation=:generation AND w.attempt_id=:id
                FOR UPDATE OF p
                """, key, (rs, n) -> rs.getObject(1, UUID.class)).size() == 1);
        jdbc.update("""
                INSERT INTO agent_graph_call_local_usage(token,input_tokens,output_tokens)
                VALUES(:token,:input,:output) ON CONFLICT DO NOTHING
                """, key);
        boolean conflict = Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM agent_graph_budget_usage
                                WHERE tenant_code=:tenant AND run_id=:run AND call_attempt_id=:id
                                  AND (input_tokens<>:input OR output_tokens<>:output))
                    OR EXISTS(SELECT 1 FROM agent_graph_call_receipt
                                WHERE token=:token AND input_tokens IS NOT NULL
                                  AND (input_tokens<>:input OR output_tokens<>:output))
                """, key, Boolean.class));
        if (conflict) {
            dispute(jdbc, token, "USAGE_CONFLICT", input + ":" + output);
            return;
        }
        if (!Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM agent_graph_call_dispute WHERE token=:token)
                """, key, Boolean.class))) {
            insertUsage(jdbc, key);
        }
    }

    private static void insertUsage(NamedParameterJdbcTemplate jdbc, MapSqlParameterSource key) {
        jdbc.update("""
                INSERT INTO agent_graph_budget_usage(tenant_code,run_id,call_attempt_id,input_tokens,output_tokens)
                VALUES(:tenant,:run,:id,:input,:output) ON CONFLICT DO NOTHING
                """, key);
    }

    private static void dispute(
            NamedParameterJdbcTemplate jdbc, UUID token, String reason, String detail) {
        jdbc.update("""
                INSERT INTO agent_graph_call_dispute(token,reason,detail_sha256)
                VALUES(:token,:reason,:hash) ON CONFLICT DO NOTHING
                """, Map.of("token", token, "reason", reason, "hash",
                        GraphGatewayCodec.sha256(token + ":" + reason + ":" + detail)));
    }
}
