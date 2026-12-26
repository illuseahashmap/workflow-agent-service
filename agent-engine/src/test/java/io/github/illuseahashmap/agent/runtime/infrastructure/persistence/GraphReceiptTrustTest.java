package io.github.illuseahashmap.agent.runtime.infrastructure.persistence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.illuseahashmap.workflow.shared.exception.BusinessException;
import io.github.illuseahashmap.workflow.shared.exception.ErrorCode;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.Signature;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class GraphReceiptTrustTest {
    private static final long NOW = 1_800_000_000_000L;
    private static final Clock CLOCK = Clock.fixed(Instant.ofEpochMilli(NOW), ZoneOffset.UTC);
    private static final String AUDIENCE = "test-deployment:alpha";
    private static final String PROTOCOL = "workflow-agent/model-call/v1\n";
    private static final String HASH = "a".repeat(64);
    private static final UUID CLIENT = UUID.fromString("52b96319-7abb-480e-a91b-0917d288eb16");
    private final ObjectMapper json = new ObjectMapper();
    private KeyPair issuer;
    private GraphReceiptTrust trust;

    @BeforeEach
    void setUp() throws Exception {
        issuer = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        trust = new GraphReceiptTrust(AUDIENCE, "[" + config() + "]", CLOCK);
    }

    private ObjectNode config() {
        return json.createObjectNode().put("keyId", "source-v1")
                .put("publicKey", base64(issuer.getPublic().getEncoded()))
                .put("resourceKey", "account:main").put("providerId", 41)
                .put("validFromMs", NOW - 1000).put("validUntilMs", NOW + 1000);
    }

    private ObjectNode payload() {
        return json.createObjectNode().put("audience", AUDIENCE).put("keyId", "source-v1")
                .put("evidenceId", "event.17").put("clientRequestId", CLIENT.toString())
                .put("resourceKey", "account:main").put("providerId", 41).put("bodySha256", HASH)
                .put("outcome", "COMPLETED").put("observedAtMs", NOW - 100)
                .put("inputTokens", 71).put("outputTokens", 2);
    }

    private static String base64(byte[] value) {
        return Base64.getEncoder().encodeToString(value);
    }

    private ObjectNode envelope(byte[] data, KeyPair signer, String protocol) throws Exception {
        Signature signature = Signature.getInstance("Ed25519");
        signature.initSign(signer.getPrivate());
        signature.update(protocol.getBytes(StandardCharsets.US_ASCII));
        signature.update(data);
        return json.createObjectNode().put("payload", base64(data)).put("signature", base64(signature.sign()));
    }

    private byte[] signed(ObjectNode data) throws Exception {
        return signed(json.writeValueAsBytes(data));
    }

    private byte[] signed(byte[] data) throws Exception {
        return json.writeValueAsBytes(envelope(data, issuer, PROTOCOL));
    }

    private void reject(byte[] file) {
        assertThatThrownBy(() -> trust.verify(file))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.BAD_REQUEST));
    }

    @ParameterizedTest
    @ValueSource(strings = {"COMPLETED", "CANCELLED", "REJECTED"})
    void verifiesOriginalSignedBytesAndRetainsTheirExactIdentity(String outcome) throws Exception {
        var data = payload().put("outcome", outcome).put("observedAtMs", NOW - 1000);
        byte[] bytes = json.writerWithDefaultPrettyPrinter().writeValueAsBytes(data);
        var file = signed(bytes);
        var proof = trust.verify(file);
        assertThat(proof.audience()).isEqualTo(AUDIENCE);
        assertThat(proof.keyId()).isEqualTo("source-v1");
        assertThat(proof.evidenceId()).isEqualTo("event.17");
        assertThat(proof.resource()).isEqualTo("account:main");
        assertThat(proof.provider()).isEqualTo(41);
        assertThat(proof.bodySha256()).isEqualTo(HASH);
        assertThat(proof.clientRequestId()).isEqualTo(CLIENT);
        assertThat(proof.outcome()).isEqualTo(outcome);
        assertThat(proof.inputTokens()).isEqualTo(71L);
        assertThat(proof.outputTokens()).isEqualTo(2L);
        assertThat(proof.digest()).isEqualTo(HexFormat.of().formatHex(
                MessageDigest.getInstance("SHA-256").digest(bytes)));
        assertThat(proof.payload()).isEqualTo(base64(bytes));
        assertThat(proof.signature()).isEqualTo(json.readTree(file).path("signature").textValue());
        assertThat(trust.verify(file)).isEqualTo(proof);
    }

    @Test
    void preservesUnknownUsageAndNeverInfersMissingCounts() throws Exception {
        var unknown = trust.verify(signed(payload().putNull("inputTokens").putNull("outputTokens")));
        assertThat(unknown.inputTokens()).isNull();
        assertThat(unknown.outputTokens()).isNull();
        var known = trust.verify(signed(payload().put("inputTokens", 0).put("outputTokens", 0)));
        assertThat(known.inputTokens()).isZero();
        assertThat(known.outputTokens()).isZero();
        for (var bad : List.of(payload().putNull("inputTokens"), payload().putNull("outputTokens"),
                payload().put("inputTokens", -1), payload().put("outputTokens", 2147483648L),
                payload().put("inputTokens", "1"), payload().put("outputTokens", 1.5))) {
            reject(signed(bad));
        }
    }

    @Test
    void rejectsEvenValidSignaturesOutsideTheirScopeValidityOrTerminalProtocol() throws Exception {
        for (var bad : List.of(payload().put("keyId", "different"), payload().put("providerId", 42),
                payload().put("providerId", "41"), payload().put("resourceKey", "account:other"),
                payload().put("audience", "test-deployment:beta"), payload().put("observedAtMs", NOW + 1),
                payload().put("observedAtMs", NOW - 1001), payload().put("observedAtMs", 0),
                payload().put("outcome", "NOT_FOUND"), payload().put("outcome", "CANCEL_REQUESTED"),
                payload().put("outcome", "PENDING"), payload().put("outcome", "completed"),
                payload().put("bodySha256", "g".repeat(64)), payload().put("clientRequestId", "1-1-1-1-1"),
                payload().put("evidenceId", "bad\nidentifier"), payload().put("evidenceId", "x".repeat(129)),
                payload().put("evidenceUri", "https://invalid.example"))) {
            reject(signed(bad));
        }
        assertThat(trust.verify(signed(payload().put("observedAtMs", NOW))).observedAtMs()).isEqualTo(NOW);
        trust = new GraphReceiptTrust(AUDIENCE, "[" + config().put("validUntilMs", NOW) + "]", CLOCK);
        reject(signed(payload()));
    }

    @Test
    void rejectsWrongKeyWrongProtocolChangedPayloadAndMalformedEnvelope() throws Exception {
        byte[] bytes = json.writeValueAsBytes(payload());
        var different = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        reject(json.writeValueAsBytes(envelope(bytes, different, PROTOCOL)));
        reject(json.writeValueAsBytes(envelope(bytes, issuer, "unrelated-service/v1\n")));
        reject(json.writeValueAsBytes(envelope(bytes, issuer, PROTOCOL)
                .put("payload", base64(json.writeValueAsBytes(payload().put("inputTokens", 9))))));
        reject(json.writeValueAsBytes(envelope(bytes, issuer, PROTOCOL).put("signature", "not-base64")));
        reject(json.writeValueAsBytes(envelope(bytes, issuer, PROTOCOL).put("publicKey", "not-accepted")));
        var unsignedPadding = envelope(bytes, issuer, PROTOCOL);
        unsignedPadding.put("signature", unsignedPadding.path("signature").asText().replace("=", ""));
        reject(json.writeValueAsBytes(unsignedPadding));
        reject(signed((payload().toString().replace("{", "{\"providerId\":41,")).getBytes(StandardCharsets.UTF_8)));
        reject(signed((payload() + " {}").getBytes(StandardCharsets.UTF_8)));
        reject(signed(new byte[] {(byte) 0xff}));
        reject((envelope(bytes, issuer, PROTOCOL) + " {}").getBytes(StandardCharsets.UTF_8));
        reject(null);
        reject(new byte[0]);
        reject(new byte[GraphReceiptTrust.MAX_BYTES + 1]);
    }

    @Test
    void disabledConfigurationPreservesLegacyBehaviorAndInvalidKeysFailClosed() throws Exception {
        var disabled = new GraphReceiptTrust("", "");
        assertThat(disabled.audience()).isEmpty();
        byte[] file = signed(payload());
        assertThatThrownBy(() -> disabled.verify(file))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.CONFLICT));
        String valid = "[" + config() + "]";
        assertThatThrownBy(() -> new GraphReceiptTrust("bad audience", valid))
                .isInstanceOf(IllegalArgumentException.class);
        for (String invalid : List.of("", "[]", "{}", valid + " {}", "[" + config() + "," + config() + "]",
                "[" + config().put("providerId", 0) + "]", "[" + config().put("resourceKey", " ") + "]",
                "[" + config().put("validUntilMs", NOW - 1000) + "]", "[" + config().put("keyId", "") + "]",
                "[" + config().put("publicKey", "fake-credential") + "]",
                "[" + config().put("extra", true) + "]", "x".repeat(65537))) {
            assertThatThrownBy(() -> new GraphReceiptTrust(AUDIENCE, invalid))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageNotContaining("fake-credential");
        }
    }
}
