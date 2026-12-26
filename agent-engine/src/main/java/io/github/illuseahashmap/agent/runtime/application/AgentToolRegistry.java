package io.github.illuseahashmap.agent.runtime.application;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.illuseahashmap.agent.runtime.application.graph.GraphGatewayContract;
import io.github.illuseahashmap.agent.runtime.application.impl.DelegationAgentTool;
import io.github.illuseahashmap.agent.runtime.application.port.GraphRunAuthorityPort;
import io.github.illuseahashmap.agent.runtime.application.port.AgentTool;
import io.github.illuseahashmap.agent.definition.application.port.AgentToolCatalogPort;
import io.github.illuseahashmap.agent.definition.domain.AgentExecutionMode;
import io.github.illuseahashmap.agent.runtime.application.port.AgentToolDefinition;
import io.github.illuseahashmap.agent.runtime.application.port.AgentToolExecutionAuditRepository;
import io.github.illuseahashmap.agent.runtime.application.port.AgentToolPolicyRepository;
import io.github.illuseahashmap.agent.runtime.application.port.AgentToolResolver;
import io.github.illuseahashmap.agent.provider.application.port.ModelProviderRequest;
import io.github.illuseahashmap.agent.runtime.domain.AgentFailure;
import io.github.illuseahashmap.agent.runtime.domain.AgentFailureCategory;
import io.github.illuseahashmap.agent.runtime.domain.ResultStatus;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.Set;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

/** Central policy boundary for tenant authorization, schema validation and tool idempotency. */
@Component
public class AgentToolRegistry implements AgentToolCatalogPort {

    private final Map<String, AgentTool> tools;
    private final AgentToolPolicyRepository policyRepository;
    private final AgentToolExecutionAuditRepository auditRepository;
    private final AgentOutputSchemaValidator schemaValidator;
    private final ObjectMapper objectMapper;
    private final List<AgentToolResolver> resolvers;
    private final io.github.illuseahashmap.agent.runtime.application.port.AgentToolSnapshotRepository snapshots;

    @Autowired
    public AgentToolRegistry(
            List<AgentTool> tools,
            AgentToolPolicyRepository policyRepository,
            AgentToolExecutionAuditRepository auditRepository,
            AgentOutputSchemaValidator schemaValidator,
            ObjectMapper objectMapper,
            List<AgentToolResolver> resolvers,
            io.github.illuseahashmap.agent.runtime.application.port.AgentToolSnapshotRepository snapshots
    ) {
        this.tools = index(tools);
        this.policyRepository = policyRepository;
        this.auditRepository = auditRepository;
        this.schemaValidator = schemaValidator;
        this.objectMapper = objectMapper;
        this.resolvers = List.copyOf(resolvers);
        this.snapshots = snapshots;
    }

    /** Isolated registry with fixed in-memory metadata for executor tests. */
    public AgentToolRegistry(List<AgentTool> tools) {
        this(tools, AgentToolPolicyRepository.ALLOW_ALL,
                AgentToolExecutionAuditRepository.NOOP,
                new AgentOutputSchemaValidator(new ObjectMapper()), new ObjectMapper(), List.of(), isolatedSnapshots(tools));
    }

    /** Isolated registry for policy and audit unit tests. */
    public AgentToolRegistry(List<AgentTool> tools, AgentToolPolicyRepository policyRepository,
                             AgentToolExecutionAuditRepository auditRepository,
                             AgentOutputSchemaValidator schemaValidator, ObjectMapper objectMapper) {
        this(tools, policyRepository, auditRepository, schemaValidator, objectMapper, List.of(), isolatedSnapshots(tools));
    }

