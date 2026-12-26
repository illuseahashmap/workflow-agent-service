package io.github.illuseahashmap.agent.runtime.infrastructure.persistence;

import com.fasterxml.jackson.databind.JsonNode;

import io.github.illuseahashmap.agent.runtime.application.graph.GraphDelegationPolicy;
import io.github.illuseahashmap.agent.runtime.application.graph.GraphGatewayCodec;
import io.github.illuseahashmap.agent.runtime.application.graph.GraphGatewayException;
import io.github.illuseahashmap.agent.runtime.application.port.AgentTool;

import java.nio.charset.StandardCharsets;
import java.util.Set;

/** A successful Run may still decline its assignment. Only settled technical failures can be retried. */
final class DelegationOutcome {
    private static final GraphGatewayCodec CODEC = new GraphGatewayCodec();
    private static final Set<String> TECHNICAL_FAILURES = Set.of(
            "GRAPH_MODEL_BUDGET_EXHAUSTED", "GRAPH_TOOL_BUDGET_EXHAUSTED",
            "GRAPH_LOGICAL_BUDGET_EXHAUSTED", "GRAPH_PHYSICAL_BUDGET_EXHAUSTED",
            "GRAPH_TOOL_RETRY_EXHAUSTED");

    private DelegationOutcome() {}

    static boolean canReassign(String status, String error) {
        return "TIMED_OUT".equals(status) && "AGENT_DEADLINE_EXCEEDED".equals(error)
                || "FAILED".equals(status) && error != null && TECHNICAL_FAILURES.contains(error);
    }

    static String display(String status, boolean active, String content) {
        return switch (status) {
            case "QUEUED", "RUNNING", "PAUSED" -> active ? "IN_PROGRESS" : "WAITING_HANDOFF";
            case "SUCCEEDED" -> opinion(content);
            case "FAILED", "CANCELLED", "TIMED_OUT" -> status;
            default -> "UNVERIFIED";
        };
    }

    static String opinion(String content) {
        if (content == null || content.length() > AgentTool.MAX_OUTPUT_CHARS) {
            return "UNVERIFIED";
        }
        try {
            var body = CODEC.read(content.getBytes(StandardCharsets.UTF_8), JsonNode.class);
            if (GraphDelegationPolicy.isBusinessOpinion(body)) {
                return "SUCCEEDED";
            }
            return body != null && "NOT_APPLICABLE".equals(body.path("delegationStatus").textValue())
                    ? "NOT_APPLICABLE" : "UNVERIFIED";
        } catch (GraphGatewayException invalid) {
            return "UNVERIFIED";
        }
    }
}
