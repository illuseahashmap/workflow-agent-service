package io.github.illuseahashmap.agent.runtime.application.graph;

import static io.github.illuseahashmap.agent.runtime.application.graph.GraphGatewayContract.require;
import static io.github.illuseahashmap.agent.runtime.application.graph.GraphGatewayException.Code.AUTHORITY_DENIED;
import static io.github.illuseahashmap.agent.runtime.application.graph.GraphGatewayException.Code.DEADLINE_EXPIRED;
import static io.github.illuseahashmap.agent.runtime.application.graph.GraphGatewayException.Code.MODEL_REJECTED;
import static io.github.illuseahashmap.agent.runtime.application.graph.GraphGatewayException.Code.MODEL_TRANSIENT;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import io.github.illuseahashmap.agent.definition.domain.AgentDefinitionVersion;
import io.github.illuseahashmap.agent.definition.domain.AgentDefinitionVersionRepository;
import io.github.illuseahashmap.agent.provider.application.ModelProviderRegistry;
import io.github.illuseahashmap.agent.provider.application.port.AgentCredentialResolver;
import io.github.illuseahashmap.agent.provider.application.port.ModelProviderException;
import io.github.illuseahashmap.agent.provider.application.port.ModelProviderFailureKind;
import io.github.illuseahashmap.agent.provider.application.port.ModelProviderRequest;
import io.github.illuseahashmap.agent.provider.application.port.ModelProviderResponse;
import io.github.illuseahashmap.agent.provider.domain.AgentProviderRepository;
import io.github.illuseahashmap.agent.provider.domain.AgentProviderType;
import io.github.illuseahashmap.agent.runtime.application.AgentExecutionException;
import io.github.illuseahashmap.agent.runtime.application.AgentOutputSchemaValidator;
import io.github.illuseahashmap.agent.runtime.application.AgentToolRegistry;
import io.github.illuseahashmap.agent.runtime.application.checkpoint.CheckpointContextPolicy;
import io.github.illuseahashmap.agent.runtime.application.graph.GraphGatewayContract.AuthorizationRequest;
import io.github.illuseahashmap.agent.runtime.application.graph.GraphGatewayContract.Authorized;
import io.github.illuseahashmap.agent.runtime.application.graph.GraphGatewayContract.Invocation;
import io.github.illuseahashmap.agent.runtime.application.graph.GraphGatewayContract.InvokeRequest;
import io.github.illuseahashmap.agent.runtime.application.graph.GraphGatewayContract.Receipt;
import io.github.illuseahashmap.agent.runtime.application.graph.GraphGatewayContract.Reply;
import io.github.illuseahashmap.agent.runtime.application.impl.DefaultAgentResultPolicy;
import io.github.illuseahashmap.agent.runtime.application.port.AgentTool;
import io.github.illuseahashmap.agent.runtime.application.port.GraphCognitionPort;
import io.github.illuseahashmap.agent.runtime.application.port.GraphGatewayPort;
import io.github.illuseahashmap.agent.runtime.application.port.GraphRunAuthorityPort;
import io.github.illuseahashmap.agent.runtime.application.port.GraphRunAuthorityPort.AuthorizedRun;
import io.github.illuseahashmap.agent.runtime.application.routing.AgentRouteMode;
import io.github.illuseahashmap.workflow.shared.context.ExecutionDeadline;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * One governed model call or deterministic validation. Never runs an Agent loop, repair, or
 * business completion.
 */
public final class GraphCognitionGateway implements GraphGatewayPort {
    private static final Set<String> VALIDATION_REJECTIONS =
            Set.of(
                    "AGENT_RESULT_EMPTY",
                    "AGENT_RESULT_CONTENT_FILTERED",
                    "AGENT_RESULT_EVIDENCE_INSUFFICIENT",
                    "AGENT_RESULT_BUSINESS_REJECTED",
                    "AGENT_RESULT_INCOMPLETE",
                    "AGENT_RESULT_PARTIAL",
                    "AGENT_RESULT_STATUS_INVALID",
                    "AGENT_FINAL_COMMAND_INVALID",
                    "AGENT_OUTPUT_NOT_JSON",
                    "AGENT_OUTPUT_SCHEMA_INVALID",
                    "AGENT_DECISION_UNVERIFIED",
                    "GRAPH_FACT_MISSING",
                    "GRAPH_FACT_REJECTED",
                    "GRAPH_DELEGATION_RESULT_CONFLICT",
                    "GRAPH_FACT_CONFLICT");
    private final GraphEvidenceVerifier verifier;
    private final GraphToolGateway tools;
    private final GraphRunAuthorityPort authority;
    private final GraphCognitionPort store;
    private final AgentDefinitionVersionRepository versions;
    private final AgentProviderRepository providers;
    private final AgentCredentialResolver credentials;
    private final ModelProviderRegistry models;
    private final AgentToolRegistry registry;
    private final AgentOutputSchemaValidator schemas;
    private final CheckpointContextPolicy contextBudget;
    private final ObjectMapper json;
    private final GraphGatewayCodec codec;
    private final io.github.illuseahashmap.agent.runtime.application.port.GraphExternalEvidencePort
            external;