    private static io.github.illuseahashmap.agent.runtime.application.port.AgentToolSnapshotRepository isolatedSnapshots(
            List<AgentTool> tools) {
        var definitions = tools.stream().map(tool -> new AgentToolDefinition(
                tool.name(), tool.name(), tool.inputSchema(), tool.readOnly())).toList();
        return new io.github.illuseahashmap.agent.runtime.application.port.AgentToolSnapshotRepository() {
            private final Map<String, List<AgentToolDefinition>> versions = new java.util.HashMap<>();
            public void freeze(String tenant, long version, List<AgentToolDefinition> values) {
                var previous = versions.putIfAbsent(tenant + ":" + version, List.copyOf(values));
                if (previous != null && !previous.equals(values)) {
                    throw new IllegalStateException("Tool snapshot is immutable");
                }
            }
            public List<AgentToolDefinition> find(String tenant, long version) {
                return versions.getOrDefault(tenant + ":" + version, definitions);
            }
        };
    }

    @Override
    public void freezePublication(String tenantCode, long versionId, String toolSetJson) {
        var codes = parseToolSet(toolSetJson, "AgentVersion tool set");
        var definitions = codes.stream().map(code -> policyRepository.findAuthorized(tenantCode, code)
                .orElseThrow(() -> new io.github.illuseahashmap.workflow.shared.exception.BusinessException(
                        io.github.illuseahashmap.workflow.shared.exception.ErrorCode.CONFLICT,
                        "Tool authorization changed before publication")))
                .toList();
        for (var definition : definitions) {
            if (!definition.readOnly() || definition.sideEffect()) {
                throw new io.github.illuseahashmap.workflow.shared.exception.BusinessException(
                        io.github.illuseahashmap.workflow.shared.exception.ErrorCode.CONFLICT,
                        "Only read-only tools may be published");
            }
            try {
                schemaValidator.validateDefinition(definition.inputSchema());
            } catch (AgentExecutionException exception) {
                throw new io.github.illuseahashmap.workflow.shared.exception.BusinessException(
                        io.github.illuseahashmap.workflow.shared.exception.ErrorCode.CONFLICT,
                        "Tool Schema changed before publication", exception);
            }
        }
        snapshots.freeze(tenantCode, versionId, definitions);
    }

    @Override
    public List<ModelProviderRequest.ToolDefinition> availableToolDefinitions(
            String tenantCode, long versionId, String versionToolSetJson, String nodeToolSetJson) {
        var requested = availableToolCodes(versionToolSetJson, nodeToolSetJson);
        var effective = policyRepository.findAuthorized(tenantCode, requested).stream()
                .filter(def -> def.readOnly() && !def.sideEffect()).map(AgentToolDefinition::toolCode)
                .filter(this::isRegistered).collect(Collectors.toUnmodifiableSet());
        var frozen = snapshots.find(tenantCode, versionId).stream()
                .filter(tool -> effective.contains(tool.toolCode())).toList();
        if (frozen.size() != effective.size()) {
            throw toolProtocol("AGENT_TOOL_SNAPSHOT_MISSING", "Published tool metadata is incomplete");
        }
        return frozen.stream()
                .map(tool -> new ModelProviderRequest.ToolDefinition(tool.toolCode(), tool.toolName(), tool.inputSchema(),
                        tool.capabilityType())).toList();
    }

    public AgentTool require(String name) {
        AgentTool tool = tools.get(name);
        if (tool == null) {
            tool = resolvers.stream().map(resolver -> resolver.resolve(name)).flatMap(Optional::stream)
                    .findFirst().orElse(null);
        }
        if (tool == null) {
            throw toolProtocol("AGENT_TOOL_NOT_REGISTERED", "Agent tool is not registered: " + name);
        }
        return tool;
    }

    public Set<String> registeredToolNames() {
        return tools.keySet();
    }

