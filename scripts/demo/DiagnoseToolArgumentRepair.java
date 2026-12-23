import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import io.github.illuseahashmap.agent.definition.domain.AgentDefinitionVersion;
import io.github.illuseahashmap.agent.definition.domain.AgentExecutionMode;
import io.github.illuseahashmap.agent.definition.domain.AgentFailurePolicy;
import io.github.illuseahashmap.agent.definition.domain.AgentVersionStatus;
import io.github.illuseahashmap.agent.provider.application.port.ModelProviderException;
import io.github.illuseahashmap.agent.provider.application.port.ModelProviderRequest;
import io.github.illuseahashmap.agent.provider.application.port.ModelProviderResponse;
import io.github.illuseahashmap.agent.provider.infrastructure.openai.LangChain4jOpenAiModelProviderAdapter;
import io.github.illuseahashmap.agent.provider.infrastructure.openai.ProviderEndpointValidator;
import io.github.illuseahashmap.agent.runtime.application.AgentExecutionException;
import io.github.illuseahashmap.agent.runtime.application.AgentOutputSchemaValidator;
import io.github.illuseahashmap.agent.runtime.application.checkpoint.CheckpointContextPolicy;
import io.github.illuseahashmap.agent.runtime.application.graph.GraphGatewayCodec;
import io.github.illuseahashmap.agent.runtime.application.graph.GraphGatewayContract.Binding;
import io.github.illuseahashmap.agent.runtime.application.graph.GraphGatewayContract.Invocation;
import io.github.illuseahashmap.agent.runtime.application.graph.GraphGatewayException;
import io.github.illuseahashmap.agent.runtime.application.graph.GraphMemory;
import io.github.illuseahashmap.agent.runtime.application.graph.GraphMemoryDeployment;
import io.github.illuseahashmap.agent.runtime.application.graph.GraphModelPrompt;
import io.github.illuseahashmap.agent.runtime.application.graph.GraphToolArgumentRepair;
import io.github.illuseahashmap.agent.runtime.application.impl.DefaultAgentResultPolicy;
import io.github.illuseahashmap.agent.runtime.application.port.GraphCognitionPort;
import io.github.illuseahashmap.agent.runtime.application.port.GraphExternalEvidencePort;
import io.github.illuseahashmap.agent.runtime.application.port.GraphRunAuthorityPort.AuthorizedRun;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Fixed-input diagnostic for the single controlled tool-argument repair. It never restores a
 * historical Run, edits a ledger, or regenerates the rejected first-round proposal. Only the
 * repair model call is live and explicitly authorized with {@code --live}.
 */
class DiagnoseToolArgumentRepair {
    private static final String MODEL = "deepseek/deepseek-v4-flash";
    private static final int MAX_MODEL_CALLS = 8;
    private static final int MAX_TOOL_CALLS = 4;
    private static final int OUTPUT_TOKENS = 8192;
    private static final int TIMEOUT_SECONDS = 120;
    private static final int MAX_REPAIR_CALLS = 1;
    private static final List<String> CASE_IDS = List.of("ready", "scope");