    public GraphCognitionGateway(
            GraphToolGateway tools,
            GraphRunAuthorityPort authority,
            GraphCognitionPort store,
            AgentDefinitionVersionRepository versions,
            AgentProviderRepository providers,
            AgentCredentialResolver credentials,
            ModelProviderRegistry models,
            AgentToolRegistry registry,
            AgentOutputSchemaValidator schemas,
            CheckpointContextPolicy contextBudget,
            ObjectMapper json,
            GraphGatewayCodec codec) {
        this(
                tools,
                authority,
                store,
                versions,
                providers,
                credentials,
                models,
                registry,
                schemas,
                contextBudget,
                json,
                codec,
                io.github.illuseahashmap.agent.runtime.application.port.GraphExternalEvidencePort
                        .NONE);
    }

    public GraphCognitionGateway(
            GraphToolGateway tools,
            GraphRunAuthorityPort authority,
            GraphCognitionPort store,
            AgentDefinitionVersionRepository versions,
            AgentProviderRepository providers,
            AgentCredentialResolver credentials,
            ModelProviderRegistry models,
            AgentToolRegistry registry,
            AgentOutputSchemaValidator schemas,
            CheckpointContextPolicy contextBudget,
            ObjectMapper json,
            GraphGatewayCodec codec,
            io.github.illuseahashmap.agent.runtime.application.port.GraphExternalEvidencePort
                    external) {
        this(
                tools,
                authority,
                store,
                versions,
                providers,
                credentials,
                models,
                registry,
                schemas,
                contextBudget,
                json,
                codec,
                external,
                null);
    }

    public GraphCognitionGateway(
            GraphToolGateway tools,
            GraphRunAuthorityPort authority,
            GraphCognitionPort store,
            AgentDefinitionVersionRepository versions,
            AgentProviderRepository providers,
            AgentCredentialResolver credentials,
            ModelProviderRegistry models,
            AgentToolRegistry registry,
            AgentOutputSchemaValidator schemas,
            CheckpointContextPolicy contextBudget,
            ObjectMapper json,
            GraphGatewayCodec codec,
            io.github.illuseahashmap.agent.runtime.application.port.GraphExternalEvidencePort
                    external,
            GraphEvidenceVerifier verifier) {
        this.verifier = verifier;
        this.external = external;
        this.tools = tools;
        this.authority = authority;
        this.store = store;
        this.versions = versions;
        this.providers = providers;
        this.credentials = credentials;
        this.models = models;
        this.registry = registry;
        this.schemas = schemas;
        this.contextBudget = contextBudget;
        this.json = json;
        this.codec = codec;
    }

    @Override
    public boolean tracksPhysicalCalls() {
        return true;
    }

    @Override
    public Authorized authorize(String capability, AuthorizationRequest request) {
        return tools.authorize(capability, request);
    }

    @Override
    public java.util.Optional<Reply> replay(String capability, InvokeRequest request) {
        if ("TOOL".equals(request.request().kind())) {
            return tools.replay(capability, request);
        }
        if ("READ_RESULT".equals(request.request().kind())) {
            return java.util.Optional.of(invoke(capability, request));
        }
        var run = authority.authorize(capability, request.binding(), request.generation());
        if ("VALIDATE".equals(request.request().kind())) {
            var version =
                    versions.findByVersionId(
                                    run.binding().tenantCode(), run.binding().agentVersionId())
                            .orElseThrow(() -> new GraphGatewayException(AUTHORITY_DENIED));
            if (EvidenceVerification.policy(version.outputSchema(), version.modelName()) != null) {
                return java.util.Optional.empty();
            }
            return java.util.Optional.of(invoke(capability, request));
        }
        if (store.hasResponse(run, request.request())) {
            // Raw responses are immutable. invoke cannot enter the provider branch once one exists.
            return java.util.Optional.of(invoke(capability, request));
        }
        return java.util.Optional.empty();
    }

