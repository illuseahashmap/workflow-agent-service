package io.github.illuseahashmap.agent.provider.application.port;

import java.time.Duration;
import java.util.List;

public record ModelProviderRequest(
        String baseUrl,
        String credential,
        String model,
        String systemPrompt,
        String userInput,
        Duration timeout,
        String traceId,
        List<ToolDefinition> tools,
        ToolResult toolResult,
        StructuredOutput structuredOutput,
        Integer maximumOutputTokens,
        ContextWindow contextWindow) {

    public ModelProviderRequest(
            String baseUrl,
            String credential,
            String model,
            String systemPrompt,
            String userInput,
            Duration timeout,
            String traceId,
            List<ToolDefinition> tools,
            ToolResult toolResult,
            StructuredOutput structuredOutput,
            Integer maximumOutputTokens) {
        this(
                baseUrl,
                credential,
                model,
                systemPrompt,
                userInput,
                timeout,
                traceId,
                tools,
                toolResult,
                structuredOutput,
                maximumOutputTokens,
                null);
    }

    public ModelProviderRequest withTimeout(Duration remaining) {
        return new ModelProviderRequest(
                baseUrl,
                credential,
                model,
                systemPrompt,
                userInput,
                remaining,
                traceId,
                tools,
                toolResult,
                structuredOutput,
                maximumOutputTokens,
                contextWindow);
    }

    public ModelProviderRequest(
            String baseUrl,
            String credential,
            String model,
            String systemPrompt,
            String userInput,
            Duration timeout,
            String traceId,
            List<ToolDefinition> tools,
            ToolResult toolResult,
            StructuredOutput structuredOutput) {
        this(
                baseUrl,
                credential,
                model,
                systemPrompt,
                userInput,
                timeout,
                traceId,
                tools,
                toolResult,
                structuredOutput,
                null);
    }

    public ModelProviderRequest withMaximumOutputTokens(int limit) {
        return new ModelProviderRequest(
                baseUrl,
                credential,
                model,
                systemPrompt,
                userInput,
                timeout,
                traceId,
                tools,
                toolResult,
                structuredOutput,
                limit,
                contextWindow);
    }

    public ModelProviderRequest withContextBudget(int contextTokens, int outputTokens, int safetyTokens) {
        return new ModelProviderRequest(
                baseUrl,
                credential,
                model,
                systemPrompt,
                userInput,
                timeout,
                traceId,
                tools,
                toolResult,
                structuredOutput,
                outputTokens,
                new ContextWindow(contextTokens, safetyTokens));
    }

    public ModelProviderRequest(
            String baseUrl,
            String credential,
            String model,
            String systemPrompt,
            String userInput,
            Duration timeout,
            String traceId) {
        this(
                baseUrl,
                credential,
                model,
                systemPrompt,
                userInput,
                timeout,
                traceId,
                List.of(),
                null,
                null);
    }

    public ModelProviderRequest(
            String baseUrl,
            String credential,
            String model,
            String systemPrompt,
            String userInput,
            Duration timeout,
            String traceId,
            List<ToolDefinition> tools,
            ToolResult toolResult) {
        this(
                baseUrl,
                credential,
                model,
                systemPrompt,
                userInput,
                timeout,
                traceId,
                tools,
                toolResult,
                null);
    }

    public ModelProviderRequest {
        if (maximumOutputTokens != null && maximumOutputTokens < 1) {
            throw new IllegalArgumentException("maximumOutputTokens must be positive");
        }
        if (contextWindow != null
                && (maximumOutputTokens == null
                        || (long) maximumOutputTokens + contextWindow.safetyTokens() >= contextWindow.contextTokens())) {
            throw new IllegalArgumentException("Context window must reserve room for input");
        }
        tools = tools == null ? List.of() : List.copyOf(tools);
    }

    public record ContextWindow(int contextTokens, int safetyTokens) {
        public ContextWindow {
            if (contextTokens <= 0 || safetyTokens <= 0) {
                throw new IllegalArgumentException("Context and safety tokens must be positive");
            }
        }
    }

    public record ToolDefinition(
            String name, String description, String inputSchema, String capabilityType) {
        public ToolDefinition(String name, String description, String inputSchema) {
            this(name, description, inputSchema, "DIRECT");
        }

        public ToolDefinition {
            capabilityType =
                    capabilityType == null || capabilityType.isBlank() ? "DIRECT" : capabilityType;
        }
    }

    public record ToolResult(String callId, String toolName, String argumentsJson, String output) {}

    /** Provider-neutral request for a JSON response constrained by a named schema. */
    public record StructuredOutput(String name, String jsonSchema) {}
}