    public static void main(String[] args) throws Exception {
        if (args.length != 3 && args.length != 5) {
            throw new IllegalArgumentException(
                    "fixed-input.json output-dir sourceCommit [provider.json --live]");
        }
        if (args.length == 5 && !"--live".equals(args[4])) {
            throw new IllegalArgumentException("Explicit --live required for provider calls");
        }
        if (!args[2].matches("[a-f0-9]{40}")) {
            throw new IllegalArgumentException("Exact 40-hex sourceCommit required");
        }
        boolean live = args.length == 5;

        ObjectMapper mapper = new ObjectMapper();
        GraphGatewayCodec codec = new GraphGatewayCodec();
        AgentOutputSchemaValidator schemas = new AgentOutputSchemaValidator(mapper);
        JsonNode fixture = mapper.readTree(Files.readString(Path.of(args[0]), StandardCharsets.UTF_8));
        Path output = Path.of(args[1]);
        Files.createDirectory(output);
        Files.copy(Path.of(args[0]), output.resolve("fixed-input.json"));

        require(fixture.path("fixtureVersion").asInt() == 1, "Unsupported fixture version");
        require(MODEL.equals(required(fixture, "model")), "Model drift");
        JsonNode budget = fixture.path("budget");
        require(budget.path("maxModelCalls").asInt() == MAX_MODEL_CALLS, "Model budget drift");
        require(budget.path("maxToolCalls").asInt() == MAX_TOOL_CALLS, "Tool budget drift");
        require(budget.path("outputTokens").asInt() == OUTPUT_TOKENS, "Output budget drift");
        require(budget.path("timeoutSeconds").asInt() == TIMEOUT_SECONDS, "Timeout drift");

        JsonNode agentVersion = fixture.path("agentVersion");
        require(agentVersion.path("timeoutSeconds").asInt() == TIMEOUT_SECONDS, "Version timeout drift");
        require(MODEL.equals(agentVersion.path("modelName").asText()), "Version model drift");
        AgentDefinitionVersion version =
                new AgentDefinitionVersion(
                        agentVersion.hasNonNull("id") ? agentVersion.path("id").asLong() : null,
                        required(agentVersion, "tenantCode"),
                        agentVersion.path("definitionId").asLong(),
                        agentVersion.path("version").asInt(),
                        AgentVersionStatus.valueOf(agentVersion.path("status").asText("PUBLISHED")),
                        AgentExecutionMode.valueOf(
                                agentVersion.path("executionMode").asText("MODEL_ONLY")),
                        agentVersion.path("providerId").asLong(),
                        required(agentVersion, "modelName"),
                        required(agentVersion, "systemPrompt"),
                        agentVersion.path("timeoutSeconds").asInt(),
                        AgentFailurePolicy.valueOf(
                                agentVersion.path("failurePolicy").asText("FAIL_PROCESS")),
                        optional(agentVersion, "inputSchema"),
                        required(agentVersion, "outputSchema"),
                        null,
                        null,
                        null,
                        null,
                        null,
                        agentVersion.path("toolSetJson").asText("[]"));
        require(
                GraphToolArgumentRepair.enabled(codec, version.outputSchema()),
                "Published version does not authorize tool-argument repair");

        GraphMemory.Policy memoryPolicy =
                codec.read(
                        mapper.writeValueAsBytes(fixture.path("memoryPolicy")),
                        GraphMemory.Policy.class);
        require(memoryPolicy.version() == 2, "Memory v2 policy required");
        require(memoryPolicy.limits().outputTokens() == OUTPUT_TOKENS, "Memory output budget drift");
        GraphMemory.Context memory = new GraphMemory.Context(memoryPolicy, null, null);

        JsonNode toolNode = fixture.path("tool");
        String toolName = required(toolNode, "name");
        require("knowledge_search".equals(toolNode.path("code").asText("knowledge_search")), "Tool drift");
        String frozenSchema = required(toolNode, "inputSchema");
        String currentSchema = optional(toolNode, "currentInputSchema");
        JsonNode frozenSchemaNode =
                codec.read(frozenSchema.getBytes(StandardCharsets.UTF_8), JsonNode.class);
        JsonNode currentSchemaNode =
                currentSchema == null
                        ? null
                        : codec.read(currentSchema.getBytes(StandardCharsets.UTF_8), JsonNode.class);
        List<String> schemaDifferences =
                currentSchemaNode == null
                        ? List.of()
                        : differences("", frozenSchemaNode, currentSchemaNode);
        ModelProviderRequest.ToolDefinition definition =
                new ModelProviderRequest.ToolDefinition(
                        toolName,
                        toolNode.path("description").asText(""),
                        frozenSchema,
                        toolNode.path("capabilityType").asText("DIRECT"));
        List<ModelProviderRequest.ToolDefinition> definitions = List.of(definition);
        String definitionsJson =
                new String(codec.write(definitions), StandardCharsets.UTF_8);
        int contextCharacters = fixture.path("contextCharacters").asInt(40000);
        CheckpointContextPolicy contextBudget = new CheckpointContextPolicy(contextCharacters);

        JsonNode manifest = fixture.path("memoryManifest");
        require(manifest.isObject(), "Fixture memoryManifest required");
        Path manifestFile = output.resolve("memory-manifest.json");
        Files.writeString(
                manifestFile,
                mapper.writerWithDefaultPrettyPrinter().writeValueAsString(manifest),
                StandardCharsets.UTF_8,
                StandardOpenOption.CREATE_NEW);
        System.setProperty("workflow.graph.memory.manifest", manifestFile.toString());

        JsonNode providerConfig =
                live
                        ? mapper.readTree(
                                Files.readString(Path.of(args[3]), StandardCharsets.UTF_8))
                        : null;
        if (live) {
            require(MODEL.equals(required(providerConfig, "model")), "Provider model drift");
            required(providerConfig, "baseUrl");
            required(providerConfig, "apiKey");
        }

        List<Map<String, Object>> outcomes = new ArrayList<>();
        int exitCode = 0;
        int seen = 0;
        for (JsonNode item : fixture.path("cases")) {
            String caseId = required(item, "caseId");
            if (!CASE_IDS.contains(caseId) || outcomes.size() >= CASE_IDS.size()) {
                throw new IllegalArgumentException("Only fixed ready/scope cases are admitted");
            }
            if (outcomes.stream().anyMatch(row -> caseId.equals(row.get("caseId")))) {
                throw new IllegalArgumentException("Duplicate caseId");
            }
            seen++;
            ModelProviderResponse original = response(item.path("originalResponse"));
            var resultPolicy = new DefaultAgentResultPolicy(mapper);
            require(
                    resultPolicy.responseSignal(original).accepted(),
                    "Historical rejected proposal must be an accepted model result");
            JsonNode originalEnvelope = GraphToolArgumentRepair.envelope(original);
            List<ParsedCall> originalCalls = calls(originalEnvelope);
            require(!originalCalls.isEmpty(), "Original proposal has no tool call");
            require(
                    "AGENT_INPUT_SCHEMA_INVALID".equals(
                            schemaResult(schemas, definitions, frozenSchema, originalCalls)),
                    "Original proposal must be rejected by the frozen tool Schema");
            String originalFrozenSchema = schemaResult(schemas, definitions, frozenSchema, originalCalls);
            String originalCurrentSchema =
                    currentSchema == null
                            ? null
                            : schemaResult(schemas, definitions, currentSchema, originalCalls);
            if (currentSchema != null) {
                require(
                        "AGENT_INPUT_SCHEMA_INVALID".equals(originalCurrentSchema),
                        "Original proposal must also be rejected by the current tool Schema");
            }

            Binding binding =
                    codec.read(mapper.writeValueAsBytes(item.path("binding")), Binding.class);
            require(binding.stateSchemaVersion() == 2, "Graph state schema must be v2");
            require(binding.maxModelCalls() == MAX_MODEL_CALLS, "Binding model budget drift");
            require(binding.maxToolCalls() == MAX_TOOL_CALLS, "Binding tool budget drift");
            require(binding.runId() > 0 && binding.agentVersionId() > 0, "Binding identity drift");
            AuthorizedRun run =
                    new AuthorizedRun(
                            binding,
                            1,
                            fixture.path("principalId").asText("fixed-input-diagnostic"),
                            required(item, "processInstanceId"),
                            fixture.path("versionToolSetJson").asText("[]"),
                            fixture.path("nodeToolSetJson").asText("[]"));
            String snapshot = readSnapshot(mapper, item.path("inputSnapshot"));
            String input = GraphModelPrompt.input(codec, snapshot);
            GraphCognitionPort.History history =
                    new GraphCognitionPort.History(
                            snapshot, List.of(), null, null, null, memory, null, null);

            Invocation historicalRequest =
                    codec.read(
                            mapper.writeValueAsBytes(item.path("historicalRequest")),
                            Invocation.class);
            String repairOperationId =
                    GraphToolArgumentRepair.PREFIX
                            + codec.fingerprint(
                                    List.of(
                                            codec.fingerprint(binding),
                                            codec.fingerprint(historicalRequest)));
            GraphToolArgumentRepair.Context repairContext =
                    new GraphToolArgumentRepair.Context(original);

            GraphModelPrompt.Rendered rendered =
                    GraphModelPrompt.render(
                            new GraphModelPrompt.Inputs(
                                    repairOperationId,
                                    binding.stateSchemaVersion(),
                                    version,
                                    MODEL,
                                    definitions,
                                    history,
                                    input,
                                    run,
                                    GraphExternalEvidencePort.NONE,
                                    contextBudget,
                                    () -> {
                                        GraphMemoryDeployment.requireModel(
                                                binding.graphArtifactDigest(),
                                                MODEL,
                                                memoryPolicy);
                                    },
                                    () -> repairContext,
                                    mapper,
                                    codec));
            checkContext(contextBudget, rendered, definitionsJson);
            String prompt = rendered.prompt();
            String context = rendered.context();
            String renderDigest = codec.fingerprint(List.of(prompt, context));
            if (rendered.manifest() != null) {
                require(
                        renderDigest.equals(
                                String.valueOf(rendered.manifest().get("request_content_digest"))),
                        "Memory manifest request digest drift");
            }
            String promptSha256 = GraphGatewayCodec.sha256(prompt);
            String contextSha256 = GraphGatewayCodec.sha256(context);
            List<String> originalArguments = new ArrayList<>();
            for (ParsedCall call : originalCalls) {
                originalArguments.add(GraphGatewayCodec.sha256(call.arguments().toString()));
            }

            var requestRow = new LinkedHashMap<String, Object>();
            requestRow.put("caseId", caseId);
            requestRow.put("historicalRunId", item.path("historicalRunId").asLong());
            requestRow.put("historicalOperationId", item.path("historicalOperationId").asText());
            requestRow.put("repairOperationId", repairOperationId);
            requestRow.put("historicalRequestDigest", codec.fingerprint(historicalRequest));
            requestRow.put("model", MODEL);
            requestRow.put("maximumOutputTokens", OUTPUT_TOKENS);
            requestRow.put("timeoutSeconds", TIMEOUT_SECONDS);
            requestRow.put("sourceCommit", args[2]);
            requestRow.put("repairGrant", "tool:repair:FORMAT_INVALID_SINGLE");
            requestRow.put("systemPrompt", prompt);
            requestRow.put("userInput", context);
            requestRow.put("promptSha256", promptSha256);
            requestRow.put("contextSha256", contextSha256);
            requestRow.put("requestFingerprint", renderDigest);
            Files.writeString(
                    output.resolve(caseId + "-request.json"),
                    mapper.writerWithDefaultPrettyPrinter().writeValueAsString(requestRow),
                    StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE_NEW);

            var row = new LinkedHashMap<String, Object>();
            row.put("caseId", caseId);
            row.put("historicalRunId", item.path("historicalRunId").asLong());
            row.put("historicalOperationId", item.path("historicalOperationId").asText());
            row.put("repairOperationId", repairOperationId);
            String originalResponseSha256 = codec.fingerprint(item.path("originalResponse"));
            row.put("originalResponseSha256", originalResponseSha256);
            row.put("originalContentSha256", GraphGatewayCodec.sha256(original.content()));
            row.put("originalArgumentsSha256", originalArguments);
            row.put("frozenToolSchemaSha256", codec.fingerprint(frozenSchemaNode));
            row.put(
                    "currentToolSchemaSha256",
                    currentSchemaNode == null ? null : codec.fingerprint(currentSchemaNode));
            row.put(
                    "toolSchemaMatchesCurrent",
                    currentSchemaNode == null || frozenSchemaNode.equals(currentSchemaNode));
            row.put("toolSchemaDifferences", schemaDifferences);
            row.put("originalSchemaResult", originalFrozenSchema);
            row.put(
                    "originalCurrentSchemaResult",
                    currentSchema == null ? "NOT_PROVIDED" : originalCurrentSchema);
            row.put("repairPromptSha256", promptSha256);
            row.put("repairContextSha256", contextSha256);
            row.put("requestFingerprint", renderDigest);
            row.put("estimatedInputTokens", manifestEstimate(rendered));
            row.put("model", MODEL);
            row.put("maximumOutputTokens", OUTPUT_TOKENS);
            row.put("timeoutSeconds", TIMEOUT_SECONDS);
            row.put("maxModelCalls", MAX_MODEL_CALLS);
            row.put("maxToolCalls", MAX_TOOL_CALLS);
            row.put("maxRepairCalls", MAX_REPAIR_CALLS);
            row.put("physicalCalls", 0);
            row.put("repairCallsStarted", 0);
            row.put("secondRepairAttempted", false);
            row.put("shapeOnly", null);
            row.put("schemaPassed", null);
            row.put("currentSchemaPassed", null);
            row.put("reason", "PREPARED_NOT_EXECUTED");
            if (item.hasNonNull("originalResponseSha256")) {
                require(
                        originalResponseSha256.equals(item.path("originalResponseSha256").asText()),
                        "Original response hash drift");
            }
            row.put("evidenceRepairPathComparison", evidenceComparison(mapper, item, prompt, context, promptSha256, contextSha256, renderDigest));

            if (live) {
                String baseUrl = required(providerConfig, "baseUrl");
                String apiKey = required(providerConfig, "apiKey");
                int started = 0;
                Files.writeString(
                        output.resolve(caseId + "-started.json"),
                        mapper.writeValueAsString(
                                Map.of(
                                        "caseId", caseId,
                                        "startedAt", Instant.now().toString(),
                                        "maximumPhysicalCalls", MAX_REPAIR_CALLS,
                                        "promptSha256", promptSha256,
                                        "contextSha256", contextSha256)),
                        StandardCharsets.UTF_8,
                        StandardOpenOption.CREATE_NEW);
                started++;
                row.put("repairCallsStarted", started);
                boolean admitted = false;
                try {
                    ProviderEndpointValidator validator =
                            new ProviderEndpointValidator(false, false);
                    validator.validate(URI.create(baseUrl));
                    admitted = true;
                    row.put("invocationAttempts", 1);
                    var adapter =
                            new LangChain4jOpenAiModelProviderAdapter(
                                    mapper, validator, 1048576);
                    ModelProviderResponse response =
                            adapter.invoke(
                                    new ModelProviderRequest(
                                                    baseUrl,
                                                    apiKey,
                                                    MODEL,
                                                    prompt,
                                                    context,
                                                    Duration.ofSeconds(TIMEOUT_SECONDS),
                                                    UUID.randomUUID().toString())
                                            .withMaximumOutputTokens(OUTPUT_TOKENS));
                    Files.write(
                            output.resolve(caseId + "-response.json"),
                            codec.write(response),
                            StandardOpenOption.CREATE_NEW);
                    row.put("physicalCalls", 1);
                    row.put("responseSha256", codec.fingerprint(response));
                    row.put(
                            "responseContentSha256",
                            GraphGatewayCodec.sha256(response.content() == null ? "" : response.content()));
                    row.put("finishReason", response.finishReason());
                    row.put("actualModel", response.actualModel());
                    row.put("inputTokens", response.inputTokens());
                    row.put("outputTokens", response.outputTokens());
                    row.put("reasoningTokens", response.reasoningTokens());
                    row.put("latencyMillis", response.latencyMillis());
                    evaluateRepair(
                            mapper,
                            schemas,
                            definitions,
                            frozenSchema,
                            currentSchema,
                            repairContext,
                            response,
                            row);
                } catch (Exception failed) {
                    // No raw exception messages: providers may include request information.
                    row.put("reason", admitted ? "CALL_FAILED_OR_UNKNOWN" : "PREFLIGHT_BLOCKED");
                    row.put("errorType", failed.getClass().getSimpleName());
                    if (failed instanceof ModelProviderException providerFailure) {
                        row.put("errorCode", providerFailure.errorCode());
                    }
                    if (admitted) {
                        row.remove("physicalCalls");
                        row.put("physicalCallsUnknown", true);
                    }
                    exitCode = 1;
                }
            }
            if (((Number) row.get("repairCallsStarted")).intValue() > MAX_REPAIR_CALLS) {
                throw new IllegalStateException("More than one repair call was attempted");
            }
            outcomes.add(row);
            var summary = new LinkedHashMap<String, Object>();
            summary.put("sourceCommit", args[2]);
            summary.put("mode", live ? "FIXED_INPUT_TOOL_ARGUMENT_REPAIR_DIAGNOSTIC" : "OFFLINE_PREPARE");
            summary.put("fixtureVersion", 1);
            summary.put("fixtureSha256", GraphGatewayCodec.sha256(Files.readAllBytes(Path.of(args[0]))));
            summary.put("baseSourceCommit", fixture.path("baseSourceCommit").asText());
            summary.put(
                    "promptSource",
                    "CURRENT_PRODUCTION_TEMPLATE_REBUILT_NOT_HISTORICAL_PROMPT_REPLAY");
            summary.put("bindingReference", "REPAIR_BATCH_RUN_1_OR_3_NOT_RESTORED");
            summary.put("syntheticBindingFields", List.of("subject_ref", "deadline_epoch_ms", "processInstanceId"));
            summary.put("historicalRunRestored", false);
            summary.put("fixtureProvenance", fixture.path("provenance"));
            summary.put("model", MODEL);
            summary.put("maximumOutputTokens", OUTPUT_TOKENS);
            summary.put("timeoutSeconds", TIMEOUT_SECONDS);
            summary.put("maxModelCalls", MAX_MODEL_CALLS);
            summary.put("maxToolCalls", MAX_TOOL_CALLS);
            summary.put("historicalRunsModified", false);
            summary.put("newBusinessRuns", 0);
            summary.put("ledgerModified", false);
            summary.put("exitCode", exitCode);
            summary.put("cases", outcomes);
            Files.writeString(
                    output.resolve("summary.json"),
                    mapper.writerWithDefaultPrettyPrinter().writeValueAsString(summary),
                    StandardCharsets.UTF_8);
            System.out.println(caseId + ": " + row.get("reason"));
        }
        require(seen == CASE_IDS.size(), "Fixture must contain exactly ready and scope");
        System.exit(exitCode);
    }

