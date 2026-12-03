package io.github.illuseahashmap.agent.runtime.application.graph;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.illuseahashmap.agent.runtime.application.port.GraphCognitionPort;

import org.junit.jupiter.api.Test;

import java.util.List;

class MemoryContextAssemblerTest {
    private final GraphGatewayCodec codec = new GraphGatewayCodec();

    private GraphCognitionPort.History history(GraphMemory.Read read, String... originals) {
        var facts =
                java.util.stream.IntStream.range(0, originals.length)
                        .mapToObj(
                                i ->
                                        new GraphCognitionPort.ToolFact(
                                                "r:" + i,
                                                "lookup",
                                                "{}",
                                                originals[i],
                                                GraphGatewayCodec.sha256(originals[i])))
                        .toList();
        var policy =
                new GraphMemory.Policy(
                        2, 1024, 1024, new GraphMemory.Limits(4096, 1024, 512, 4, 8, 65536, 4));
        return new GraphCognitionPort.History(
                "{}",
                facts,
                null,
                null,
                null,
                new GraphMemory.Context(policy, null, read),
                null,
                null);
    }

    @Test
    void requestedNeighborBundleIsNeverTruncatedToFit() {
        var read = new GraphMemory.Read("search-context:1", "r:0", "", "OK", "中".repeat(1000));
        assertThatThrownBy(
                        () ->
                                MemoryContextAssembler.assemble(
                                        "instructions", "{}", history(read), false, codec))
                .isInstanceOf(GraphGatewayException.class)
                .extracting(e -> ((GraphGatewayException) e).code())
                .isEqualTo(GraphGatewayException.Code.CONTEXT_DENIED);
    }

    @Test
    void selectsCompletePreviewsAndRecordsOmittedSourcesWithoutClaimingCoverage() {
        var assembled =
                MemoryContextAssembler.assemble(
                        "instructions",
                        "{}",
                        history(null, "中".repeat(2000), "Small authorized result"),
                        false,
                        codec);
        assertThat(assembled.context()).contains("Small authorized result").doesNotContain("中");
        assertThat(assembled.manifest().get("omitted_sources")).isEqualTo(List.of("r:0"));
        assertThat(assembled.manifest().get("associated_sources")).isEqualTo(List.of("r:0", "r:1"));
        assertThat(assembled.manifest().get("coverage")).isEqualTo("ASSEMBLED_NOT_VERIFIED");
        assertThat((int) assembled.manifest().get("estimated_input_tokens"))
                .isLessThanOrEqualTo((int) assembled.manifest().get("input_allowance"));
        assertThat(assembled.manifest().get("output_reserve")).isEqualTo(1024);
    }

    @Test
    void fixedInputOrEmptySummaryBudgetFailsExplicitly() {
        assertThatThrownBy(
                        () ->
                                MemoryContextAssembler.assemble(
                                        "中".repeat(3000), "{}", history(null), false, codec))
                .isInstanceOf(GraphGatewayException.class);
        assertThatThrownBy(
                        () ->
                                MemoryContextAssembler.assemble(
                                        "instructions", "{}", history(null), true, codec))
                .isInstanceOf(GraphGatewayException.class);
    }
}
