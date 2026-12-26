-- Synthetic support cases only. Run with psql -X -q --csv -v tenant=... -v instance=... -f scripts/demo/tool-policy-report.sql
-- Read the ledger by tenant and Run. No raw outputs, prompts, receipts, names or credentials.
\set ON_ERROR_STOP on
BEGIN READ ONLY;
SET LOCAL app.system_worker = 'false';
SET LOCAL app.tenant_code = :'tenant';
SET LOCAL TIME ZONE 'UTC';

WITH runs AS (
    SELECT r.tenant_code, r.id AS run_id, r.agent_version_id, r.status,
           r.workflow_resumed_at, r.error_code,
           CASE WHEN r.status = 'SUCCEEDED'
                     AND pg_input_is_valid(r.output_snapshot_json->>'content', 'jsonb')
                THEN (r.output_snapshot_json->>'content')::jsonb->>'decision'
           END AS decision
    FROM agent_run r
    WHERE r.tenant_code = :'tenant' AND r.process_instance_id = :'instance'
      AND :'tenant' <> '' AND :'instance' <> ''
)
SELECT r.run_id, r.agent_version_id, r.status,
       CASE WHEN r.decision IN ('READY_FOR_L2', 'NEED_INFORMATION', 'REVIEW_SERVICE_SCOPE')
            THEN r.decision END AS decision,
       r.workflow_resumed_at, r.error_code, s.reason AS stop_reason,
       (SELECT count(*) FROM agent_graph_reference ref
        WHERE ref.tenant_code = r.tenant_code AND ref.run_id = r.run_id
          AND ref.kind = 'TOOL_RECEIPT' AND ref.tool_code = 'knowledge_search') AS knowledge_receipts,
       calls.model_calls, calls.tool_calls, calls.unsettled_calls, calls.input_tokens, calls.output_tokens,
       -- Preserve every attempt in chronological order. No attempt gives NULL.
       (SELECT string_agg(coalesce(v.reason, 'NO_VERDICT'), '|' ORDER BY a.created_at, a.call_attempt_id)
        FROM agent_graph_verification_attempt a
        LEFT JOIN agent_graph_verification_verdict v USING (tenant_code, run_id, call_attempt_id)
        WHERE a.tenant_code = r.tenant_code AND a.run_id = r.run_id) AS verification_reason,
       (SELECT coalesce(sum(m.physical_calls), 0) FROM agent_graph_v2_model_call m
        WHERE m.tenant_code = r.tenant_code AND m.run_id = r.run_id
          AND m.operation_id LIKE 'tool:repair:%') AS repair_attempts
FROM runs r
LEFT JOIN agent_graph_run_stop s USING (tenant_code, run_id)
CROSS JOIN LATERAL (
    -- Counts refer to call reservations, not provider billing. Tokens cover settled usage only.
    SELECT count(*) FILTER (WHERE o.kind = 'MODEL') AS model_calls,
           count(*) FILTER (WHERE o.kind = 'TOOL') AS tool_calls,
           count(*) FILTER (WHERE u.call_attempt_id IS NULL) AS unsettled_calls,
           coalesce(sum(u.input_tokens), 0) AS input_tokens,
           coalesce(sum(u.output_tokens), 0) AS output_tokens
    FROM agent_graph_budget_call c
    JOIN agent_graph_budget_operation o USING (tenant_code, run_id, operation_id)
    LEFT JOIN agent_graph_budget_usage u USING (tenant_code, run_id, call_attempt_id)
    WHERE c.tenant_code = r.tenant_code AND c.run_id = r.run_id
) calls
ORDER BY r.run_id;
ROLLBACK;
