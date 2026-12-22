package io.github.illuseahashmap.agent.runtime.application.graph;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.illuseahashmap.agent.provider.application.port.ModelProviderResponse;
import io.github.illuseahashmap.agent.runtime.application.port.GraphExternalEvidencePort.Original;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

class EvidenceVerificationTest {
    private final EvidenceVerification.Packet packet =
            new EvidenceVerification.Packet(
                    "digest",
                    "input",
                    List.of(new Original("A", "条款", "允许上门，偏远地区除外"), new Original("B", "冲突", "仅远程")),
                    Set.of("A"));

    private String decide(String json) {
        return EvidenceVerification.decide(
                packet, new ModelProviderResponse(json, "model", "id", "stop", 1, 1, 0, 1));
    }

    @Test
    void requireExactQuoteForEveryCitation() {
        String valid =
                "{\"verdict\":\"SUPPORTED\",\"quotes\":[{\"source\":\"A\",\"quote\":\"偏远地区除外\"}]}";
        assertThat(decide(valid)).isEqualTo(EvidenceVerification.PASS);
        for (var invalid :
                List.of(
                        valid.replace("偏远地区除外", "免费上门"),
                        valid.replace("\"A\"", "\"B\""),
                        valid + " trailing",
                        valid.replace("SUPPORTED", "UNKNOWN"),
                        valid.replace("\"A\"", "null"),
                        "{\"verdict\":\"SUPPORTED\",\"quotes\":[]}",
                        "{}",
                        "[]",
                        valid.replace("\"verdict\"", "\"verdict\":\"NO\",\"verdict\""))) {
            assertThat(decide(invalid)).isEqualTo("VERIFICATION_INVALID");
        }
        assertThat(decide("{\"verdict\":\"INSUFFICIENT\",\"quotes\":[]}"))
                .isEqualTo("VERIFICATION_INSUFFICIENT");
    }

    @Test
    void noPolicyKeepsLegacyAndNoKeyOrUrlOverrideIsAccepted() {
        assertThat(EvidenceVerification.policy("{}", "model")).isNull();
        String schema =
                "{\"x-graph-memory\":{\"version\":2},\"x-graph-verification\":{\"version\":1}}";
        assertThat(EvidenceVerification.policy(schema, "main").model()).isEqualTo("main");
        assertThatThrownBy(
                        () ->
                                EvidenceVerification.policy(
                                        schema.replace("1}", "1,\"apiKey\":\"x\"}"), "main"))
                .isInstanceOf(GraphGatewayException.class);
    }
}