    @Override
    public Reply invoke(String capability, InvokeRequest request) {
        require(!request.request().operationId().startsWith(EvidenceVerification.PREFIX));
        if ("TOOL".equals(request.request().kind())) {
            return tools.invoke(capability, request);
        }
        long remaining = request.binding().deadlineEpochMs() - System.currentTimeMillis();
        if (remaining <= 0) {
            throw new GraphGatewayException(DEADLINE_EXPIRED);
        }
        try (var budget =
                ExecutionDeadline.open(
                        Duration.ofMillis(Math.min(remaining, 120_000)), System::nanoTime)) {
            authorize(
                    capability, new AuthorizationRequest(request.binding(), request.generation()));
            var run = authority.authorize(capability, request.binding(), request.generation());
            AgentDefinitionVersion version =
                    versions.findByVersionId(
                                    run.binding().tenantCode(), run.binding().agentVersionId())
                            .orElseThrow(() -> new GraphGatewayException(AUTHORITY_DENIED));
            require(
                    version.published()
                            && version.id() == run.binding().agentVersionId()
                            && version.tenantCode().equals(run.binding().tenantCode()));
            require(
                    run.binding().stateSchemaVersion() == 2
                            || (!"READ_RESULT".equals(request.request().kind())
                                    && !request.request().operationId().startsWith("summary:")));
            var history = store.history(run, request.request());
            authorizeEvidence(run, history);
            if (!"MODEL".equals(request.request().kind())) {
                io.github.illuseahashmap.agent.runtime.application.port.GraphRunBudgetPort.from(
                                authority)
                        .admit(run, request.request());
            }
            String input = input(history.inputSnapshot());
            schemas.validateInput(version.inputSchema(), input);
            Receipt receipt =
                    "MODEL".equals(request.request().kind())
                            ? model(capability, request, run, version, history, input)
                            : "READ_RESULT".equals(request.request().kind())
                                    ? store.readResult(run, request.request())
                                    : validate(capability, request, run, version, history);
            budget.remaining();
            if (!run.equals(
                    authority.authorize(capability, request.binding(), request.generation()))) {
                throw new GraphGatewayException(AUTHORITY_DENIED);
            }
            authorizeEvidence(run, history);
            return new Reply(
                    codec.fingerprint(run.binding()),
                    request.request().operationId(),
                    codec.fingerprint(request.request()),
                    receipt,
                    null);
        } catch (GraphGatewayException failure) {
            if (request.binding().stateSchemaVersion() == 2
                    && request.request().operationId().startsWith(GraphToolArgumentRepair.PREFIX)
                    && (failure.code() == GraphGatewayException.Code.INVALID_REQUEST
                            || failure.code() == MODEL_REJECTED)) {
                var current = authority.authorize(capability, request.binding(), request.generation());
                io.github.illuseahashmap.agent.runtime.application.port.GraphRunBudgetPort.from(authority)
                        .stop(current, "GRAPH_TOOL_ARGUMENT_REPAIR_REJECTED");
                throw new GraphGatewayException(GraphGatewayException.Code.RUN_STOPPED);
            }
            if (request.binding().stateSchemaVersion() == 2
                    && (failure.code() == GraphGatewayException.Code.MODEL_BUDGET_EXHAUSTED
                            || failure.code() == GraphGatewayException.Code.TOOL_BUDGET_EXHAUSTED
                            || failure.code() == GraphGatewayException.Code.CONTEXT_DENIED
                            || (failure.code() == GraphGatewayException.Code.INVALID_REQUEST
                                    && request.request().operationId().startsWith("summary:")))) {
                var current =
                        authority.authorize(capability, request.binding(), request.generation());
                io.github.illuseahashmap.agent.runtime.application.port.GraphRunBudgetPort.from(
                                authority)
                        .stop(
                                current,
                                failure.code() == GraphGatewayException.Code.MODEL_BUDGET_EXHAUSTED
                                        ? "GRAPH_MODEL_BUDGET_EXHAUSTED"
                                        : failure.code()
                                                        == GraphGatewayException.Code
                                                                .TOOL_BUDGET_EXHAUSTED
                                                ? "GRAPH_TOOL_BUDGET_EXHAUSTED"
                                                : failure.code()
                                                                == GraphGatewayException.Code
                                                                        .CONTEXT_DENIED
                                                        ? "GRAPH_CONTEXT_DENIED"
                                                        : "GRAPH_MEMORY_SUMMARY_REJECTED");
                throw new GraphGatewayException(GraphGatewayException.Code.RUN_STOPPED);
            }
            throw failure;
        } catch (GraphEvidenceVerifier.Busy busy) {
            return new Reply(
                    codec.fingerprint(request.binding()),
                    request.request().operationId(),
                    codec.fingerprint(request.request()),
                    null,
                    GraphGatewayContract.Deferred.afterBackoff(
                            request.binding(),
                            "verify-wait:" + codec.fingerprint(request.request()),
                            "QUOTA",
                            System.currentTimeMillis()));
        } catch (ExecutionDeadline.Exceeded failure) {
            throw new GraphGatewayException(DEADLINE_EXPIRED);
        } catch (ModelProviderException failure) {
            if (request.binding().stateSchemaVersion() == 2
                    && failure.failureKind() == ModelProviderFailureKind.PERMANENT) {
                var current =
                        authority.authorize(capability, request.binding(), request.generation());
                io.github.illuseahashmap.agent.runtime.application.port.GraphRunBudgetPort.from(
                                authority)
                        .stop(current, "PROVIDER_CONTEXT_LIMIT_EXCEEDED".equals(failure.errorCode())
                                ? "GRAPH_CONTEXT_DENIED" : "GRAPH_MODEL_REJECTED");
                throw new GraphGatewayException(GraphGatewayException.Code.RUN_STOPPED);
            }
            throw new GraphGatewayException(
                    failure.failureKind() == ModelProviderFailureKind.PERMANENT
                            ? MODEL_REJECTED
                            : MODEL_TRANSIENT);
        } catch (AgentExecutionException failure) {
            if (request.binding().stateSchemaVersion() == 2
                    && java.util.Set.of("AGENT_INPUT_SCHEMA_INVALID", "AGENT_INPUT_NOT_JSON")
                            .contains(failure.failure().errorCode())) {
                var current =
                        authority.authorize(capability, request.binding(), request.generation());
                var published = versions.findByVersionId(current.binding().tenantCode(), current.binding().agentVersionId());
                if ("MODEL".equals(request.request().kind())
                        && "AGENT_INPUT_SCHEMA_INVALID".equals(failure.failure().errorCode())
                        && published.isPresent()
                        && GraphToolArgumentRepair.enabled(codec, published.get().outputSchema())
                        && store.hasResponse(current, request.request())
                        && store.offerToolArgumentRepair(current, request.request())) {
                    throw new GraphGatewayException(GraphGatewayException.Code.CORRECTION_REQUIRED);
                }
                io.github.illuseahashmap.agent.runtime.application.port.GraphRunBudgetPort.from(
                                authority)
                        .stop(current, failure.failure().errorCode());
                throw new GraphGatewayException(GraphGatewayException.Code.RUN_STOPPED);
            }
            if (Set.of("KNOWLEDGE_RESULT_ACCESS_REVOKED", "AGENT_TOOL_NOT_AUTHORIZED",
                            "AGENT_TOOL_POLICY_INVALID").contains(failure.failure().errorCode())
                    && request.binding().stateSchemaVersion() == 2) {
                var current =
                        authority.authorize(capability, request.binding(), request.generation());
                stopV2(current, failure.failure().errorCode());
            }
            throw new GraphGatewayException(MODEL_REJECTED);
        }
    }

