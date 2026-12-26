package io.github.illuseahashmap.agent.runtime.application.graph;

import io.github.illuseahashmap.agent.runtime.infrastructure.persistence.GraphReceiptTrust;

import com.fasterxml.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;

/** Local, short-lived signing authority independent of the platform's receipt parser. */
final class TestCallIssuer {
    private final KeyPair pair;
    private final JsonMapper json = JsonMapper.builder().build();

    TestCallIssuer() throws Exception {
        pair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
    }

    GraphReceiptTrust trust() {
        return new GraphReceiptTrust("uat", """
                [{"keyId":"edge","providerId":1,"resourceKey":"account:physical","publicKey":"%s",
                  "validFromMs":1,"validUntilMs":4102444800000}]
                """.formatted(encode(pair.getPublic().getEncoded())));
    }

    byte[] file(UUID client, String id, String outcome, boolean metered, String body) throws Exception {
        var payload = json.createObjectNode()
                .put("clientRequestId", client.toString()).put("evidenceId", id).put("keyId", "edge")
                .put("resourceKey", "account:physical").put("providerId", 1).put("audience", "uat")
                .put("bodySha256", body).put("observedAtMs", System.currentTimeMillis()).put("outcome", outcome);
        if (metered) {
            payload.put("inputTokens", 12).put("outputTokens", 7);
        } else {
            payload.putNull("inputTokens").putNull("outputTokens");
        }
        byte[] bytes = json.writeValueAsBytes(payload);
        var signer = Signature.getInstance("Ed25519");
        signer.initSign(pair.getPrivate());
        signer.update("workflow-agent/model-call/v1\n".getBytes(StandardCharsets.US_ASCII));
        signer.update(bytes);
        return json.writeValueAsBytes(Map.of("payload", encode(bytes), "signature", encode(signer.sign())));
    }

    private static String encode(byte[] bytes) {
        return Base64.getEncoder().encodeToString(bytes);
    }
}