    @Override
    public void validatePublication(String tenantCode, AgentExecutionMode executionMode, String toolSetJson) {
        try {
            JsonNode root = objectMapper.readTree(toolSetJson);
            if (root == null || !root.isArray()) {
                throw new io.github.illuseahashmap.workflow.shared.exception.BusinessException(
                        io.github.illuseahashmap.workflow.shared.exception.ErrorCode.BAD_REQUEST,
                        "Agent tool set must be a JSON array");
            }
            List<String> invalid = new java.util.ArrayList<>();
            if (root.size() > 0 && executionMode != AgentExecutionMode.PLATFORM_AGENT) {
                invalid.add("tool set requires PLATFORM_AGENT execution mode");
            }
            root.forEach(node -> {
                if (!node.isTextual() || !StringUtils.hasText(node.asText())) {
                    invalid.add("blank or non-text tool code");
                    return;
                }
                String toolCode = node.asText().trim();
                try {
                    require(toolCode);
                } catch (AgentExecutionException exception) {
                    invalid.add(toolCode + " is not registered");
                    return;
                }
                AgentToolDefinition definition = policyRepository.findAuthorized(tenantCode, toolCode).orElse(null);
                if (definition == null) {
                    invalid.add(toolCode + " is not authorized for the tenant");
                    return;
                }
                if (!StringUtils.hasText(definition.inputSchema())) {
                    invalid.add(toolCode + " has no input Schema");
                    return;
                }
                try {
                    schemaValidator.validateDefinition(definition.inputSchema());
                } catch (AgentExecutionException exception) {
                    invalid.add(toolCode + " has an invalid input Schema");
                }
            });
            if (!invalid.isEmpty()) {
                throw new io.github.illuseahashmap.workflow.shared.exception.BusinessException(
                        io.github.illuseahashmap.workflow.shared.exception.ErrorCode.BAD_REQUEST,
                        "Agent tool set is invalid: " + String.join(", ", invalid));
            }
        } catch (io.github.illuseahashmap.workflow.shared.exception.BusinessException exception) {
            throw exception;
        } catch (JsonProcessingException exception) {
            throw new io.github.illuseahashmap.workflow.shared.exception.BusinessException(
                    io.github.illuseahashmap.workflow.shared.exception.ErrorCode.BAD_REQUEST,
                    "Agent tool set is invalid", exception);
        }
    }

    public List<ModelProviderRequest.ToolDefinition> availableToolDefinitions(String tenantCode) {
        return policyRepository.findAuthorized(tenantCode, tools.keySet()).stream()
                .filter(definition -> isRegistered(definition.toolCode()))
                .map(definition -> new ModelProviderRequest.ToolDefinition(
                        definition.toolCode(), definition.toolName(), definition.inputSchema(),
                        definition.capabilityType()))
                .toList();
    }

    /** Returns the immutable AgentVersion set intersected with the BPMN node set and tenant grants. */
    public List<ModelProviderRequest.ToolDefinition> availableToolDefinitions(
            String tenantCode, String versionToolSetJson, String nodeToolSetJson) {
        Set<String> versionTools = parseToolSet(versionToolSetJson, "AgentVersion tool set");
        Set<String> nodeTools = StringUtils.hasText(nodeToolSetJson)
                ? parseToolSet(nodeToolSetJson, "BPMN node tool set") : versionTools;
        Set<String> effectiveTools = versionTools.stream()
                .filter(nodeTools::contains)
                .collect(Collectors.toUnmodifiableSet());
        return policyRepository.findAuthorized(tenantCode, effectiveTools).stream()
                .filter(definition -> isRegistered(definition.toolCode()))
                .map(definition -> new ModelProviderRequest.ToolDefinition(
                        definition.toolCode(), definition.toolName(), definition.inputSchema(),
                        definition.capabilityType()))
                .toList();
    }

    public AgentTool.Result execute(String tenantCode, String toolCode, AgentTool.Request request) {
        return execute(tenantCode, null, null, toolCode, request);
    }

    /** One invocation-local cache of immutable outputs. Authorization decisions are never cached. */
    public static final class RunHistory {
        private final AgentTool.ResultAccessContext context;
        private final long runId;
        private final boolean stableIntents;
        private final Map<String, AgentToolExecutionAuditRepository.Audit> entries = new java.util.HashMap<>();

