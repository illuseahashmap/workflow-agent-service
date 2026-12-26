package io.github.illuseahashmap.agent.runtime.infrastructure.persistence;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

/**
 * Run-lifetime caps across the root and all its children, including terminal and retried work.
 * Called under the current Run lock after checking its exclusive turn. Handoff takes that lock
 * too, so the family cannot have two concurrent writers. Do not lock the parent from a child:
 * cancellation takes locks in the opposite direction.
 */
record JdbcGraphFamilyBudget(
        long root,
        boolean delegated,
        boolean hasChildren,
        boolean pendingChild,
        int logical,
        int physical,
        int validations,
        int modelCalls,
        int toolCalls,
        boolean memoryV2) {
    static JdbcGraphFamilyBudget load(NamedParameterJdbcTemplate jdbc, MapSqlParameterSource key) {
        return jdbc.queryForObject(
                """
                SELECT p.id, r.parent_run_id IS NOT NULL AS delegated,
                       EXISTS (SELECT 1 FROM agent_run c WHERE c.tenant_code=:tenant
                               AND c.parent_run_id=r.id) AS has_children,
                       EXISTS (SELECT 1 FROM agent_run c WHERE c.tenant_code=:tenant AND c.parent_run_id=r.id
                               AND c.status IN ('QUEUED','RUNNING','PAUSED')) AS pending_child,
                       b.logical_limit,b.physical_limit,b.validation_limit,
                       (e.binding_json::jsonb->>'max_model_calls')::int AS models,
                       (e.binding_json::jsonb->>'max_tool_calls')::int AS tools,
                       m.policy_json::jsonb->>'version'='2' AS memory_v2
                FROM agent_run r JOIN agent_run p ON p.tenant_code=r.tenant_code AND p.id=COALESCE(r.parent_run_id,r.id)
                JOIN agent_graph_run_budget b ON b.tenant_code=p.tenant_code AND b.run_id=p.id
                JOIN agent_graph_execution e ON e.tenant_code=p.tenant_code AND e.run_id=p.id
                LEFT JOIN agent_graph_memory_policy m ON m.tenant_code=p.tenant_code AND m.run_id=p.id
                WHERE r.tenant_code=:tenant AND r.id=:run
                """,
                key,
                (rs, n) ->
                        new JdbcGraphFamilyBudget(
                                rs.getLong("id"),
                                rs.getBoolean("delegated"),
                                rs.getBoolean("has_children"),
                                rs.getBoolean("pending_child"),
                                rs.getInt("logical_limit"),
                                rs.getInt("physical_limit"),
                                rs.getInt("validation_limit"),
                                rs.getInt("models"),
                                rs.getInt("tools"),
                                rs.getBoolean("memory_v2")));
    }

    boolean allows(
            NamedParameterJdbcTemplate jdbc,
            MapSqlParameterSource key,
            String kind,
            boolean isPhysical) {
        if (!delegated && !hasChildren) {
            return true; // Local checks alone suffice for an ordinary Run.
        }
        // Leave the root one model invocation (logical and physical) and one validation.
        int reserve = delegated ? 1 : 0;
        boolean validation = "VALIDATE".equals(kind);
        boolean sharesValidation = !isPhysical && (validation || (!memoryV2 && "READ_RESULT".equals(kind)));
        int totalLimit = (isPhysical ? physical : logical) - reserve;
        int kindLimit =
                sharesValidation
                        ? validations - reserve
                        : switch (kind) {
                            case "MODEL" -> modelCalls - reserve;
                            case "TOOL" -> toolCalls;
                            default -> totalLimit;
                        };
        // Count attempts, even if their outcome is unknown or the generation was fenced.
        String attempts =
                isPhysical
                        ? " JOIN agent_graph_budget_call a USING(tenant_code,run_id,operation_id)"
                        : "";
        return Boolean.TRUE.equals(
                jdbc.queryForObject(
                        """
                        SELECT (:validation OR count(*) FILTER (WHERE o.kind<>'VALIDATE') < :totalLimit)
                           AND count(*) FILTER (WHERE o.kind=:kind OR
                                (:combined AND o.kind IN ('VALIDATE','READ_RESULT'))) < :kindLimit
                        FROM agent_graph_budget_operation o %s
                        JOIN agent_run r ON r.tenant_code=o.tenant_code AND r.id=o.run_id
                        WHERE o.tenant_code=:tenant AND (r.id=:root OR r.parent_run_id=:root)
                        """.formatted(attempts),
                        key.addValue("validation", validation)
                                .addValue("combined", sharesValidation && !memoryV2)
                                .addValue("totalLimit", totalLimit)
                                .addValue("kindLimit", kindLimit)
                                .addValue("root", root),
                        Boolean.class));
    }
}
