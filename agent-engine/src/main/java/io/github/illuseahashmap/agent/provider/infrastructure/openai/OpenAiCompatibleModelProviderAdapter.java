package io.github.illuseahashmap.agent.provider.infrastructure.openai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.github.illuseahashmap.agent.provider.application.port.ModelProviderCapabilities;
import io.github.illuseahashmap.agent.provider.application.port.ModelProviderException;
import io.github.illuseahashmap.agent.provider.application.port.ModelProviderFailureKind;
import io.github.illuseahashmap.agent.provider.application.port.ModelProviderPort;
import io.github.illuseahashmap.agent.provider.application.port.ModelProviderRequest;
import io.github.illuseahashmap.agent.provider.application.port.ModelProviderResponse;
import io.github.illuseahashmap.agent.provider.application.port.ModelProviderWire;
import io.github.illuseahashmap.agent.provider.domain.AgentProviderType;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Locale;

@Component
@ConditionalOnProperty(name = "workflow.agent.provider.openai.adapter", havingValue = "legacy")
public class OpenAiCompatibleModelProviderAdapter implements ModelProviderPort.Http {

    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(10);

    private final ObjectMapper objectMapper;
    private final HttpClient httpClient;
    private final ProviderEndpointValidator endpointValidator;
    private final int maximumResponseBytes;
    private final ProviderContextBudget contextBudget;

    public OpenAiCompatibleModelProviderAdapter(
            ObjectMapper objectMapper, ProviderEndpointValidator endpointValidator, int maximumResponseBytes) {
        this(objectMapper, endpointValidator, maximumResponseBytes, ProviderContextBudget.REQUEST_ONLY);
    }

    @Autowired
    OpenAiCompatibleModelProviderAdapter(
            ObjectMapper objectMapper,
            ProviderEndpointValidator endpointValidator,
            @Value("${workflow.agent.provider.egress.maximum-response-bytes:1048576}")
                    int maximumResponseBytes,
            ProviderContextBudget contextBudget) {
        this.contextBudget = contextBudget;
        this.objectMapper = objectMapper;
        this.endpointValidator = endpointValidator;
        this.maximumResponseBytes =
                Math.max(1024, Math.min(maximumResponseBytes, 10 * 1024 * 1024));
        this.httpClient = HttpClient.newBuilder().connectTimeout(CONNECT_TIMEOUT).build();
    }

    public OpenAiCompatibleModelProviderAdapter(ObjectMapper objectMapper) {
        // The one-argument constructor is retained for isolated adapter tests; Spring uses the
        // strict bean above.
        this(objectMapper, new ProviderEndpointValidator(true), 1024 * 1024);
    }

    @Override
    public AgentProviderType providerType() {
        return AgentProviderType.OPENAI_COMPATIBLE;
    }

    @Override
    public ModelProviderCapabilities capabilities(String baseUrl) {
        boolean responses = isResponsesEndpoint(endpointUri(baseUrl));
        return new ModelProviderCapabilities(
                responses ? "OPENAI_RESPONSES_COMPATIBLE" : "OPENAI_CHAT_COMPLETIONS_COMPATIBLE",
                !responses,
                false,
                false,
                true);
    }

    @Override
    public void preflight(ModelProviderRequest request) {
        if (request.contextWindow() != null || contextBudget.contextTokens() > 0) {
            validate(request);
            payload(request, isResponsesEndpoint(endpointUri(request.baseUrl())));
        }
    }

    @Override
    public java.util.OptionalInt defaultOutputLimit() {
        return contextBudget.defaultOutputLimit();
    }

    @Override
    public void preflightBudgeted(ModelProviderRequest request, ModelProviderWire.Terms terms) {
        validate(request);
        boolean responses = isResponsesEndpoint(endpointUri(request.baseUrl()));
        GovernedHttpTransport.checkBudget(payload(request, responses), responses, java.util.Objects.requireNonNull(terms));
    }

