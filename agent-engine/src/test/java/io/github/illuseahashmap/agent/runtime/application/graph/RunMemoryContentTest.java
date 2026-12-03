package io.github.illuseahashmap.agent.runtime.application.graph;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.illuseahashmap.agent.runtime.application.port.GraphCognitionPort.ToolFact;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;

class RunMemoryContentTest {
    private ToolFact fact(String source, String output) {
        return new ToolFact(source, "lookup", "{}", output, GraphGatewayCodec.sha256(output));
    }

    @Test
    void pagePreservesUnicodeAndPrecisionBeyondWireStringLimit() {
        String original = "中文😀".repeat(30000);
        var fact =
                fact(
                        "receipt:1",
                        "{\"body\":\""
                                + original
                                + "\",\"amount\":1234567890.12345678901234567890}");
        StringBuilder combined = new StringBuilder();
        int offset = 0;
        do {
            var page = RunMemoryContent.page(fact, "/body", offset, 2048);
            combined.append(page.content());
            assertThat(page.end()).isGreaterThan(offset);
            offset = page.end();
            if (!page.hasMore()) {
                break;
            }
        } while (true);
        assertThat(combined.toString()).isEqualTo(original);
        assertThat(RunMemoryContent.page(fact, "/amount", 0, 1024).content())
                .isEqualTo("1234567890.1234567890123456789");
    }

    @Test
    void rejectsDuplicateKeysAndMissingFieldsWithoutPretendingEmptySuccess() {
        assertThatThrownBy(
                        () -> RunMemoryContent.page(fact("r:1", "{\"a\":1,\"a\":2}"), "/a", 0, 10))
                .hasMessage("NOT_JSON");
        assertThatThrownBy(() -> RunMemoryContent.page(fact("r:1", "{}"), "/absent", 0, 10))
                .hasMessage("MISSING_FIELD");
    }

    @Test
    void mandatoryNeighborExposesExceptionAndMergesOverlappingWindows() {
        String text =
                "x".repeat(900) + "客户套餐允许上门" + "x".repeat(150) + "但是偏远地区除外" + "x".repeat(2000);
        var result = RunMemoryContent.search(List.of(fact("r:1", text)), "客户套餐", 10, 24000, 1);
        assertThat(result.status()).isEqualTo("OK");
        assertThat(result.ranges()).hasSize(1);
        assertThat(result.ranges().getFirst().content()).contains("但是偏远地区除外");
        assertThat(result.ranges().getFirst().hits()).hasSizeGreaterThan(1);
    }

    @Test
    void budgetCannotStripNeighborAndKeepOnlyHit() {
        var result =
                RunMemoryContent.search(
                        List.of(fact("r:1", "客户套餐" + "汉".repeat(4000))), "客户套餐", 5, 256, 1);
        assertThat(result.status()).isEqualTo("CONTEXT_DENIED");
        assertThat(result.ranges()).isEmpty();
    }

    @Test
    void farHitsAndDifferentVersionsAreNotJoined() {
        var text = "客户套餐" + "x".repeat(9000) + "客户套餐";
        var result =
                RunMemoryContent.search(
                        List.of(fact("r:1", text), fact("r:2", text)), "客户套餐", 10, 24000, 1);
        assertThat(result.ranges()).hasSize(4);
        assertThat(result.ranges())
                .allSatisfy(r -> assertThat(r.content().length()).isLessThan(4000));
    }

    @Test
    void normalizationDoesNotChangeSourceCoordinatesAndReplayIsDeterministic() {
        var facts = List.of(fact("r:1", "Cafe\u0301 中文服务😀"));
        var a = RunMemoryContent.search(facts, "CAFÉ", 5, 8192, 1);
        assertThat(a).isEqualTo(RunMemoryContent.search(facts, "CAFÉ", 5, 8192, 1));
        assertThat(a.ranges().getFirst().content()).isEqualTo("Cafe\u0301 中文服务😀");
    }

    @Test
    void sparseActionRejectsCursorOverridesAndUntrustedRunIds() {
        var codec = new GraphGatewayCodec();
        assertThatThrownBy(
                        () ->
                                GraphMemory.Action.parse(
                                        codec.read(
                                                "{\"action\":\"READ_PAGE\",\"cursor\":\"c:1\",\"reference\":\"r:2\"}"
                                                        .getBytes(StandardCharsets.UTF_8),
                                                com.fasterxml.jackson.databind.JsonNode.class)))
                .isInstanceOf(GraphGatewayException.class);
        var old =
                codec.read(
                        "{\"version\":1,\"inline_characters\":512,\"summary_characters\":1024}"
                                .getBytes(StandardCharsets.UTF_8),
                        GraphMemory.Policy.class);
        assertThat(old.limits()).isNull();
    }
}