    private record ParsedCall(String tool, JsonNode arguments) {}

    private static List<ParsedCall> calls(JsonNode envelope) {
        List<ParsedCall> result = new ArrayList<>();
        if ("TOOL_CALL".equals(envelope.path("action").asText())) {
            result.add(new ParsedCall(envelope.path("tool").asText(), envelope.path("arguments")));
        } else {
            for (JsonNode item : envelope.path("tools")) {
                result.add(new ParsedCall(item.path("tool").asText(), item.path("arguments")));
            }
        }
        return result;
    }

    private static String schemaResult(
            AgentOutputSchemaValidator schemas,
            List<ModelProviderRequest.ToolDefinition> definitions,
            String schema,
            List<ParsedCall> parsed) {
        for (ParsedCall call : parsed) {
            ModelProviderRequest.ToolDefinition definition =
                    definitions.stream()
                            .filter(item -> item.name().equals(call.tool()))
                            .findFirst()
                            .orElse(null);
            if (definition == null) {
                return "UNKNOWN_TOOL";
            }
            try {
                schemas.validateInput(schema, call.arguments().toString());
            } catch (AgentExecutionException invalid) {
                return invalid.failure().errorCode();
            }
        }
        return "ACCEPTED";
    }

    private static void evaluateRepair(
            ObjectMapper mapper,
            AgentOutputSchemaValidator schemas,
            List<ModelProviderRequest.ToolDefinition> definitions,
            String frozenSchema,
            String currentSchema,
            GraphToolArgumentRepair.Context original,
            ModelProviderResponse response,
            Map<String, Object> row) {
        boolean signalAccepted = new DefaultAgentResultPolicy(mapper).responseSignal(response).accepted();
        boolean envelopeValid = false;
        List<ParsedCall> repairedCalls = List.of();
        try {
            repairedCalls = calls(GraphToolArgumentRepair.envelope(response));
            envelopeValid = !repairedCalls.isEmpty();
        } catch (RuntimeException invalidEnvelope) {
            envelopeValid = false;
        }
        boolean shapeOnly = false;
        if (envelopeValid) {
            try {
                GraphToolArgumentRepair.requirePreserved(original, response);
                shapeOnly = true;
            } catch (GraphGatewayException notPreserved) {
                shapeOnly = false;
            }
        }
        String schemaCode =
                envelopeValid
                        ? schemaResult(schemas, definitions, frozenSchema, repairedCalls)
                        : "ENVELOPE_INVALID";
        String currentResult =
                !envelopeValid
                        ? "ENVELOPE_INVALID"
                        : currentSchema == null
                                ? "NOT_PROVIDED"
                                : schemaResult(schemas, definitions, currentSchema, repairedCalls);
        boolean schemaPassed = "ACCEPTED".equals(schemaCode);
        Boolean currentSchemaPassed =
                currentSchema == null ? null : "ACCEPTED".equals(currentResult);
        row.put("resultSignalAccepted", signalAccepted);
        row.put("envelopeValid", envelopeValid);
        row.put("shapeOnly", shapeOnly);
        row.put("schemaPassed", schemaPassed);
        row.put("currentSchemaPassed", currentSchemaPassed);
        row.put("schemaResult", schemaCode);
        row.put("currentSchemaResult", currentResult);
        row.put("repairedToolCalls", repairedCalls.size());
        String reason;
        if (!signalAccepted) {
            reason = "REPAIR_RESULT_REJECTED";
        } else if (!envelopeValid) {
            reason = "REPAIR_ENVELOPE_INVALID";
        } else if (!shapeOnly) {
            reason = "REPAIR_NOT_SHAPE_ONLY";
        } else if (!schemaPassed) {
            reason = "REPAIR_SCHEMA_INVALID";
        } else {
            reason = "REPAIRED_SCHEMA_VALID";
        }
        row.put("reason", reason);
    }