    private byte[] payload(ModelProviderRequest request, boolean responsesApi) {
        var effective = contextBudget.withDefaults(request);
        try {
            byte[] bytes = requestBody(effective, responsesApi).getBytes(java.nio.charset.StandardCharsets.UTF_8);
            ProviderContextBudget.check(bytes, contextBudget.inputAllowance(effective));
            return bytes;
        } catch (IOException failure) {
            throw new ModelProviderException(
                    "PROVIDER_REQUEST_INVALID",
                    ModelProviderFailureKind.PERMANENT,
                    "Model request serialization failed",
                    failure);
        }
    }

    @Override
    public ModelProviderResponse invoke(ModelProviderRequest request) {
        return invokeOnce(request, null);
    }

    @Override
    public ModelProviderResponse invokeBound(ModelProviderRequest request, ModelProviderWire wire) {
        return invokeOnce(request, java.util.Objects.requireNonNull(wire));
    }

    private ModelProviderResponse invokeOnce(ModelProviderRequest request, ModelProviderWire wire) {
        validate(request);
        long startedNanos = System.nanoTime();
        try {
            URI endpoint = endpointUri(request.baseUrl());
            boolean responsesApi = isResponsesEndpoint(endpoint);
            byte[] payload = payload(request, responsesApi);
            endpointValidator.validate(endpoint);
            HttpRequest httpRequest =
                    HttpRequest.newBuilder(endpoint)
                            .timeout(request.timeout())
                            .header("Authorization", "Bearer " + request.credential())
                            .header("Content-Type", "application/json")
                            .header("Accept", "application/json")
                            .POST(HttpRequest.BodyPublishers.ofByteArray(payload))
                            .build();
            var attempts = new ModelProviderException.HttpAttempts();
            attempts.started();
            HttpResponse<InputStream> response =
                    GovernedHttpTransport.send(
                            httpRequest,
                            payload,
                            httpClient,
                            endpointValidator,
                            maximumResponseBytes,
                            wire);
            String responseBody;
            try (InputStream body = response.body()) {
                byte[] bytes = body.readNBytes(maximumResponseBytes + 1);
                if (bytes.length > maximumResponseBytes) {
                    throw new ModelProviderException(
                            "PROVIDER_RESPONSE_TOO_LARGE",
                            ModelProviderFailureKind.PERMANENT,
                            "Model Provider response exceeded the configured size limit");
                }
                responseBody = new String(bytes, java.nio.charset.StandardCharsets.UTF_8);
            }
            long latencyMillis = Duration.ofNanos(System.nanoTime() - startedNanos).toMillis();
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                attempts.completed(response.statusCode());
                throw attempts.classify(httpFailure(response.statusCode(), responseBody));
            }
            return parseResponse(responseBody, latencyMillis, responsesApi);
        } catch (GovernedHttpTransport.ResponseTooLargeException exception) {
            throw new ModelProviderException(
                    "PROVIDER_RESPONSE_TOO_LARGE",
                    ModelProviderFailureKind.PERMANENT,
                    "Model Provider response exceeded the configured size limit",
                    exception);
        } catch (java.net.http.HttpTimeoutException exception) {
            throw new ModelProviderException(
                    "PROVIDER_TIMEOUT",
                    ModelProviderFailureKind.TIMEOUT,
                    "Model Provider request timed out",
                    exception);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new ModelProviderException(
                    "PROVIDER_INTERRUPTED",
                    ModelProviderFailureKind.RETRYABLE,
                    "Model Provider request was interrupted",
                    exception);
        } catch (IOException exception) {
            throw new ModelProviderException(
                    "PROVIDER_UNAVAILABLE",
                    ModelProviderFailureKind.RETRYABLE,
                    "Model Provider is unavailable",
                    exception);
        }
    }

    private String requestBody(ModelProviderRequest request, boolean responsesApi)
            throws IOException {
        ObjectNode body = objectMapper.createObjectNode();
        body.put("model", request.model());
        if (request.maximumOutputTokens() != null) {
            body.put(
                    responsesApi ? "max_output_tokens" : "max_completion_tokens",
                    request.maximumOutputTokens());
        }
        if (responsesApi) {
            if (StringUtils.hasText(request.systemPrompt())) {
                body.put("instructions", request.systemPrompt());
            }
            // DeepSeek Ark's compatible Responses endpoint currently accepts the
            // textual input contract, but rejects the OpenAI Responses `tools`
            // payload. The runtime still injects the governed tool contract into
            // instructions and validates every legacy TOOL_CALL server-side.
            // Native tools remain enabled for Chat Completions below.
            body.put("input", request.userInput());
            return objectMapper.writeValueAsString(body);
        }
        body.put("stream", false);
        ArrayNode messages = body.putArray("messages");
        if (StringUtils.hasText(request.systemPrompt())) {
            messages.addObject().put("role", "system").put("content", request.systemPrompt());
        }
        messages.addObject().put("role", "user").put("content", request.userInput());
        if (request.toolResult() != null) {
            ObjectNode assistant = messages.addObject().put("role", "assistant");
            ArrayNode calls = assistant.putArray("tool_calls");
            ObjectNode call =
                    calls.addObject()
                            .put("id", request.toolResult().callId())
                            .put("type", "function")
                            .putObject("function");
            call.put("name", request.toolResult().toolName());
            call.put("arguments", request.toolResult().argumentsJson());
            messages.addObject()
                    .put("role", "tool")
                    .put("tool_call_id", request.toolResult().callId())
                    .put("content", request.toolResult().output());
        }
        addChatTools(body, request.tools());
        return objectMapper.writeValueAsString(body);
    }

    private void addChatTools(ObjectNode body, List<ModelProviderRequest.ToolDefinition> tools) {
        if (tools.isEmpty()) {
            return;
        }
        ArrayNode definitions = body.putArray("tools");
        for (ModelProviderRequest.ToolDefinition tool : tools) {
            ObjectNode function =
                    definitions.addObject().put("type", "function").putObject("function");
            function.put("name", tool.name());
            function.put("description", tool.description());
            function.set("parameters", schema(tool.inputSchema()));
        }
    }

    private void addResponsesTools(ObjectNode body, List<ModelProviderRequest.ToolDefinition> tools)
            throws IOException {
        if (tools.isEmpty()) {
            return;
        }
        ArrayNode definitions = body.putArray("tools");
        for (ModelProviderRequest.ToolDefinition tool : tools) {
            ObjectNode definition = definitions.addObject().put("type", "function");
            definition.put("name", tool.name());
            definition.put("description", tool.description());
            definition.set("parameters", schema(tool.inputSchema()));
        }
    }

    private JsonNode schema(String schema) {
        try {
            return objectMapper.readTree(schema);
        } catch (IOException exception) {
            return objectMapper.createObjectNode().put("type", "object");
        }
    }

    private ModelProviderResponse parseResponse(
            String responseBody, long latencyMillis, boolean responsesApi) {
        try {
            JsonNode root = objectMapper.readTree(responseBody);
            return responsesApi
                    ? parseResponsesApiResponse(root, latencyMillis)
                    : parseChatCompletionResponse(root, latencyMillis);
        } catch (ModelProviderException exception) {
            throw exception;
        } catch (IOException exception) {
            throw new ModelProviderException(
                    "PROVIDER_INVALID_RESPONSE",
                    ModelProviderFailureKind.PERMANENT,
                    "Model Provider returned an invalid response",
                    exception);
        }
    }

    private ModelProviderResponse parseChatCompletionResponse(JsonNode root, long latencyMillis) {
        JsonNode choice = root.path("choices").path(0);
        JsonNode message = choice.path("message");
        ModelProviderResponse.ToolCall toolCall = parseChatToolCall(message.path("tool_calls"));
        String content = message.path("content").asText(null);
        if (!StringUtils.hasText(content) && toolCall != null) {
            content = "";
        }
        if (toolCall == null) {
            requireContent(content);
        }
        JsonNode usage = root.path("usage");
        int reasoningTokens =
                usage.path("completion_tokens_details").path("reasoning_tokens").asInt(0);
        return new ModelProviderResponse(
                content,
                root.path("model").asText(null),
                root.path("id").asText(null),
                choice.path("finish_reason").asText(null),
                usage.path("prompt_tokens").asInt(0),
                usage.path("completion_tokens").asInt(0),
                reasoningTokens,
                latencyMillis,
                toolCall);
    }

    private ModelProviderResponse parseResponsesApiResponse(JsonNode root, long latencyMillis) {
        String content = root.path("output_text").asText(null);
        if (!StringUtils.hasText(content)) {
            content = findOutputText(root.path("output"));
        }
        ModelProviderResponse.ToolCall toolCall = parseResponsesToolCall(root.path("output"));
        if (!StringUtils.hasText(content) && toolCall != null) {
            content = "";
        }
        if (toolCall == null) {
            requireContent(content);
        }
        JsonNode usage = root.path("usage");
        int reasoningTokens = usage.path("output_tokens_details").path("reasoning_tokens").asInt(0);
        return new ModelProviderResponse(
                content,
                root.path("model").asText(null),
                root.path("id").asText(null),
                root.path("status").asText(null),
                usage.path("input_tokens").asInt(0),
                usage.path("output_tokens").asInt(0),
                reasoningTokens,
                latencyMillis,
                toolCall);
    }

    private ModelProviderResponse.ToolCall parseChatToolCall(JsonNode calls) {
        if (!calls.isArray() || calls.isEmpty()) {
            return null;
        }
        JsonNode call = calls.path(0);
        String name = call.path("function").path("name").asText(null);
        String arguments = call.path("function").path("arguments").asText(null);
        return StringUtils.hasText(name) && arguments != null
                ? new ModelProviderResponse.ToolCall(name, arguments, call.path("id").asText(null))
                : null;
    }

    private ModelProviderResponse.ToolCall parseResponsesToolCall(JsonNode output) {
        if (!output.isArray()) {
            return null;
        }
        for (JsonNode item : output) {
            if ("function_call".equals(item.path("type").asText())
                    && StringUtils.hasText(item.path("name").asText(null))) {
                return new ModelProviderResponse.ToolCall(
                        item.path("name").asText(),
                        item.path("arguments").asText("{}"),
                        item.path("call_id").asText(null));
            }
        }
        return null;
    }

    private String findOutputText(JsonNode output) {
        for (JsonNode item : output) {
            for (JsonNode content : item.path("content")) {
                if ("output_text".equals(content.path("type").asText())) {
                    String text = content.path("text").asText(null);
                    if (StringUtils.hasText(text)) {
                        return text;
                    }
                }
            }
        }
        return null;
    }

    private void requireContent(String content) {
        if (!StringUtils.hasText(content)) {
            throw new ModelProviderException(
                    "PROVIDER_EMPTY_RESPONSE",
                    ModelProviderFailureKind.PERMANENT,
                    "Model Provider returned an empty response");
        }
    }

    private ModelProviderException httpFailure(int statusCode, String responseBody) {
        if (statusCode == 429 && ProviderUsageLimit.exceeded(objectMapper, responseBody)) {
            return new ModelProviderException(
                    "PROVIDER_USAGE_LIMIT_EXCEEDED",
                    ModelProviderFailureKind.PERMANENT,
                    "Model Provider usage limit requires operator intervention");
        }
        ModelProviderFailureKind failureKind =
                statusCode == 408 || statusCode == 409 || statusCode == 429 || statusCode >= 500
                        ? ModelProviderFailureKind.RETRYABLE
                        : ModelProviderFailureKind.PERMANENT;
        String errorCode = remoteErrorCode(responseBody);
        if (errorCode == null) {
            errorCode =
                    switch (statusCode) {
                        case 401, 403 -> "PROVIDER_AUTHENTICATION_FAILED";
                        case 404 -> "PROVIDER_ENDPOINT_NOT_FOUND";
                        case 429 -> "PROVIDER_RATE_LIMITED";
                        default ->
                                statusCode >= 500
                                        ? "PROVIDER_UNAVAILABLE"
                                        : "PROVIDER_REQUEST_REJECTED";
                    };
        }
        return new ModelProviderException(
                errorCode,
                failureKind,
                "Model Provider request failed with HTTP " + statusCode,
                safeRemoteDetail(responseBody));
    }

    /**
     * Extracts only a short, non-secret operator hint; raw provider payloads are never persisted.
     */
    private String safeRemoteDetail(String responseBody) {
        if (!StringUtils.hasText(responseBody)) {
            return null;
        }
        try {
            JsonNode root = objectMapper.readTree(responseBody);
            String detail =
                    firstText(
                            root.path("error").path("message"),
                            root.path("message"),
                            root.path("error").path("detail"));
            if (!StringUtils.hasText(detail)) {
                return null;
            }
            String cleaned = detail.replaceAll(
                            "(?i)(api[-_ ]?key|authorization|bearer|token)\\s*[:=]\\s*"
                                    + "(?:(?:bearer|basic)\\s+)?[^,;\\s]+",
                            "$1=[REDACTED]")
                    .replaceAll("(?i)\\b(bearer|basic)\\s+[^,;\\s]+", "$1=[REDACTED]")
                    .replaceAll("[\\r\\n\\t]+", " ")
                    .strip();
            // Redaction and whitespace normalization can shorten the text. Formatting a hint
            // must never obscure a complete HTTP rejection or leave its physical permit held.
            return cleaned.substring(0, Math.min(400, cleaned.length()));
        } catch (IOException exception) {
            return null;
        }
    }

    private String remoteErrorCode(String responseBody) {
        if (!StringUtils.hasText(responseBody)) {
            return null;
        }
        try {
            JsonNode root = objectMapper.readTree(responseBody);
            String remoteCode =
                    firstText(
                            root.path("error").path("code"),
                            root.path("error").path("type"),
                            root.path("code"));
            if (!StringUtils.hasText(remoteCode)) {
                return null;
            }
            String normalized =
                    remoteCode
                            .toUpperCase(Locale.ROOT)
                            .replaceAll("[^A-Z0-9]+", "_")
                            .replaceAll("^_+|_+$", "");
            if (!StringUtils.hasText(normalized)) {
                return null;
            }
            int maximumRemoteCodeLength = 55;
            return "PROVIDER_"
                    + normalized.substring(
                            0, Math.min(normalized.length(), maximumRemoteCodeLength));
        } catch (IOException exception) {
            return null;
        }
    }

    private String firstText(JsonNode... nodes) {
        for (JsonNode node : nodes) {
            String value = node.asText(null);
            if (StringUtils.hasText(value)) {
                return value;
            }
        }
        return null;
    }

    private URI endpointUri(String baseUrl) {
        String normalized = baseUrl.strip();
        while (normalized.endsWith("/")) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        if (normalized.endsWith("/chat/completions") || normalized.endsWith("/responses")) {
            return URI.create(normalized);
        }
        return URI.create(normalized + "/chat/completions");
    }

    private boolean isResponsesEndpoint(URI endpoint) {
        return endpoint.getPath().endsWith("/responses");
    }

    private void validate(ModelProviderRequest request) {
        if (!StringUtils.hasText(request.baseUrl())) {
            throw new ModelProviderException(
                    "PROVIDER_BASE_URL_MISSING",
                    ModelProviderFailureKind.PERMANENT,
                    "Model Provider Base URL is required");
        }
        if (!StringUtils.hasText(request.credential())) {
            throw new ModelProviderException(
                    "PROVIDER_CREDENTIAL_MISSING",
                    ModelProviderFailureKind.PERMANENT,
                    "Model Provider credential is required");
        }
        if (!StringUtils.hasText(request.model())) {
            throw new ModelProviderException(
                    "PROVIDER_MODEL_MISSING",
                    ModelProviderFailureKind.PERMANENT,
                    "Model name is required");
        }
    }
}
