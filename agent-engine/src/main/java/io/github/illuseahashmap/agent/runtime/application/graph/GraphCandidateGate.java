package io.github.illuseahashmap.agent.runtime.application.graph;

import static io.github.illuseahashmap.agent.runtime.application.graph.GraphGatewayContract.require;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import io.github.illuseahashmap.agent.definition.domain.AgentDefinitionVersion;
import io.github.illuseahashmap.agent.runtime.application.AgentCandidateValidator;
import io.github.illuseahashmap.agent.runtime.application.AgentOutputSchemaValidator;
import io.github.illuseahashmap.agent.runtime.application.checkpoint.CheckpointContextPolicy;
import io.github.illuseahashmap.agent.runtime.application.checkpoint.TaskMemory;
import io.github.illuseahashmap.agent.runtime.application.port.GraphCognitionPort.History;
import io.github.illuseahashmap.agent.runtime.application.port.GraphRunAuthorityPort.AuthorizedRun;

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
            throw new io.github.illuseahashmap.agent.runtime.application.AgentExecutionException(
                    new io.github.illuseahashmap.agent.runtime.domain.AgentFailure(
                            history.taskFacts().reason(),
                            io.github.illuseahashmap.agent.runtime.domain.AgentFailureCategory
                                    .RESULT_POLICY,
                            false,
                            io.github.illuseahashmap.agent.runtime.domain.ResultStatus.REJECTED,
                            "Required subject-bound facts are not satisfied"));
        }
        JsonNode input =
                new GraphGatewayCodec()
                        .read(
                                history.inputSnapshot().getBytes(StandardCharsets.UTF_8),
                                JsonNode.class)
                        .path("input");
        require(!input.isMissingNode() && !input.isNull());
        new AgentCandidateValidator(schemas, json)
                .validate(
                        version,
                        history.candidate(),
                        output -> {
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
}