    private static void checkContext(
            CheckpointContextPolicy contextBudget,
            GraphModelPrompt.Rendered rendered,
            String definitionsJson) {
        try {
            contextBudget.requireFits(
                    (long) rendered.prompt().length()
                            + rendered.context().length()
                            + definitionsJson.length());
        } catch (AgentExecutionException overBudget) {
            throw new IllegalStateException("Production context budget denies this request");
        }
    }

    private static Object manifestEstimate(GraphModelPrompt.Rendered rendered) {
        return rendered.manifest() == null
                ? "NOT_APPLICABLE"
                : rendered.manifest().get("estimated_input_tokens");
    }

    private static ModelProviderResponse response(JsonNode node) {
        ModelProviderResponse.ToolCall toolCall = null;
        JsonNode tool = node.path("tool_call");
        if (tool.isObject()) {
            toolCall =
                    new ModelProviderResponse.ToolCall(
                            tool.path("name").asText(null),
                            tool.path("arguments_json").asText(null),
                            tool.path("call_id").isNull() ? null : tool.path("call_id").asText(null));
        }
        return new ModelProviderResponse(
                textOrNull(node, "content"),
                textOrNull(node, "actual_model"),
                textOrNull(node, "provider_request_id"),
                textOrNull(node, "finish_reason"),
                node.path("input_tokens").asInt(),
                node.path("output_tokens").asInt(),
                node.path("reasoning_tokens").asInt(),
                node.path("latency_millis").asLong(),
                toolCall);
    }

