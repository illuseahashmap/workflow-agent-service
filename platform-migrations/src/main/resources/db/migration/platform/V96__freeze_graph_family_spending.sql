-- One immutable ceiling and price snapshot for the root. V92 descendants, including
-- failed specialists and reassignment, draw against this same row. No historical backfill.
CREATE TABLE agent_graph_family_budget (
    tenant_code VARCHAR(64) NOT NULL,
    root_run_id BIGINT NOT NULL,
    max_tokens BIGINT NOT NULL CHECK (max_tokens BETWEEN 1 AND 1000000000000),
    max_cost_micros BIGINT NOT NULL CHECK (max_cost_micros BETWEEN 1 AND 1000000000000),
    main_model TEXT NOT NULL CHECK (btrim(main_model)<>''),
    card_json TEXT NOT NULL CHECK (jsonb_typeof(card_json::jsonb)='object'),
    price_version TEXT NOT NULL CHECK (btrim(price_version)<>''),
    PRIMARY KEY (tenant_code,root_run_id),
    FOREIGN KEY (tenant_code,root_run_id) REFERENCES agent_graph_run_budget(tenant_code,run_id)
);

-- Insert while holding the capacity lock, before V75 dispatch. The deferred FK
-- prevents an abandoned hold if the caller exits without recording dispatch.
CREATE TABLE agent_graph_family_hold (
    tenant_code VARCHAR(64) NOT NULL,
    root_run_id BIGINT NOT NULL,
    run_id BIGINT NOT NULL,
    call_attempt_id UUID NOT NULL,
    token UUID NOT NULL UNIQUE,
    model TEXT NOT NULL CHECK (btrim(model)<>''),
    provider_id BIGINT NOT NULL CHECK (provider_id>0),
    resource_key VARCHAR(256) NOT NULL,
    input_ceiling BIGINT NOT NULL CHECK (input_ceiling BETWEEN 1 AND 10000000),
    output_ceiling BIGINT NOT NULL CHECK (output_ceiling BETWEEN 1 AND 10000000),
    input_micros_per_million BIGINT NOT NULL CHECK (input_micros_per_million BETWEEN 0 AND 1000000000000),
    output_micros_per_million BIGINT NOT NULL CHECK (output_micros_per_million BETWEEN 0 AND 1000000000000),
    CHECK (input_micros_per_million>0 OR output_micros_per_million>0),
    PRIMARY KEY (tenant_code,run_id,call_attempt_id),
    FOREIGN KEY (tenant_code,root_run_id) REFERENCES agent_graph_family_budget(tenant_code,root_run_id),
    FOREIGN KEY (tenant_code,run_id,call_attempt_id) REFERENCES agent_graph_budget_call(tenant_code,run_id,call_attempt_id),
    FOREIGN KEY (token,tenant_code,run_id) REFERENCES agent_graph_call_permit(token,tenant_code,run_id),
    FOREIGN KEY (token,resource_key) REFERENCES agent_graph_call_allocation(token,resource_key),
    FOREIGN KEY (token) REFERENCES agent_graph_call_dispatch(token) DEFERRABLE INITIALLY DEFERRED
);
CREATE INDEX graph_family_hold_root ON agent_graph_family_hold(tenant_code,root_run_id);

-- Tenant summaries need a durable conflict flag only, never the V94 signature or
-- the gateway payload. Multiple contradictory facts still count as one attempt.
CREATE TABLE agent_graph_family_dispute (
    tenant_code VARCHAR(64) NOT NULL,
    run_id BIGINT NOT NULL,
    call_attempt_id UUID NOT NULL,
    PRIMARY KEY (tenant_code,run_id,call_attempt_id),
    FOREIGN KEY (tenant_code,run_id,call_attempt_id) REFERENCES agent_graph_family_hold(tenant_code,run_id,call_attempt_id)
);

