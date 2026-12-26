package io.github.illuseahashmap.agent.runtime.application.impl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import io.github.illuseahashmap.agent.runtime.application.AgentExecutionException;
import io.github.illuseahashmap.agent.runtime.application.AgentToolRegistry;
import io.github.illuseahashmap.agent.runtime.application.graph.GraphGatewayCodec;
import io.github.illuseahashmap.agent.runtime.application.graph.GraphGatewayContract.Invocation;
import io.github.illuseahashmap.agent.runtime.application.graph.GraphGatewayException;
import io.github.illuseahashmap.agent.runtime.application.port.AgentTool;
import io.github.illuseahashmap.agent.runtime.application.port.GraphDelegationPort;
import io.github.illuseahashmap.agent.runtime.application.port.GraphRunAuthorityPort.AuthorizedRun;
import io.github.illuseahashmap.agent.runtime.domain.AgentFailure;
import io.github.illuseahashmap.agent.runtime.domain.AgentFailureCategory;
import io.github.illuseahashmap.agent.runtime.domain.ResultStatus;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/** Only Graph v2 can turn this tool intent into a durable child and a resumable wait. */
@Component
public final class DelegationAgentTool implements AgentTool {
    public static final String CODE = "delegate_agent";
    private static final Set<String> TERMINAL =
            Set.of("SUCCEEDED", "FAILED", "TIMED_OUT", "NOT_APPLICABLE");
    private final Supplier<GraphDelegationPort> port;
    private final Supplier<AgentToolRegistry> registry;
    private final GraphGatewayCodec codec = new GraphGatewayCodec();

    @Autowired
    public DelegationAgentTool(ObjectProvider<GraphDelegationPort> port,
            ObjectProvider<AgentToolRegistry> registry) {
        this(port::getIfAvailable, registry::getObject);
    }

    public DelegationAgentTool(Supplier<GraphDelegationPort> port, Supplier<AgentToolRegistry> registry) {
        this.port = port;
        this.registry = registry;
    }

    @Override public String name() { return CODE; }

    @Override public String inputSchema() {
        return """
                {"type":"object","properties":{"expert":{"type":"string"}},"required":["expert"],"additionalProperties":false}
                """.trim();
    }

    @Override public Result execute(Request request) { throw denied(); }

    public Optional<String> delegate(AuthorizedRun parent, Invocation invocation, Map<String, Object> arguments) {
        if (parent.binding().stateSchemaVersion() != 2 || !"TOOL".equals(invocation.kind())
                || !CODE.equals(invocation.tool().toolCode())
                || !invocation.operationId().equals(invocation.tool().argumentsRef())
                || !invocation.operationId().matches("intent:[0-9a-f-]{36}")
                || arguments.size() != 1 || !(arguments.get("expert") instanceof String expert)
                || expert.isBlank()) {
            throw denied();
        }
        var outcome = verified(() -> requiredPort().delegate(parent, invocation, expert));
        if (outcome == null || outcome.childRunId() < 1 || outcome.childRunId() == parent.binding().runId()
                || !expert.equals(outcome.expert()) || outcome.status() == null
                || ("SUCCEEDED".equals(outcome.status()) != (outcome.content() != null))) {
            throw denied();
        }
        if ("WAITING".equals(outcome.status())) {
            return Optional.empty();
        }
        if (!TERMINAL.contains(outcome.status())) {
            throw denied();
        }
        var envelope = JsonNodeFactory.instance.objectNode()
                .put("childRunId", outcome.childRunId()).put("operation", invocation.operationId())
                .put("expert", expert).put("status", outcome.status()).putNull("content");
        if (outcome.content() != null) {
            envelope.set("content", object(outcome.content()));
        }
        return Optional.of(envelope.toString());
    }

    /** Recheck child ownership and every child tool grant on reads, replay and final validation. */
    @Override public void validateResultAccess(ResultAccessContext parent, String output) {
        var envelope = object(output);
        var id = envelope.path("childRunId");
        String operation = envelope.path("operation").textValue();
        String expert = envelope.path("expert").textValue();
        String status = envelope.path("status").textValue();
        if (envelope.size() != 5 || !id.isIntegralNumber() || !id.canConvertToLong()
                || id.longValue() < 1 || parent.runId() < 1 || parent.runId() == id.longValue()
                || operation == null || !operation.matches("intent:[0-9a-f-]{36}")
                || expert == null || expert.isBlank() || status == null || !TERMINAL.contains(status)
                || !("SUCCEEDED".equals(status)
                    ? envelope.path("content").isObject() : envelope.path("content").isNull())) {
            throw denied();
        }
        var content = envelope.path("content");
        var child = verified(() -> requiredPort().childContext(parent, id.longValue(), operation, expert,
                status, content.isNull() ? null : content.toString()));
        if (child == null || child.runId() != id.longValue() || !parent.tenantCode().equals(child.tenantCode())
                || child.principalId() == null || !Objects.equals(parent.principalId(), child.principalId())) {
            throw denied();
        }
        registry.get().validateDelegatedResultAccess(child, parent.runId(), "SUCCEEDED".equals(status));
    }

    private JsonNode object(String json) {
        if (json == null || json.length() > MAX_OUTPUT_CHARS) {
            throw denied();
        }
        try {
            var node = codec.read(json.getBytes(StandardCharsets.UTF_8), JsonNode.class);
            if (!node.isObject()) {
                throw denied();
            }
            return node;
        } catch (GraphGatewayException malformed) {
            throw denied();
        }
    }

    private static <T> T verified(Supplier<T> lookup) {
        try {
            return lookup.get();
        } catch (GraphGatewayException failure) {
            // A revoked grant or indeterminate child must stop the parent, never trigger reassignment.
            switch (failure.code()) {
                case AUTHORITY_DENIED, REFERENCE_DENIED, INVALID_REQUEST, BINDING_MISMATCH -> throw denied();
                case TOOL_REJECTED, TOOL_OUTCOME_UNKNOWN -> throw new AgentExecutionException(new AgentFailure(
                        "AGENT_DELEGATION_OUTCOME_BLOCKED", AgentFailureCategory.RESULT_POLICY,
                        false, ResultStatus.REJECTED, "Specialist outcome cannot authorize a new assignment"));
                case TOOL_BUDGET_EXHAUSTED, DEADLINE_EXPIRED -> throw new AgentExecutionException(
                        new AgentFailure("AGENT_DELEGATION_BUDGET_EXHAUSTED", AgentFailureCategory.TOOL_PROTOCOL,
                                false, ResultStatus.FAILED, "Insufficient remaining delegation budget"));
                default -> throw failure;
            }
        }
    }

    private GraphDelegationPort requiredPort() {
        var available = port.get();
        if (available == null) { throw denied(); }
        return available;
    }

    private static AgentExecutionException denied() {
        return new AgentExecutionException(new AgentFailure("AGENT_TOOL_NOT_AUTHORIZED",
                AgentFailureCategory.TOOL_PROTOCOL, false, ResultStatus.FAILED, "Child delegation denied"));
    }
}