    private static String textOrNull(JsonNode node, String field) {
        return node.hasNonNull(field) ? node.path(field).asText() : null;
    }

    private static Map<String, Object> evidenceComparison(
            ObjectMapper mapper,
            JsonNode item,
            String prompt,
            String context,
            String promptSha256,
            String contextSha256,
            String requestFingerprint)
            throws Exception {
        JsonNode expected = item.path("expectedRepairPath");
        if (!expected.isObject()) {
            return null;
        }
        String expectedPrompt = expected.path("promptSha256").asText();
        String expectedContext = expected.path("contextSha256").asText();
        String expectedFingerprint = expected.path("requestFingerprint").asText();
        String expectedNormalized = expected.path("promptSha256SortedToolKeys").asText();
        String normalizedPrompt = normalizedToolKeyPromptSha256(mapper, prompt);
        boolean promptMatches = promptSha256.equals(expectedPrompt);
        boolean contextMatches = contextSha256.equals(expectedContext);
        boolean fingerprintMatches = requestFingerprint.equals(expectedFingerprint);
        boolean normalizedMatches = normalizedPrompt.equals(expectedNormalized);
        var comparison = new LinkedHashMap<String, Object>();
        comparison.put("expectedPromptSha256", expectedPrompt);
        comparison.put("expectedContextSha256", expectedContext);
        comparison.put("expectedRequestFingerprint", expectedFingerprint);
        comparison.put("expectedPromptSha256SortedToolKeys", expectedNormalized);
        comparison.put("actualPromptSha256", promptSha256);
        comparison.put("actualContextSha256", contextSha256);
        comparison.put("actualRequestFingerprint", requestFingerprint);
        comparison.put("actualPromptSha256SortedToolKeys", normalizedPrompt);
        comparison.put("promptMatches", promptMatches);
        comparison.put("contextMatches", contextMatches);
        comparison.put("requestFingerprintMatches", fingerprintMatches);
        comparison.put("promptMatchesAfterToolKeyOrderNormalization", normalizedMatches);
        comparison.put(
                "difference",
                promptMatches && contextMatches && fingerprintMatches
                        ? "EXACT"
                        : normalizedMatches && contextMatches
                                ? "ONLY_TOOL_DEFINITION_KEY_ORDER_MAP_OF_JVM_SALT"
                                : "UNEXPLAINED");
        return comparison;
    }