    private ModelProviderRequest preflightProvider(
            AuthorizedRun run, Invocation operation, Prepared prepared, GraphCognitionPort.History history) {
        var provider = prepared.provider();
        String credential =
                provider.type() == AgentProviderType.OPENAI_COMPATIBLE
                        ? credentials.resolve(run.binding().tenantCode(), provider.id())
                        : "";
        var adapter = models.require(provider.type());
        var capabilities = adapter.capabilities(provider.baseUrl());
        var providerRequest =
                new ModelProviderRequest(
                        provider.baseUrl(),
                        credential,
                        prepared.model(),
                        prepared.prompt(),
                        prepared.context(),
                        ExecutionDeadline.remainingOrNull(),
                        UUID.randomUUID().toString(),
                        run.binding().stateSchemaVersion() == 1
                                        && capabilities != null
                                        && capabilities.nativeToolCalling()
                                ? prepared.definitions()
                                : List.of(),
                        null);
        if (history.memory() != null && history.memory().policy().version() == 2) {
            var limits = history.memory().policy().limits();
            providerRequest = providerRequest.withContextBudget(
                    limits.contextTokens(), limits.outputTokens(), limits.safetyTokens());
        }
        return GraphCallScope.preflightModel(
                run, operation, provider.id(), adapter, providerRequest,
                io.github.illuseahashmap.agent.runtime.application.port.GraphRunBudgetPort.from(authority));
    }

