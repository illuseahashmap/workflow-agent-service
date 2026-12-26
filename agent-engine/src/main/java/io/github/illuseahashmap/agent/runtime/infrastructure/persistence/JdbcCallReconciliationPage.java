package io.github.illuseahashmap.agent.runtime.infrastructure.persistence;

import io.github.illuseahashmap.workflow.shared.exception.BusinessException;
import io.github.illuseahashmap.workflow.shared.exception.ErrorCode;
import io.github.illuseahashmap.workflow.shared.response.PageResult;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import java.time.OffsetDateTime;
import java.util.Set;

/** Operations view. Never return request content, credentials or raw evidence. */
public final class JdbcCallReconciliationPage {
    private JdbcCallReconciliationPage() {}

    public record Row(
            String token, String tenantCode, String runId, String rootRunId, String operationId,
            long generation, String state, String status, OffsetDateTime claimedAt,
            String resourceKey, String providerId, String clientRequestId, String bodySha256,
            String attemptId, String keyId, String evidenceId, String outcome, Long inputTokens,
            Long outputTokens, String operatorId, OffsetDateTime recordedAt, String disputeReason) {}

    private static final Set<String> STATUSES =
            Set.of("WAITING_TERMINAL", "PENDING", "SETTLED", "LEGACY", "DISPUTED");
    private static final String BASE = """
            SELECT p.token,p.tenant_code,p.run_id,root.id AS root_id,p.operation_id,p.generation,p.state,
                   p.claimed_at,w.resource_key,w.provider_id,w.client_request_id,w.body_sha256,w.attempt_id,
                   x.key_id,x.evidence_id,x.outcome,x.input_tokens,x.output_tokens,x.operator_id,x.recorded_at,q.reason,
                   CASE WHEN q.reason IS NOT NULL THEN 'DISPUTED'
                        WHEN x.token IS NOT NULL THEN 'SETTLED'
                        WHEN w.token IS NULL THEN 'LEGACY'
                        WHEN root.parent_run_id IS NULL AND root.id IS NOT NULL
                            AND r.status IN ('SUCCEEDED','FAILED','CANCELLED','TIMED_OUT')
                            AND root.status IN ('SUCCEEDED','FAILED','CANCELLED','TIMED_OUT') THEN 'PENDING'
                        ELSE 'WAITING_TERMINAL' END AS status
            FROM (
                SELECT token FROM agent_graph_call_permit
                 WHERE tenant_code=:tenant AND state<>'RELEASED' AND state='QUARANTINED'
                UNION SELECT token FROM agent_graph_call_receipt
                UNION SELECT token FROM agent_graph_call_dispute
            ) candidates
            JOIN agent_graph_call_permit p ON p.token=candidates.token AND p.tenant_code=:tenant
            JOIN agent_run r ON r.tenant_code=p.tenant_code AND r.id=p.run_id
            LEFT JOIN agent_run root ON root.tenant_code=r.tenant_code AND root.id=COALESCE(r.parent_run_id,r.id)
            LEFT JOIN agent_graph_call_wire w ON w.token=p.token
            LEFT JOIN agent_graph_call_receipt x ON x.token=p.token
            LEFT JOIN LATERAL (
                SELECT reason FROM agent_graph_call_dispute
                WHERE token=p.token ORDER BY recorded_at DESC,reason LIMIT 1
            ) q ON true
            WHERE (p.state='QUARANTINED' OR x.token IS NOT NULL OR q.reason IS NOT NULL)
            """;

    static PageResult<Row> read(NamedParameterJdbcTemplate jdbc, String tenantCode, String runId,
            String status, int pageNum, int pageSize) {
        if (tenantCode == null || tenantCode.isBlank() || tenantCode.length() > 64
                || pageNum < 1 || pageSize < 1 || pageSize > 100
                || (status != null && !STATUSES.contains(status))) {
            throw invalid();
        }
        var params = new MapSqlParameterSource("tenant", tenantCode)
                .addValue("limit", pageSize).addValue("offset", (pageNum - 1L) * pageSize);
        String query = BASE;
        if (runId != null) {
            try {
                if (!runId.matches("[1-9][0-9]{0,18}")) {
                    throw invalid();
                }
                params.addValue("run", Long.parseLong(runId));
            } catch (NumberFormatException invalidId) {
                throw invalid();
            }
            query += " AND (p.run_id=:run OR root.id=:run)";
        }
        String rows = " FROM (" + query + ") cases";
        if (status != null) {
            params.addValue("status", status);
            rows += " WHERE status=:status";
        }
        long total = jdbc.queryForObject("SELECT count(*)" + rows, params, Long.class);
        var records = jdbc.query("SELECT *" + rows + " ORDER BY claimed_at DESC,token LIMIT :limit OFFSET :offset",
                params, (rs, n) -> new Row(
                        rs.getString("token"), rs.getString("tenant_code"), rs.getString("run_id"),
                        rs.getString("root_id"), rs.getString("operation_id"), rs.getLong("generation"),
                        rs.getString("state"), rs.getString("status"), rs.getObject("claimed_at", OffsetDateTime.class),
                        rs.getString("resource_key"), rs.getString("provider_id"), rs.getString("client_request_id"),
                        rs.getString("body_sha256"), rs.getString("attempt_id"), rs.getString("key_id"),
                        rs.getString("evidence_id"), rs.getString("outcome"), rs.getObject("input_tokens", Long.class),
                        rs.getObject("output_tokens", Long.class), rs.getString("operator_id"),
                        rs.getObject("recorded_at", OffsetDateTime.class), rs.getString("reason")));
        return new PageResult<>(total, pageNum, pageSize, records);
    }

    private static BusinessException invalid() {
        return new BusinessException(ErrorCode.BAD_REQUEST, "Invalid reconciliation filter");
    }
}
