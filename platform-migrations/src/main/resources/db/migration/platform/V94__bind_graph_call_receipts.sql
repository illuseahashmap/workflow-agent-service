-- V71 allowed a tenant to insert usage, but only the trusted graph host sees the
-- V75 dispatch and V94 receipt. Preserve tenant reads and require that same writer.
CREATE POLICY graph_budget_usage_worker_insert ON agent_graph_budget_usage
    AS RESTRICTIVE FOR INSERT WITH CHECK (current_setting('app.system_worker',true)='true');

-- Wire identity, trusted terminal evidence and late observations are append-only.
-- A dispatch is a send fence, not proof that a provider observed the request.
CREATE TABLE agent_graph_call_wire (
    token UUID PRIMARY KEY REFERENCES agent_graph_call_dispatch(token),
    client_request_id UUID NOT NULL UNIQUE,
    attempt_id UUID NOT NULL UNIQUE,
    resource_key VARCHAR(256) NOT NULL,
    provider_id BIGINT NOT NULL CHECK (provider_id > 0),
    body_sha256 TEXT NOT NULL CHECK (body_sha256 ~ '^[a-f0-9]{64}$'),
    audience TEXT NOT NULL CHECK (length(btrim(audience)) BETWEEN 1 AND 256),
    registered_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    FOREIGN KEY (token,resource_key) REFERENCES agent_graph_call_allocation(token,resource_key)
);

CREATE TABLE agent_graph_call_receipt (
    token UUID PRIMARY KEY REFERENCES agent_graph_call_wire(token),
    key_id TEXT NOT NULL CHECK (length(key_id) BETWEEN 1 AND 256),
    evidence_id TEXT NOT NULL CHECK (length(evidence_id) BETWEEN 1 AND 256),
    receipt_sha256 TEXT NOT NULL CHECK (receipt_sha256 ~ '^[a-f0-9]{64}$'),
    outcome TEXT NOT NULL CHECK (outcome IN ('COMPLETED','REJECTED','CANCELLED')),
    input_tokens BIGINT,
    output_tokens BIGINT,
    payload TEXT NOT NULL CHECK (octet_length(payload) BETWEEN 1 AND 65536),
    signature TEXT NOT NULL CHECK (length(signature) BETWEEN 1 AND 4096),
    operator_id TEXT NOT NULL CHECK (length(operator_id) BETWEEN 1 AND 256),
    recorded_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    UNIQUE (key_id,evidence_id),
    CHECK ((input_tokens IS NULL AND output_tokens IS NULL)
        OR (input_tokens IS NOT NULL AND output_tokens IS NOT NULL AND input_tokens >= 0 AND output_tokens >= 0))
);

-- V75 RETURNED does not distinguish a successful adapter return from a definite rejection.
CREATE TABLE agent_graph_call_local (
    token UUID PRIMARY KEY REFERENCES agent_graph_call_wire(token),
    outcome TEXT NOT NULL CHECK (outcome IN ('COMPLETED','REJECTED')),
    recorded_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp()
);

-- Retain actual late measurements even when a signed settlement already exists.
CREATE TABLE agent_graph_call_local_usage (
    token UUID NOT NULL REFERENCES agent_graph_call_wire(token),
    input_tokens BIGINT NOT NULL CHECK (input_tokens >= 0),
    output_tokens BIGINT NOT NULL CHECK (output_tokens >= 0),
    recorded_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (token,input_tokens,output_tokens)
);

CREATE TABLE agent_graph_call_dispute (
    token UUID NOT NULL REFERENCES agent_graph_call_wire(token),
    reason TEXT NOT NULL CHECK (length(reason) BETWEEN 1 AND 128),
    detail_sha256 TEXT NOT NULL CHECK (detail_sha256 ~ '^[a-f0-9]{64}$'),
    recorded_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (token,reason,detail_sha256)
);

-- A later verified but contradictory claim must not replace the original receipt.
CREATE TABLE agent_graph_call_dispute_evidence (
    token UUID NOT NULL REFERENCES agent_graph_call_wire(token),
    key_id VARCHAR(128) NOT NULL CHECK (length(key_id) > 0),
    evidence_id VARCHAR(128) NOT NULL CHECK (length(evidence_id) > 0),
    receipt_sha256 TEXT NOT NULL CHECK (receipt_sha256 ~ '^[a-f0-9]{64}$'),
    payload TEXT NOT NULL CHECK (octet_length(payload) BETWEEN 1 AND 65536),
    signature TEXT NOT NULL CHECK (length(signature) BETWEEN 1 AND 4096),
    operator_id TEXT NOT NULL CHECK (length(operator_id) BETWEEN 1 AND 256),
    recorded_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (token,receipt_sha256)
);
CREATE INDEX graph_dispute_evidence_source ON agent_graph_call_dispute_evidence(key_id,evidence_id);

