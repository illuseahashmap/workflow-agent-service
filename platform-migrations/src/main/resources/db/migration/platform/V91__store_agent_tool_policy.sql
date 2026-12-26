-- Policies belong to an AgentVersion. Published legacy contracts stay byte-for-byte unchanged.
ALTER TABLE agent_definition_version
    ADD COLUMN tool_policy_json jsonb,
    ADD CONSTRAINT ck_agent_version_tool_policy_object
        CHECK (tool_policy_json IS NULL OR jsonb_typeof(tool_policy_json) = 'object');

-- Apply the same immutability rule on direct updates as on the publication API.
CREATE FUNCTION guard_published_tool_policy() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF OLD.status = 'PUBLISHED' AND (
        OLD.tool_policy_json IS DISTINCT FROM NEW.tool_policy_json
        OR (OLD.tool_policy_json IS NOT NULL AND NEW.status IS DISTINCT FROM OLD.status)
    ) THEN
        RAISE EXCEPTION 'Published Agent tool policy is immutable';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER guard_published_tool_policy BEFORE UPDATE OF tool_policy_json, status ON agent_definition_version
    FOR EACH ROW EXECUTE FUNCTION guard_published_tool_policy();
