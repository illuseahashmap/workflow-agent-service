package io.github.illuseahashmap.agent.definition.application.dto;

import io.github.illuseahashmap.agent.definition.domain.AgentFailurePolicy;
import io.github.illuseahashmap.agent.definition.domain.AgentExecutionMode;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.util.List;

public record AgentVersionCommand(
        AgentExecutionMode executionMode,
        Long providerId,
        @Size(max = 128) String modelName,
        @Size(max = 20000) String systemPrompt,
        @Min(1) @Max(3600) int timeoutSeconds,
        @NotNull AgentFailurePolicy failurePolicy,
        @Size(max = 20000) String inputSchema,
        @Size(max = 20000) String outputSchema,
        List<@Size(max = 128) String> toolCodes,
        Long retrievalProfileVersionId,
        java.util.Map<String, Object> toolPolicy,
        Boolean clearToolPolicy
) {
    public AgentVersionCommand(
            AgentExecutionMode executionMode, Long providerId, String modelName, String systemPrompt,
            int timeoutSeconds, AgentFailurePolicy failurePolicy, String inputSchema, String outputSchema,
            List<String> toolCodes, Long retrievalProfileVersionId) {
        this(executionMode, providerId, modelName, systemPrompt, timeoutSeconds, failurePolicy,
                inputSchema, outputSchema, toolCodes, retrievalProfileVersionId, null, false);
    }


    public AgentVersionCommand {
        clearToolPolicy = Boolean.TRUE.equals(clearToolPolicy);
        executionMode = executionMode == null ? AgentExecutionMode.MODEL_ONLY : executionMode;
        toolCodes = toolCodes == null ? List.of() : List.copyOf(toolCodes);
    }

    public AgentVersionCommand(
            Long providerId, String modelName, String systemPrompt, int timeoutSeconds,
            AgentFailurePolicy failurePolicy, String inputSchema, String outputSchema) {
        this(AgentExecutionMode.MODEL_ONLY, providerId, modelName, systemPrompt,
                timeoutSeconds, failurePolicy, inputSchema, outputSchema, List.of(), null);
    }

    public AgentVersionCommand(
            Long providerId, String modelName, String systemPrompt, int timeoutSeconds,
            AgentFailurePolicy failurePolicy, String outputSchema) {
        this(AgentExecutionMode.MODEL_ONLY, providerId, modelName, systemPrompt,
                timeoutSeconds, failurePolicy, null, outputSchema, List.of(), null);
    }

    public AgentVersionCommand(
            AgentExecutionMode executionMode, Long providerId, String modelName, String systemPrompt,
            int timeoutSeconds, AgentFailurePolicy failurePolicy, String inputSchema, String outputSchema) {
        this(executionMode, providerId, modelName, systemPrompt, timeoutSeconds, failurePolicy,
                inputSchema, outputSchema, List.of(), null);
    }
}