        public RunHistory(AgentTool.ResultAccessContext context, long runId) {
            this(context, runId, false);
        }
        public RunHistory(AgentTool.ResultAccessContext context, long runId, boolean stableIntents) {
            this.context = context;
            this.runId = runId;
            this.stableIntents = stableIntents;
        }
        public boolean contains(String reference) { return entries.containsKey(reference); }
        public int size() { return entries.size(); }
        public boolean conflicts(int step, String tool) {
            String prefix = runId + ":tool:" + step + ":";
            return entries.keySet().stream().anyMatch(key -> key.startsWith(prefix) && !key.equals(prefix + tool));
        }
    }

    /** A delegated tool result cannot be a portal into another level of delegation. */
    public void validateDelegatedResultAccess(AgentTool.ResultAccessContext child) {
        validateDelegatedScope(child);
        validateRunResultAccess(new RunHistory(child, child.runId(), true));
    }

    /** Called only after the delegation port verifies the parent, child and exact terminal envelope. */
    public void validateDelegatedResultAccess(AgentTool.ResultAccessContext child, long parentRunId,
            boolean hasOpinion) {
        validateDelegatedScope(child);
        if (parentRunId <= 0 || child.runId() <= 0 || parentRunId == child.runId()) {
            throw toolProtocol("AGENT_TOOL_NOT_AUTHORIZED", "Invalid delegation identity");
        }
        // A failed, timed-out or declined consultation has no business content to authorize.
        if (hasOpinion) {
            validateRunResultAccess(new RunHistory(child, child.runId(), true), parentRunId);
        }
    }

    private void validateDelegatedScope(AgentTool.ResultAccessContext child) {
        if (child.versionToolSetJson() == null || !Set.of("knowledge_search")
                .containsAll(availableToolCodes(child.versionToolSetJson(), child.nodeToolSetJson()))) {
            throw toolProtocol("AGENT_TOOL_NOT_AUTHORIZED", "Invalid child tool scope");
        }
    }

    public int validateRunResultAccess(RunHistory history) {
        return validateRunResultAccess(history, null);
    }

    private int validateRunResultAccess(RunHistory history, Long parentRunId) {
        var context = history.context;
        long runId = history.runId;
        var ledger = history.entries;
        if (runId < 1) { return 0; }
        var rows = auditRepository.findSucceededByRun(context.tenantCode(), runId, Set.copyOf(ledger.keySet()));
        if (rows.size() > 1000) {
            throw toolProtocol("AGENT_RESULT_HISTORY_LIMIT", "Tool result history exceeds recovery limit");
        }
        Set<String> seen = new java.util.HashSet<>();
        Set<String> codes = rows.stream().map(AgentToolExecutionAuditRepository.Audit::toolCode).collect(Collectors.toSet());
        Set<String> allowed = codes.isEmpty() ? Set.of() : policyRepository.findAuthorized(context.tenantCode(), codes)
                .stream().filter(d -> d.readOnly() && !d.sideEffect()).map(AgentToolDefinition::toolCode).collect(Collectors.toSet());
        if (!allowed.containsAll(codes) || (context.versionToolSetJson() != null
                && !availableToolCodes(context.versionToolSetJson(), context.nodeToolSetJson()).containsAll(codes))) {
            throw toolProtocol("AGENT_TOOL_NOT_AUTHORIZED", "Tool history is no longer authorized");
        }
        var implementations = codes.stream().collect(Collectors.toMap(Function.identity(), this::require));
        for (var row : rows) {
            var key = row.idempotencyKey();
            var committed = row.output() == null ? ledger.get(key) : row;
            boolean identityMatches = history.stableIntents
                    ? key.matches(runId + ":intent:[0-9a-f-]{36}:" + java.util.regex.Pattern.quote(row.toolCode()))
                    : key.startsWith(runId + ":tool:");
            if (!identityMatches || !seen.add(key) || committed == null
                    || !context.tenantCode().equals(row.tenantCode()) || !"SUCCEEDED".equals(row.status())
                    || !row.toolCode().equals(committed.toolCode()) || !row.argumentsHash().equals(committed.argumentsHash())) {
                throw toolProtocol("AGENT_CHECKPOINT_INVALID", "Invalid or ambiguous tool result member");
            }
            var tool = implementations.get(row.toolCode());
            if (parentRunId == null) {
                tool.validateResultAccess(context, committed.output());
            } else {
                tool.validateDelegatedResultAccess(context, parentRunId, committed.output());
            }
            ledger.put(key, committed);
        }
        if (!seen.containsAll(ledger.keySet())) {
            throw toolProtocol("AGENT_CHECKPOINT_INVALID", "Committed tool result disappeared");
        }
        return rows.size();
    }

