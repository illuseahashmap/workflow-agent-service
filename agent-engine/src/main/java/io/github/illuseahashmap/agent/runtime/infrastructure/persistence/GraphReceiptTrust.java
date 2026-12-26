package io.github.illuseahashmap.agent.runtime.infrastructure.persistence;

import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.json.JsonMapper;

import io.github.illuseahashmap.workflow.shared.exception.BusinessException;
import io.github.illuseahashmap.workflow.shared.exception.ErrorCode;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.time.Clock;
import java.util.Base64;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** Operator-pinned public keys only. No endpoint, key or credential is obtained from an uploaded file. */
public final class GraphReceiptTrust {
    public static final int MAX_BYTES = 8192;
    private static final String ID = "[A-Za-z0-9._:-]{1,128}";
    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .build();
    private final String audience;
    private final Map<String, Issuer> issuers;
    private final Clock clock;

    private record Issuer(String resource, long provider, PublicKey key, long validFrom, long validUntil) {}

    record Receipt(String audience, String keyId, String evidenceId, UUID clientRequestId, String resource,
            long provider, String bodySha256, String outcome, long observedAtMs, Long inputTokens,
            Long outputTokens, String digest, String payload, String signature) {}

    public GraphReceiptTrust(String audience, String keys) {
        this(audience, keys, Clock.systemUTC());
    }

    GraphReceiptTrust(String audience, String keys, Clock clock) {
        this.clock = clock;
        this.audience = audience;
        if ("".equals(audience) && "".equals(keys)) {
            issuers = Map.of();
            return;
        }
        try {
            check(audience.matches(ID) && keys.length() <= 65536);
            var list = JSON.readTree(keys);
            check(list.isArray() && !list.isEmpty() && list.size() <= 64);
            var parsed = new HashMap<String, Issuer>();
            for (var item : list) {
                check(item.isObject() && item.size() == 6);
                var id = id(item, "keyId");
                var key = KeyFactory.getInstance("Ed25519").generatePublic(
                        new X509EncodedKeySpec(decode(text(item, "publicKey"))));
                long from = positive(item, "validFromMs");
                long until = positive(item, "validUntilMs");
                check(until > from && parsed.putIfAbsent(id, new Issuer(resource(item),
                        positive(item, "providerId"), key, from, until)) == null);
            }
            issuers = Map.copyOf(parsed);
        } catch (Exception invalid) {
            throw new IllegalArgumentException("Invalid graph receipt audience or trusted issuers");
        }
    }

    public String audience() {
        return audience;
    }

    boolean covers(long providerId, String resource) {
        long now = clock.millis();
        return issuers.values().stream().anyMatch(issuer -> issuer.provider() == providerId
                && issuer.resource().equals(resource) && issuer.validFrom() <= now && now < issuer.validUntil());
    }

    Receipt verify(byte[] file) {
        if (issuers.isEmpty()) {
            throw new BusinessException(ErrorCode.CONFLICT, "No receipt trust configured");
        }
        try {
            check(file != null && file.length > 0 && file.length <= MAX_BYTES);
            var envelope = parse(file);
            check(envelope.isObject() && envelope.size() == 2);
            var payload = text(envelope, "payload");
            var signature = text(envelope, "signature");
            var bytes = decode(payload);
            var data = parse(bytes);
            check(data.isObject() && data.size() == 11);
            var kid = id(data, "keyId");
            var issuer = issuers.get(kid);
            check(issuer != null);
            var verifier = Signature.getInstance("Ed25519");
            verifier.initVerify(issuer.key());
            verifier.update("workflow-agent/model-call/v1\n".getBytes(StandardCharsets.US_ASCII));
            verifier.update(bytes);
            check(verifier.verify(decode(signature)));
            var now = clock.millis();
            var observed = positive(data, "observedAtMs");
            check(issuer.validFrom() <= observed && observed <= now && now < issuer.validUntil());
            check(audience.equals(id(data, "audience")) && issuer.resource().equals(resource(data))
                    && issuer.provider() == positive(data, "providerId"));
            var outcome = text(data, "outcome");
            check(Set.of("COMPLETED", "REJECTED", "CANCELLED").contains(outcome));
            String digest = text(data, "bodySha256");
            check(digest.matches("[0-9a-f]{64}"));
            String client = text(data, "clientRequestId");
            var clientId = UUID.fromString(client);
            check(clientId.toString().equals(client));
            Long input = usage(data, "inputTokens");
            Long output = usage(data, "outputTokens");
            check((input == null) == (output == null));
            return new Receipt(audience, kid, id(data, "evidenceId"), clientId, issuer.resource(), issuer.provider(),
                    digest, outcome, observed, input, output,
                    HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)), payload, signature);
        } catch (Exception invalid) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "Invalid or untrusted terminal receipt");
        }
    }

    private static JsonNode parse(byte[] bytes) throws java.io.IOException {
        return JSON.readTree(StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString());
    }

    private static String resource(JsonNode node) {
        var key = text(node, "resourceKey");
        check(!key.isBlank() && key.length() <= 256 && key.chars().noneMatch(Character::isISOControl));
        return key;
    }

    private static String id(JsonNode node, String field) {
        String value = text(node, field);
        check(value.matches(ID));
        return value;
    }

    private static String text(JsonNode node, String field) {
        check(node.path(field).isTextual());
        return node.path(field).textValue();
    }

    private static byte[] decode(String encoded) {
        var bytes = Base64.getDecoder().decode(encoded);
        check(Base64.getEncoder().encodeToString(bytes).equals(encoded));
        return bytes;
    }

    private static long positive(JsonNode node, String field) {
        var n = node.path(field);
        check(n.isIntegralNumber() && n.canConvertToLong() && n.longValue() > 0);
        return n.longValue();
    }

    private static Long usage(JsonNode node, String field) {
        var n = node.path(field);
        if (n.isNull()) {
            return null;
        }
        check(n.isIntegralNumber() && n.canConvertToLong() && n.longValue() >= 0
                && n.longValue() <= Integer.MAX_VALUE);
        return n.longValue();
    }

    private static void check(boolean condition) {
        if (!condition) {
            throw new IllegalArgumentException();
        }
    }
}
