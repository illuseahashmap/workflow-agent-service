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
    private final GraphGatewayCodec codec = new GraphGatewayCodec();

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