DO $$ DECLARE t TEXT; BEGIN
    FOREACH t IN ARRAY ARRAY['agent_graph_call_wire','agent_graph_call_receipt',
                              'agent_graph_call_local','agent_graph_call_local_usage','agent_graph_call_dispute',
                              'agent_graph_call_dispute_evidence'] LOOP
        EXECUTE format('CREATE TRIGGER %I BEFORE UPDATE OR DELETE ON %I FOR EACH ROW EXECUTE FUNCTION reject_graph_reference_rewrite()',t||'_immutable',t);
        EXECUTE format('ALTER TABLE %I ENABLE ROW LEVEL SECURITY',t);
        EXECUTE format('ALTER TABLE %I FORCE ROW LEVEL SECURITY',t);
        EXECUTE format('CREATE POLICY worker_access ON %I USING (current_setting(''app.system_worker'',true)=''true'') WITH CHECK (current_setting(''app.system_worker'',true)=''true'')',t);
    END LOOP;
END $$;

-- Serialize with V75 even if a previous binary or a maintenance client uses the old API.
CREATE FUNCTION guard_graph_call_wire() RETURNS trigger LANGUAGE plpgsql SET search_path=pg_catalog AS $$
DECLARE valid BOOLEAN;
BEGIN
    EXECUTE format($query$
        SELECT true FROM %1$I.agent_graph_call_permit p
        JOIN %1$I.agent_graph_call_dispatch d USING(token,tenant_code,run_id)
        JOIN %1$I.agent_graph_budget_call c ON c.tenant_code=p.tenant_code AND c.run_id=p.run_id
            AND c.call_attempt_id=d.budget_call_attempt AND c.operation_id=p.operation_id AND c.generation=p.generation
        JOIN %1$I.agent_graph_budget_operation o ON o.tenant_code=p.tenant_code AND o.run_id=p.run_id
            AND o.operation_id=p.operation_id AND o.kind='MODEL' AND o.request_digest=p.request_digest
        WHERE p.token=$1 AND d.budget_call_attempt=$2 AND p.state='ACTIVE' AND p.tracking_version=1
            AND NOT EXISTS (SELECT 1 FROM %1$I.agent_graph_call_outcome x WHERE x.token=p.token)
            AND 1=(SELECT count(*) FROM %1$I.agent_graph_call_allocation a WHERE a.token=p.token)
        FOR UPDATE OF p
    $query$, TG_TABLE_SCHEMA) INTO valid USING NEW.token,NEW.attempt_id;
    IF valid IS DISTINCT FROM true THEN RAISE EXCEPTION 'Invalid physical model attempt'; END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER graph_wire_fence BEFORE INSERT ON agent_graph_call_wire
    FOR EACH ROW EXECUTE FUNCTION guard_graph_call_wire();

-- The signature is verified by the trusted importer. The database independently
-- enforces that settlement cannot unblock a live business decision.
CREATE FUNCTION guard_graph_call_receipt() RETURNS trigger LANGUAGE plpgsql SET search_path=pg_catalog AS $$
DECLARE valid BOOLEAN;
BEGIN
    EXECUTE format($query$
        SELECT true FROM %1$I.agent_graph_call_permit p
        JOIN %1$I.agent_run r ON r.tenant_code=p.tenant_code AND r.id=p.run_id
        JOIN %1$I.agent_run root ON root.tenant_code=r.tenant_code AND root.id=COALESCE(r.parent_run_id,r.id)
        WHERE p.token=$1 AND p.state='QUARANTINED' AND p.tracking_version=1
            AND root.parent_run_id IS NULL
            AND root.status IN ('SUCCEEDED','FAILED','CANCELLED','TIMED_OUT')
            AND r.status IN ('SUCCEEDED','FAILED','CANCELLED','TIMED_OUT')
            AND NOT EXISTS (SELECT 1 FROM %1$I.agent_graph_call_outcome x WHERE x.token=p.token)
            AND NOT EXISTS (SELECT 1 FROM %1$I.agent_graph_call_local l WHERE l.token=p.token)
            AND NOT EXISTS (SELECT 1 FROM %1$I.agent_graph_call_dispute q WHERE q.token=p.token)
        FOR UPDATE OF p
    $query$, TG_TABLE_SCHEMA) INTO valid USING NEW.token;
    IF valid IS DISTINCT FROM true THEN RAISE EXCEPTION 'Model receipt must settle an undisputed terminal run'; END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER graph_receipt_fence BEFORE INSERT ON agent_graph_call_receipt
    FOR EACH ROW EXECUTE FUNCTION guard_graph_call_receipt();