    private Receipt model(
            String capability,
            InvokeRequest request,
            AuthorizedRun run,
            AgentDefinitionVersion version,
            GraphCognitionPort.History history,
            String input) {
        var prepared = prepare(request, run, version, history, input);
        ModelProviderRequest providerRequest = null;
        if (!store.hasResponse(run, request.request())) {
            checkContext(request, history, prepared);
            // Reject oversized payloads before recording delivery or claiming a physical call.
            providerRequest = preflightProvider(run, request.request(), prepared, history);
        }
        if (prepared.manifest() != null) {
            store.recordDelivery(run, request.request(), text(codec.canonicalTree(prepared.manifest())));
        }
        io.github.illuseahashmap.agent.runtime.application.port.GraphRunBudgetPort.from(authority)
                .admit(run, request.request());
        var provider = prepared.provider();
        var model = prepared.model();
        var definitions = prepared.definitions();
        String prompt = prepared.prompt();
        String context = prepared.context();
        boolean planning =
                history.plan() != null && request.request().operationId().startsWith("plan:");
        String configuration =
                codec.fingerprint(
                        java.util.Arrays.asList(
                                version.id(),
                                provider.id(),
                                provider.baseUrl(),
                                model,
                                prompt,
                                context));
        var claim = store.beginModel(run, request.request(), configuration);
        ModelProviderResponse response = claim.response();
        if (response == null) {
            // Context was checked before admission; no hidden compression or extra provider call.
            if (!run.equals(
                    authority.authorize(capability, request.binding(), request.generation()))) {
                throw new GraphGatewayException(AUTHORITY_DENIED);
            }
            // Preflight and taking the model ticket may block. Recheck delegated data before
            // charging another physical attempt or handing specialist content to a provider.
            if (history.tools().stream().anyMatch(fact -> GraphDelegationPolicy.TOOL.equals(fact.toolCode()))) {
                authorizeEvidence(run, history);
            }
            require(providerRequest != null);
            var adapter = models.require(provider.type());
            providerRequest = providerRequest.withTimeout(ExecutionDeadline.remainingOrNull());
            var runBudget =
                    io.github.illuseahashmap.agent.runtime.application.port.GraphRunBudgetPort.from(
                            authority);
            String callAttempt = runBudget.reserveCall(run, request.request());
            GraphCallScope.dispatchingModel(run, request.request(), callAttempt, provider.id(), providerRequest);
            var result = GraphCallScope.invokeModel(
                    run, request.request(), provider.id(), adapter, providerRequest, runBudget);
            response = result.response();
            result.settle(runBudget, run, callAttempt);
            ExecutionDeadline.remainingOrNull();
            // Commit raw response before interpreting policy, tool JSON, or a final answer.
            store.saveResponse(run, request.request(), claim.ticket(), response);
        }
        if (request.request().operationId().startsWith("summary:")) {
            require(
                    new DefaultAgentResultPolicy(json).responseSignal(response).accepted()
                            && response.toolCall() == null);
            return store.finishSummary(run, request.request());
        }
        var toolRepair = store.toolArgumentRepair(run, request.request());
        if (toolRepair != null) {
            require(new DefaultAgentResultPolicy(json).responseSignal(response).accepted());
            GraphToolArgumentRepair.requirePreserved(toolRepair, response);
        }
        if (history.repair() != null) {
            // A repair produces a candidate only. Tool/read commands fail the ordinary final gate.
            return store.finishModel(run, request.request(), null, null);
        }
        if (planning
                || (history.route() != null
                        && request.request().operationId().startsWith("route:"))) {
            return store.finishModel(run, request.request(), null, null);
        }
        if (!new DefaultAgentResultPolicy(json).responseSignal(response).accepted()) {
            return store.finishModel(run, request.request(), null, null);
        }
        boolean v2 = run.binding().stateSchemaVersion() == 2;
        var toolPolicy = v2 ? GraphToolPolicy.parseVersion(version, codec) : null;
        boolean composed = toolPolicy != null && (history.route() != null || history.plan() != null
                || toolPolicy.delegation() != null);
        if (v2 && response.toolCall() != null) {
            checkedProposal(run, response, definitions, history, composed);
        }
        if (v2 && response.toolCall() == null && response.content() != null) {
            JsonNode batch;
            try {
                batch = json.readTree(response.content());
            } catch (java.io.IOException ignored) {
                batch = null;
            }
            if (batch != null
                    && java.util.Set.of("SEARCH_HISTORY", "READ_PAGE")
                            .contains(batch.path("action").asText())) {
                require(history.memory() != null && history.memory().policy().version() == 2);
                return store.finishMemoryIntent(
                        run,
                        request.request(),
                        GraphMemory.Action.parse(
                                codec.read(
                                        response.content().getBytes(StandardCharsets.UTF_8),
                                        JsonNode.class)));
            }
            if (batch != null && "READ_RESULT".equals(batch.path("action").asText())) {
                require(history.memory() != null);
                return store.finishReadIntent(
                        run,
                        request.request(),
                        codec.read(
                                response.content().getBytes(StandardCharsets.UTF_8),
                                GraphMemory.ReadAction.class));
            }
            if (batch != null && "TOOL_CALLS".equals(batch.path("action").asText())) {
                batch = checkedProposal(run, response, definitions, history, composed);
                var calls = new java.util.ArrayList<ModelProviderResponse.ToolCall>();
                for (var item : batch.path("tools")) {
                    String name = item.path("tool").asText();
                    String arguments = item.path("arguments").toString();
                    if (history.route() != null
                            && history.route().accepted() != null
                            && !history.route().accepted().requestedTools().contains(name)) {
                        return store.finishModel(run, request.request(), null, null);
                    }
                    var definition =
                            definitions.stream()
                                    .filter(t -> t.name().equals(name))
                                    .findFirst()
                                    .orElseThrow(() -> new GraphGatewayException(MODEL_REJECTED));
                    codec.arguments(arguments);
                    schemas.validateInput(definition.inputSchema(), arguments);
                    calls.add(new ModelProviderResponse.ToolCall(name, arguments, null));
                }
                return store.finishModels(run, request.request(), calls);
            }
        }
        ModelProviderResponse.ToolCall call = response.toolCall();
        if (call == null && response.content() != null) {
            JsonNode node;
            try {
                node = json.readTree(response.content());
            } catch (java.io.IOException ignored) {
                node = null;
            }
            if (node != null && "TOOL_CALL".equals(node.path("action").asText())) {
                node = v2 ? checkedProposal(run, response, definitions, history, composed)
                        : codec.read(response.content().getBytes(StandardCharsets.UTF_8), JsonNode.class);
                call =
                        new ModelProviderResponse.ToolCall(
                                node.path("tool").asText(),
                                node.path("arguments").toString(),
                                null);
            }
        }
        if (call == null) {
            return store.finishModel(run, request.request(), null, null);
        }
        var selected = call;
        if (history.route() != null
                && history.route().accepted() != null
                && !history.route().accepted().requestedTools().contains(selected.name())) {
            return store.finishModel(run, request.request(), null, null);
        }
        var definition =
                definitions.stream()
                        .filter(t -> t.name().equals(selected.name()))
                        .findFirst()
                        .orElseThrow(() -> new GraphGatewayException(MODEL_REJECTED));
        codec.arguments(call.argumentsJson());
        schemas.validateInput(definition.inputSchema(), call.argumentsJson());
        return store.finishModel(run, request.request(), call.name(), call.argumentsJson());
    }

