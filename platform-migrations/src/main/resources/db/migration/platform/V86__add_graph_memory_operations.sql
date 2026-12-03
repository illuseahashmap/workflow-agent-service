-- Immutable memory v2 receipts, cursors and delivery provenance. Existing V77 rows are untouched.
ALTER TABLE agent_graph_read_result DROP CONSTRAINT agent_graph_read_result_status_check;
ALTER TABLE agent_graph_read_result ADD CHECK(status IN ('OK','TOO_LARGE','MISSING_FIELD','NOT_JSON','MEMORY_LIMIT'));
CREATE TABLE agent_graph_memory_projection (
 tenant_code VARCHAR(64) NOT NULL, run_id BIGINT NOT NULL, source_ref VARCHAR(256) NOT NULL,
 source_digest VARCHAR(64) NOT NULL, projection_version INTEGER NOT NULL CHECK(projection_version=1),
 body TEXT NOT NULL CHECK(octet_length(body)<=16777216),
 PRIMARY KEY(tenant_code,run_id,source_ref),
 FOREIGN KEY(tenant_code,run_id) REFERENCES agent_graph_memory_policy(tenant_code,run_id)
);
CREATE TABLE agent_graph_memory_intent (
 tenant_code VARCHAR(64) NOT NULL, run_id BIGINT NOT NULL, intent_ref VARCHAR(256) NOT NULL,
 model_operation VARCHAR(256) NOT NULL, tool_code VARCHAR(64) NOT NULL,
 action_json TEXT NOT NULL, snapshot_digest VARCHAR(64) NOT NULL, sources_json TEXT NOT NULL,
 result_byte_limit INTEGER NOT NULL CHECK(result_byte_limit BETWEEN 256 AND 24000),
 PRIMARY KEY(tenant_code,run_id,intent_ref), UNIQUE(tenant_code,run_id,model_operation),
 FOREIGN KEY(tenant_code,run_id,model_operation) REFERENCES agent_graph_v2_model_call(tenant_code,run_id,operation_id),
 CHECK(tool_code IN ('graph_search_history','graph_read_page'))
);
CREATE TABLE agent_graph_memory_operation (
 tenant_code VARCHAR(64) NOT NULL, run_id BIGINT NOT NULL, operation_id VARCHAR(256) NOT NULL,
 request_digest VARCHAR(64) NOT NULL, operation_type VARCHAR(32) NOT NULL,
 limited BOOLEAN NOT NULL DEFAULT false,
 PRIMARY KEY(tenant_code,run_id,operation_id),
 FOREIGN KEY(tenant_code,run_id,operation_id) REFERENCES agent_graph_budget_operation(tenant_code,run_id,operation_id),
 CHECK(operation_type IN ('HISTORY_SEARCH','PAGE_READ','LEGACY_READ','SUMMARY'))
);
CREATE TABLE agent_graph_memory_result (
 tenant_code VARCHAR(64) NOT NULL, run_id BIGINT NOT NULL, operation_id VARCHAR(256) NOT NULL,
 intent_ref VARCHAR(256) NOT NULL, reference VARCHAR(256) NOT NULL, status VARCHAR(32) NOT NULL,
 content TEXT NOT NULL CHECK(octet_length(content)<=32768), receipt_json TEXT NOT NULL,
 PRIMARY KEY(tenant_code,run_id,operation_id), UNIQUE(tenant_code,run_id,intent_ref), UNIQUE(tenant_code,run_id,reference),
 FOREIGN KEY(tenant_code,run_id,intent_ref) REFERENCES agent_graph_memory_intent(tenant_code,run_id,intent_ref),
 FOREIGN KEY(tenant_code,run_id,operation_id) REFERENCES agent_graph_memory_operation(tenant_code,run_id,operation_id)
);
CREATE TABLE agent_graph_memory_cursor (
 tenant_code VARCHAR(64) NOT NULL, run_id BIGINT NOT NULL, cursor_id VARCHAR(256) NOT NULL,
 operation_id VARCHAR(256) NOT NULL, source_ref VARCHAR(256) NOT NULL, source_digest VARCHAR(64) NOT NULL,
 pointer TEXT NOT NULL, next_offset INTEGER NOT NULL CHECK(next_offset>=0),
 page_size INTEGER NOT NULL CHECK(page_size BETWEEN 1 AND 2048), codec_version INTEGER NOT NULL CHECK(codec_version=1),
 PRIMARY KEY(tenant_code,run_id,cursor_id),
 FOREIGN KEY(tenant_code,run_id,operation_id) REFERENCES agent_graph_memory_operation(tenant_code,run_id,operation_id)
);
CREATE TABLE agent_graph_memory_state_event (
 tenant_code VARCHAR(64) NOT NULL, run_id BIGINT NOT NULL, operation_id VARCHAR(256) NOT NULL,
 state_json TEXT NOT NULL CHECK(octet_length(state_json)<=262144),
 PRIMARY KEY(tenant_code,run_id,operation_id),
 FOREIGN KEY(tenant_code,run_id) REFERENCES agent_graph_memory_policy(tenant_code,run_id)
);
CREATE TABLE agent_graph_memory_delivery (
 tenant_code VARCHAR(64) NOT NULL, run_id BIGINT NOT NULL, operation_id VARCHAR(256) NOT NULL,
 request_digest VARCHAR(64) NOT NULL, manifest_json TEXT NOT NULL CHECK(octet_length(manifest_json)<=262144),
 PRIMARY KEY(tenant_code,run_id,operation_id),
 FOREIGN KEY(tenant_code,run_id) REFERENCES agent_graph_memory_policy(tenant_code,run_id)
);
DO $$ DECLARE t TEXT; BEGIN
 FOREACH t IN ARRAY ARRAY['agent_graph_memory_projection','agent_graph_memory_intent','agent_graph_memory_operation',
 'agent_graph_memory_result','agent_graph_memory_cursor','agent_graph_memory_delivery','agent_graph_memory_state_event'] LOOP
  EXECUTE format('CREATE TRIGGER %I BEFORE UPDATE OR DELETE ON %I FOR EACH ROW EXECUTE FUNCTION reject_graph_reference_rewrite()',t||'_immutable',t);
  EXECUTE format('ALTER TABLE %I ENABLE ROW LEVEL SECURITY',t);
  EXECUTE format('ALTER TABLE %I FORCE ROW LEVEL SECURITY',t);
  EXECUTE format('CREATE POLICY %I ON %I USING (tenant_code=current_setting(''app.tenant_code'',true) OR current_setting(''app.system_worker'',true)=''true'') WITH CHECK (tenant_code=current_setting(''app.tenant_code'',true) OR current_setting(''app.system_worker'',true)=''true'')','isolate_'||t,t);
 END LOOP;
END $$;