    private static String normalizedToolKeyPromptSha256(ObjectMapper mapper, String prompt)
            throws Exception {
        String prefix = "\nAvailable tools: ";
        String suffix = "\nFinal business answers must match this JSON Schema exactly";
        int start = prompt.indexOf(prefix);
        if (start < 0) {
            throw new IllegalStateException("Available tools block missing");
        }
        start += prefix.length();
        int end = prompt.indexOf(suffix, start);
        if (end < 0) {
            throw new IllegalStateException("Available tools block end missing");
        }
        JsonNode tools = mapper.readTree(prompt.substring(start, end));
        String normalized =
                prompt.substring(0, start)
                        + mapper.writeValueAsString(sortedNode(mapper, tools))
                        + prompt.substring(end);
        return GraphGatewayCodec.sha256(normalized);
    }

    private static JsonNode sortedNode(ObjectMapper mapper, JsonNode node) {
        if (node.isObject()) {
            var result = mapper.createObjectNode();
            var names = new java.util.TreeSet<String>();
            node.fieldNames().forEachRemaining(names::add);
            for (String name : names) {
                result.set(name, sortedNode(mapper, node.get(name)));
            }
            return result;
        }
        if (node.isArray()) {
            var result = mapper.createArrayNode();
            for (JsonNode item : node) {
                result.add(sortedNode(mapper, item));
            }
            return result;
        }
        return node;
    }