    // Validate the entire persisted proposal before evaluating any sibling's schema.
    // A bad model envelope must not look like a malformed Worker request or grant a repair.
    private JsonNode checkedProposal(
            AuthorizedRun run,
            ModelProviderResponse response,
            List<ModelProviderRequest.ToolDefinition> definitions,
            GraphCognitionPort.History history,
            boolean composed) {
        JsonNode proposal;
        try {
            proposal = GraphToolArgumentRepair.envelope(response);
        } catch (GraphGatewayException invalid) {
            if (invalid.code() != GraphGatewayException.Code.INVALID_REQUEST) {
                throw invalid;
            }
            io.github.illuseahashmap.agent.runtime.application.port.GraphRunBudgetPort.from(authority)
                    .stop(run, "AGENT_INPUT_SCHEMA_INVALID");
            throw new GraphGatewayException(GraphGatewayException.Code.RUN_STOPPED);
        }
        if (composed && history.plan() != null) {
            // Check identity and dependencies before granting argument repair or issuing an intent.
            // The locked store repeats this against its authoritative plan at dispatch.
            try {
                var plan = history.plan().accepted();
                require(plan != null && "TOOL_CALL".equals(proposal.path("action").asText()));
                plan.validateActionIdentity(proposal);
                plan.executable(proposal.path("plan_step_id").asText(), history.taskFacts(),
                        proposal.path("tool").asText());
            } catch (GraphGatewayException invalid) {
                stopV2(run, "GRAPH_MODEL_REJECTED");
            }
        }
        Iterable<JsonNode> calls = "TOOL_CALL".equals(proposal.path("action").asText())
                ? List.of(proposal) : proposal.path("tools");
        for (JsonNode call : calls) {
            String name = call.path("tool").asText();
            if (GraphDelegationPolicy.TOOL.equals(name)
                    && (!composed || !"TOOL_CALL".equals(proposal.path("action").asText()))) {
                stopV2(run, "GRAPH_MODEL_REJECTED");
            }
            if (!composed && history.route() != null && history.route().accepted() != null
                    && !history.route().accepted().requestedTools().contains(name)) {
                continue; // Keep the legacy route's rejected-candidate path.
            }
            if (definitions.stream().noneMatch(tool -> tool.name().equals(name))) {
                io.github.illuseahashmap.agent.runtime.application.port.GraphRunBudgetPort.from(authority)
                        .stop(run, "GRAPH_MODEL_REJECTED");
                throw new GraphGatewayException(GraphGatewayException.Code.RUN_STOPPED);
            }
        }
        return proposal;
    }

    private record Prepared(
            io.github.illuseahashmap.agent.provider.domain.AgentProvider provider,
            String model,
            List<
                            io.github.illuseahashmap.agent.provider.application.port
                                    .ModelProviderRequest.ToolDefinition>
                    definitions,
            String prompt,
            String context,
            java.util.Map<String, Object> manifest) {}

    private Prepared prepare(
            InvokeRequest request,
            AuthorizedRun run,
            AgentDefinitionVersion version,
            GraphCognitionPort.History history,
            String input) {
        require(version.providerId() != null);
        var delegation = GraphDelegationPolicy.parse(version.toolPolicyJson(), codec);
        if (delegation != null) {
            var results = history.tools().stream()
                    .filter(fact -> GraphDelegationPolicy.TOOL.equals(fact.toolCode())).toList();
            if (results.size() >= delegation.maxChildren()
                    && results.stream().noneMatch(GraphDelegationPolicy::success)) {
                stopV2(run, "GRAPH_DELEGATION_EXHAUSTED");
            }
        }
        var provider =
                providers
                        .findById(run.binding().tenantCode(), version.providerId())
                        .filter(p -> p.enabled())
                        .orElseThrow(() -> new GraphGatewayException(AUTHORITY_DENIED));
        String model =
                version.modelName() == null || version.modelName().isBlank()
                        ? provider.defaultModel()
                        : version.modelName();
        var definitions =
                registry.availableToolDefinitions(
                        run.binding().tenantCode(),
                        version.id(),
                        run.versionToolSetJson(),
                        run.nodeToolSetJson());
        // Replaying the route proposal must reproduce its initial choices, even after acceptance.
        boolean selectingRoute = request.request().operationId().startsWith("route:")
                && GraphToolPolicy.parseVersion(version, codec) != null;
        if (!selectingRoute && history.route() != null && history.route().accepted() != null) {
            var selected = history.route().accepted().requestedTools();
            definitions = definitions.stream().filter(t -> selected.contains(t.name())).toList();
        }
        if (history.taskFacts() != null) {
            var allowed =
                    history.taskFacts().facts().stream()
                            .map(GraphTaskContract.FactState::tool)
                            .collect(java.util.stream.Collectors.toSet());
            definitions = definitions.stream().filter(t -> allowed.contains(t.name())).toList();
        }
        var rendered =
                GraphModelPrompt.render(
                        new GraphModelPrompt.Inputs(
                                request.request().operationId(),
                                run.binding().stateSchemaVersion(),
                                version,
                                model,
                                definitions,
                                history,
                                input,
                                run,
                                external,
                                contextBudget,
                                () -> {
                                    if (history.memory() != null
                                            && history.memory().policy().version() == 2) {
                                        GraphMemoryDeployment.requireModel(
                                                run.binding().graphArtifactDigest(),
                                                model,
                                                history.memory().policy());
                                        require(
                                                models.require(provider.type())
                                                        .capabilities(provider.baseUrl())
                                                        .outputTokenLimit());
                                    }
                                },
                                () -> store.toolArgumentRepair(run, request.request()),
                                json,
                                codec));
        return new Prepared(
                provider,
                model,
                rendered.visibleTools(),
                rendered.prompt(),
                rendered.context(),
                rendered.manifest());
    }

