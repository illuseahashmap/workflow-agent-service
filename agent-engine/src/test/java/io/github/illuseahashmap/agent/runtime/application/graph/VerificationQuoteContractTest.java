package io.github.illuseahashmap.agent.runtime.application.graph;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.illuseahashmap.agent.provider.application.port.ModelProviderResponse;
import io.github.illuseahashmap.agent.runtime.application.port.GraphExternalEvidencePort.Original;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class VerificationQuoteContractTest {
    private final GraphGatewayCodec codec = new GraphGatewayCodec();
    private final VerificationDecisionContract contract = new VerificationDecisionContract(
            Map.of("REVIEW", "Manual review"), List.of("REVIEW"),
            List.of(new VerificationDecisionContract.Rule("scope", "Remote only")), List.of());
    private final EvidenceVerification.Packet packet = new EvidenceVerification.Packet("digest",
            "{\"candidate\":{\"summary\":\"Onsite approved\"},\"input\":{}}",
            List.of(new Original("A", "Policy", "Remote only"), new Original("B", "Scope", "No free replacement")),
            Set.of("A", "B"), new EvidenceVerification.Policy("model", 3, contract));

    private ModelProviderResponse response(String value) {
        return new ModelProviderResponse(value, "model", "request", "stop", 1, 1, 0, 1);
    }

    @Test
    void exactlyOneVerbatimStringPerSourcePassesWithoutRepair() {
        String value = "{\"verdict\":\"SUPPORTED\",\"quotes\":{\"B\":\"No free replacement\",\"A\":\"Remote only\"},\"issues\":[]}";
        assertThat(EvidenceVerification.decide(packet, response(value))).isEqualTo(EvidenceVerification.PASS);
        assertThat(EvidenceVerification.retainedResult(packet, response(value), EvidenceVerification.PASS)).isEqualTo(value);
    }

    @Test
    void duplicateMissingAdditionalAndNonVerbatimSourcesFailClosed() {
        for (var quotes : List.of("{\"A\":\"Remote only\",\"A\":\"Remote only\",\"B\":\"No free replacement\"}",
                "{\"A\":\"Remote only\"}",
                "{\"A\":\"Remote only\",\"B\":\"No free replacement\",\"C\":\"Remote only\"}",
                "{\"A\":[\"Remote only\"],\"B\":\"No free replacement\"}",
                "{\"A\":null,\"B\":\"No free replacement\"}",
                "{\"A\":\"Remote...only\",\"B\":\"No free replacement\"}", "[]")) {
            var reply = response("{\"verdict\":\"SUPPORTED\",\"quotes\":" + quotes + ",\"issues\":[]}");
            assertThat(EvidenceVerification.decide(packet, reply)).isEqualTo("VERIFICATION_INVALID");
            assertThat(EvidenceVerification.retainedResult(packet, reply, "VERIFICATION_INVALID")).isEqualTo("{}");
        }
    }

    @Test
    void negativeEvidenceRequirementsAreUnchanged() {
        String value = new String(codec.write(new VerificationQuoteContract.Verdict("CONTRADICTED", Map.of(), List.of(
                new EvidenceVerification.Issue("CONTRADICTION", "/summary", "Onsite approved", "A", "Remote only", "Onsite conflicts with scope")))),
                StandardCharsets.UTF_8);
        assertThat(EvidenceVerification.decide(packet, response(value))).isEqualTo("VERIFICATION_CONTRADICTED");
        assertThat(EvidenceVerification.retainedResult(packet, response(value), "VERIFICATION_CONTRADICTED")).isEqualTo(value);
        assertThat(EvidenceVerification.decide(packet, response(value.replace("Remote only", "Invented")))).isEqualTo("VERIFICATION_INVALID");
        assertThat(EvidenceVerification.decide(packet, response("{\"verdict\":\"CONTRADICTED\",\"quotes\":{},\"issues\":[]}")))
                .isEqualTo("VERIFICATION_INVALID");
    }

    @Test
    void contractEnumeratesExactSourcesDeterministicallyWithoutSelectingVerdict() {
        assertThat(VerificationQuoteContract.describe(Set.of("B", "A")))
                .isEqualTo(VerificationQuoteContract.describe(Set.of("A", "B")));
        var schema = new String(codec.write(Map.of("properties", Map.of("decision", Map.of("enum", List.of("REVIEW"))),
                "x-graph-memory", Map.of("version", 2),
                "x-graph-verification", Map.of("version", 3, "decisionContract", contract))), StandardCharsets.UTF_8);
        assertThat(EvidenceVerification.policy(schema, "model")).isEqualTo(packet.policy());
        assertThat(EvidenceVerification.prompt(packet.policy())).contains("NOT an array", "never the verdict");
    }
}
