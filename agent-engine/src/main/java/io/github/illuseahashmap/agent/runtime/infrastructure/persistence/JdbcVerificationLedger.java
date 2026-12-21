package io.github.illuseahashmap.agent.runtime.infrastructure.persistence;

import io.github.illuseahashmap.agent.runtime.application.graph.EvidenceVerification;
import io.github.illuseahashmap.agent.runtime.application.port.GraphRunAuthorityPort.AuthorizedRun;
import io.github.illuseahashmap.agent.runtime.application.port.VerificationLedger;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

public record JdbcVerificationLedger(
        NamedParameterJdbcTemplate jdbc, JdbcGraphExecutionStore executions)
        implements VerificationLedger {
    private MapSqlParameterSource key(AuthorizedRun run) {
        return new MapSqlParameterSource("tenant", run.binding().tenantCode())
                .addValue("run", run.binding().runId());
    }

    public String lookup(AuthorizedRun run, String candidate, String digest) {
        var rows =
                jdbc.query(
                        """
                        SELECT a.input_digest,v.reason,
                            (a.generation=:generation AND a.created_at > clock_timestamp()-interval '120 seconds') AS inflight FROM agent_graph_verification_attempt a
                        LEFT JOIN agent_graph_verification_verdict v USING(tenant_code,run_id,call_attempt_id)
                        WHERE a.tenant_code=:tenant AND a.run_id=:run AND a.candidate_ref=:candidate
                        """,
                        key(run).addValue("candidate", candidate)
                                .addValue("generation", run.generation()),
                        (rs, n) -> {
                            if (!digest.equals(rs.getString(1))) {
                                return "VERIFICATION_MISMATCH";
                            }
                            if (rs.getString(2) != null) {
                                return rs.getString(2);
                            }
                            return rs.getBoolean(3)
                                    ? "VERIFICATION_IN_FLIGHT"
                                    : EvidenceVerification.UNKNOWN;
                        });
        return rows.isEmpty() ? null : rows.getFirst();
    }

    public boolean claim(
            AuthorizedRun run, String candidate, String digest, String model, String call) {
        return executions.withCurrentRun(
                run,
                () ->
                        jdbc.update(
                                        """
                                        INSERT INTO agent_graph_verification_attempt
                                        (tenant_code,run_id,candidate_ref,operation_id,input_digest,model,generation,call_attempt_id)
                                        VALUES(:tenant,:run,:candidate,:op,:digest,:model,:generation,CAST(:call AS uuid))
                                        ON CONFLICT DO NOTHING
                                        """,
                                        key(run).addValue("candidate", candidate)
                                                .addValue("digest", digest)
                                                .addValue("model", model)
                                                .addValue(
                                                        "op", EvidenceVerification.PREFIX + digest)
                                                .addValue("generation", run.generation())
                                                .addValue("call", call))
                                == 1);
    }

    public void finish(
            AuthorizedRun run, String call, String reason, String responseDigest, String result) {
        executions.withCurrentRun(
                run,
                () ->
                        jdbc.update(
                                """
                                INSERT INTO agent_graph_verification_verdict
                                (tenant_code,run_id,call_attempt_id,reason,response_digest,result_json)
                                VALUES(:tenant,:run,CAST(:call AS uuid),:reason,:digest,:result)
                                """,
                                key(run).addValue("call", call)
                                        .addValue("reason", reason)
                                        .addValue("digest", responseDigest)
                                        .addValue("result", result)));
    }
}