    private void checkContext(
            InvokeRequest request, GraphCognitionPort.History history, Prepared prepared) {
        try {
            contextBudget.requireFits(
                    (long) prepared.prompt().length()
                            + prepared.context().length()
                            // The v2 text protocol already includes these exact schemas in the prompt.
                            + (request.binding().stateSchemaVersion() == 1
                                    ? text(prepared.definitions()).length() : 0));
        } catch (AgentExecutionException overBudget) {
            if (history.memory() != null) {
                boolean canMerge =
                        !request.request().operationId().startsWith("summary:")
                                && !history.memory().delta(history.tools()).isEmpty();
                throw new GraphGatewayException(
                        canMerge
                                ? GraphGatewayException.Code.CONTEXT_REQUIRED
                                : GraphGatewayException.Code.CONTEXT_DENIED);
            }
            if (request.binding().stateSchemaVersion() == 2) {
                throw new GraphGatewayException(GraphGatewayException.Code.CONTEXT_DENIED);
            }
            throw overBudget;
        }
    }

    @Override
    public void preflight(String capability, InvokeRequest request) {
        if (!"MODEL".equals(request.request().kind())) {
            return;
        }
        try (var deadline =
                ExecutionDeadline.open(
                        Duration.ofMillis(
                                Math.max(
                                        1,
                                        Math.min(
                                                120_000,
                                                request.binding().deadlineEpochMs()
                                                        - System.currentTimeMillis()))),
                        System::nanoTime)) {
            var run = authority.authorize(capability, request.binding(), request.generation());
            var history = store.history(run, request.request());
            authorizeEvidence(run, history);
            var version =
                    versions.findByVersionId(
                                    run.binding().tenantCode(), run.binding().agentVersionId())
                            .orElseThrow(() -> new GraphGatewayException(AUTHORITY_DENIED));
            require(version.published() && version.tenantCode().equals(run.binding().tenantCode()));
            String input = input(history.inputSnapshot());
            schemas.validateInput(version.inputSchema(), input);
            if (!store.hasResponse(run, request.request())) {
                checkContext(request, history, prepare(request, run, version, history, input));
            }
            deadline.remaining();
        } catch (GraphGatewayException failure) {
            if (request.binding().stateSchemaVersion() == 2
                    && failure.code() == GraphGatewayException.Code.CONTEXT_DENIED) {
                var current =
                        authority.authorize(capability, request.binding(), request.generation());
                io.github.illuseahashmap.agent.runtime.application.port.GraphRunBudgetPort.from(
                                authority)
                        .stop(current, "GRAPH_CONTEXT_DENIED");
                throw new GraphGatewayException(GraphGatewayException.Code.RUN_STOPPED);
            }
            throw failure;
        } catch (AgentExecutionException failure) {
            String reason = failure.failure().errorCode();
            if (request.binding().stateSchemaVersion() == 2 && Set.of(
                    "AGENT_INPUT_SCHEMA_INVALID", "AGENT_INPUT_NOT_JSON",
                    "AGENT_TOOL_NOT_AUTHORIZED", "AGENT_TOOL_POLICY_INVALID").contains(reason)) {
                var current = authority.authorize(capability, request.binding(), request.generation());
                stopV2(current, reason);
            }
            throw new GraphGatewayException(MODEL_REJECTED);
        } catch (ExecutionDeadline.Exceeded failure) {
            throw new GraphGatewayException(DEADLINE_EXPIRED);
        }
    }

