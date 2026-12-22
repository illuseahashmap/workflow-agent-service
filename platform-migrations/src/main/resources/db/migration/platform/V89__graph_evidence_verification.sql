-- An attempt without a verdict is uncertain. Never reuse it for a second dispatch.
CREATE TABLE agent_graph_verification_attempt (
 tenant_code VARCHAR(64) NOT NULL, run_id BIGINT NOT NULL, candidate_ref VARCHAR(256) NOT NULL,
 operation_id VARCHAR(256) NOT NULL, input_digest VARCHAR(64) NOT NULL, model VARCHAR(256) NOT NULL,
 generation BIGINT NOT NULL, call_attempt_id UUID NOT NULL, created_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
 PRIMARY KEY(tenant_code,run_id,candidate_ref), UNIQUE(tenant_code,run_id,call_attempt_id),
 FOREIGN KEY(tenant_code,run_id,call_attempt_id) REFERENCES agent_graph_budget_call(tenant_code,run_id,call_attempt_id),
 FOREIGN KEY(tenant_code,run_id,operation_id) REFERENCES agent_graph_budget_operation(tenant_code,run_id,operation_id)
);
CREATE TABLE agent_graph_verification_verdict (
 tenant_code VARCHAR(64) NOT NULL, run_id BIGINT NOT NULL, call_attempt_id UUID NOT NULL,
 reason VARCHAR(64) NOT NULL, response_digest VARCHAR(64) NOT NULL, result_json TEXT NOT NULL CHECK(octet_length(result_json)<=32768),
 created_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
 PRIMARY KEY(tenant_code,run_id,call_attempt_id),
 FOREIGN KEY(tenant_code,run_id,call_attempt_id) REFERENCES agent_graph_verification_attempt(tenant_code,run_id,call_attempt_id),
 FOREIGN KEY(tenant_code,run_id,call_attempt_id) REFERENCES agent_graph_budget_usage(tenant_code,run_id,call_attempt_id)
);
DO $$ DECLARE t TEXT; BEGIN
 FOREACH t IN ARRAY ARRAY['agent_graph_verification_attempt','agent_graph_verification_verdict'] LOOP
  EXECUTE format('CREATE TRIGGER %I BEFORE UPDATE OR DELETE ON %I FOR EACH ROW EXECUTE FUNCTION reject_graph_reference_rewrite()',t||'_immutable',t);
  EXECUTE format('ALTER TABLE %I ENABLE ROW LEVEL SECURITY',t);
  EXECUTE format('ALTER TABLE %I FORCE ROW LEVEL SECURITY',t);
  EXECUTE format('CREATE POLICY %I ON %I USING (tenant_code=current_setting(''app.tenant_code'',true) OR current_setting(''app.system_worker'',true)=''true'') WITH CHECK (tenant_code=current_setting(''app.tenant_code'',true) OR current_setting(''app.system_worker'',true)=''true'')','isolate_'||t,t);
 END LOOP;
END $$;
