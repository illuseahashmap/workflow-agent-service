-- NULL on both columns preserves the execution policy of already published versions.
-- Limits apply when this version starts a root Run. A delegated Run shares its own root's budget.
ALTER TABLE agent_version_runtime
    ADD COLUMN max_group_tokens BIGINT,
    ADD COLUMN max_group_cost_micros BIGINT,
    ADD CONSTRAINT agent_runtime_group_limits CHECK (
        (max_group_tokens IS NULL AND max_group_cost_micros IS NULL)
        OR (backend='LANGGRAPH' AND state_schema_version=2
            AND max_group_tokens IS NOT NULL AND max_group_cost_micros IS NOT NULL
            AND max_group_tokens BETWEEN 1 AND 1000000000000
            AND max_group_cost_micros BETWEEN 1 AND 1000000000000)
    );

-- Keep V82's publication guard, trigger and immutable audit table, including cloned limits.
CREATE OR REPLACE FUNCTION inherit_agent_runtime_binding() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.status='DRAFT' THEN
        INSERT INTO agent_version_runtime (
            tenant_code, agent_version_id, backend, artifact_digest, state_schema_version,
            max_model_calls, max_tool_calls, max_group_tokens, max_group_cost_micros
        )
        SELECT NEW.tenant_code, NEW.id, r.backend, r.artifact_digest, r.state_schema_version,
               r.max_model_calls, r.max_tool_calls, r.max_group_tokens, r.max_group_cost_micros
          FROM agent_definition_version v
          JOIN agent_version_runtime r ON r.agent_version_id=v.id AND r.tenant_code=v.tenant_code
         WHERE v.tenant_code=NEW.tenant_code AND v.definition_id=NEW.definition_id AND v.version=NEW.version-1;
        INSERT INTO agent_version_runtime_audit (tenant_code, agent_version_id, actor, configuration)
        SELECT NEW.tenant_code, NEW.id, NEW.created_by, to_jsonb(r)
          FROM agent_version_runtime r
         WHERE r.tenant_code=NEW.tenant_code AND r.agent_version_id=NEW.id;
    END IF;
    RETURN NEW;
END $$;