    public String restoreStep(RunHistory history, int step, String tool, String reference, String argumentsJson) {
        long runId = history.runId;
        String expected = runId + ":tool:" + step + ":" + tool;
        var row = history.entries.get(expected);
        if (runId < 1 || step < 1 || !expected.equals(reference) || row == null
                || !tool.equals(row.toolCode()) || !row.argumentsHash().equals(hash(argumentsJson))) {
            throw toolProtocol("AGENT_CHECKPOINT_INVALID", "Tool result does not belong to this run, step and arguments");
        }
        return row.output();
    }

    /** Restore by platform-issued stable operation identity, independently of graph ordering. */
    public String restoreOperation(RunHistory history, String operation, String tool, String reference, Map<String, Object> arguments) {
        String expected = history.runId + ":" + operation + ":" + tool;
        var row = history.entries.get(expected);
        if (history.runId < 1 || operation == null || !operation.matches("intent:[0-9a-f-]{36}")
                || !expected.equals(reference) || row == null || !tool.equals(row.toolCode())
                || !row.argumentsHash().equals(hash(serialize(arguments)))) {
            throw toolProtocol("AGENT_CHECKPOINT_INVALID", "Tool result does not belong to this run, operation and arguments");
        }
        return row.output();
    }

    public String restoreStep(RunHistory history, int step, String tool, String reference, Map<String, Object> arguments) {
        return restoreStep(history, step, tool, reference, serialize(arguments));
    }

    public void validateResultAccess(AgentTool.ResultAccessContext context, String toolCode, String output) {
        AgentTool tool = require(toolCode);
        if (context.versionToolSetJson() != null
                && !availableToolCodes(context.versionToolSetJson(), context.nodeToolSetJson()).contains(toolCode)) {
            throw toolProtocol("AGENT_TOOL_NOT_BOUND_TO_VERSION", "Recovered tool is not bound to the current node");
        }
        policyRepository.findAuthorized(context.tenantCode(), toolCode)
                .orElseThrow(() -> toolProtocol("AGENT_TOOL_NOT_AUTHORIZED", "Recovered tool is no longer authorized"));
        tool.validateResultAccess(context, output);
    }

    public AgentTool.Result execute(
            String tenantCode,
            String versionToolSetJson,
            String nodeToolSetJson,
            String toolCode,
            AgentTool.Request request
    ) {
        return execute(tenantCode, versionToolSetJson, nodeToolSetJson, toolCode, request, () -> { });
    }

    /** Called only after a new audit claim; cache hits and in-progress requests never reserve a send. */
    public AgentTool.Result execute(String tenantCode, String versionToolSetJson, String nodeToolSetJson,
            String toolCode, AgentTool.Request request, Runnable beforeInvocation) {
        return execute(tenantCode, versionToolSetJson, nodeToolSetJson, toolCode, request, beforeInvocation, () -> { });
    }