DO $$ DECLARE t TEXT; BEGIN
    FOREACH t IN ARRAY ARRAY['agent_graph_family_budget','agent_graph_family_hold','agent_graph_family_dispute'] LOOP
        EXECUTE format('ALTER TABLE %I ENABLE ROW LEVEL SECURITY',t);
        EXECUTE format('ALTER TABLE %I FORCE ROW LEVEL SECURITY',t);
        EXECUTE format('CREATE POLICY family_read ON %I FOR SELECT USING (
            tenant_code=current_setting(''app.tenant_code'',true) OR current_setting(''app.system_worker'',true)=''true'')',t);
        EXECUTE format('CREATE POLICY family_write ON %I FOR INSERT WITH CHECK (
            current_setting(''app.system_worker'',true)=''true'')',t);
        EXECUTE format('CREATE TRIGGER %I BEFORE UPDATE OR DELETE ON %I FOR EACH ROW EXECUTE FUNCTION reject_graph_reference_rewrite()',t||'_immutable',t);
    END LOOP;
END $$;

-- A new root with a configured version cannot silently run uncapped on an old
-- host. Check on commit because the snapshot follows the execution and V71 rows.
-- A child inherits its root, even if its own standalone version has other limits.
CREATE FUNCTION require_graph_family_budget() RETURNS trigger LANGUAGE plpgsql SET search_path=pg_catalog AS $$
DECLARE missing BOOLEAN;
BEGIN
    EXECUTE format($query$
        SELECT EXISTS (
            SELECT 1 FROM %1$I.agent_run r
            JOIN %1$I.agent_version_runtime v ON v.tenant_code=r.tenant_code AND v.agent_version_id=r.agent_version_id
            LEFT JOIN %1$I.agent_graph_family_budget b ON b.tenant_code=r.tenant_code AND b.root_run_id=r.id
            WHERE r.tenant_code=$1 AND r.id=$2 AND r.parent_run_id IS NULL AND v.max_group_tokens IS NOT NULL
              AND (b.root_run_id IS NULL OR b.max_tokens<>v.max_group_tokens OR b.max_cost_micros<>v.max_group_cost_micros)
        )
    $query$, TG_TABLE_SCHEMA) INTO missing USING NEW.tenant_code,NEW.run_id;
    IF missing THEN RAISE EXCEPTION 'Missing frozen graph family budget' USING ERRCODE='23514'; END IF;
    RETURN NULL;
END $$;
CREATE CONSTRAINT TRIGGER require_graph_family_budget AFTER INSERT ON agent_graph_execution
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION require_graph_family_budget();

CREATE FUNCTION guard_graph_family_budget() RETURNS trigger LANGUAGE plpgsql SET search_path=pg_catalog AS $$
DECLARE valid BOOLEAN; card JSONB := NEW.card_json::jsonb;
BEGIN
    EXECUTE format($query$
        SELECT EXISTS (
            SELECT 1 FROM %1$I.agent_run r
            JOIN %1$I.agent_version_runtime v ON v.tenant_code=r.tenant_code AND v.agent_version_id=r.agent_version_id
            JOIN %1$I.agent_definition_version d ON d.tenant_code=r.tenant_code AND d.id=r.agent_version_id
            JOIN %1$I.agent_graph_resource_binding a ON a.tenant_code=r.tenant_code AND a.kind='PROVIDER'
                AND a.target_id=d.provider_id::text
            WHERE r.tenant_code=$1 AND r.id=$2 AND r.parent_run_id IS NULL
              AND v.max_group_tokens=$3 AND v.max_group_cost_micros=$4 AND d.model_name=$5
              AND d.provider_id::text=$6 AND a.resource_key=$7
        )
    $query$, TG_TABLE_SCHEMA) INTO valid USING NEW.tenant_code,NEW.root_run_id,NEW.max_tokens,
        NEW.max_cost_micros,NEW.main_model,card->>'providerId',card->>'resourceKey';
    IF valid IS DISTINCT FROM true OR (card->>'tenantCode') IS DISTINCT FROM NEW.tenant_code
            OR (card->>'version') IS DISTINCT FROM NEW.price_version THEN
        RAISE EXCEPTION 'Family budget does not match the root version' USING ERRCODE='23514';
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER guard_graph_family_budget BEFORE INSERT ON agent_graph_family_budget
    FOR EACH ROW EXECUTE FUNCTION guard_graph_family_budget();

