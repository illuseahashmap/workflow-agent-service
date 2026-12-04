-- Immutable candidate originals remain independent of the bounded tool-delivery envelope.
CREATE TABLE knowledge_run_evidence_snapshot (
 tenant_code VARCHAR(64) NOT NULL, run_id BIGINT NOT NULL, snapshot_id UUID NOT NULL,
 operation_id VARCHAR(256) NOT NULL, request_digest VARCHAR(64) NOT NULL,
 content_digest VARCHAR(64) NOT NULL, body TEXT NOT NULL CHECK(octet_length(body)<=8388608),
 created_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
 expires_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp()+INTERVAL '7 days',
 PRIMARY KEY(tenant_code,run_id,snapshot_id), UNIQUE(tenant_code,run_id,operation_id),
 FOREIGN KEY(run_id,tenant_code) REFERENCES agent_run(id,tenant_code)
);
CREATE INDEX knowledge_run_evidence_expiry ON knowledge_run_evidence_snapshot(tenant_code,expires_at);
CREATE TABLE knowledge_run_evidence_delivery (
 tenant_code VARCHAR(64) NOT NULL, run_id BIGINT NOT NULL, snapshot_id UUID NOT NULL,
 group_id INTEGER NOT NULL CHECK(group_id>=0), operation_id VARCHAR(256) NOT NULL,
 start_cp INTEGER NOT NULL CHECK(start_cp>=0), end_cp INTEGER NOT NULL CHECK(end_cp>start_cp),
 PRIMARY KEY(tenant_code,run_id,snapshot_id,group_id,operation_id),
 FOREIGN KEY(tenant_code,run_id,snapshot_id) REFERENCES knowledge_run_evidence_snapshot(tenant_code,run_id,snapshot_id) ON DELETE CASCADE
);
CREATE FUNCTION guard_run_evidence_snapshot() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
 IF TG_OP='UPDATE' THEN RAISE EXCEPTION 'Evidence snapshots are immutable'; END IF;
 IF OLD.expires_at > clock_timestamp() OR EXISTS (
   SELECT 1 FROM agent_run WHERE id=OLD.run_id AND tenant_code=OLD.tenant_code AND status IN ('QUEUED','RUNNING')
 ) THEN RAISE EXCEPTION 'Only expired terminal Run snapshots can be deleted'; END IF;
 RETURN OLD;
END $$;
CREATE TRIGGER knowledge_run_evidence_immutable BEFORE UPDATE OR DELETE ON knowledge_run_evidence_snapshot
 FOR EACH ROW EXECUTE FUNCTION guard_run_evidence_snapshot();
CREATE TRIGGER knowledge_run_evidence_delivery_immutable BEFORE UPDATE ON knowledge_run_evidence_delivery
 FOR EACH ROW EXECUTE FUNCTION reject_graph_reference_rewrite();
DO $$ DECLARE t TEXT; BEGIN
 FOREACH t IN ARRAY ARRAY['knowledge_run_evidence_snapshot','knowledge_run_evidence_delivery'] LOOP
  EXECUTE format('ALTER TABLE %I ENABLE ROW LEVEL SECURITY',t);
  EXECUTE format('ALTER TABLE %I FORCE ROW LEVEL SECURITY',t);
  EXECUTE format('CREATE POLICY %I ON %I USING (tenant_code=current_setting(''app.tenant_code'',true) OR current_setting(''app.system_worker'',true)=''true'') WITH CHECK (tenant_code=current_setting(''app.tenant_code'',true) OR current_setting(''app.system_worker'',true)=''true'')','isolate_'||t,t);
 END LOOP;
END $$;