    /** Return hook runs immediately after the adapter, before result policy/audit publication. */
    public AgentTool.Result execute(String tenantCode, String versionToolSetJson, String nodeToolSetJson,
            String toolCode, AgentTool.Request request, Runnable beforeInvocation, Runnable afterInvocation) {
        AgentTool tool = require(toolCode);
        if (DelegationAgentTool.CODE.equals(toolCode)) {
            throw toolProtocol("AGENT_TOOL_NOT_AUTHORIZED", "Delegation requires a graph v2 intent");
        }
        String argumentsJson = authorizedArguments(tenantCode, versionToolSetJson, nodeToolSetJson,
                toolCode, request, tool);
        String argumentsHash = hash(argumentsJson);
        String idempotencyKey = stableIdempotencyKey(request, toolCode, argumentsHash);
        if (!StringUtils.hasText(idempotencyKey)) {
            throw toolProtocol("AGENT_TOOL_IDEMPOTENCY_KEY_REQUIRED", "Agent tool idempotency key is required");
        }
        var now = Instant.now();
        var claim = auditRepository.tryClaim(new AgentToolExecutionAuditRepository.Audit(
                tenantCode, toolCode, idempotencyKey, argumentsHash, "RUNNING", null,
                null, request.traceId(), now), request.traceId(),
                now.plus(request.timeout()), now);
        if (!claim.acquired()) {
            var audit = claim.audit();
            if (!audit.argumentsHash().equals(argumentsHash)) {
                throw toolProtocol("AGENT_TOOL_IDEMPOTENCY_CONFLICT",
                        "Agent tool idempotency key was reused with different arguments");
            }
            if ("SUCCEEDED".equals(audit.status())) {
                validateResultAccess(new AgentTool.ResultAccessContext(tenantCode, request.agentVersionId(),
                        request.principalId(), versionToolSetJson, nodeToolSetJson, request.runId()), toolCode, audit.output());
                return new AgentTool.Result(audit.output(), idempotencyKey);
            }
            if ("UNKNOWN".equals(audit.status())) {
                throw toolProtocol("AGENT_TOOL_EXECUTION_UNKNOWN",
                        "Agent tool execution outcome requires manual verification");
            }
            throw toolProtocol("AGENT_TOOL_EXECUTION_IN_PROGRESS",
                    "Agent tool execution is already claimed by another worker");
        }

        try {
            var executionRequest = request.withIdempotencyKey(idempotencyKey);
            var remaining = io.github.illuseahashmap.workflow.shared.context.ExecutionDeadline.remainingOrNull();
            if (remaining != null) {
                executionRequest = executionRequest.withTimeout(
                        io.github.illuseahashmap.workflow.shared.context.ExecutionDeadline.minimum(request.timeout(), remaining));
            }
            beforeInvocation.run();
            AgentTool.Result result = tool.execute(executionRequest);
            afterInvocation.run();
            if (result == null || result.output() == null || result.output().length() > AgentTool.MAX_OUTPUT_CHARS) {
                throw toolProtocol("AGENT_TOOL_OUTPUT_INVALID", "Agent tool output is empty or too large");
            }
            auditRepository.complete(new AgentToolExecutionAuditRepository.Audit(
                    tenantCode, toolCode, idempotencyKey, argumentsHash, "SUCCEEDED",
                    result.output(), null, request.traceId(), Instant.now()), request.traceId());
            return new AgentTool.Result(result.output(), idempotencyKey);
        } catch (RuntimeException exception) {
            auditRepository.complete(new AgentToolExecutionAuditRepository.Audit(
                    tenantCode, toolCode, idempotencyKey, argumentsHash, "FAILED", null,
                    "AGENT_TOOL_EXECUTION_FAILED", request.traceId(), Instant.now()), request.traceId());
            throw exception;
        }
    }

