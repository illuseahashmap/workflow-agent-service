package io.github.illuseahashmap.agent.runtime.infrastructure.persistence;

import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import java.util.LinkedHashMap;
import java.util.Map;

/** Read-only, tenant-scoped projection. Never copies graph facts into native execution tables. */
public final class JdbcGraphRunTraceQuery {
    private final NamedParameterJdbcTemplate jdbc;

    public JdbcGraphRunTraceQuery(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public Map<String, Object> find(Map<String, Object> key) {
        if (!Boolean.TRUE.equals(
                jdbc.queryForObject(
                        """
                        SELECT COUNT(*) > 0 FROM agent_run
                        WHERE tenant_code=:tenantCode AND id=:runId AND execution_backend='LANGGRAPH'
                        """,
                        key,
                        Boolean.class))) {
            return null;
        }
        var result = new LinkedHashMap<String, Object>();
        result.put("source", "LANGGRAPH_GOVERNED_LEDGER");
        var family = JdbcGraphFamilyLedger.summary(
                jdbc, (String) key.get("tenantCode"), Long.parseLong(key.get("runId").toString()));
        if (family != null) {
            result.put("familyBudget", family);
        }
        result.put(
                "models",
                jdbc.queryForList(
                        """
                        SELECT ordinal, operation_id AS "operationId", generation, physical_calls AS "physicalCalls",
                            CASE WHEN response_json IS NULL THEN 'AWAITING_RESPONSE' ELSE 'RETURNED' END AS status,
                            response_json::jsonb->>'actual_model' AS model,
                            response_json::jsonb->>'provider_request_id' AS "requestId",
                            response_json::jsonb->>'finish_reason' AS "finishReason",
                            (response_json::jsonb->>'input_tokens')::bigint AS "inputTokens",
                            (response_json::jsonb->>'output_tokens')::bigint AS "outputTokens",
                            (response_json::jsonb->>'reasoning_tokens')::bigint AS "reasoningTokens",
                            (response_json::jsonb->>'latency_millis')::bigint AS "latencyMillis",
                            left(response_json::jsonb->>'content',16384) AS content,
                            length(response_json::jsonb->>'content')>16384 AS truncated
                        FROM (
                            SELECT ordinal,operation_id,generation,physical_calls,response_json
                            FROM agent_graph_v2_model_call WHERE tenant_code=:tenantCode AND run_id=:runId
                            UNION ALL
                            SELECT ordinal,'v1-model:'||ordinal,generation,physical_calls,response_json
                            FROM agent_graph_model_call WHERE tenant_code=:tenantCode AND run_id=:runId
                        ) calls ORDER BY ordinal LIMIT 200
                        """,
                        key));
        result.put(
                "steps",
                jdbc.queryForList(
                        """
                        SELECT operation_id AS "operationId",kind AS type,tool_code AS tool,
                            CASE WHEN kind='ARGUMENTS' THEN 'PREPARED' ELSE 'RECEIPT_STORED' END AS status,
                            reference, left(body,16384) AS "detailJson",length(body)>16384 AS "detailTruncated"
                        FROM agent_graph_reference WHERE tenant_code=:tenantCode AND run_id=:runId AND kind='ARGUMENTS'
                        UNION ALL
                        SELECT r.operation_id,r.kind,r.tool_code,COALESCE(a.status,'RECEIPT_STORED'),r.reference,
                            left(a.output_snapshot,16384),length(a.output_snapshot)>16384
                        FROM agent_graph_reference r LEFT JOIN agent_tool_execution_audit a
                            ON a.tenant_code=r.tenant_code AND a.id::text=r.body::jsonb->>'audit_id'
                            AND a.idempotency_key=r.body::jsonb->>'idempotency_key'
                        WHERE r.tenant_code=:tenantCode AND r.run_id=:runId AND r.kind='TOOL_RECEIPT'
                        UNION ALL
                        SELECT operation_id,'VALIDATION',NULL,reason_code,NULL,
                            jsonb_build_object('reason',reason_code,'accepted',receipt_json::jsonb->'accepted',
                                'receiptRef',receipt_json::jsonb->'receipt_ref')::text,false
                        FROM agent_graph_v2_validation WHERE tenant_code=:tenantCode AND run_id=:runId
                        UNION ALL
                        SELECT request_digest,'VALIDATION',NULL,reason_code,NULL,
                            jsonb_build_object('reason',reason_code,'accepted',receipt_json::jsonb->'accepted')::text,false
                        FROM agent_graph_validation WHERE tenant_code=:tenantCode AND run_id=:runId
                        UNION ALL
                        SELECT operation_id,'ROUTE',NULL,CASE WHEN accepted THEN 'ACCEPTED' ELSE 'REJECTED' END,NULL,
                            left(route_json::text,16384),length(route_json::text)>16384
                        FROM agent_graph_route_verdict WHERE tenant_code=:tenantCode AND run_id=:runId
                        UNION ALL
                        SELECT operation_id,'PLAN',NULL,CASE WHEN accepted THEN 'ACCEPTED' ELSE 'REJECTED' END,NULL,
                            left(plan_json::text,16384),length(plan_json::text)>16384
                        FROM agent_graph_plan_verdict WHERE tenant_code=:tenantCode AND run_id=:runId
                        UNION ALL
                        SELECT operation_id,'SUMMARY',NULL,'STORED',reference,
                            left(jsonb_build_object('notes',notes,'parentRef',parent_ref)::text,16384),length(notes)>16000
                        FROM agent_graph_memory WHERE tenant_code=:tenantCode AND run_id=:runId
                        UNION ALL
                        SELECT operation_id,'READ_RESULT',NULL,status,reference,left(content,16384),length(content)>16384
                        FROM agent_graph_read_result WHERE tenant_code=:tenantCode AND run_id=:runId
                        UNION ALL
                        SELECT r.operation_id,o.operation_type,NULL,r.status,r.reference,left(r.content,16384),length(r.content)>16384
                        FROM agent_graph_memory_result r JOIN agent_graph_memory_operation o USING(tenant_code,run_id,operation_id)
                        WHERE r.tenant_code=:tenantCode AND r.run_id=:runId
                        UNION ALL
                        SELECT d.operation_id,'MEMORY_DELIVERY',NULL,
                            CASE WHEN c.response_json IS NOT NULL THEN 'RESPONSE_STORED' ELSE 'ASSEMBLED_DELIVERY_UNKNOWN' END,
                            NULL,left(d.manifest_json,16384),length(d.manifest_json)>16384
                        FROM agent_graph_memory_delivery d LEFT JOIN agent_graph_v2_model_call c USING(tenant_code,run_id,operation_id)
                        WHERE d.tenant_code=:tenantCode AND d.run_id=:runId
                        ORDER BY "operationId",type LIMIT 500
                        """,
                        key));
        result.put(
                "checkpointSummaries",
                jdbc.queryForList(
                        """
                        SELECT e.generation, d.status AS "dispatchStatus",d.completion_status AS "completionStatus",
                            d.completion_reason AS "completionReason", d.completed_at AS "completedAt",
                            COALESCE(d.observation_json::jsonb->>'checkpoint_id',d.checkpoint_id) AS "checkpointId",
                            d.observation_json::jsonb->>'status' AS "observedStatus",
                            d.completion_failures AS "completionFailures"
                        FROM agent_graph_execution e JOIN agent_graph_dispatch d
                            ON e.tenant_code=d.tenant_code AND e.run_id=d.run_id
                        WHERE e.tenant_code=:tenantCode AND e.run_id=:runId
                        """,
                        key));
        result.put(
                "recovery",
                jdbc.queryForList(
                        """
                        SELECT 'STOP' AS type,reason,stopped_at AS "createdAt" FROM agent_graph_run_stop
                        WHERE tenant_code=:tenantCode AND run_id=:runId
                        UNION ALL
                        SELECT 'CORRECTION',reason,created_at FROM agent_graph_correction
                        WHERE tenant_code=:tenantCode AND run_id=:runId
                        UNION ALL
                        SELECT operation_type,reason,created_at FROM agent_run_operation
                        WHERE tenant_code=:tenantCode AND agent_run_id=:runId
                        UNION ALL
                        SELECT 'TOOL_FAILURE',error_code,failed_at FROM agent_graph_tool_failure
                        WHERE tenant_code=:tenantCode AND run_id=:runId
                        ORDER BY "createdAt" LIMIT 500
                        """,
                        key));
        return result;
    }
}
