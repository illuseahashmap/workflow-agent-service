package io.github.illuseahashmap.agent.runtime.infrastructure.persistence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.security.KeyPairGenerator;
import java.util.Base64;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class GraphFamilyPricesTest {
    private static final String CARD = """
            {"tenantCode":"alpha","providerId":1,"resourceKey":"account:one","baseUrl":"https://test.invalid/v1",
             "version":"v1","audience":"test","rates":[
               {"model":"fixture","inputCeiling":3,"outputCeiling":4,
                "inputMicrosPerMillion":1,"outputMicrosPerMillion":499999}]}
            """;

    private GraphReceiptTrust trust() throws Exception {
        var key = KeyPairGenerator.getInstance("Ed25519").generateKeyPair().getPublic();
        return new GraphReceiptTrust("test", """
                [{"keyId":"fixture","providerId":1,"resourceKey":"account:one","publicKey":"%s",
                  "validFromMs":1,"validUntilMs":4102444800000}]
                """.formatted(Base64.getEncoder().encodeToString(key.getEncoded())));
    }

    @Test
    void separatesTenantsAccountsHostsAndSigningScopes() throws Exception {
        var prices = new GraphFamilyPrices("[" + CARD + "]", trust());
        String url = "https://test.invalid/v1";
        var active = prices.active("alpha", 1, "account:one", url);
        assertThat(active.rate("fixture").cost(3)).isEqualTo(3);
        assertThat(active.rate("fixture").cost(1)).isEqualTo(2);
        assertThat(active.rate("Fixture")).isNull();
        assertThat(prices.active("beta", 1, "account:one", url)).isNull();
        assertThat(prices.active("alpha", 1, "account:two", url)).isNull();
        assertThat(prices.active("alpha", 1, "account:one", url + "/changed")).isNull();
        var other = new GraphFamilyPrices("[" + CARD.replace("account:one", "account:two") + "]", trust());
        assertThat(other.active("alpha", 1, "account:two", url)).isNull();
    }

    @Test
    void roundsEachDirectionAndNeverMultipliesInsideALong() {
        var rate = new GraphFamilyPrices.Rate("m", 10_000_000, 10_000_000,
                1_000_000_000_000L, 1_000_000_000_000L);
        assertThat(rate.cost(10_000_000)).isEqualTo(20_000_000_000_000L);
        assertThatThrownBy(() -> rate.cost(10_000_001)).isInstanceOf(IllegalArgumentException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"1.5", "\"2\"", "-1", "null", "1000000000001", "1000000000000000000000"})
    void rejectsMalformedPricing(String invalid) throws Exception {
        var trust = trust();
        var config = "[" + CARD.replace("499999", invalid) + "]";
        assertThatThrownBy(() -> new GraphFamilyPrices(config, trust)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectsDuplicateAmbiguousAndUntrustedCards() throws Exception {
        var trust = trust();
        for (var invalid : java.util.List.of(CARD + "," + CARD, CARD.replace("499999", "0,\"outputMicrosPerMillion\":2"),
                CARD.replace("https://test", "https://user:password@test"),
                CARD.replace("\"audience\":\"test\"", "\"audience\":\"another\""))) {
            assertThatThrownBy(() -> new GraphFamilyPrices("[" + invalid + "]", trust))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }
}
