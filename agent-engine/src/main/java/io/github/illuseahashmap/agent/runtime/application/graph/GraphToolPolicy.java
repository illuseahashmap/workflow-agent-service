package io.github.illuseahashmap.agent.runtime.application.graph;

import static io.github.illuseahashmap.agent.runtime.application.graph.GraphGatewayContract.require;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.github.illuseahashmap.agent.provider.application.port.ModelProviderRequest.ToolDefinition;
import io.github.illuseahashmap.agent.runtime.application.AgentExecutionException;
import io.github.illuseahashmap.agent.runtime.application.port.GraphCognitionPort.History;
import io.github.illuseahashmap.agent.runtime.domain.AgentFailure;
import io.github.illuseahashmap.agent.runtime.domain.AgentFailureCategory;
import io.github.illuseahashmap.agent.runtime.domain.ResultStatus;

import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.List;
import java.util.Map;

/** Versioned tool scope and evidence requirements. Routing and planning stay with the graph. */
public record GraphToolPolicy(
        int version,
        String requiredFirst,
        List<String> requiredTools,
        List<String> commonTools,
        String selector,
        Map<String, List<String>> groups,
        List<Guard> missingGuards,
        GraphDelegationPolicy delegation) {
    private static final String KEY = "x-graph-tool-policy";
    private static final int MAX_VISIBLE = 8;

    public record Guard(List<String> pointers, List<String> unknownValues, List<String> allowOnly) {
        public Guard {
            require(!pointers.isEmpty() && pointers.size() <= 32);
            pointers.forEach(GraphToolPolicy::pointer);
            require(unknownValues.size() <= 16 && !allowOnly.isEmpty() && allowOnly.size() <= 32);
            unknownValues.forEach(GraphToolPolicy::label);
            allowOnly.forEach(GraphToolPolicy::label);
            pointers = List.copyOf(pointers);
            unknownValues = List.copyOf(unknownValues);
            allowOnly = List.copyOf(allowOnly);
        }

        boolean active(JsonNode input) {
            for (String pointer : pointers) {
                var value = input.at(pointer);
                if (!value.isTextual() || value.textValue().isBlank()
                        || unknownValues.contains(value.textValue().strip())) {
                    return true;
                }
            }
            return false;
        }
    }

    public GraphToolPolicy {
        require((version == 1 || version == 2) && groups.size() <= 64 && missingGuards.size() <= 16);
        require(requiredFirst != null);
        requiredTools = List.copyOf(requiredTools);
        requiredTools.forEach(GraphToolPolicy::tool);
        if (version == 1) {
            tool(requiredFirst);
            require(requiredTools.equals(List.of(requiredFirst)));
        } else {
            require(!commonTools.isEmpty() || !groups.isEmpty());
            require(requiredFirst.isEmpty() || requiredTools.contains(requiredFirst));
            require(commonTools.containsAll(requiredTools)
                    && new HashSet<>(requiredTools).size() == requiredTools.size());
        }
        require(selector.isEmpty() == groups.isEmpty());
        if (!selector.isEmpty()) {
            pointer(selector);
        }
        commonTools.forEach(GraphToolPolicy::tool);
        require(new HashSet<>(commonTools).size() == commonTools.size()
                && commonTools.size() <= MAX_VISIBLE);
        for (var entry : groups.entrySet()) {
            label(entry.getKey());
            var names = new HashSet<>(commonTools);
            require(!entry.getValue().isEmpty());
            for (String name : entry.getValue()) {
                tool(name);
                require(names.add(name));
            }
            require(names.size() <= MAX_VISIBLE);
        }
        commonTools = List.copyOf(commonTools);
        groups = groups.entrySet().stream().collect(java.util.stream.Collectors.toUnmodifiableMap(
                Map.Entry::getKey, entry -> List.copyOf(entry.getValue())));
        missingGuards = List.copyOf(missingGuards);
    }

    private static void label(String value) {
        require(value != null && !value.isBlank() && value.equals(value.strip()) && value.length() <= 128);
    }

    private static void tool(String name) {
        label(name);
        require(name.matches("[a-zA-Z0-9_.:-]+") && !GraphMemory.localTool(name));
    }

    private static void pointer(String value) {
        require(value != null && value.length() <= 256 && value.matches("(/[^/~]+)+"));
    }

    public static GraphToolPolicy parseVersion(
            io.github.illuseahashmap.agent.definition.domain.AgentDefinitionVersion version,
            GraphGatewayCodec codec) {
        return parse(version.outputSchema(), version.toolPolicyJson(), codec);
    }

    public static GraphToolPolicy parse(String schema, GraphGatewayCodec codec) {
        return parse(schema, null, codec);
    }

    private static ObjectNode root(String schema, GraphGatewayCodec codec) {
        return schema == null || schema.isBlank()
                ? com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode()
                : codec.read(schema.getBytes(StandardCharsets.UTF_8), ObjectNode.class);
    }

    public static GraphToolPolicy parse(String schema, String separate, GraphGatewayCodec codec) {
        if (separate == null && (schema == null || (!schema.contains(KEY) && !schema.contains("\\u")))) {
            return null;
        }
        var root = root(schema, codec);
        if (separate == null && !root.has(KEY)) {
            return null;
        }
        require(separate == null || !root.has(KEY));
        var node = separate == null ? root.path(KEY)
                : codec.read(separate.getBytes(StandardCharsets.UTF_8), JsonNode.class);
        require(node.isObject());
        if ("1".equals(node.path("version").asText())) {
            require(!node.has("required_tools") && !root.has("x-graph-routing")
                    && !root.has("x-graph-planning") && !root.has("x-graph-checklist"));
            ((ObjectNode) node).putArray("required_tools").add(node.path("required_first").asText());
        }
        if (node.has("delegation")) {
            require(separate != null && node.get("delegation").isObject() && !root.has("x-graph-checklist")
                    && !root.has("x-graph-planning"));
        } else {
            ((ObjectNode) node).putNull("delegation");
        }
        var policy = codec.read(codec.write(node), GraphToolPolicy.class);
        if (policy.delegation() != null) {
            require(policy.version() == 2 && policy.requiredTools().contains(GraphDelegationPolicy.TOOL));
            policy.delegation().requireCompatibleResults(root, root);
        } else {
            require(!policy.commonTools().contains(GraphDelegationPolicy.TOOL)
                    && !policy.requiredFirst().equals(GraphDelegationPolicy.TOOL)
                    && policy.groups().values().stream().noneMatch(group -> group.contains(GraphDelegationPolicy.TOOL)));
        }
        var task = GraphTaskContract.parseSchema(schema, codec);
        var mandatory = new HashSet<>(policy.requiredTools());
        if (task != null) {
            // The checklist already fixes the full execution scope. A selector would be unreachable.
            require(policy.groups().isEmpty());
            var tools = new HashSet<String>();
            task.requiredFacts().forEach(fact -> tools.add(fact.tool()));
            require(tools.containsAll(mandatory) && policy.commonTools().containsAll(tools));
            mandatory.addAll(tools);
        }
        if (root.has("x-graph-verification")) {
            require(mandatory.contains("knowledge_search")
                    || (policy.version() == 1 && policy.commonTools().contains("knowledge_search")));
        }
        if (root.has("x-graph-planning")) {
            require(task != null);
            codec.read(codec.write(root.get("x-graph-planning")), GraphPlan.Policy.class);
        }
        if (root.has("x-graph-routing")) {
            codec.read(codec.write(root.get("x-graph-routing")), GraphRoute.Policy.class);
        }
        if (!policy.missingGuards().isEmpty()) {
            var choices = root.path("properties").path("decision").path("enum");
            require(choices.isArray() && !choices.isEmpty());
            var decisions = new HashSet<String>();
            choices.forEach(choice -> {
                label(choice.textValue());
                decisions.add(choice.textValue());
            });
            var intersection = new HashSet<>(decisions);
            for (var guard : policy.missingGuards()) {
                require(decisions.containsAll(guard.allowOnly()));
                intersection.retainAll(guard.allowOnly());
            }
            require(!intersection.isEmpty());
        }
        return policy;
    }

    public void requireBound(List<String> codes) {
        require(codes.contains(GraphDelegationPolicy.TOOL) == (delegation != null));
        require(codes.containsAll(requiredTools) && codes.containsAll(commonTools)
                && groups.values().stream().allMatch(codes::containsAll));
    }

    public record MinimumCalls(int models, int tools) {
        public void requireFits(int availableModels, int availableTools) {
            require(availableModels >= models && availableTools >= tools);
        }
    }

    private static MinimumCalls minimumCalls(
            String schema, GraphToolPolicy policy, boolean specialist, GraphGatewayCodec codec) {
        var root = root(schema, codec);
        var task = GraphTaskContract.parseSchema(schema, codec);
        int count = task != null
                ? (int) task.requiredFacts().stream().map(GraphTaskContract.FactRule::tool).distinct().count()
                : policy == null ? 0 : policy.requiredTools().size();
        // Specialists can be published without an explicit tool policy. Independent evidence
        // contracts still need at least one knowledge lookup on a substantiated answer path.
        if (specialist && count == 0 && (root.has("x-graph-verification") || root.has("x-workflow-decision")
                || root.has("x-workflow-evidence") || root.has("x-workflow-citation-claim"))) {
            count = 1;
        }
        String first = policy == null ? "" : policy.requiredFirst();
        int modelTurns = root.has("x-graph-planning") ? count
                : count == 0 ? 0 : !first.isEmpty() && count > 1 ? 2 : 1;
        if (policy != null && policy.delegation() != null) {
            // No batch can contain delegate_agent. A failed consultation needs a new proposal.
            int attempts = policy.delegation().maxChildren();
            int regular = count - 1;
            modelTurns = attempts + (regular > 0 ? 1 : 0)
                    + (regular > 1 && !first.isEmpty() && !GraphDelegationPolicy.TOOL.equals(first) ? 1 : 0);
            count = attempts + regular;
        }
        int models = modelTurns + 1 + (root.has("x-graph-routing") ? 1 : 0)
                + (root.has("x-graph-planning") ? 1 : 0) + (root.has("x-graph-verification") ? 1 : 0);
        return new MinimumCalls(models, count);
    }

    public void requireCapacity(String schema, int models, int tools, GraphGatewayCodec codec) {
        var own = minimumCalls(schema, this, false, codec);
        // The definition publisher also resolves each frozen expert and checks its actual costs.
        int childAnswers = delegation == null ? 0 : delegation.maxChildren();
        own.requireFits(models - childAnswers, tools);
    }

    public static MinimumCalls specialistMinimum(String schema, String separate, GraphGatewayCodec codec) {
        var policy = parse(schema, separate, codec);
        require(policy == null || policy.delegation() == null);
        return minimumCalls(schema, policy, true, codec);
    }

    public void requireFamilyCapacity(
            String schema, int models, int tools, List<MinimumCalls> experts, GraphGatewayCodec codec) {
        require(delegation != null && experts.size() == delegation.experts().size());
        // The model-heaviest and tool-heaviest legal selections need not be the same experts.
        int attempts = delegation.maxChildren();
        int childModels = experts.stream().map(MinimumCalls::models).sorted(java.util.Comparator.reverseOrder())
                .limit(attempts).mapToInt(Integer::intValue).sum();
        int childTools = experts.stream().map(MinimumCalls::tools).sorted(java.util.Comparator.reverseOrder())
                .limit(attempts).mapToInt(Integer::intValue).sum();
        minimumCalls(schema, this, false, codec).requireFits(models - childModels, tools - childTools);
    }

    public void requireInputSchema(String schema, GraphGatewayCodec codec) {
        if (!selector.isEmpty() || !missingGuards.isEmpty()) {
            require(schema != null);
            var root = codec.read(schema.getBytes(StandardCharsets.UTF_8), JsonNode.class);
            require("object".equals(root.path("type").asText()));
            if (!selector.isEmpty()) {
                requireStringField(root, selector);
            }
            missingGuards.forEach(guard -> guard.pointers().forEach(path -> requireStringField(root, path)));
        }
    }

    private static void requireStringField(JsonNode root, String path) {
        var node = root;
        for (String key : path.substring(1).split("/")) {
            node = node.path("properties").path(key);
        }
        require("string".equals(node.path("type").asText()));
    }

    /** Lower bound only. The real input, history, memory instructions and wire request are checked later. */
    public void requireFixedContext(
            String systemPrompt, String outputSchema, List<ToolDefinition> frozen,
            io.github.illuseahashmap.agent.runtime.application.checkpoint.CheckpointContextPolicy budget,
            GraphGatewayCodec codec) {
        var root = root(outputSchema, codec);
        var memory = root.get("x-graph-memory");
        var limits = memory == null ? null : codec.read(codec.write(memory), GraphMemory.Policy.class).limits();
        var definitions = frozen.stream().collect(java.util.stream.Collectors.toMap(
                ToolDefinition::name, java.util.function.Function.identity()));
        var sets = new java.util.ArrayList<List<String>>();
        if (!requiredFirst.isEmpty()) {
            sets.add(List.of(requiredFirst));
        }
        var task = GraphTaskContract.parseSchema(outputSchema, codec);
        sets.add(task == null ? commonTools : task.requiredFacts().stream()
                .map(GraphTaskContract.FactRule::tool).distinct().toList());
        for (var group : groups.values()) {
            var names = new java.util.ArrayList<>(commonTools);
            names.addAll(group);
            sets.add(names);
        }
        var schema = businessSchema(outputSchema, codec);
        for (var names : sets) {
            require(definitions.keySet().containsAll(names));
            var prompt = GraphModelPrompt.basePrompt(systemPrompt, schema, 2,
                    names.stream().map(definitions::get).toList(), codec);
            if (delegation != null && names.contains(GraphDelegationPolicy.TOOL)) {
                prompt += delegation.instruction(List.of(), codec);
            }
            budget.requireFits(prompt.length());
            if (limits != null) {
                require(MemoryContextAssembler.estimate(prompt, "", codec)
                        <= limits.contextTokens() - limits.outputTokens() - limits.safetyTokens());
            }
        }
    }

    // Do not leak inactive tool names, unrelated schemas or control-plane instructions.
    static String businessSchema(String schema, GraphGatewayCodec codec) {
        if (schema == null || schema.isBlank()) {
            return schema;
        }
        var business = root(schema, codec);
        business.remove(KEY);
        return business.toString();
    }

    private JsonNode input(String snapshot, GraphGatewayCodec codec) {
        if (selector.isEmpty() && missingGuards.isEmpty()) {
            return null;
        }
        var input = GraphModelPrompt.input(codec, snapshot);
        JsonNode object = codec.read(input.getBytes(StandardCharsets.UTF_8), JsonNode.class);
        require(object.isObject());
        return object;
    }

    public List<String> followUp(String snapshot, GraphGatewayCodec codec) {
        var object = input(snapshot, codec);
        if (selector.isEmpty()) {
            return commonTools;
        }
        var value = object.at(selector);
        if (!value.isTextual()) {
            return commonTools;
        }
        var active = new java.util.ArrayList<>(commonTools);
        active.addAll(groups.getOrDefault(value.textValue(), List.of()));
        return List.copyOf(active);
    }

    /** Scope before model routing. Stable order makes replays independent of grant iteration order. */
    public Set<String> activeTools(String snapshot, GraphGatewayCodec codec) {
        var active = new LinkedHashSet<>(followUp(snapshot, codec));
        if (version == 1) {
            active.add(requiredFirst);
        }
        return Collections.unmodifiableSet(active);
    }

    Set<String> scope(History history, GraphGatewayCodec codec) {
        var active = new LinkedHashSet<>(activeTools(history.inputSnapshot(), codec));
        if (history.taskFacts() != null) {
            active.retainAll(required(history));
        }
        return Collections.unmodifiableSet(active);
    }

    Set<String> required(History history) {
        var required = new LinkedHashSet<>(requiredTools);
        if (history.taskFacts() != null) {
            history.taskFacts().facts().forEach(fact -> required.add(fact.tool()));
        }
        return Collections.unmodifiableSet(required);
    }

    private Set<String> outstanding(History history) {
        var missing = new LinkedHashSet<>(required(history));
        for (var fact : history.tools()) {
            if (!GraphDelegationPolicy.TOOL.equals(fact.toolCode()) || GraphDelegationPolicy.success(fact)) {
                missing.remove(fact.toolCode());
            }
        }
        return missing;
    }

    boolean pending(History history) {
        return !requiredFirst.isEmpty() && outstanding(history).contains(requiredFirst);
    }

    void validatePlan(GraphPlan plan, History history) {
        if (pending(history)) {
            require(plan.steps().stream().anyMatch(step -> step.dependsOn().isEmpty()
                    && step.capabilityChoices().equals(List.of(requiredFirst))));
        }
    }

    List<ToolDefinition> visible(
            History history, List<ToolDefinition> authorized, GraphGatewayCodec codec,
            String operation, GraphToolArgumentRepair.Context repair) {
        if (history.repair() != null || operation.startsWith("summary:")) {
            return List.of();
        }
        var names = new java.util.LinkedHashSet<String>();
        boolean routing = operation.startsWith("route:");
        boolean planning = operation.startsWith("plan:");
        if (!routing && !planning && pending(history)) {
            names.add(requiredFirst);
        } else if (version == 1) {
            names.addAll(followUp(history.inputSnapshot(), codec));
        } else {
            names.addAll(scope(history, codec));
        }
        if (!routing && history.route() != null && history.route().accepted() != null) {
            var selected = history.route().accepted().requestedTools();
            require(selected.containsAll(required(history)));
            names.retainAll(selected);
        }
        if (delegation != null && history.tools().stream()
                .anyMatch(fact -> GraphDelegationPolicy.TOOL.equals(fact.toolCode())
                        && GraphDelegationPolicy.success(fact))) {
            names.remove(GraphDelegationPolicy.TOOL);
        }
        if (repair != null) {
            var envelope = GraphToolArgumentRepair.envelope(repair.original());
            var original = new HashSet<String>();
            if ("TOOL_CALL".equals(envelope.path("action").asText())) {
                original.add(envelope.path("tool").asText());
            } else {
                envelope.path("tools").forEach(call -> original.add(call.path("tool").asText()));
            }
            require(names.containsAll(original));
            names.retainAll(original);
        }
        // A missing grant must not promote a replacement tool or silently alter a replay.
        return names.stream().map(code -> authorized.stream()
                .filter(tool -> code.equals(tool.name())).findFirst()
                .orElseThrow(() -> new AgentExecutionException(new AgentFailure(
                        "AGENT_TOOL_NOT_AUTHORIZED", AgentFailureCategory.TOOL_PROTOCOL, false,
                        ResultStatus.REJECTED, "Selected tool is no longer authorized"))))
                .toList();
    }

    String planningInstruction(History history) {
        return "\nInclude all mandatory business tools: " + required(history)
                + (pending(history) ? ". First business tool: " + requiredFirst
                        + ". Give it a dedicated step with no dependencies when planning."
                        : ". The platform imposes no initial tool order.");
    }

    String instruction(History history, GraphGatewayCodec codec) {
        if (pending(history)) {
            return "\nFirst call " + requiredFirst
                    + " before answering. No other business tool is available until its receipt is committed.";
        }
        StringBuilder text = new StringBuilder();
        if (version == 1) {
            text.append("\nThe required first tool has completed.");
        } else {
            text.append("\nBusiness tools still requiring committed receipts: ").append(outstanding(history))
                    .append(". Choose their order subject to the accepted plan. A receipt never replaces a required fact.");
        }
        var input = input(history.inputSnapshot(), codec);
        for (var guard : missingGuards) {
            if (guard.active(input)) {
                text.append(" Missing input restricts decision to ").append(guard.allowOnly()).append('.');
            }
        }
        return text.toString();
    }

    void validate(History history, String output, GraphGatewayCodec codec) {
        if (delegation != null && !delegation.matchesResult(history.tools(), output, codec)) {
            throw failure("GRAPH_DELEGATION_RESULT_CONFLICT",
                    "Required result fields must match the final successful specialist receipt");
        }
        if (!outstanding(history).isEmpty()) {
            throw failure("GRAPH_FACT_MISSING", "A mandatory tool has no committed receipt");
        }
        if (!missingGuards.isEmpty()) {
            var input = input(history.inputSnapshot(), codec);
            String decision;
            try {
                decision = codec.read(output.getBytes(StandardCharsets.UTF_8), JsonNode.class)
                        .path("decision").textValue();
            } catch (GraphGatewayException invalid) {
                throw failure("GRAPH_FACT_REJECTED", "Invalid guarded decision");
            }
            for (var guard : missingGuards) {
                if (guard.active(input) && (decision == null || !guard.allowOnly().contains(decision))) {
                    throw failure("GRAPH_FACT_CONFLICT", "Decision conflicts with missing business input");
                }
            }
        }
    }

    private static AgentExecutionException failure(String code, String message) {
        return new AgentExecutionException(new AgentFailure(
                code, AgentFailureCategory.RESULT_POLICY, false, ResultStatus.REJECTED, message));
    }
}
