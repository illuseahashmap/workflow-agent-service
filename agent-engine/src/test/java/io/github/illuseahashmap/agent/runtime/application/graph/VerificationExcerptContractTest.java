package io.github.illuseahashmap.agent.runtime.application.graph;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.illuseahashmap.agent.provider.application.port.ModelProviderResponse;
import io.github.illuseahashmap.agent.runtime.application.port.GraphExternalEvidencePort.Original;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class VerificationExcerptContractTest {
    private final GraphGatewayCodec codec = new GraphGatewayCodec();
    private final VerificationDecisionContract contract = new VerificationDecisionContract(
            Map.of("REVIEW", "Manual review"), List.of("REVIEW"),
            List.of(new VerificationDecisionContract.Rule("scope", "Remote only")), List.of());

    private EvidenceVerification.Packet packet(int version) {
        return new EvidenceVerification.Packet("digest",
                "{\"candidate\":{\"summary\":\"Onsite approved\"},\"input\":{}}",
                List.of(new Original("A", "Policy", "Remote only. Unrelated section. No onsite service."),
                        new Original("B", "Scope", "No free replacement")),
                Set.of("A", "B"), new EvidenceVerification.Policy("model", version, contract));
    }

    private ModelProviderResponse response(String value) {
        return new ModelProviderResponse(value, "model", "request", "stop", 1, 1, 0, 1);
    }

    private String supported(Object quotes) {
        return new String(codec.write(Map.of("verdict", "SUPPORTED", "quotes", quotes, "issues", List.of())), StandardCharsets.UTF_8);
    }

    @Test
    void separatePassagesFromOneSourcePassWithoutJoiningOrChangingLegacyV3() {
        String value = supported(Map.of("A", List.of("Remote only.", "No onsite service."), "B", List.of("No free replacement")));
        assertThat(EvidenceVerification.decide(packet(4), response(value))).isEqualTo(EvidenceVerification.PASS);
        assertThat(EvidenceVerification.retainedResult(packet(4), response(value), EvidenceVerification.PASS)).isEqualTo(value);
        assertThat(EvidenceVerification.decide(packet(3), response(value))).isEqualTo("VERIFICATION_INVALID");
        String legacy = supported(Map.of("A", "Remote only.", "B", "No free replacement"));
        assertThat(EvidenceVerification.decide(packet(3), response(legacy))).isEqualTo(EvidenceVerification.PASS);
        assertThat(EvidenceVerification.decide(packet(4), response(legacy))).isEqualTo("VERIFICATION_INVALID");
    }

    @Test
    void malformedRepeatedMissingExtraAndInventedExcerptsAreRejectedWithoutRepair() {
        for (String quotes : List.of(
                "{\"A\":[\"Remote only.\"],\"A\":[\"No onsite service.\"],\"B\":[\"No free replacement\"]}",
                "{\"A\":[\"Remote only.\",\"Remote only.\"],\"B\":[\"No free replacement\"]}",
                "{\"A\":[\"Remote only.\"]}",
                "{\"A\":[\"Remote only.\"],\"B\":[\"No free replacement\"],\"C\":[\"Remote only.\"]}",
                "{\"A\":[],\"B\":[\"No free replacement\"]}",
                "{\"A\":null,\"B\":[\"No free replacement\"]}",
                "{\"A\":[null],\"B\":[\"No free replacement\"]}",
                "{\"A\":[1],\"B\":[\"No free replacement\"]}",
                "{\"A\":[\" \"],\"B\":[\"No free replacement\"]}",
                "{\"A\":[\"Remote only. No onsite service.\"],\"B\":[\"No free replacement\"]}",
                "{\"A\":[\"No free replacement\"],\"B\":[\"Remote only.\"]}",
                "{\"A\":[\"Remote only.\",\"Invented\"],\"B\":[\"No free replacement\"]}", "[]")) {
            var reply = response("{\"verdict\":\"SUPPORTED\",\"quotes\":" + quotes + ",\"issues\":[]}");
            assertThat(EvidenceVerification.decide(packet(4), reply)).as(quotes).isEqualTo("VERIFICATION_INVALID");
            assertThat(EvidenceVerification.retainedResult(packet(4), reply, "VERIFICATION_INVALID")).isEqualTo("{}");
        }
    }

    @Test
    void excerptCountLengthAndExistingWholeResponseBudgetAreEnforced() {
        var base = packet(4);
        String text = "x".repeat(2049);
        var single = new EvidenceVerification.Packet("digest", base.context(),
                List.of(new Original("A", "Policy", text)), Set.of("A"), base.policy());
        assertThat(EvidenceVerification.decide(single, response(supported(Map.of("A", List.of(text.substring(0, 2048)))))))
                .isEqualTo(EvidenceVerification.PASS);
        assertThat(EvidenceVerification.decide(single, response(supported(Map.of("A", List.of(text)))))).isEqualTo("VERIFICATION_INVALID");
        assertThat(EvidenceVerification.decide(single, response(supported(Map.of("A", List.of("x", "xx", "xxx", "xxxx"))))))
                .isEqualTo(EvidenceVerification.PASS);
        assertThat(EvidenceVerification.decide(single, response(supported(Map.of("A", List.of("x", "xx", "xxx", "xxxx", "xxxxx"))))))
                .isEqualTo("VERIFICATION_INVALID");
        String unicode = new String(Character.toChars(0x1F600)).repeat(2048);
        var unicodePacket = new EvidenceVerification.Packet("digest", base.context(),
                List.of(new Original("A", "Policy", unicode)), Set.of("A"), base.policy());
        String unicodeWire = "{\"verdict\":\"SUPPORTED\",\"quotes\":{\"A\":[\"" + unicode + "\"]},\"issues\":[]}";
        assertThat(unicodeWire.getBytes(StandardCharsets.UTF_8).length).isLessThan(16384);
        assertThat(EvidenceVerification.decide(unicodePacket, response(unicodeWire)))
                .isEqualTo(EvidenceVerification.PASS);
        String oversized = supported(Map.of("A", List.of(unicode, unicode.substring(2), unicode.substring(4))));
        assertThat(oversized.getBytes(StandardCharsets.UTF_8).length).isGreaterThan(16384);
        assertThat(EvidenceVerification.decide(unicodePacket, response(oversized))).isEqualTo("VERIFICATION_INVALID");
    }

    @Test
    void negativeEvidenceAndTruncationRulesRemainUnchanged() {
        var issue = new EvidenceVerification.Issue("CONTRADICTION", "/summary", "Onsite approved", "A", "No onsite service.", "Onsite conflicts with scope");
        String value = new String(codec.write(new VerificationExcerptContract.Verdict("CONTRADICTED", Map.of(), List.of(issue))), StandardCharsets.UTF_8);
        assertThat(EvidenceVerification.decide(packet(4), response(value))).isEqualTo("VERIFICATION_CONTRADICTED");
        assertThat(EvidenceVerification.retainedResult(packet(4), response(value), "VERIFICATION_CONTRADICTED")).isEqualTo(value);
        assertThat(EvidenceVerification.decide(packet(4), response(value.replace("No onsite service.", "Invented"))))
                .isEqualTo("VERIFICATION_INVALID");
        assertThat(EvidenceVerification.decide(packet(4), response("{\"verdict\":\"CONTRADICTED\",\"quotes\":{},\"issues\":[]}")))
                .isEqualTo("VERIFICATION_INVALID");
        var reply = new ModelProviderResponse(supported(Map.of("A", List.of("Remote only."), "B", List.of("No free replacement"))), "model", "id", "length", 1, 1, 0, 1);
        assertThat(EvidenceVerification.decide(packet(4), reply)).isEqualTo("VERIFICATION_INVALID");
    }

    @Test
    void publishedSchemaAndPromptSpecifyBoundedArraysDeterministically() {
        var description = VerificationExcerptContract.describe(Set.of("B", "A"));
        assertThat(description).isEqualTo(VerificationExcerptContract.describe(Set.of("A", "B")));
        var node = codec.read(codec.write(description), com.fasterxml.jackson.databind.JsonNode.class);
        var item = node.path("supported_quotes_schema").path("properties").path("A");
        assertThat(item.path("maxItems").asInt()).isEqualTo(4);
        assertThat(item.path("uniqueItems").asBoolean()).isTrue();
        assertThat(item.path("items").path("maxLength").asInt()).isEqualTo(2048);
        String schema = new String(codec.write(Map.of("properties", Map.of("decision", Map.of("enum", List.of("REVIEW"))),
                "x-graph-memory", Map.of("version", 2), "x-graph-verification", Map.of("version", 4, "decisionContract", contract))), StandardCharsets.UTF_8);
        assertThat(EvidenceVerification.policy(schema, "model")).isEqualTo(packet(4).policy());
        assertThat(EvidenceVerification.prompt(packet(4).policy())).contains("array of 1 to 4", "2048 Unicode code points")
                .doesNotContain("value is ONE contiguous");
    }
}
