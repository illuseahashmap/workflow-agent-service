package io.github.illuseahashmap.agent.runtime.infrastructure.persistence;

import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;

import java.math.BigInteger;
import java.net.URI;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** Deployment-owned CNY prices. Each ceiling is a contractual billable maximum at the gateway. */
public final class GraphFamilyPrices {
    private static final long PRICE_LIMIT = 1_000_000_000_000L;
    private static final int TOKEN_LIMIT = 10_000_000;
    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES)
            .enable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
            .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
            .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS)
            .build();
    private final GraphReceiptTrust trust;
    private final Map<Account, Card> cards;

    private record Account(String tenant, long provider, String resource) {}

    record Rate(String model, int inputCeiling, int outputCeiling,
                long inputMicrosPerMillion, long outputMicrosPerMillion) {
        Rate {
            check(label(model, 128));
            check(inputCeiling > 0 && inputCeiling <= TOKEN_LIMIT
                    && outputCeiling > 0 && outputCeiling <= TOKEN_LIMIT);
            check(inputMicrosPerMillion >= 0 && inputMicrosPerMillion <= PRICE_LIMIT
                    && outputMicrosPerMillion >= 0 && outputMicrosPerMillion <= PRICE_LIMIT
                    && (inputMicrosPerMillion > 0 || outputMicrosPerMillion > 0));
        }

        long cost(int output) {
            check(output > 0 && output <= outputCeiling);
            return Math.addExact(charge(inputCeiling, inputMicrosPerMillion),
                    charge(output, outputMicrosPerMillion));
        }

        private static long charge(int tokens, long rate) {
            return BigInteger.valueOf(tokens).multiply(BigInteger.valueOf(rate))
                    .add(BigInteger.valueOf(999_999)).divide(BigInteger.valueOf(1_000_000)).longValueExact();
        }
    }

    record Card(String tenantCode, long providerId, String resourceKey, String baseUrl, String audience,
                String version, List<Rate> rates) {
        Card {
            check(label(tenantCode, 64) && providerId > 0 && label(resourceKey, 256));
            check(label(baseUrl, 512) && label(audience, 128) && label(version, 128));
            URI uri = URI.create(baseUrl);
            check(uri.getHost() != null && uri.getUserInfo() == null && uri.getFragment() == null
                    && uri.getRawQuery() == null && ("https".equalsIgnoreCase(uri.getScheme())
                    || ("http".equalsIgnoreCase(uri.getScheme()) && "127.0.0.1".equals(uri.getHost()))));
            rates = List.copyOf(rates);
            check(!rates.isEmpty() && rates.size() <= 64
                    && rates.stream().map(Rate::model).distinct().count() == rates.size());
        }

        Rate rate(String model) {
            return rates.stream().filter(item -> item.model().equals(model)).findFirst().orElse(null);
        }

        String encode() {
            try {
                return JSON.writeValueAsString(this);
            } catch (java.io.IOException failure) {
                throw new IllegalStateException("Cannot freeze group model prices");
            }
        }
    }

    public GraphFamilyPrices(String configuration, GraphReceiptTrust trust) {
        this.trust = Objects.requireNonNull(trust);
        if ("".equals(configuration)) {
            cards = Map.of();
            return;
        }
        try {
            check(configuration.length() <= 262144);
            var items = JSON.readValue(configuration, Card[].class);
            check(items.length > 0 && items.length <= 128);
            var catalog = new HashMap<Account, Card>();
            for (var card : items) {
                check(card.audience().equals(trust.audience()));
                var key = new Account(card.tenantCode(), card.providerId(), card.resourceKey());
                check(catalog.putIfAbsent(key, card) == null);
            }
            cards = Map.copyOf(catalog);
        } catch (Exception invalid) {
            throw new IllegalArgumentException("Invalid graph price cards or receipt audience");
        }
    }

    static GraphFamilyPrices disabled() {
        return new GraphFamilyPrices("", new GraphReceiptTrust("", ""));
    }

    Card active(String tenant, long provider, String resource, String url) {
        var card = cards.get(new Account(tenant, provider, resource));
        return card != null && card.baseUrl().equals(url) && trust.covers(provider, resource) ? card : null;
    }

    private static boolean label(String value, int limit) {
        return value != null && !value.isBlank() && value.length() <= limit && value.equals(value.strip())
                && value.chars().noneMatch(Character::isISOControl);
    }

    private static void check(boolean valid) {
        if (!valid) {
            throw new IllegalArgumentException("Invalid model price or ceiling");
        }
    }
}
