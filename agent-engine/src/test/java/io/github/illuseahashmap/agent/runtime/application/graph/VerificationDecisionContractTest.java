package io.github.illuseahashmap.agent.runtime.application.graph;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.illuseahashmap.agent.provider.application.port.ModelProviderResponse;
import io.github.illuseahashmap.agent.runtime.application.port.GraphExternalEvidencePort.Original;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class VerificationDecisionContractTest {
    private final GraphGatewayCodec codec = new GraphGatewayCodec();
    private final VerificationDecisionContract contract = new VerificationDecisionContract(
            Map.of("REVIEW", "Manual review, not approval"), List.of("REVIEW"),
            List.of(new VerificationDecisionContract.Rule("manual", "Never approve free replacement")),
            List.of("/ticket/request"));
    private final EvidenceVerification.Policy policy = new EvidenceVerification.Policy("model", 2, contract);

    private EvidenceVerification.Packet packet() {
        return new EvidenceVerification.Packet("digest",
                "{\"input\":{\"ticket\":{\"request\":\"Please approve\"}},\"candidate\":{\"decision\":\"REVIEW\",\"summary\":\"Free replacement approved\"}}",
                List.of(new Original("A", "Policy", "Only paid replacement is available")), Set.of("A"), policy);
    }

    private ModelProviderResponse response(String content) {
        return new ModelProviderResponse(content, "model", "id", "stop", 1, 1, 0, 1);
    }

    private String verdict(String type, String source, String quote) {
        return new String(codec.write(new EvidenceVerification.ExplainedVerdict(type, List.of(), List.of(
                new EvidenceVerification.Issue(type.equals("CONTRADICTED") ? "CONTRADICTION" : "MISSING_EVIDENCE",
                        "/summary", "Free replacement approved", source, quote,
                        "Approval is not established by the cited policy")))), StandardCharsets.UTF_8);
    }

    @Test
    void snapshotStringUsesBusinessPointersAndMalformedObjectsFailClosed() {
        var ticket = "{\"ticket\":{\"request\":\"Please approve\"}}";
        var snapshot = new String(codec.write(Map.of("input", ticket)), StandardCharsets.UTF_8);
        assertThat(EvidenceVerification.businessInput(snapshot, 1).textValue()).isEqualTo(ticket);
        for (int version : List.of(2, 3, 4)) {
            var input = EvidenceVerification.businessInput(snapshot, version);
            assertThat(input.at("/ticket/request").textValue()).isEqualTo("Please approve");
            assertThat(EvidenceVerification.businessInput("{\"input\":" + ticket + "}", version)).isEqualTo(input);
        }
        assertThat(EvidenceVerification.businessInput("{\"input\":\"question\"}", 4).textValue()).isEqualTo("question");
        assertThatThrownBy(() -> EvidenceVerification.businessInput("{\"input\":\"{bad\"}", 4))
                .isInstanceOf(GraphGatewayException.class);
    }

    @Test
    void keyedWireSchemasHaveStableNestedOrderAcrossHosts() {
        for (int version : List.of(3, 4)) {
            var contract = EvidenceVerification.outputContract(version, Set.of("Z", "A"));
            assertThat(contract.toString()).startsWith("{\"rejected_quotes_schema\":{\"maxProperties\":0,\"type\":\"object\"}");
            assertThat(contract.at("/supported_quotes_schema/properties").toString()).startsWith("{\"A\":");
            assertThat(contract.at("/supported_quotes_schema/required").toString()).isEqualTo("[\"A\",\"Z\"]");
            assertThat(contract.at("/supported_quotes_schema/properties/A").toString())
                    .startsWith(version == 3 ? "{\"minLength\":" : "{\"items\":{\"maxLength\":");
        }
    }

    @Test
    void validRejectionsRetainBoundedFindingsWithoutBecomingSuccess() {
        for (var json : List.of(verdict("CONTRADICTED", "A", "Only paid replacement"),
                verdict("CONTRADICTED", "contract:manual", "Never approve free replacement"),
                verdict("CONTRADICTED", "input:/ticket/request", "Please approve"))) {
            var reply = response(json);
            assertThat(EvidenceVerification.decide(packet(), reply)).isEqualTo("VERIFICATION_CONTRADICTED");
            assertThat(EvidenceVerification.retainedResult(packet(), reply, "VERIFICATION_CONTRADICTED")).isEqualTo(json);
        }
        assertThat(EvidenceVerification.decide(packet(), response(verdict("INSUFFICIENT", "", ""))))
                .isEqualTo("VERIFICATION_INSUFFICIENT");
    }

    @Test
    void inventedOrMissingFindingsFailClosedAndAreNotRetained() {
        String valid = verdict("CONTRADICTED", "A", "Only paid replacement");
        for (String json : List.of(valid.replace("Only paid replacement", "Free replacement"),
                valid.replace("Free replacement approved", "Never said"),
                valid.replace("/summary", "/missing"), valid.replace("/summary", "/bad~pointer"),
                valid.replace("CONTRADICTION", "MISSING_EVIDENCE"),
                verdict("CONTRADICTED", "", ""), verdict("CONTRADICTED", "contract:missing", "Never"),
                "{\"verdict\":\"CONTRADICTED\",\"quotes\":[],\"issues\":[]}",
                "{\"verdict\":\"CONTRADICTED\",\"quotes\":[]}",
                valid.replace("Approval is not established by the cited policy", "x".repeat(1025)))) {
            var reply = response(json);
            assertThat(EvidenceVerification.decide(packet(), reply)).isEqualTo("VERIFICATION_INVALID");
            assertThat(EvidenceVerification.retainedResult(packet(), reply, "VERIFICATION_INVALID")).isEqualTo("{}");
        }
    }

    @Test
    void supportedStillRequiresEveryExactCitationAndNoNegativeFindings() {
        String valid = "{\"verdict\":\"SUPPORTED\",\"quotes\":[{\"source\":\"A\",\"quote\":\"Only paid replacement\"}],\"issues\":[]}";
        assertThat(EvidenceVerification.decide(packet(), response(valid))).isEqualTo(EvidenceVerification.PASS);
        assertThat(EvidenceVerification.decide(packet(), response(valid.replace("Only paid", "Free"))))
                .isEqualTo("VERIFICATION_INVALID");
        assertThat(EvidenceVerification.decide(packet(), response("{\"verdict\":\"SUPPORTED\",\"quotes\":[],\"issues\":[]}")))
                .isEqualTo("VERIFICATION_INVALID");
        var truncated = new ModelProviderResponse(valid, "model", "id", "length", 1, 1, 0, 1);
        assertThat(EvidenceVerification.decide(packet(), truncated)).isEqualTo("VERIFICATION_INVALID");
    }

    @Test
    void repeatedSupportSourcesRemainInvalidEvenWhenEveryQuoteIsVerbatim() {
        var twoSources = new EvidenceVerification.Packet("digest", packet().context(),
                List.of(new Original("A", "Policy", "Only paid replacement is available"),
                        new Original("B", "Scope", "Remote service only")), Set.of("A", "B"), policy);
        var repeated = new EvidenceVerification.ExplainedVerdict("SUPPORTED", List.of(
                new EvidenceVerification.Quote("A", "Only paid replacement"),
                new EvidenceVerification.Quote("A", "is available"),
                new EvidenceVerification.Quote("B", "Remote service only")), List.of());
        var reply = response(new String(codec.write(repeated), StandardCharsets.UTF_8));
        assertThat(EvidenceVerification.decide(twoSources, reply)).isEqualTo("VERIFICATION_INVALID");
        assertThat(EvidenceVerification.retainedResult(twoSources, reply, "VERIFICATION_INVALID")).isEqualTo("{}");
    }

    @Test
    void publishedContractMustMatchDecisionEnumAndPriority() {
        String schema = new String(codec.write(Map.of("properties", Map.of("decision", Map.of("enum", List.of("REVIEW"))),
                "x-graph-memory", Map.of("version", 2),
                "x-graph-verification", Map.of("version", 2, "decisionContract", contract))), StandardCharsets.UTF_8);
        assertThat(EvidenceVerification.policy(schema, "model")).isEqualTo(policy);
        assertThat(EvidenceVerification.prompt(policy)).contains("request_pointers", "Never approve free replacement");
        assertThatThrownBy(() -> EvidenceVerification.policy(schema.replace("\"enum\":[\"REVIEW\"]", "\"enum\":[\"APPROVE\"]"), "model"))
                .isInstanceOf(GraphGatewayException.class);
        assertThatThrownBy(() -> new VerificationDecisionContract(contract.decisions(), List.of("APPROVE"), contract.rules(), contract.requestPointers()))
                .isInstanceOf(GraphGatewayException.class);
    }

    @Test
    void legacyPolicyAndNegativeRetentionStayUnchanged() {
        var legacy = new EvidenceVerification.Packet("digest", "unused", packet().originals(), Set.of("A"));
        var reply = response("{\"verdict\":\"CONTRADICTED\",\"quotes\":[]}");
        assertThat(EvidenceVerification.prompt(new EvidenceVerification.Policy("model"))).isEqualTo(EvidenceVerification.PROMPT);
        assertThat(EvidenceVerification.decide(legacy, reply)).isEqualTo("VERIFICATION_CONTRADICTED");
        assertThat(EvidenceVerification.retainedResult(legacy, reply, "VERIFICATION_CONTRADICTED")).isEqualTo("{}");
    }
}
