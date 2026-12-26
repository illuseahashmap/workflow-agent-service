-- Only the root owns an outstanding slot. A delegated Run borrows its execution turn.
-- Existing rows keep their original V68 counters and are all roots.
ALTER TABLE agent_run DROP CONSTRAINT IF EXISTS ck_agent_run_trigger_type;
ALTER TABLE agent_run
    ADD COLUMN parent_run_id BIGINT,
    ADD COLUMN delegation_operation TEXT,
    ADD COLUMN delegation_digest TEXT,
    ADD COLUMN delegation_expert TEXT,
    ADD COLUMN delegation_wait_id TEXT,
    ADD COLUMN delegation_active BOOLEAN NOT NULL DEFAULT false,
    ADD CONSTRAINT ck_agent_run_trigger_type CHECK (trigger_type IN ('FLOWABLE','MANUAL_TEST','DELEGATED')),
    ADD CONSTRAINT fk_agent_delegation_parent FOREIGN KEY (parent_run_id,tenant_code)
        REFERENCES agent_run(id,tenant_code),
    ADD CONSTRAINT ck_agent_delegation_shape CHECK (
        (parent_run_id IS NULL AND trigger_type <> 'DELEGATED' AND NOT delegation_active
            AND delegation_operation IS NULL AND delegation_digest IS NULL
            AND delegation_expert IS NULL AND delegation_wait_id IS NULL)
        OR
        (parent_run_id IS NOT NULL AND parent_run_id <> id AND trigger_type = 'DELEGATED'
            AND process_instance_id IS NULL AND delegation_operation IS NOT NULL
            AND length(delegation_operation) BETWEEN 1 AND 256 AND delegation_digest IS NOT NULL
            AND delegation_digest ~ '^[a-f0-9]{64}$' AND delegation_expert IS NOT NULL
            AND length(delegation_expert) BETWEEN 1 AND 256 AND delegation_wait_id IS NOT NULL
            AND delegation_wait_id ~ '^child:[a-f0-9]{64}$')
    );

CREATE UNIQUE INDEX agent_delegation_idempotency
    ON agent_run(tenant_code,parent_run_id,delegation_operation) WHERE parent_run_id IS NOT NULL;
CREATE UNIQUE INDEX agent_delegation_open
    ON agent_run(tenant_code,parent_run_id)
    WHERE parent_run_id IS NOT NULL AND status IN ('QUEUED','RUNNING','PAUSED');

-- Keep V68's locking, both limit checks and ON CONFLICT semantics for all ordinary Runs.
DROP TRIGGER agent_run_admission ON agent_run;
CREATE TRIGGER agent_run_admission_insert AFTER INSERT ON agent_run
    FOR EACH ROW WHEN (NEW.parent_run_id IS NULL) EXECUTE FUNCTION enforce_agent_run_admission();
CREATE TRIGGER agent_run_admission_update AFTER UPDATE OF status,tenant_code ON agent_run
    FOR EACH ROW WHEN (NEW.parent_run_id IS NULL) EXECUTE FUNCTION enforce_agent_run_admission();
CREATE TRIGGER agent_run_admission_delete AFTER DELETE ON agent_run
    FOR EACH ROW WHEN (OLD.parent_run_id IS NULL) EXECUTE FUNCTION enforce_agent_run_admission();