    private String authorizedArguments(String tenantCode, String versionToolSetJson, String nodeToolSetJson,
            String toolCode, AgentTool.Request request, AgentTool tool) {
        if (versionToolSetJson != null
                && !availableToolCodes(versionToolSetJson, nodeToolSetJson).contains(toolCode)) {
            throw toolProtocol("AGENT_TOOL_NOT_BOUND_TO_VERSION",
                    "Agent tool is not bound to the current Agent version/node: " + toolCode);
        }
        AgentToolDefinition definition = policyRepository.findAuthorized(tenantCode, toolCode)
                .orElseThrow(() -> toolProtocol("AGENT_TOOL_NOT_AUTHORIZED",
                        "Agent tool is not authorized for the current tenant: " + toolCode));
        if (request.agentVersionId() != null) {
            var current = definition;
            definition = snapshots.find(tenantCode, request.agentVersionId()).stream()
                    .filter(toolDefinition -> toolDefinition.toolCode().equals(toolCode)).findFirst()
                    .orElseThrow(() -> toolProtocol("AGENT_TOOL_SNAPSHOT_MISSING", "Published tool metadata is missing"));
            if (!current.readOnly() || current.sideEffect() || !definition.readOnly() || definition.sideEffect()) {
                throw toolProtocol("AGENT_TOOL_POLICY_INVALID", "Current or frozen tool policy prohibits execution");
            }
        }
        if (!definition.readOnly() || !tool.readOnly() || !StringUtils.hasText(definition.inputSchema())) {
            throw toolProtocol("AGENT_TOOL_POLICY_INVALID", "Agent tool policy is invalid: " + toolCode);
        }
        String argumentsJson = serialize(request.arguments());
        schemaValidator.validateInput(definition.inputSchema(), argumentsJson);
        return argumentsJson;
    }

    /**
     * The durable child row claims this logical operation. A RUNNING tool audit would strand a
     * parent on deferred handoff. Publish an immutable receipt only after a terminal outcome.
     * The envelope's child status, separately checked by policy, determines business success.
     */
    public Optional<AgentTool.Result> delegate(GraphRunAuthorityPort.AuthorizedRun run,
            GraphGatewayContract.Invocation invocation, AgentTool.Request request, Runnable recheck) {
        String code = DelegationAgentTool.CODE;
        String tenant = run.binding().tenantCode();
        if (!(require(code) instanceof DelegationAgentTool tool)
                || run.binding().stateSchemaVersion() != 2 || !"TOOL".equals(invocation.kind())
                || !code.equals(invocation.tool().toolCode())
                || !tenant.equals(request.tenantCode()) || run.binding().runId() != request.runId()
                || !run.principalId().equals(request.principalId())
                || !java.util.Objects.equals(request.agentVersionId(), run.binding().agentVersionId())
                || !invocation.operationId().equals(request.logicalStepId())) {
            throw toolProtocol("AGENT_TOOL_NOT_AUTHORIZED", "Invalid child delegation context");
        }
        var argumentsHash = hash(authorizedArguments(tenant, run.versionToolSetJson(), run.nodeToolSetJson(),
                code, request, tool));
        var key = stableIdempotencyKey(request, code, argumentsHash);
        recheck.run();
        var terminal = tool.delegate(run, invocation, request.arguments());
        recheck.run();
        if (terminal.isEmpty()) {
            return Optional.empty();
        }
        String output = terminal.get();
        if (output.length() > AgentTool.MAX_OUTPUT_CHARS) {
            throw toolProtocol("AGENT_TOOL_OUTPUT_INVALID", "Delegated result is too large");
        }
        validateResultAccess(new AgentTool.ResultAccessContext(tenant, request.agentVersionId(),
                run.principalId(), run.versionToolSetJson(), run.nodeToolSetJson(), request.runId()), code, output);
        auditRepository.save(new AgentToolExecutionAuditRepository.Audit(tenant, code, key, argumentsHash,
                "SUCCEEDED", output, null, request.traceId(), Instant.now()));
        var saved = auditRepository.findByIdempotencyKey(tenant, code, key)
                .orElseThrow(() -> toolProtocol("AGENT_CHECKPOINT_INVALID", "Missing child receipt"));
        if (!argumentsHash.equals(saved.argumentsHash()) || !"SUCCEEDED".equals(saved.status())
                || !output.equals(saved.output())) {
            throw toolProtocol("AGENT_CHECKPOINT_INVALID", "Conflicting child receipt");
        }
        return Optional.of(new AgentTool.Result(output, key));
    }

