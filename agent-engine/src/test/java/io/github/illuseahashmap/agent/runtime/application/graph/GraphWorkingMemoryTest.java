package io.github.illuseahashmap.agent.runtime.application.graph;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

import java.util.List;

class GraphWorkingMemoryTest {
    @Test
    void summaryPromptUsesTheSameBoundedJsonContractAsValidation() {
        String prompt = GraphWorkingMemory.summaryInstruction(256);
        assertThat(prompt)
                .contains(
                        "256 UTF-16", "source_refs", "open_questions", "32768 UTF-8", "unresolved");
        assertThat(prompt).doesNotContain("text only");
        assertThatThrownBy(() -> GraphWorkingMemory.summaryInstruction(0))
                .isInstanceOf(GraphGatewayException.class);
    }

    @Test
    void repeatedCompressionCannotEraseOpenQuestionsOrPromoteModelClaims() {
        var codec = new GraphGatewayCodec();
        String first =
                GraphWorkingMemory.merge(
                        "{\"notes\":\"待核查\",\"source_refs\":[\"r:1\"],\"open_questions\":[\"是否有例外\"]}",
                        null,
                        List.of("r:1"),
                        256,
                        codec);
        String second =
                GraphWorkingMemory.merge(
                        "{\"notes\":\"看起来允许\",\"source_refs\":[],\"open_questions\":[]}",
                        first,
                        List.of("r:1"),
                        256,
                        codec);
        assertThat(GraphWorkingMemory.questions(second, codec)).hasSize(1);
        assertThat(GraphWorkingMemory.questions(second, codec).getFirst().get("state"))
                .isEqualTo("REQUIRES_REVIEW");
        assertThatThrownBy(
                        () ->
                                GraphWorkingMemory.merge(
                                        "{\"notes\":\"done\",\"source_refs\":[],\"open_questions\":[],\"resolved\":true}",
                                        first,
                                        List.of("r:1"),
                                        256,
                                        codec))
                .isInstanceOf(GraphGatewayException.class);
        assertThatThrownBy(
                        () ->
                                GraphWorkingMemory.merge(
                                        "{\"notes\":\"done\",\"source_refs\":[\"foreign:1\"],\"open_questions\":[]}",
                                        first,
                                        List.of("r:1"),
                                        256,
                                        codec))
                .isInstanceOf(GraphGatewayException.class);
    }

    @Test
    void overflowCannotBypassContextReserve() {
        assertThatThrownBy(
                        () ->
                                new GraphMemory.Limits(
                                        4096, Integer.MAX_VALUE, Integer.MAX_VALUE, 1, 1, 8192, 1))
                .isInstanceOf(GraphGatewayException.class);
    }

    @Test
    void omittedPreviewIsStillPendingAfterRepeatedCompression() {
        var refs = List.of("r:1", "r:2", "r:3");
        var previous = new GraphMemory.Summary("memory:old", "old", List.of("r:1"));
        var processed = GraphWorkingMemory.previewedSources(previous, List.of("r:3"), refs);
        assertThat(processed).containsExactly("r:1", "r:3");
        var next = new GraphMemory.Summary("memory:next", "next", processed);
        var context = new GraphMemory.Context(null, next, null);
        var facts = refs.stream().map(ref -> new io.github.illuseahashmap.agent.runtime.application.port
                .GraphCognitionPort.ToolFact(ref, "lookup", "{}", "data", "digest")).toList();
        assertThat(context.delta(facts)).containsExactly(facts.get(1));
        assertThat(GraphWorkingMemory.previewedSources(next, List.of("r:2"), refs)).isEqualTo(refs);
    }

    @Test
    void authorizedButUndeliveredSourceCannotBeCitedInSummary() {
        var codec = new GraphGatewayCodec();
        String previous = "{\"notes\":\"prior\",\"source_refs\":[\"r:1\"],\"open_questions\":[]}";
        String delivery =
                "{\"ranges\":[{\"source\":\"r:2\"}],\"associated_sources\":[\"r:1\",\"r:2\",\"r:3\"]}";
        var allowed =
                GraphWorkingMemory.summarySources(
                        previous, delivery, List.of("r:1", "r:2", "r:3"), codec);
        assertThat(allowed).containsExactly("r:1", "r:2");
        assertThatThrownBy(
                        () ->
                                GraphWorkingMemory.merge(
                                        "{\"notes\":\"invented from unseen"
                                            + " original\",\"source_refs\":[\"r:3\"],\"open_questions\":[]}",
                                        previous,
                                        allowed,
                                        256,
                                        codec))
                .isInstanceOf(GraphGatewayException.class);
        assertThat(
                        GraphWorkingMemory.merge(
                                "{\"notes\":\"prior and"
                                    + " current\",\"source_refs\":[\"r:1\",\"r:2\"],\"open_questions\":[]}",
                                previous,
                                allowed,
                                256,
                                codec))
                .contains("r:1", "r:2");
    }
}
