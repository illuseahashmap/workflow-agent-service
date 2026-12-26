package io.github.illuseahashmap.agent.runtime.application.graph;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.github.illuseahashmap.agent.provider.application.port.ModelProviderRequest.ToolDefinition;
import io.github.illuseahashmap.agent.provider.application.port.ModelProviderResponse;
import io.github.illuseahashmap.agent.runtime.application.AgentExecutionException;
import io.github.illuseahashmap.agent.runtime.application.port.GraphCognitionPort.History;
import io.github.illuseahashmap.agent.runtime.application.port.GraphCognitionPort.ToolFact;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

class GraphToolPolicyTest {
    private final ObjectMapper json = new ObjectMapper();
    private final GraphGatewayCodec codec = new GraphGatewayCodec();
    private static final Path PACK = Path.of("../docs/fixtures/demos/support-escalation-v1");
    private static final String GROUPED = """
            {"type":"object","x-graph-tool-policy":{"version":1,"required_first":"search",
            "common_tools":["check"],"selector":"/kind","groups":{"a":["info"],"b":["other"]},
            "missing_guards":[]}}
            """;

    private ToolFact receipt(String tool) {
        return new ToolFact("receipt:1", tool, "{}", "{}", "digest");
    }

    @Test
    void realTicketsKeepTheirExpectedDecisionAndUnknownInputsCannotPassAsReady() throws Exception {
        var schema = (ObjectNode) json.readTree(Files.readString(PACK.resolve("output.schema.json")));
        var standalone = Files.readString(PACK.resolve("tool-policy-v2.json"));
        var v2 = GraphToolPolicy.parse(schema.toString(), standalone, codec);
        assertThat(v2.requiredFirst()).isEmpty();
        assertThat(v2.requiredTools()).containsExactly("knowledge_search");
        verifyTickets(v2);
        schema.set("x-graph-tool-policy", json.readTree(Files.readString(PACK.resolve("tool-policy.json"))));
        verifyTickets(GraphToolPolicy.parse(schema.toString(), codec));
        assertThatThrownBy(() -> GraphToolPolicy.parse(schema.toString(), standalone, codec))
                .isInstanceOf(GraphGatewayException.class);
    }

    private void verifyTickets(GraphToolPolicy policy) throws Exception {
        policy.requireBound(List.of("knowledge_search"));
        policy.requireInputSchema(Files.readString(PACK.resolve("input.schema.json")), codec);
        var tickets = json.readTree(Files.readString(PACK.resolve("cases.json")));
        assertThat(tickets.size()).isEqualTo(5);
        for (var test : tickets) {
            var data = json.createObjectNode();
            data.set("ticket", test.get("ticket"));
            var actual = json.createObjectNode().put("decision", test.path("expectedDecision").textValue());
            for (var snapshot : List.of("{\"input\":" + data + "}",
                    json.createObjectNode().put("input", data.toString()).toString())) {
                var history = new History(snapshot, List.of(receipt("knowledge_search")), null);
                policy.validate(history, actual.toString(), codec);
                if (List.of("missing", "unknown").contains(test.path("caseId").textValue())) {
                    assertThatThrownBy(() -> policy.validate(history, "{\"decision\":\"READY_FOR_L2\"}", codec))
                            .isInstanceOf(AgentExecutionException.class);
                }
                if ("unknown".equals(test.path("caseId").textValue())) {
                    assertThatThrownBy(() -> policy.validate(history, "{\"decision\":\"NEED_INFORMATION\"}", codec))
                            .isInstanceOf(AgentExecutionException.class);
                }
            }
        }
    }

    @Test
    void hideInactiveDefinitionsAndNarrowRepairToTheOriginalAuthorizedProposal() {
        var policy = GraphToolPolicy.parse(GROUPED, codec);
        var all = List.of("other", "info", "search", "check").stream()
                .map(name -> new ToolDefinition(name, name, "{}")).toList();
        String input = "{\"input\":{\"kind\":\"a\"}}";
        var before = new History(input, List.of(receipt("other")), null);
        var after = new History(input, List.of(receipt("search")), null);
        assertThat(policy.visible(before, all, codec, "model:1", null)).extracting(ToolDefinition::name)
                .containsExactly("search");
        assertThat(policy.visible(after, all, codec, "model:2", null)).extracting(ToolDefinition::name)
                .containsExactly("check", "info");
        var original = new ModelProviderResponse("", "fixture", "req", "tool_calls", 1, 2, 0, 1,
                new ModelProviderResponse.ToolCall("info", "{}", "call"));
        var repair = new GraphToolArgumentRepair.Context(original);
        assertThat(policy.visible(after, all, codec, "tool:repair:1", repair)).extracting(ToolDefinition::name)
                .containsExactly("info");
        assertThatThrownBy(() -> policy.visible(before, all, codec, "tool:repair:1", repair))
                .isInstanceOf(GraphGatewayException.class);
        assertThat(policy.visible(after, all, codec, "summary:1", null)).isEmpty();
        assertThat(GraphToolPolicy.businessSchema(GROUPED, codec)).isEqualTo("{\"type\":\"object\"}");
    }

    @Test
    void publicationChecksEachPossibleGroupWithoutCombiningUnrelatedSchemas() {
        var policy = GraphToolPolicy.parse(GROUPED, codec);
        var budget = new io.github.illuseahashmap.agent.runtime.application.checkpoint.CheckpointContextPolicy(4096);
        var frozen = List.of("search", "check", "info", "other").stream().map(code ->
                new ToolDefinition(code, List.of("info", "other").contains(code) ? "x".repeat(1800) : "", "{}"))
                .toList();
        policy.requireFixedContext("hello", GROUPED, frozen, budget, codec);
        var large = new java.util.ArrayList<>(frozen);
        large.set(3, new ToolDefinition("other", "x".repeat(4100), "{}"));
        assertThatThrownBy(() -> policy.requireFixedContext("hello", GROUPED, large, budget, codec))
                .isInstanceOf(AgentExecutionException.class);
    }

