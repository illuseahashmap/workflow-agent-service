package io.github.illuseahashmap.agent.runtime.application.graph;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.illuseahashmap.agent.runtime.application.AgentExecutionException;
import io.github.illuseahashmap.agent.runtime.application.port.GraphCognitionPort.History;
import io.github.illuseahashmap.agent.runtime.application.port.GraphCognitionPort.ToolFact;

import org.junit.jupiter.api.Test;

import java.util.List;

class GraphDelegationPolicyTest {
    private static final String JSON = """
            {"version":2,"required_tools":["delegate_agent"],"required_first":"",
             "common_tools":["delegate_agent"],"selector":"","groups":{},"missing_guards":[],
             "delegation":{"max_children":2,"timeout_seconds":30,"reserve_seconds":5,
             "experts":[{"alias":"warranty","version_id":17891,"description":"Warranty period"},
                        {"alias":"region","version_id":17892,"description":"Regional limits"}]}}
            """;
    private static final String SCHEMA = """
            {"type":"object","properties":{"decision":{"type":"string"},"reviewCode":{"type":"string"},
             "approved":{"type":"boolean"},"count":{"type":"integer"},"amount":{"type":"number"}},
             "required":["decision","reviewCode","approved","count","amount"]}
            """;
    private static final String FIELDS = "[\"decision\",\"reviewCode\",\"approved\",\"count\",\"amount\"]";
    private static final String ANSWER = """
            {"decision":"DENY","reviewCode":"EXCEPTION","approved":false,
             "count":0,"amount":0.123456789012345678901,"reason":"Source text"}
            """;
    private final GraphGatewayCodec codec = new GraphGatewayCodec();

    private static String bind(String fields) {
        return JSON.replace("\"experts\":[", "\"result_fields\":" + fields + ",\"experts\":[");
    }

    private static ToolFact receipt(String alias, String status, String content) {
        return new ToolFact("receipt:" + alias, "delegate_agent", "{\"expert\":\"" + alias + "\"}",
                "{\"status\":\"" + status + "\",\"expert\":\"" + alias + "\",\"content\":" + content + "}", "digest");
    }

    private void conflict(GraphToolPolicy policy, List<ToolFact> facts, String answer) {
        assertThatThrownBy(() -> policy.validate(new History("{}", facts, null), answer, codec))
                .isInstanceOfSatisfying(AgentExecutionException.class,
                        failure -> assertThat(failure.failure().errorCode())
                                .isEqualTo("GRAPH_DELEGATION_RESULT_CONFLICT"));
    }

    @Test
    void bindingsAreOptionalOnlyWhenOmittedAndRoundTripWithoutChangingOldPolicies() {
        var legacy = GraphToolPolicy.parse("{}", JSON, codec);
        assertThat(legacy.delegation().resultFields()).isNull();
        assertThat(new String(codec.write(legacy), java.nio.charset.StandardCharsets.UTF_8))
                .doesNotContain("result_fields");
        assertThat(GraphDelegationPolicy.parse(JSON, codec)).isEqualTo(legacy.delegation());
        legacy.validate(new History("{}", List.of(receipt("warranty", "SUCCEEDED", ANSWER)), null), "{}", codec);

        var configured = GraphToolPolicy.parse(SCHEMA, bind(FIELDS), codec);
        assertThat(configured.delegation()).isEqualTo(GraphDelegationPolicy.parse(bind(FIELDS), codec));
        assertThat(codec.read(codec.write(configured), GraphToolPolicy.class)).isEqualTo(configured);
        var keys = java.util.stream.IntStream.range(0, 17).mapToObj(i -> "_field" + i).toList();
        String tooMany = new String(codec.write(keys), java.nio.charset.StandardCharsets.UTF_8);
        for (String bad : List.of("null", "[]", "false", "{}", "\"decision\"", "[null]", "[1]", "[true]",
                "[\"\"]", "[\"a.b\"]", "[\"/field\"]", "[\"0a\"]", "[\"decision\",\"decision\"]",
                "[\"" + "a".repeat(65) + "\"]", tooMany)) {
            assertThatThrownBy(() -> GraphDelegationPolicy.parse(bind(bad), codec))
                    .isInstanceOf(GraphGatewayException.class);
            assertThatThrownBy(() -> GraphToolPolicy.parse(SCHEMA, bind(bad), codec))
                    .isInstanceOf(GraphGatewayException.class);
        }
    }

