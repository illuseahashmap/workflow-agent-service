-- psql -v tenant=default -v instance=... -f scripts/demo/verification-report.sql
\set ON_ERROR_STOP on
BEGIN READ ONLY;
SELECT set_config('app.tenant_code', :'tenant', true);
SELECT r.process_instance_id, r.id AS run_id, r.status, r.workflow_resumed_at,
       r.error_code, s.reason AS stop_reason, c.operation_id AS repair_grant,
       m.physical_calls AS repair_attempts, m.response_json IS NOT NULL AS repair_response_saved,
       cr.receipt_ref IS NOT NULL AS repair_committed,
       a.generation, a.model, a.call_attempt_id, v.reason, u.input_tokens, u.output_tokens,
       a.created_at AS claimed_at, v.created_at AS decided_at
FROM agent_run r
LEFT JOIN agent_graph_run_stop s ON (s.tenant_code, s.run_id) = (r.tenant_code, r.id)
LEFT JOIN agent_graph_correction c ON (c.tenant_code, c.run_id) = (r.tenant_code, r.id)
    AND c.operation_id LIKE 'tool:repair:%'
LEFT JOIN agent_graph_v2_model_call m ON (m.tenant_code, m.run_id, m.operation_id) =
    (c.tenant_code, c.run_id, c.operation_id)
LEFT JOIN agent_graph_correction_result cr ON (cr.tenant_code, cr.run_id, cr.operation_id) =
    (c.tenant_code, c.run_id, c.operation_id)
LEFT JOIN agent_graph_verification_attempt a ON (a.tenant_code, a.run_id) = (r.tenant_code, r.id)
LEFT JOIN agent_graph_verification_verdict v ON (v.tenant_code, v.run_id, v.call_attempt_id) =
    (a.tenant_code, a.run_id, a.call_attempt_id)
LEFT JOIN agent_graph_budget_usage u ON (u.tenant_code, u.run_id, u.call_attempt_id) =
    (a.tenant_code, a.run_id, a.call_attempt_id)
WHERE r.tenant_code = :'tenant' AND r.process_instance_id = :'instance'
ORDER BY r.id, a.created_at;
ROLLBACK;