    private String stableIdempotencyKey(AgentTool.Request request, String toolCode, String argumentsHash) {
        if (request.runId() > 0 && StringUtils.hasText(request.logicalStepId())) {
            return request.runId() + ":" + request.logicalStepId().trim()
                    + ":" + toolCode;
        }
        return request.idempotencyKey();
    }

    private Set<String> availableToolCodes(String versionToolSetJson, String nodeToolSetJson) {
        Set<String> versionTools = parseToolSet(versionToolSetJson, "AgentVersion tool set");
        if (!StringUtils.hasText(nodeToolSetJson)) {
            return versionTools;
        }
        versionTools.retainAll(parseToolSet(nodeToolSetJson, "BPMN node tool set"));
        return versionTools;
    }

    private Set<String> parseToolSet(String json, String label) {
        try {
            JsonNode root = objectMapper.readTree(json);
            if (!StringUtils.hasText(json) || root == null || !root.isArray()) {
                throw toolProtocol("AGENT_TOOL_SET_INVALID", label + " must be a JSON array");
            }
            Set<String> result = new java.util.LinkedHashSet<>();
            for (var item : root) {
                if (!item.isTextual() || !StringUtils.hasText(item.asText())) {
                    throw toolProtocol("AGENT_TOOL_SET_INVALID", label + " contains an invalid tool code");
                }
                result.add(item.asText());
            }
            return result;
        } catch (AgentExecutionException exception) {
            throw exception;
        } catch (JsonProcessingException exception) {
            throw toolProtocol("AGENT_TOOL_SET_INVALID", label + " must be valid JSON");
        }
    }

    private Map<String, AgentTool> index(List<AgentTool> registeredTools) {
        return registeredTools.stream().collect(Collectors.toUnmodifiableMap(
                AgentTool::name,
                Function.identity(),
                (left, right) -> {
                    throw new IllegalStateException("Duplicate Agent tool: " + left.name());
                }));
    }

    private boolean isRegistered(String toolCode) {
        return tools.containsKey(toolCode) || resolvers.stream()
                .anyMatch(resolver -> resolver.resolve(toolCode).isPresent());
    }

    private String serialize(Map<String, Object> arguments) {
        try {
            return objectMapper.writeValueAsString(arguments == null ? Map.of() : arguments);
        } catch (JsonProcessingException exception) {
            throw new AgentExecutionException(new AgentFailure(
                    "AGENT_TOOL_ARGUMENTS_INVALID", AgentFailureCategory.TOOL_PROTOCOL,
                    false, ResultStatus.FAILED, "Agent tool arguments must be JSON"), exception);
        }
    }

    private String hash(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8));
            return java.util.HexFormat.of().formatHex(digest);
        } catch (java.security.NoSuchAlgorithmException exception) {
            throw new AgentExecutionException(new AgentFailure(
                    "AGENT_TOOL_HASH_ERROR", AgentFailureCategory.EXECUTION_UNEXPECTED,
                    false, ResultStatus.FAILED, "Unable to hash Agent tool arguments"), exception);
        }
    }

    private AgentExecutionException toolProtocol(String errorCode, String message) {
        return new AgentExecutionException(new AgentFailure(
                errorCode, AgentFailureCategory.TOOL_PROTOCOL, false,
                ResultStatus.FAILED, message));
    }
}
