package io.github.illuseahashmap.agent.runtime.infrastructure.persistence;

import io.github.illuseahashmap.agent.runtime.infrastructure.persistence.GraphReceiptTrust.Receipt;
import io.github.illuseahashmap.workflow.shared.exception.BusinessException;
import io.github.illuseahashmap.workflow.shared.exception.ErrorCode;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Types;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/** Terminal accounting only. This path never publishes a response or changes workflow state. */
final class JdbcTrustedCallReceipts {
    private final NamedParameterJdbcTemplate jdbc;
    private final GraphReceiptTrust trust;
    private final TransactionTemplate transaction;

    JdbcTrustedCallReceipts(NamedParameterJdbcTemplate jdbc, GraphReceiptTrust trust) {
        this.jdbc = jdbc;
        this.trust = trust;
        transaction = new TransactionTemplate(new DataSourceTransactionManager(
                Objects.requireNonNull(jdbc.getJdbcTemplate().getDataSource())));
        transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        transaction.setTimeout(5);
    }

    String settle(UUID token, byte[] file, String operator) {
        if (token == null || operator == null || operator.isBlank() || operator.length() > 128) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "Invalid reconciliation identity");
        }
        // Signature verification is local and outside the global capacity lock.
        Receipt proof = trust.verify(file);
        String result = transaction.execute(status -> record(token, proof, operator));
        // A verified conflict is itself evidence. Commit it before returning an HTTP error.
        if ("DISPUTED".equals(result)) {
            throw conflict("Conflicting external call evidence recorded");
        }
        return Objects.requireNonNull(result);
    }

    private String record(UUID token, Receipt proof, String operator) {
        GraphCapacityLock.lock(jdbc);
        var params = new MapSqlParameterSource("token", token)
                .addValue("client", proof.clientRequestId()).addValue("resource", proof.resource())
                .addValue("provider", proof.provider()).addValue("audience", proof.audience())
                .addValue("body", proof.bodySha256()).addValue("source", proof.keyId())
                .addValue("evidence", proof.evidenceId()).addValue("digest", proof.digest())
                .addValue("outcome", proof.outcome()).addValue("payload", proof.payload())
                .addValue("signature", proof.signature()).addValue("actor", operator)
                .addValue("input", proof.inputTokens(), Types.BIGINT).addValue("output", proof.outputTokens(), Types.BIGINT);

        var rows = jdbc.queryForList("""
                SELECT p.state,r.status AS run_state,root.status AS root_state,
                       floor(extract(epoch FROM w.registered_at)*1000)::bigint AS registered_ms,
                       x.receipt_sha256,x.outcome AS signed_outcome,x.input_tokens AS signed_input,
                       x.output_tokens AS signed_output,l.outcome AS local_outcome,
                       u.input_tokens,u.output_tokens,
                       EXISTS(SELECT 1 FROM agent_graph_call_dispute q WHERE q.token=p.token) AS disputed
                  FROM agent_graph_call_permit p
                  JOIN agent_graph_call_wire w USING(token)
                  JOIN agent_graph_call_dispatch d ON d.token=p.token AND d.tenant_code=p.tenant_code
                        AND d.run_id=p.run_id AND d.budget_call_attempt=w.attempt_id
                  JOIN agent_graph_budget_call c ON c.call_attempt_id=w.attempt_id AND c.tenant_code=p.tenant_code
                        AND c.run_id=p.run_id AND c.operation_id=p.operation_id AND c.generation=p.generation
                  JOIN agent_graph_budget_operation b ON b.tenant_code=c.tenant_code AND b.run_id=c.run_id
                        AND b.operation_id=c.operation_id AND b.kind='MODEL' AND b.request_digest=p.request_digest
                  JOIN agent_run r ON r.tenant_code=p.tenant_code AND r.id=p.run_id
                  JOIN agent_run root ON root.tenant_code=r.tenant_code AND root.id=COALESCE(r.parent_run_id,r.id)
                        AND root.parent_run_id IS NULL
                  JOIN agent_graph_call_allocation a ON a.token=p.token AND a.resource_key=w.resource_key
                  LEFT JOIN agent_graph_call_receipt x ON x.token=p.token
                  LEFT JOIN agent_graph_call_local l ON l.token=p.token
                  LEFT JOIN agent_graph_budget_usage u ON u.tenant_code=p.tenant_code
                        AND u.run_id=p.run_id AND u.call_attempt_id=w.attempt_id
                 WHERE p.token=:token AND p.tracking_version=1 AND w.client_request_id=:client
                   AND w.resource_key=:resource AND w.provider_id=:provider AND w.audience=:audience
                   AND w.body_sha256=:body AND 1=(SELECT count(*) FROM agent_graph_call_allocation WHERE token=p.token)
                 FOR UPDATE OF p
                """, params);
        if (rows.size() != 1) {
            throw conflict("Receipt does not identify this dispatch");
        }
        var row = rows.getFirst();
        if (((Number) row.get("registered_ms")).longValue() > proof.observedAtMs()) {
            throw conflict("Evidence precedes registration");
        }
        if (!terminal(row.get("run_state")) || !terminal(row.get("root_state"))) {
            throw conflict("Both the run and its root must be terminal");
        }
        if (Boolean.TRUE.equals(row.get("disputed"))) {
            throw conflict("Dispute requires independent review");
        }
        if (proof.digest().equals(row.get("receipt_sha256"))) {
            return "DUPLICATE";
        }
        if (differs(row, "signed_outcome", proof.outcome()) || differs(row, "local_outcome", proof.outcome())) {
            return dispute(params, "OUTCOME_CONFLICT");
        }
        if (differs(row, "input_tokens", proof.inputTokens()) || differs(row, "output_tokens", proof.outputTokens())
                || differs(row, "signed_input", proof.inputTokens()) || differs(row, "signed_output", proof.outputTokens())) {
            return dispute(params, "USAGE_CONFLICT");
        }
        if (!"QUARANTINED".equals(row.get("state")) || row.get("local_outcome") != null || row.get("receipt_sha256") != null) {
            throw conflict("Physical attempt already resolved");
        }
        if (Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM agent_graph_call_receipt WHERE key_id=:source AND evidence_id=:evidence)
                    OR EXISTS(SELECT 1 FROM agent_graph_call_dispute_evidence
                              WHERE key_id=:source AND evidence_id=:evidence)
                """, params, Boolean.class))) {
            return dispute(params, "REUSED_EVIDENCE_ID");
        }
        jdbc.update("""
                INSERT INTO agent_graph_call_receipt(token,key_id,evidence_id,receipt_sha256,outcome,
                    input_tokens,output_tokens,payload,signature,operator_id)
                VALUES(:token,:source,:evidence,:digest,:outcome,:input,:output,:payload,:signature,:actor)
                """, params);
        if (proof.inputTokens() != null && row.get("input_tokens") == null) {
            jdbc.update("""
                    INSERT INTO agent_graph_budget_usage(tenant_code,run_id,call_attempt_id,input_tokens,output_tokens)
                    SELECT tenant_code,run_id,budget_call_attempt,:input,:output
                    FROM agent_graph_call_dispatch WHERE token=:token
                    """, params);
        }
        if (jdbc.update("""
                UPDATE agent_graph_call_permit SET state='RELEASED',resolution='signed-terminal',settled_at=clock_timestamp()
                 WHERE token=:token AND state='QUARANTINED'
                """, params) != 1) {
            throw conflict("Physical call changed during reconciliation");
        }
        return "SETTLED";
    }

    private String dispute(MapSqlParameterSource params, String reason) {
        jdbc.update("""
                INSERT INTO agent_graph_call_dispute(token,reason,detail_sha256)
                VALUES(:token,:reason,:digest) ON CONFLICT DO NOTHING
                """, params.addValue("reason", reason));
        jdbc.update("""
                INSERT INTO agent_graph_call_dispute_evidence(token,receipt_sha256,payload,signature,operator_id,key_id,evidence_id)
                VALUES(:token,:digest,:payload,:signature,:actor,:source,:evidence) ON CONFLICT DO NOTHING
                """, params);
        return "DISPUTED";
    }

    private static boolean differs(Map<String, Object> row, String name, Object reported) {
        return reported != null && row.get(name) != null && !reported.equals(row.get(name));
    }

    private static boolean terminal(Object status) {
        return status instanceof String s && switch (s) {
            case "SUCCEEDED", "FAILED", "TIMED_OUT", "CANCELLED" -> true;
            default -> false;
        };
    }

    private static BusinessException conflict(String message) {
        return new BusinessException(ErrorCode.CONFLICT, message);
    }
}