-- V75 still handles the send fence. A metered model additionally needs exactly
-- its own hold. A TOOL can never masquerade as that model by borrowing its attempt.
CREATE FUNCTION guard_graph_family_dispatch() RETURNS trigger LANGUAGE plpgsql SET search_path=pg_catalog AS $$
DECLARE family BIGINT; valid BOOLEAN;
BEGIN
    EXECUTE format($query$
        SELECT b.root_run_id FROM %1$I.agent_run r
        JOIN %1$I.agent_graph_family_budget b
          ON b.tenant_code=r.tenant_code AND b.root_run_id=COALESCE(r.parent_run_id,r.id)
        WHERE r.tenant_code=$1 AND r.id=$2
    $query$, TG_TABLE_SCHEMA) INTO family USING NEW.tenant_code,NEW.run_id;
    IF family IS NULL THEN RETURN NEW; END IF;
    EXECUTE format($query$
        SELECT EXISTS (
            SELECT 1 FROM %1$I.agent_graph_call_permit p
            JOIN %1$I.agent_graph_budget_call c ON c.tenant_code=p.tenant_code AND c.run_id=p.run_id
                AND c.operation_id=p.operation_id AND c.generation=p.generation AND c.call_attempt_id=$2
            JOIN %1$I.agent_graph_budget_operation o ON o.tenant_code=c.tenant_code AND o.run_id=c.run_id
                AND o.operation_id=c.operation_id
            LEFT JOIN %1$I.agent_graph_family_hold h ON h.token=p.token
            WHERE p.token=$1 AND o.request_digest=p.request_digest
              AND ((o.kind='TOOL' AND h.token IS NULL)
                OR (o.kind='MODEL' AND h.root_run_id=$3 AND h.call_attempt_id=c.call_attempt_id))
        )
    $query$, TG_TABLE_SCHEMA) INTO valid USING NEW.token,NEW.budget_call_attempt,family;
    IF valid IS DISTINCT FROM true THEN
        RAISE EXCEPTION 'Physical model dispatch requires a matching family hold' USING ERRCODE='23514';
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER guard_graph_family_dispatch BEFORE INSERT ON agent_graph_call_dispatch
    FOR EACH ROW EXECUTE FUNCTION guard_graph_family_dispatch();

-- A hold can only bind an unsent model permit. The deferred FK above and V75
-- ensure that the permit cannot be reused by a different physical attempt.
CREATE FUNCTION guard_graph_family_hold() RETURNS trigger LANGUAGE plpgsql SET search_path=pg_catalog AS $$
DECLARE valid BOOLEAN;
BEGIN
    EXECUTE format($query$
        SELECT EXISTS (
            SELECT 1 FROM %1$I.agent_run r
            JOIN %1$I.agent_graph_family_budget b
              ON b.tenant_code=r.tenant_code AND b.root_run_id=COALESCE(r.parent_run_id,r.id)
            JOIN %1$I.agent_definition_version v ON v.tenant_code=r.tenant_code AND v.id=r.agent_version_id
            JOIN %1$I.agent_graph_resource_binding a
              ON a.tenant_code=r.tenant_code AND a.kind='PROVIDER' AND a.target_id=v.provider_id::text
            WHERE r.tenant_code=$1 AND r.id=$2 AND b.root_run_id=$3 AND v.provider_id=$4
              AND a.resource_key=$5 AND b.card_json::jsonb->>'providerId'=$4::text
              AND b.card_json::jsonb->>'resourceKey'=$5
              AND EXISTS (
                  SELECT 1 FROM jsonb_array_elements(b.card_json::jsonb->'rates') AS rate
                  WHERE rate->>'model'=$6 AND (rate->>'inputCeiling')::bigint=$7
                    AND (rate->>'outputCeiling')::bigint>=$8
                    AND (rate->>'inputMicrosPerMillion')::bigint=$9
                    AND (rate->>'outputMicrosPerMillion')::bigint=$10)
              AND NOT EXISTS (SELECT 1 FROM %1$I.agent_graph_call_dispatch d WHERE d.token=$11)
              AND NOT EXISTS (SELECT 1 FROM %1$I.agent_graph_budget_usage u
                              WHERE u.tenant_code=$1 AND u.run_id=$2 AND u.call_attempt_id=$12)
        )
    $query$, TG_TABLE_SCHEMA) INTO valid USING NEW.tenant_code,NEW.run_id,NEW.root_run_id,NEW.provider_id,
        NEW.resource_key,NEW.model,NEW.input_ceiling,NEW.output_ceiling,NEW.input_micros_per_million,
        NEW.output_micros_per_million,NEW.token,NEW.call_attempt_id;
    IF valid IS DISTINCT FROM true THEN
        RAISE EXCEPTION 'Family hold does not match frozen prices and account' USING ERRCODE='23514';
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER guard_graph_family_hold BEFORE INSERT ON agent_graph_family_hold
    FOR EACH ROW EXECUTE FUNCTION guard_graph_family_hold();

