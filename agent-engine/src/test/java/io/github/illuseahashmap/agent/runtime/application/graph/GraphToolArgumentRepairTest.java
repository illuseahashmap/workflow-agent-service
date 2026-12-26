package io.github.illuseahashmap.agent.runtime.application.graph;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.illuseahashmap.agent.provider.application.port.ModelProviderResponse;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class GraphToolArgumentRepairTest {
    private static ModelProviderResponse response(String value) {
        return new ModelProviderResponse(value, "fixture", "request", "stop", 1, 1, 0, 1);
    }

    private static String proposal(String arguments) {
        return "{\"action\":\"TOOL_CALL\",\"tool\":\"lookup\",\"arguments\":" + arguments + "}";
    }

    @Test
    void oversizedVersionCannotOptInByIntegerTruncation() {
        var codec = new GraphGatewayCodec();
        var schema = "{\"x-graph-tool-argument-repair\":{\"version\":4294967297}}";
        org.assertj.core.api.Assertions.assertThat(GraphToolArgumentRepair.enabled(codec, schema)).isFalse();
    }

    @Test
    void repairsShapeButStillRequiresTheOrdinarySchemaGate() {
        var original = new GraphToolArgumentRepair.Context(response(proposal("{\"tags\":\"same\"}")));
        assertThatCode(() -> GraphToolArgumentRepair.requirePreserved(original,
                response(proposal("{\"tags\":[\"same\"]}")))).doesNotThrowAnyException();
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "{\"tags\":[\"changed\"]}", "{}", "{\"tags\":[\"same\"],\"newFact\":true}",
        "{\"tags\":[\"same\",\"same\"]}", "{\"renamed\":[\"same\"]}"
    })
    void cannotChangeValuesKeysOrCardinality(String arguments) {
        var original = new GraphToolArgumentRepair.Context(response(proposal("{\"tags\":\"same\"}")));
        assertThatThrownBy(() -> GraphToolArgumentRepair.requirePreserved(original, response(proposal(arguments))))
                .hasMessage("INVALID_REQUEST");
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "{\"action\":\"TOOL_CALL\",\"tool\":\"other\",\"arguments\":{\"tags\":[\"same\"]}}",
        "{\"decision\":\"APPROVED\"}",
        "{\"action\":\"TOOL_CALL\",\"tool\":\"lookup\",\"arguments\":{\"tags\":[\"same\"]},\"plan_revision\":2}",
        "{\"action\":\"TOOL_CALL\",\"tool\":\"lookup\",\"arguments\":{\"tags\":[\"same\"],\"tags\":[\"changed\"]}}"
    })
    void cannotReplaceToolsProduceFinalAnswersOrChangeEnvelope(String repaired) {
        var original = new GraphToolArgumentRepair.Context(response(proposal("{\"tags\":\"same\"}")));
        assertThatThrownBy(() -> GraphToolArgumentRepair.requirePreserved(original, response(repaired)))
                .isInstanceOf(GraphGatewayException.class);
    }

    @Test
    void batchRepairPreservesEverySiblingAndItsOrder() {
        String batch = "{\"action\":\"TOOL_CALLS\",\"tools\":[{\"tool\":\"one\",\"arguments\":{\"a\":1}},"
                + "{\"tool\":\"two\",\"arguments\":{\"tags\":\"same\"}}]}";
        var original = new GraphToolArgumentRepair.Context(response(batch));
        String fixed = batch.replace("\"tags\":\"same\"", "\"tags\":[\"same\"]");
        assertThatCode(() -> GraphToolArgumentRepair.requirePreserved(original, response(fixed)))
                .doesNotThrowAnyException();
        assertThatThrownBy(() -> GraphToolArgumentRepair.requirePreserved(original,
                response(fixed.replace("\"a\":1", "\"a\":2")))).hasMessage("INVALID_REQUEST");
    }
}
