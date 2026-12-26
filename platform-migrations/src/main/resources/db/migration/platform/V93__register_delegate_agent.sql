-- Visibility does not confer authority. Publication and each delegation require an
-- explicit v2 allowlist, an eligible child version and the effective node grant.
SELECT set_config('app.system_worker','true',true);

INSERT INTO agent_tool_definition(tool_code,tool_name,input_schema,read_only)
VALUES ('delegate_agent','Consult a published specialist',
        '{"type":"object","properties":{"expert":{"type":"string"}},"required":["expert"],"additionalProperties":false}',TRUE);

INSERT INTO agent_tool_tenant_grant(tenant_code,tool_code)
SELECT tenant_code,'delegate_agent' FROM workflow_tenant
ON CONFLICT (tenant_code,tool_code) DO NOTHING;

CREATE OR REPLACE FUNCTION grant_builtin_agent_tools()
RETURNS TRIGGER
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
BEGIN
    INSERT INTO agent_tool_tenant_grant (tenant_code,tool_code)
    VALUES (NEW.tenant_code, 'agent_run_status'),
           (NEW.tenant_code, 'workflow_process_context'),
           (NEW.tenant_code, 'knowledge_search'),
           (NEW.tenant_code, 'delegate_agent')
    ON CONFLICT (tenant_code,tool_code) DO NOTHING;
    RETURN NEW;
END;
$$;