    private static List<String> differences(String pointer, JsonNode left, JsonNode right) {
        List<String> result = new ArrayList<>();
        if (left == null || right == null || left.equals(right)) {
            return result;
        }
        if (left.isObject() && right.isObject()) {
            java.util.Set<String> names = new java.util.LinkedHashSet<>();
            left.fieldNames().forEachRemaining(names::add);
            right.fieldNames().forEachRemaining(names::add);
            for (String name : names) {
                String child = pointer + "/" + name.replace("~", "~0").replace("/", "~1");
                if (!left.has(name) || !right.has(name)) {
                    result.add(child);
                } else {
                    result.addAll(differences(child, left.get(name), right.get(name)));
                }
            }
            return result;
        }
        if (left.isArray() && right.isArray()) {
            if (left.size() != right.size()) {
                result.add(pointer + "/length");
                return result;
            }
            for (int i = 0; i < left.size(); i++) {
                result.addAll(differences(pointer + "/" + i, left.get(i), right.get(i)));
            }
            return result;
        }
        result.add(pointer);
        return result;
    }

    private static String readSnapshot(ObjectMapper mapper, JsonNode snapshot) throws Exception {
        if (snapshot.isTextual()) {
            return snapshot.asText();
        }
        require(snapshot.isObject(), "inputSnapshot must be a JSON object or string");
        return mapper.writeValueAsString(snapshot);
    }

    private static String required(JsonNode node, String field) {
        JsonNode value = node.path(field);
        require(value.isTextual() && !value.asText().isBlank(), "Missing fixture field: " + field);
        return value.asText();
    }

    private static String optional(JsonNode node, String field) {
        JsonNode value = node.path(field);
        return value.isTextual() ? value.asText() : null;
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new IllegalArgumentException(message);
        }
    }
}