-- Only a V94 physical request bound to this attempt and account can turn a hold
-- into measured use. Releasing a permit is not a billing observation.
CREATE FUNCTION guard_graph_family_meter() RETURNS trigger LANGUAGE plpgsql SET search_path=pg_catalog AS $$
DECLARE invalid BOOLEAN;
BEGIN
    -- A tenant sees its own holds but no wire rows. BEFORE triggers run before
    -- RLS WITH CHECK; do not disclose whether a particular attempt is metered.
    IF current_setting('app.system_worker',true) IS DISTINCT FROM 'true'
       AND NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname=current_user AND rolsuper) THEN
        RAISE EXCEPTION 'Only the graph worker can record physical facts' USING ERRCODE='42501';
    END IF;
    IF TG_TABLE_NAME='agent_graph_call_wire' THEN
        EXECUTE format($query$
            SELECT EXISTS (
                SELECT 1 FROM %1$I.agent_graph_family_hold h
                JOIN %1$I.agent_graph_family_budget b USING(tenant_code,root_run_id)
                WHERE h.token=$1 AND (h.call_attempt_id<>$2 OR h.provider_id<>$3 OR h.resource_key<>$4
                                  OR (b.card_json::jsonb->>'audience') IS DISTINCT FROM $5)
            )
        $query$, TG_TABLE_SCHEMA) INTO invalid USING NEW.token,NEW.attempt_id,NEW.provider_id,NEW.resource_key,NEW.audience;
    ELSE
        EXECUTE format($query$
            SELECT EXISTS (
                SELECT 1 FROM %1$I.agent_graph_family_hold h
                WHERE h.tenant_code=$1 AND h.run_id=$2 AND h.call_attempt_id=$3
                  AND NOT EXISTS (SELECT 1 FROM %1$I.agent_graph_call_wire w WHERE w.token=h.token)
            )
        $query$, TG_TABLE_SCHEMA) INTO invalid USING NEW.tenant_code,NEW.run_id,NEW.call_attempt_id;
    END IF;
    IF invalid THEN RAISE EXCEPTION 'Invalid graph family meter binding' USING ERRCODE='23514'; END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER graph_family_wire BEFORE INSERT ON agent_graph_call_wire
    FOR EACH ROW EXECUTE FUNCTION guard_graph_family_meter();
CREATE TRIGGER graph_family_usage BEFORE INSERT ON agent_graph_budget_usage
    FOR EACH ROW EXECUTE FUNCTION guard_graph_family_meter();

CREATE FUNCTION record_graph_family_dispute() RETURNS trigger LANGUAGE plpgsql SET search_path=pg_catalog AS $$
BEGIN
    EXECUTE format($query$
        INSERT INTO %1$I.agent_graph_family_dispute(tenant_code,run_id,call_attempt_id)
        SELECT tenant_code,run_id,call_attempt_id FROM %1$I.agent_graph_family_hold
         WHERE token=$1 ON CONFLICT DO NOTHING
    $query$, TG_TABLE_SCHEMA) USING NEW.token;
    RETURN NEW;
END $$;
CREATE TRIGGER graph_family_dispute AFTER INSERT ON agent_graph_call_dispute
    FOR EACH ROW EXECUTE FUNCTION record_graph_family_dispute();