-- A dispute may arrive between lease loss and the orphan sweep. Keep that slot
-- counted even if a later local RETURNED would normally let the sweeper release it.
CREATE FUNCTION quarantine_disputed_graph_call() RETURNS trigger LANGUAGE plpgsql SET search_path=pg_catalog AS $$
BEGIN
    EXECUTE format($query$
        UPDATE %I.agent_graph_call_permit
        SET state='QUARANTINED',resolution='physical-outcome-disputed'
        WHERE token=$1 AND state='ACTIVE'
    $query$, TG_TABLE_SCHEMA) USING NEW.token;
    RETURN NEW;
END $$;
CREATE TRIGGER graph_dispute_quarantine AFTER INSERT ON agent_graph_call_dispute
    FOR EACH ROW EXECUTE FUNCTION quarantine_disputed_graph_call();

CREATE FUNCTION guard_graph_bound_release() RETURNS trigger LANGUAGE plpgsql SET search_path=pg_catalog AS $$
DECLARE allowed BOOLEAN;
BEGIN
    -- Do not interpret wire rows hidden by RLS as a legacy permit. V67/V75 also
    -- fence these writes. Keep this guard independent of future permissive policies.
    IF current_setting('app.system_worker',true) IS DISTINCT FROM 'true'
       AND NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname=current_user AND rolsuper) THEN
        RAISE EXCEPTION 'Only the graph worker can release a permit' USING ERRCODE='42501';
    END IF;
    EXECUTE format($query$
        SELECT NOT EXISTS (SELECT 1 FROM %1$I.agent_graph_call_wire w WHERE w.token=$1)
            OR (NOT EXISTS (SELECT 1 FROM %1$I.agent_graph_call_dispute q WHERE q.token=$1)
                AND (EXISTS (SELECT 1 FROM %1$I.agent_graph_call_local l
                             JOIN %1$I.agent_graph_call_outcome o USING(token)
                             WHERE l.token=$1 AND o.outcome='RETURNED')
                  OR ($2='QUARANTINED' AND EXISTS (SELECT 1 FROM %1$I.agent_graph_call_receipt r WHERE r.token=$1))))
    $query$, TG_TABLE_SCHEMA) INTO allowed USING OLD.token,OLD.state;
    IF allowed IS DISTINCT FROM true THEN RAISE EXCEPTION 'Bound call requires terminal evidence'; END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER graph_bound_release BEFORE UPDATE OF state ON agent_graph_call_permit
    FOR EACH ROW WHEN (OLD.state <> 'RELEASED' AND NEW.state='RELEASED')
    EXECUTE FUNCTION guard_graph_bound_release();

CREATE FUNCTION guard_graph_manual_reconciliation() RETURNS trigger LANGUAGE plpgsql SET search_path=pg_catalog AS $$
DECLARE target UUID; bound BOOLEAN;
BEGIN
    IF TG_TABLE_NAME='agent_graph_call_reconciliation' THEN
        target := NEW.token;
    ELSE
        EXECUTE format('SELECT token FROM %I.agent_graph_call_reconciliation WHERE id=$1',TG_TABLE_SCHEMA)
            INTO target USING NEW.reconciliation_id;
    END IF;
    EXECUTE format('SELECT token FROM %I.agent_graph_call_permit WHERE token=$1 FOR UPDATE',TG_TABLE_SCHEMA)
        INTO target USING target;
    EXECUTE format('SELECT EXISTS (SELECT 1 FROM %I.agent_graph_call_wire WHERE token=$1)',TG_TABLE_SCHEMA)
        INTO bound USING target;
    IF target IS NULL OR bound THEN RAISE EXCEPTION 'Manual attestation cannot settle a bound call'; END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER graph_manual_proposal_fence BEFORE INSERT ON agent_graph_call_reconciliation
    FOR EACH ROW EXECUTE FUNCTION guard_graph_manual_reconciliation();
CREATE TRIGGER graph_manual_approval_fence BEFORE INSERT ON agent_graph_call_reconciliation_approval
    FOR EACH ROW EXECUTE FUNCTION guard_graph_manual_reconciliation();
