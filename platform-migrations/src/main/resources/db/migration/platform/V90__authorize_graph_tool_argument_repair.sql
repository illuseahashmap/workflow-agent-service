-- Tool argument repair shares the one-per-Run correction grant, with explicit published permission.
CREATE OR REPLACE FUNCTION require_graph_correction_policy() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
 IF NEW.operation_id LIKE 'tool:repair:%' THEN
  IF NEW.reason <> 'FORMAT_INVALID' OR NOT EXISTS(
    SELECT 1 FROM agent_run r JOIN agent_definition_version v
      ON v.tenant_code=r.tenant_code AND v.id=r.agent_version_id
    WHERE r.tenant_code=NEW.tenant_code AND r.id=NEW.run_id AND v.status='PUBLISHED'
      AND v.output_schema::jsonb->'x-graph-tool-argument-repair'='{"version":1}'::jsonb
  ) THEN
   RAISE EXCEPTION 'Tool argument repair requires frozen published permission';
  END IF;
 ELSIF NEW.reason='ROUTE_INVALID' THEN
  IF NOT EXISTS(SELECT 1 FROM agent_graph_route_policy p WHERE p.tenant_code=NEW.tenant_code AND p.run_id=NEW.run_id
    AND (p.policy_json::jsonb->>'allow_correction')::boolean) THEN
   RAISE EXCEPTION 'Route correction requires frozen permission';
  END IF;
 ELSIF NOT EXISTS(SELECT 1 FROM agent_graph_task_contract t WHERE t.tenant_code=NEW.tenant_code AND t.run_id=NEW.run_id) THEN
  RAISE EXCEPTION 'Checklist correction requires frozen task contract';
 END IF;
 RETURN NEW;
END $$;