    @Test
    void allBoundSchemaPropertiesAreRequiredNonNullableAndScalarOnBothSides() {
        var policy = GraphDelegationPolicy.parse(bind(FIELDS), codec);
        var schema = codec.read(SCHEMA.getBytes(java.nio.charset.StandardCharsets.UTF_8),
                com.fasterxml.jackson.databind.JsonNode.class);
        policy.requireCompatibleResults(schema, schema);
        for (String invalid : List.of("{}", SCHEMA.replace("\"decision\",\"reviewCode\"", "\"decision\""),
                SCHEMA.replace("\"string\"", "\"object\""), SCHEMA.replace("\"integer\"", "[\"integer\",\"null\"]"),
                SCHEMA.replace("\"number\"", "\"array\""), SCHEMA.replace("\"approved\":", "\"other\":"))) {
            assertThatThrownBy(() -> GraphToolPolicy.parse(invalid, bind(FIELDS), codec))
                    .isInstanceOf(GraphGatewayException.class);
            var child = codec.read(invalid.getBytes(java.nio.charset.StandardCharsets.UTF_8),
                    com.fasterxml.jackson.databind.JsonNode.class);
            assertThatThrownBy(() -> policy.requireCompatibleResults(schema, child))
                    .isInstanceOf(GraphGatewayException.class);
        }
        var different = codec.read(SCHEMA.replace("\"integer\"", "\"number\"")
                .getBytes(java.nio.charset.StandardCharsets.UTF_8), com.fasterxml.jackson.databind.JsonNode.class);
        assertThatThrownBy(() -> policy.requireCompatibleResults(schema, different))
                .isInstanceOf(GraphGatewayException.class);
    }

    @Test
    void requiresTheLastUniqueSuccessfulOpinionWithoutChangingUnboundFields() {
        var policy = GraphToolPolicy.parse(SCHEMA, bind(FIELDS), codec);
        var success = receipt("region", "SUCCEEDED", ANSWER);
        assertThat(policy.delegation().instruction(List.of(), codec)).contains(FIELDS);
        assertThat(policy.delegation().instruction(List.of(success), codec))
                .contains(FIELDS).doesNotContain("17892");
        String own = ANSWER.replace("Source text", "Reason provided by parent");
        for (String status : List.of("NOT_APPLICABLE", "FAILED", "TIMED_OUT")) {
            var first = receipt("warranty", status, "null");
            var history = new History("{}", List.of(first, success), null);
            policy.validate(history, own, codec);
            conflict(policy, List.of(first), own);
            conflict(policy, List.of(success, first), own);
            conflict(policy, List.of(receipt("region", status, "null"), success), own);
        }
        conflict(policy, List.of(), own);
        conflict(policy, List.of(receipt("unknown", "SUCCEEDED", ANSWER)), own);
        conflict(policy, List.of(receipt("region", "SUCCEEDED",
                ANSWER.replace("\"reason\":", "\"delegationStatus\":\"FAILED\",\"reason\":"))), own);
        conflict(policy, List.of(receipt("warranty", "SUCCEEDED", ANSWER), success), own);
        conflict(policy, List.of(receipt("region", "SUCCEEDED", ANSWER.replace(
                "\"reason\":", "\"delegationStatus\":\"NOT_APPLICABLE\",\"reason\":"))), own);
        for (String bad : List.of("{}", "null", "invalid", own.replace("DENY", "ALLOW"),
                own.replace("EXCEPTION", "exception"), own.replace("false", "0"),
                own.replace("false", "\"false\""), own.replace("\"count\":0", "\"count\":null"),
                own.replace("8901", "8902"), own.replace("\"decision\":", "\"decision\":\"DENY\",\"decision\":"))) {
            conflict(policy, List.of(success), bad);
        }
        String empty = ANSWER.replace("EXCEPTION", "   ");
        conflict(policy, List.of(receipt("region", "SUCCEEDED", empty)), empty);
    }

