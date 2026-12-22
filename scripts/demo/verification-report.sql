-- psql -v tenant=default -v instance=... -f scripts/demo/verification-report.sql
\set ON_ERROR_STOP on
BEGIN READ ONLY;
SELECT set_config('app.tenant_code', :'tenant', true);
SELECT r.process_instance_id, r.id AS run_id, r.status, r.workflow_resumed_at,
       a.generation, a.model, a.call_attempt_id, v.reason, u.input_tokens, u.output_tokens,
       a.created_at AS claimed_at, v.created_at AS decided_at
FROM agent_run r
LEFT JOIN agent_graph_verification_attempt a ON (a.tenant_code, a.run_id) = (r.tenant_code, r.id)
LEFT JOIN agent_graph_verification_verdict v ON (v.tenant_code, v.run_id, v.call_attempt_id) =
    (a.tenant_code, a.run_id, a.call_attempt_id)
LEFT JOIN agent_graph_budget_usage u ON (u.tenant_code, u.run_id, u.call_attempt_id) =
    (a.tenant_code, a.run_id, a.call_attempt_id)
WHERE r.tenant_code = :'tenant' AND r.process_instance_id = :'instance'
ORDER BY r.id, a.created_at;
ROLLBACK;
