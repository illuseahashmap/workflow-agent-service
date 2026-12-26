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
    void summaryCannotReplacePriorNotesItNeverSaw() {
        var h = history(null, "short");
        var old = new GraphMemory.Summary("memory:old", "需".repeat(950), List.of());
        var withNotes = new GraphCognitionPort.History("{}", h.tools(), null, null, null,
                new GraphMemory.Context(h.memory().policy(), old, null), null, null);
        assertThatThrownBy(() -> MemoryContextAssembler.assemble("system", "input", withNotes, true, codec))
                .hasMessage("CONTEXT_DENIED");
        assertThatThrownBy(() -> MemoryContextAssembler.assemble("system",
                "x".repeat(GraphGatewayCodec.MAX_WIRE_BYTES), h, false, codec)).hasMessage("CONTEXT_DENIED");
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

    @Test
    void knowledgePreviewKeepsBothOriginalsAndExecutableReadNavigationWithinSameBudget() {
        String output = "{\"status\":\"SUCCESS\",\"citations\":[{\"citationId\":\"" + "m".repeat(1100)
                + "\"}],\"evidence\":[{\"reference\":{\"sourceId\":\"policy\"},\"text\":\""
                + "policy ".repeat(200) + "\"},{\"reference\":{\"sourceId\":\"agreement\"},\"text\":\""
                + "agreement ".repeat(200) + "\"}]}";
        var fact = new GraphCognitionPort.ToolFact("r:1", "knowledge_search", "{\"query\":\"service\"}",
                output, GraphGatewayCodec.sha256(output));
        var preview = GraphToolObservation.preview(fact, 1024);
        assertThat(preview.pages()).hasSize(2);
        assertThat(preview.pages().stream().mapToInt(p -> p.end() - p.start()).sum()).isEqualTo(1024);
        assertThat(preview.pages().getFirst().content()).startsWith("policy");
        assertThat(preview.pages().getLast().content()).startsWith("agreement");
        String rendered = new String(codec.write(preview.body()), java.nio.charset.StandardCharsets.UTF_8);
        assertThat(rendered).contains("knowledge_search", "arguments_json", "service", "SUCCEEDED",
                "read_next", "READ_PAGE", "startCodePoint", "/evidence/1/text");
        var action = GraphMemory.Action.parse(codec.read(codec.write(preview.body()),
                com.fasterxml.jackson.databind.JsonNode.class).path("original_fields").get(1).path("read_next"));
        assertThat(action.startCodePoint()).isEqualTo(512);
        assertThat(action.pointer()).isEqualTo("/evidence/1/text");
        assertThat(RunMemoryContent.page(fact, "/evidence/1/text", 512, 1024).start()).isEqualTo(512);
        var policy = new GraphMemory.Policy(2, 1024, 4096,
                new GraphMemory.Limits(65536, 4096, 1024, 4, 16, 131072, 4));
        var history = new GraphCognitionPort.History("{}", List.of(fact), null, null, null,
                new GraphMemory.Context(policy, null, null), null, null);
        var assembled = MemoryContextAssembler.assemble("instructions", "input", history, false, codec);
        assertThat(assembled.context()).contains("policy", "agreement", "knowledge_search");
        assertThat(assembled.manifest().get("ranges").toString()).contains("/evidence/0/text", "/evidence/1/text", "complete=false");
    }

    @Test
    void ordinaryToolKeepsIdentityWithoutKnowledgeSpecificInterpretation() {
        var fact = new GraphCognitionPort.ToolFact("r:2", "lookup", "{\"id\":7}", "long".repeat(600),
                GraphGatewayCodec.sha256("long".repeat(600)));
        var preview = GraphToolObservation.preview(fact, 1024);
        assertThat(preview.pages()).hasSize(1);
        assertThat(preview.pages().getFirst().pointer()).isEmpty();
        assertThat(preview.body()).containsEntry("tool", "lookup").containsEntry("arguments_json", "{\"id\":7}");
    }
}