    @Test
    void familyBudgetIncludesReassignmentAndIndependentWorstCaseCosts() {
        var parent = GraphToolPolicy.parse("{}", JSON.replace("[\"delegate_agent\"]",
                "[\"delegate_agent\",\"knowledge_search\"]"), codec);
        var lookup = GraphToolPolicy.specialistMinimum("{}", """
                {"version":2,"required_tools":["knowledge_search"],"required_first":"",
                 "common_tools":["knowledge_search"],"selector":"","groups":{},"missing_guards":[]}
                """, codec);
        var verify = GraphToolPolicy.specialistMinimum("{\"x-graph-verification\":{}}", null, codec);
        assertThat(lookup).isEqualTo(new GraphToolPolicy.MinimumCalls(2, 1));
        assertThat(verify).isEqualTo(new GraphToolPolicy.MinimumCalls(3, 1));
        assertThat(GraphToolPolicy.specialistMinimum("{}", null, codec))
                .isEqualTo(new GraphToolPolicy.MinimumCalls(1, 0));
        assertThatThrownBy(() -> verify.requireFits(2, 1)).isInstanceOf(GraphGatewayException.class);
        assertThatThrownBy(() -> GraphToolPolicy.specialistMinimum("{}", JSON, codec))
                .isInstanceOf(GraphGatewayException.class);
        // Parent needs two individual delegation turns, one lookup and a final answer.
        var costs = List.of(verify, lookup);
        parent.requireFamilyCapacity("{}", 9, 5, costs, codec);
        assertThatThrownBy(() -> parent.requireFamilyCapacity("{}", 8, 5, costs, codec))
                .isInstanceOf(GraphGatewayException.class);
        assertThatThrownBy(() -> parent.requireFamilyCapacity("{}", 9, 4, costs, codec))
                .isInstanceOf(GraphGatewayException.class);

        var single = GraphToolPolicy.parse("{}", JSON.replace("children\":2", "children\":1"), codec);
        var alternatives = List.of(new GraphToolPolicy.MinimumCalls(3, 0), lookup);
        single.requireFamilyCapacity("{}", 5, 2, alternatives, codec);
        assertThatThrownBy(() -> single.requireFamilyCapacity("{}", 4, 2, alternatives, codec))
                .isInstanceOf(GraphGatewayException.class);
        assertThatThrownBy(() -> single.requireFamilyCapacity("{}", 5, 1, alternatives, codec))
                .isInstanceOf(GraphGatewayException.class);
    }

    @Test
    void rejectsMutableTargetsInvalidBudgetsAndUncomposableContracts() {
        for (String bad : List.of(JSON.replace("17891", "17892"), JSON.replace("region", "warranty"),
                JSON.replace("region", "Bad-Name"), JSON.replace("17891", "0"),
                JSON.replace("17891", "\"17891\""), JSON.replace("seconds\":30", "seconds\":0"),
                JSON.replace("seconds\":5", "seconds\":0"), JSON.replace("children\":2", "children\":3"),
                JSON.replace("\"required_tools\":[\"delegate_agent\"]", "\"required_tools\":[]"),
                JSON.replace("\"version\":2", "\"version\":1"),
                JSON.replace("\"version\":2", "\"extra\":false,\"version\":2"))) {
            assertThatThrownBy(() -> GraphToolPolicy.parse("{}", bad, codec))
                    .isInstanceOf(GraphGatewayException.class);
        }
        assertThatThrownBy(() -> GraphToolPolicy.parse("{\"x-graph-tool-policy\":" + JSON + "}", codec))
                .isInstanceOf(GraphGatewayException.class);
        for (String conflict : List.of("x-graph-checklist", "x-graph-planning")) {
            assertThatThrownBy(() -> GraphToolPolicy.parse("{\"" + conflict + "\":{}}", JSON, codec))
                    .isInstanceOf(GraphGatewayException.class);
        }
    }

    @Test
    void onlyAliasesAreExposedAndTwoAttemptsHaveAMinimumCost() {
        var policy = GraphToolPolicy.parse("{}", JSON, codec);
        var delegation = policy.delegation();
        assertThat(delegation.instruction(List.of(), codec)).contains("warranty", "region", "Regional limits")
                .doesNotContain("17891", "17892", "version_id");
        assertThatThrownBy(() -> delegation.expert("17891")).isInstanceOf(GraphGatewayException.class);
        assertThatThrownBy(() -> policy.requireBound(List.of())).isInstanceOf(GraphGatewayException.class);
        assertThatThrownBy(() -> policy.requireCapacity("{}", 4, 2, codec)).isInstanceOf(GraphGatewayException.class);
        assertThatThrownBy(() -> policy.requireCapacity("{}", 5, 1, codec)).isInstanceOf(GraphGatewayException.class);
        policy.requireCapacity("{}", 5, 2, codec);
    }

    @Test
    void failureMetadataCanGuideASecondChoiceButCannotSatisfyAPrerequisite() {
        var policy = GraphToolPolicy.parse("{}", JSON, codec);
        for (String status : List.of("FAILED", "TIMED_OUT", "NOT_APPLICABLE")) {
            var fact = new ToolFact("receipt:1", "delegate_agent", "{}",
                    "{\"status\":\"" + status + "\",\"expert\":\"warranty\",\"content\":null}", "digest");
            var history = new History("{}", List.of(fact), null);
            assertThatThrownBy(() -> policy.validate(history, "{}", codec)).isInstanceOf(AgentExecutionException.class);
            assertThat(policy.delegation().instruction(history.tools(), codec)).contains(status, "Regional limits")
                    .doesNotContain("Warranty period");
        }
    }
}
