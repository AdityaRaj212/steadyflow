package dev.adityaraj.steadyflow.webhook.auth;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.HexFormat;

import org.junit.jupiter.api.Test;

class ApiKeysTest {

    @Test
    void generatedKeysParseBackToTheirParts() {
        ApiKeys.Generated key = ApiKeys.generate();
        assertThat(key.fullKey()).startsWith("sf_" + key.keyId() + "_");
        ApiKeys.Presented parsed = ApiKeys.parse(key.fullKey()).orElseThrow();
        assertThat(parsed.keyId()).isEqualTo(key.keyId());
        assertThat(ApiKeys.matches(parsed.secret(), key.secretHash())).isTrue();
    }

    @Test
    void secretsMayContainUnderscoresBecauseOnlyTheFirstTwoSeparate() {
        ApiKeys.Presented parsed = ApiKeys.parse("sf_0123456789abcdef_ab_cd").orElseThrow();
        assertThat(parsed.keyId()).isEqualTo("0123456789abcdef");
        assertThat(parsed.secret()).isEqualTo("ab_cd");
    }

    @Test
    void rejectsMalformedKeys() {
        assertThat(ApiKeys.parse(null)).isEmpty();
        assertThat(ApiKeys.parse("")).isEmpty();
        assertThat(ApiKeys.parse("sk_0123456789abcdef_secret")).isEmpty();
        assertThat(ApiKeys.parse("sf_0123456789abcdef")).isEmpty();
        assertThat(ApiKeys.parse("sf__secret")).isEmpty();
        assertThat(ApiKeys.parse("sf_0123456789abcdef_")).isEmpty();
    }

    @Test
    void aWrongSecretDoesNotMatch() {
        ApiKeys.Generated key = ApiKeys.generate();
        assertThat(ApiKeys.matches("not-the-secret", key.secretHash())).isFalse();
    }

    @Test
    void storesOnlyTheSha256OfTheSecret() {
        ApiKeys.Generated key = ApiKeys.generate();
        assertThat(key.secretHash()).hasSize(32);
        String hashHex = HexFormat.of().formatHex(key.secretHash());
        assertThat(key.fullKey()).doesNotContain(hashHex);
        assertThat(key.toString()).doesNotContain(key.fullKey());
    }

    @Test
    void twoKeysAreDifferent() {
        assertThat(ApiKeys.generate().fullKey()).isNotEqualTo(ApiKeys.generate().fullKey());
    }
}