    @Test
    void standalonePolicyChecksTheInputAndTheActualBusinessGroup() {
        String grouped = """
                {"version":2,"required_first":"","required_tools":["search"],"common_tools":["search"],
                "selector":"/ticket/kind","groups":{"repair":["warranty"]},"missing_guards":[]}
                """;
        var policy = GraphToolPolicy.parse(null, grouped, codec);
        policy.requireInputSchema("""
                {"type":"object","properties":{"ticket":{"type":"object",
                    "properties":{"kind":{"type":"string"}}}}}
                """, codec);
        assertThat(policy.activeTools("{\"input\":{\"ticket\":{\"kind\":\"repair\"}}}", codec))
                .containsExactly("search", "warranty");
        assertThat(policy.activeTools("{\"input\":{\"ticket\":{\"kind\":\"other\"}}}", codec))
                .containsExactly("search");
        policy.requireFixedContext("query", null, List.of(new ToolDefinition("search", "a", "{}"),
                new ToolDefinition("warranty", "b", "{}")),
                new io.github.illuseahashmap.agent.runtime.application.checkpoint.CheckpointContextPolicy(4096),
                codec);
        policy.requireCapacity(null, 2, 1, codec);
        assertThatThrownBy(() -> policy.requireCapacity(null, 1, 1, codec))
                .isInstanceOf(GraphGatewayException.class);
        assertThatThrownBy(() -> policy.requireCapacity(null, 2, 0, codec))
                .isInstanceOf(GraphGatewayException.class);
        for (String bad : List.of(grouped.replace("first\":\"\"", "first\":\"warranty\""),
                grouped.replace("tools\":[\"search\"]", "tools\":[\"warranty\"]"),
                grouped.replace("missing_guards", "typo"))) {
            assertThatThrownBy(() -> GraphToolPolicy.parse(null, bad, codec))
                    .isInstanceOf(GraphGatewayException.class);
        }
    }

    @Test
    void verificationNeedsKnowledgeEvenAfterRoutingAndChecklistExcludesUnreachableGroups() {
        String standalone = """
                {"version":2,"required_first":"","required_tools":[],"common_tools":["knowledge_search","extra"],
                "selector":"","groups":{},"missing_guards":[]}
                """;
        String verified = """
                {"x-graph-verification":{},"x-graph-routing":{"version":1,"allow_correction":true}}
                """;
        assertThatThrownBy(() -> GraphToolPolicy.parse(verified, standalone, codec))
                .isInstanceOf(GraphGatewayException.class);
        var required = standalone.replace("tools\":[]", "tools\":[\"knowledge_search\"]");
        var policy = GraphToolPolicy.parse(verified, required, codec);
        policy.requireCapacity(verified, 4, 1, codec);
        assertThatThrownBy(() -> policy.requireCapacity(verified, 3, 1, codec))
                .isInstanceOf(GraphGatewayException.class);
        String checklist = """
                {"x-graph-verification":{},"x-graph-checklist":{"version":1,"subject_field":"id",
                "allow_correction":false,"required_facts":[
                {"id":"a","tool":"knowledge_search","value_field":"ok","expected":true}]}}
                """;
        GraphToolPolicy.parse(checklist, standalone, codec).requireFixedContext("query", checklist,
                List.of(new ToolDefinition("knowledge_search", "a", "{}")),
                new io.github.illuseahashmap.agent.runtime.application.checkpoint.CheckpointContextPolicy(4096),
                codec);
        String hidden = standalone.replace("\"selector\":\"\",\"groups\":{}",
                "\"selector\":\"/kind\",\"groups\":{\"repair\":[\"info\"]}");
        assertThatThrownBy(() -> GraphToolPolicy.parse(checklist, hidden, codec))
                .isInstanceOf(GraphGatewayException.class);
    }

    @Test
    void incompatibleOrUnboundedPoliciesFailClosed() {
        var policy = GraphToolPolicy.parse(GROUPED, codec);
        assertThat(GraphToolPolicy.parse("{}", codec)).isNull();
        assertThatThrownBy(() -> policy.requireBound(List.of("check", "search")))
                .isInstanceOf(GraphGatewayException.class);
        assertThatThrownBy(() -> policy.requireInputSchema("{\"type\":\"object\"}", codec))
                .isInstanceOf(GraphGatewayException.class);
        for (String invalid : List.of(
                GROUPED.replace("\"type\"", "\"x-graph-routing\":{},\"type\""),
                GROUPED.replace("\"type\"", "\"x-graph-planning\":{},\"type\""),
                GROUPED.replace("\"type\"", "\"x-graph-checklist\":{},\"type\""),
                GROUPED.replace("\"version\":1", "\"version\":true"),
                GROUPED.replace("\"version\":1", "\"version\":2"),
                GROUPED.replace("\"info\"", "\"check\""),
                GROUPED.replace("\"info\"", "\"a\",\"b\",\"c\",\"d\",\"e\",\"f\",\"g\",\"h\""),
                GROUPED.replace("/kind", "typo"),
                GROUPED.replace("\"missing_guards\"", "\"typo\""))) {
            assertThatThrownBy(() -> GraphToolPolicy.parse(invalid, codec))
                    .isInstanceOf(GraphGatewayException.class);
        }
    }
}
