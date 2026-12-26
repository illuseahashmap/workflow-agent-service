package io.github.illuseahashmap.agent.runtime.application.graph;

import static io.github.illuseahashmap.agent.runtime.application.graph.GraphGatewayContract.require;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import io.github.illuseahashmap.agent.definition.domain.AgentDefinitionVersion;
import io.github.illuseahashmap.agent.runtime.application.AgentCandidateValidator;
import io.github.illuseahashmap.agent.runtime.application.AgentExecutionException;
import io.github.illuseahashmap.agent.runtime.application.AgentOutputSchemaValidator;
import io.github.illuseahashmap.agent.runtime.application.checkpoint.CheckpointContextPolicy;
import io.github.illuseahashmap.agent.runtime.application.checkpoint.TaskMemory;
import io.github.illuseahashmap.agent.runtime.application.port.GraphCognitionPort.History;
import io.github.illuseahashmap.agent.runtime.application.port.GraphRunAuthorityPort.AuthorizedRun;
import io.github.illuseahashmap.agent.runtime.domain.AgentFailure;
import io.github.illuseahashmap.agent.runtime.domain.AgentFailureCategory;
import io.github.illuseahashmap.agent.runtime.domain.ResultStatus;

import java.nio.charset.StandardCharsets;

/** Shared by graph VALIDATE and business acceptance; never repairs or calls a model. */
public final class GraphCandidateGate {
    private final AgentOutputSchemaValidator schemas;
    private final ObjectMapper json;
    private final CheckpointContextPolicy budget;
    private final io.github.illuseahashmap.agent.runtime.application.port.GraphExternalEvidencePort
            external;

    public GraphCandidateGate(
            AgentOutputSchemaValidator schemas, ObjectMapper json, CheckpointContextPolicy budget) {
        this(
                schemas,
                json,
                budget,
                io.github.illuseahashmap.agent.runtime.application.port.GraphExternalEvidencePort
                        .NONE);
    }

    public GraphCandidateGate(
            AgentOutputSchemaValidator schemas,
            ObjectMapper json,
            CheckpointContextPolicy budget,
            io.github.illuseahashmap.agent.runtime.application.port.GraphExternalEvidencePort
                    external) {
        this.external = external;
        this.schemas = schemas;
        this.json = json;
        this.budget = budget;
    }

    public void validate(AuthorizedRun run, AgentDefinitionVersion version, History history) {
        if (history.taskFacts() != null && !history.taskFacts().accepted()) {
            throw rejected(history.taskFacts().reason(), "Required subject-bound facts are not satisfied");
        }
        var codec = new GraphGatewayCodec();
        var policy = GraphToolPolicy.parseVersion(version, codec);
        if (policy != null && policy.version() == 2) {
            requireAuthorizedHistory(policy, history, codec);
        }
        JsonNode input =
                codec.read(
                                history.inputSnapshot().getBytes(StandardCharsets.UTF_8),
                                JsonNode.class)
                        .path("input");
        require(!input.isMissingNode() && !input.isNull());
        // Give missing, null or mistyped bound fields the same failure at both acceptance gates,
        // before a generic schema failure can trigger a format repair of an expert's decision.
        boolean bound = policy != null && policy.delegation() != null && policy.delegation().resultFields() != null;
        if (bound) {
            policy.validate(history, history.candidate() == null ? null : history.candidate().content(), codec);
        }
        new AgentCandidateValidator(schemas, json)
                .validate(
                        version,
                        history.candidate(),
                        output -> {
                            if (policy != null && !bound) {
                                policy.validate(history, output, codec);
                            }
                            var context =
                                    new TaskMemory.Context(
                                            run.binding().tenantCode(),
                                            run.binding().runId(),
                                            run.processInstanceId(),
                                            version,
                                            input.isTextual()
                                                    ? input.textValue()
                                                    : input.toString());
                            var memory = new TaskMemory(context, json, budget);
                            for (var original : history.tools()) {
                                var fact = external.verificationFact(run, original, true);
                                memory.observe(
                                        new TaskMemory.Receipt(
                                                fact.receiptRef(),
                                                fact.receiptRef(),
                                                fact.toolCode(),
                                                fact.argumentsJson(),
                                                fact.outputDigest()),
                                        fact.output());
                            }
                            memory.verify(output);
                        });
    }

    // VALIDATE and business completion both enforce the same frozen boundaries.
    private static void requireAuthorizedHistory(GraphToolPolicy policy, History history, GraphGatewayCodec codec) {
        var allowed = new java.util.HashSet<>(policy.scope(history, codec));
        if (history.route() != null) {
            var route = history.route().accepted();
            if (route == null || !allowed.containsAll(route.requestedTools())
                    || !route.requestedTools().containsAll(policy.required(history))) {
                throw rejected("GRAPH_FACT_REJECTED", "Route does not cover required evidence");
            }
            allowed.retainAll(route.requestedTools());
        }
        if (history.plan() != null && history.plan().accepted() == null) {
            throw rejected("GRAPH_FACT_REJECTED", "No accepted plan");
        }
        if (history.tools().stream().anyMatch(tool -> !allowed.contains(tool.toolCode()))) {
            throw rejected("GRAPH_FACT_REJECTED", "Evidence outside the authorized tool scope");
        }
    }

    private static AgentExecutionException rejected(String code, String message) {
        return new AgentExecutionException(new AgentFailure(
                code, AgentFailureCategory.RESULT_POLICY, false, ResultStatus.REJECTED, message));
    }
}