    private Receipt validate(
            String capability,
            InvokeRequest request,
            AuthorizedRun run,
            AgentDefinitionVersion version,
            GraphCognitionPort.History history) {
        require("VALIDATE".equals(request.request().kind()) && history.candidate() != null);
        if (history.route() != null
                && request.request().operationId().startsWith("route-validate:")) {
            String reason;
            boolean accepted = false;
            var signal = new DefaultAgentResultPolicy(json).responseSignal(history.candidate());
            if (!signal.accepted()) {
                reason = signal.reasonCode();
            } else if (history.candidate().toolCall() != null) {
                reason = "AGENT_FINAL_COMMAND_INVALID";
            } else {
                try {
                    var definitions =
                            registry.availableToolDefinitions(
                                    run.binding().tenantCode(),
                                    version.id(),
                                    run.versionToolSetJson(),
                                    run.nodeToolSetJson());
                    var capabilities =
                            definitions.stream()
                                    .collect(
                                            java.util.stream.Collectors.toMap(
                                                    io.github.illuseahashmap.agent.provider
                                                                    .application.port
                                                                    .ModelProviderRequest
                                                                    .ToolDefinition
                                                            ::name,
                                                    io.github.illuseahashmap.agent.provider
                                                                    .application.port
                                                                    .ModelProviderRequest
                                                                    .ToolDefinition
                                                            ::capabilityType));
                    if (history.taskFacts() != null) {
                        var allowed =
                                history.taskFacts().facts().stream()
                                        .map(GraphTaskContract.FactState::tool)
                                        .collect(java.util.stream.Collectors.toSet());
                        capabilities.keySet().retainAll(allowed);
                    }
                    var policy = GraphToolPolicy.parseVersion(version, codec);
                    if (policy != null) {
                        capabilities.keySet().retainAll(policy.scope(history, codec));
                    }
                    var route = GraphRoute.parse(history.candidate().content(), capabilities);
                    if (route.mode() == AgentRouteMode.ABSTAIN) {
                        reason = "AGENT_ROUTE_ABSTAIN";
                    } else if (policy != null && !route.requestedTools().containsAll(policy.required(history))) {
                        // Missing a required tool leaves no executable solution. Use ordinary route repair.
                        reason = "AGENT_ROUTE_INVALID";
                    } else {
                        accepted = true;
                        reason = "GRAPH_ROUTE_ACCEPTED";
                    }
                } catch (AgentExecutionException invalid) {
                    reason = "AGENT_ROUTE_INVALID";
                }
            }
            return store.finishValidation(run, request.request(), accepted, reason);
        }
        if (history.plan() != null
                && request.request().operationId().startsWith("plan-validate:")) {
            boolean accepted;
            try {
                require(
                        new DefaultAgentResultPolicy(json)
                                        .responseSignal(history.candidate())
                                        .accepted()
                                && history.candidate().toolCall() == null);
                var plan =
                        codec.read(
                                history.candidate().content().getBytes(StandardCharsets.UTF_8),
                                GraphPlan.class);
                var allowed =
                        registry
                                .availableToolDefinitions(
                                        run.binding().tenantCode(),
                                        version.id(),
                                        run.versionToolSetJson(),
                                        run.nodeToolSetJson())
                                .stream()
                                .map(t -> t.name())
                                .collect(java.util.stream.Collectors.toSet());
                if (history.route() != null && history.route().accepted() != null) {
                    allowed = new java.util.HashSet<>(allowed);
                    allowed.retainAll(history.route().accepted().requestedTools());
                }
                var policy = GraphToolPolicy.parseVersion(version, codec);
                if (policy != null) {
                    allowed.retainAll(policy.scope(history, codec));
                }
                plan.validate(history.taskFacts(), allowed);
                if (policy != null) {
                    policy.validatePlan(plan, history);
                }
                accepted = true;
            } catch (GraphGatewayException | NullPointerException invalid) {
                accepted = false;
            }
            return store.finishValidation(
                    run,
                    request.request(),
                    accepted,
                    accepted ? "GRAPH_PLAN_ACCEPTED" : "GRAPH_PLAN_REJECTED");
        }
        try {
            new GraphCandidateGate(schemas, json, contextBudget, external)
                    .validate(run, version, history);
            var policy = EvidenceVerification.policy(version.outputSchema(), version.modelName());
            if (policy != null) {
                if (verifier == null) {
                    return store.finishValidation(
                            run, request.request(), false, "VERIFICATION_UNAVAILABLE");
                }
                Runnable recheck =
                        () -> {
                            if (!run.equals(
                                    authority.authorize(
                                            capability, request.binding(), request.generation()))) {
                                throw new GraphGatewayException(AUTHORITY_DENIED);
                            }
                            authorizeEvidence(run, history);
                            ExecutionDeadline.remainingOrNull();
                        };
                var reason =
                        verifier.verify(
                                run,
                                version,
                                history,
                                request.request().inputRefs().getFirst(),
                                policy,
                                recheck);
                recheck.run();
                return store.finishValidation(
                        run, request.request(), EvidenceVerification.PASS.equals(reason), reason);
            }
            return store.finishValidation(run, request.request(), true, "ACCEPTED");
        } catch (AgentExecutionException rejected) {
            if (!VALIDATION_REJECTIONS.contains(rejected.failure().errorCode())) {
                throw rejected;
            }
            return store.finishValidation(
                    run, request.request(), false, rejected.failure().errorCode());
        }
    }

    private void authorizeEvidence(AuthorizedRun run, GraphCognitionPort.History history) {
        if (history.route() != null && history.route().accepted() != null) {
            var current =
                    registry
                            .availableToolDefinitions(
                                    run.binding().tenantCode(),
                                    run.binding().agentVersionId(),
                                    run.versionToolSetJson(),
                                    run.nodeToolSetJson())
                            .stream()
                            .map(
                                    io.github.illuseahashmap.agent.provider.application.port
                                                    .ModelProviderRequest.ToolDefinition
                                            ::name)
                            .collect(java.util.stream.Collectors.toSet());
            if (!current.containsAll(history.route().accepted().requestedTools())) {
                stopV2(run, "AGENT_TOOL_NOT_AUTHORIZED");
                throw new GraphGatewayException(AUTHORITY_DENIED);
            }
        }
        var access =
                new AgentTool.ResultAccessContext(
                        run.binding().tenantCode(),
                        run.binding().agentVersionId(),
                        run.principalId(),
                        run.versionToolSetJson(),
                        run.nodeToolSetJson(),
                        run.binding().runId());
        for (var fact : history.tools()) {
            try {
                registry.validateResultAccess(access, fact.toolCode(), fact.output());
            } catch (AgentExecutionException failure) {
                stopV2(run, failure.failure().errorCode());
                throw failure;
            }
        }
    }

    private void stopV2(AuthorizedRun run, String reason) {
        if (run.binding().stateSchemaVersion() == 2) {
            io.github.illuseahashmap.agent.runtime.application.port.GraphRunBudgetPort.from(
                            authority)
                    .stop(run, reason);
            throw new GraphGatewayException(GraphGatewayException.Code.RUN_STOPPED);
        }
    }

    private String input(String snapshot) {
        return GraphModelPrompt.input(codec, snapshot);
    }

    private String text(Object value) {
        return new String(codec.write(value), StandardCharsets.UTF_8);
    }
}