-- Only a live v2 root with a committed matching tool intent may sponsor a child.
CREATE FUNCTION guard_agent_delegation() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'UPDATE' THEN
        IF ROW(NEW.parent_run_id,NEW.delegation_operation,NEW.delegation_digest,
               NEW.delegation_expert,NEW.delegation_wait_id)
           IS DISTINCT FROM
           ROW(OLD.parent_run_id,OLD.delegation_operation,OLD.delegation_digest,
               OLD.delegation_expert,OLD.delegation_wait_id)
           OR (OLD.parent_run_id IS NOT NULL AND
               (NEW.tenant_code IS DISTINCT FROM OLD.tenant_code OR
                NEW.requested_by IS DISTINCT FROM OLD.requested_by OR
                NEW.input_snapshot_json IS DISTINCT FROM OLD.input_snapshot_json OR
                NEW.agent_version_id IS DISTINCT FROM OLD.agent_version_id OR
                (OLD.execution_backend='LANGGRAPH' AND NEW.execution_backend <> 'LANGGRAPH') OR
                (OLD.delegation_active AND NOT NEW.delegation_active))) THEN
            RAISE EXCEPTION 'Delegation identity is immutable' USING ERRCODE='23514';
        END IF;
        RETURN NEW;
    END IF;
    IF NEW.parent_run_id IS NULL THEN RETURN NEW; END IF;
    IF NEW.status <> 'QUEUED' OR NEW.current_attempt_id IS NOT NULL OR NEW.delegation_active
       OR NEW.deadline_at <= clock_timestamp() THEN
        RAISE EXCEPTION 'Invalid initial delegation' USING ERRCODE='23514';
    END IF;
    PERFORM 1 FROM agent_run p
        JOIN agent_graph_execution e ON e.tenant_code=p.tenant_code AND e.run_id=p.id
        JOIN agent_graph_dispatch d ON d.tenant_code=p.tenant_code AND d.run_id=p.id
        JOIN agent_graph_run_budget b ON b.tenant_code=p.tenant_code AND b.run_id=p.id
        WHERE p.tenant_code=NEW.tenant_code AND p.id=NEW.parent_run_id
          AND p.parent_run_id IS NULL AND p.execution_backend='LANGGRAPH' AND p.status='RUNNING'
          AND p.requested_by=NEW.requested_by AND p.deadline_at>=NEW.deadline_at
          AND p.input_snapshot_json->'input'=NEW.input_snapshot_json->'input'
          AND e.state='ACTIVE' AND e.lease_expires_at>clock_timestamp() AND d.status='RUNNING'
          AND EXISTS (SELECT 1 FROM agent_graph_budget_operation o WHERE o.tenant_code=p.tenant_code
                 AND o.run_id=p.id AND o.kind='TOOL' AND o.operation_id=NEW.delegation_operation)
          AND NOT EXISTS (SELECT 1 FROM agent_graph_run_stop s WHERE s.tenant_code=p.tenant_code AND s.run_id=p.id)
        FOR UPDATE OF p;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'No eligible parent Run' USING ERRCODE='23514';
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER guard_agent_delegation BEFORE INSERT OR UPDATE ON agent_run
    FOR EACH ROW EXECUTE FUNCTION guard_agent_delegation();

-- Reservation adopts the initially queued row in the same transaction. An unreserved
-- child must never be picked up by the native Worker or evade admission by lying about its parent.
CREATE FUNCTION require_delegated_reservation() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM agent_run r JOIN agent_graph_run_budget b ON b.tenant_code=r.tenant_code AND b.run_id=r.id
        WHERE r.tenant_code=NEW.tenant_code AND r.id=NEW.id AND r.execution_backend='LANGGRAPH'
    ) THEN
        RAISE EXCEPTION 'Child requires an atomic graph v2 reservation' USING ERRCODE='23514';
    END IF;
    RETURN NULL;
END $$;
CREATE CONSTRAINT TRIGGER require_delegated_reservation AFTER INSERT ON agent_run
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW WHEN (NEW.parent_run_id IS NOT NULL)
    EXECUTE FUNCTION require_delegated_reservation();

-- Insert stops in the same transaction. The ordinary stop consumer performs the terminal
-- transition, preserving in-flight permits and late usage for reconciliation.
CREATE FUNCTION stop_delegated_children() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE root_id BIGINT;
BEGIN
    IF TG_TABLE_NAME='agent_run' THEN root_id := NEW.id; ELSE root_id := NEW.run_id; END IF;
    -- Native Run writers never need permission to create graph stops for unrelated Runs.
    IF NOT EXISTS (SELECT 1 FROM agent_run c WHERE c.tenant_code=NEW.tenant_code
                     AND c.parent_run_id=root_id AND c.status IN ('QUEUED','RUNNING','PAUSED')) THEN
        RETURN NEW;
    END IF;
    INSERT INTO agent_graph_run_stop(tenant_code,run_id,reason)
    SELECT c.tenant_code,c.id,'PARENT_STOPPED'
      FROM agent_run c
      WHERE c.tenant_code=NEW.tenant_code AND c.parent_run_id=root_id
        AND c.status IN ('QUEUED','RUNNING','PAUSED')
      FOR UPDATE OF c
      ON CONFLICT DO NOTHING;
    RETURN NEW;
END $$;
CREATE TRIGGER stop_delegated_children AFTER INSERT ON agent_graph_run_stop
    FOR EACH ROW EXECUTE FUNCTION stop_delegated_children();
CREATE TRIGGER revoke_delegated_children AFTER UPDATE OF state ON agent_graph_execution
    FOR EACH ROW WHEN (NEW.state='REVOKED' AND OLD.state<>'REVOKED') EXECUTE FUNCTION stop_delegated_children();
CREATE TRIGGER finish_delegated_children AFTER UPDATE OF status ON agent_run
    FOR EACH ROW WHEN (NEW.parent_run_id IS NULL AND NEW.status IN ('SUCCEEDED','FAILED','TIMED_OUT','CANCELLED'))
    EXECUTE FUNCTION stop_delegated_children();
