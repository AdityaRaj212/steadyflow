package dev.adityaraj.steadyflow.webhook.delivery;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;

import org.junit.jupiter.api.Test;

class WebhookSignerTest {

    // Test vector from the Standard Webhooks reference tests (libraries/python/tests/test_webhooks.py),
    // recomputed independently with openssl before being copied here.
    private static final String SPEC_SECRET = "whsec_MfKQ9r8GKYqrTwjUPD8ILPZIo2LaLaSw";
    private static final String SPEC_ID = "msg_p5jXN8AQM9LWM0D4loKWxJek";
    private static final long SPEC_TIMESTAMP = 1614265330L;
    private static final byte[] SPEC_PAYLOAD = "{\"test\": 2432232314}".getBytes(StandardCharsets.UTF_8);

    @Test
    void matchesTheStandardWebhooksReferenceVector() {
        byte[] key = SigningSecret.parse(SPEC_SECRET).key();
        assertThat(WebhookSigner.signatureHeader(SPEC_ID, SPEC_TIMESTAMP, SPEC_PAYLOAD, List.of(key)))
                .isEqualTo("v1,g0hM9SsE+OTPJTGt/tmIKtSyZlE3uFJELVlNIOLJ1OE=");
    }

    @Test
    void matchesTheReferenceVectorForABinaryPayload() {
        byte[] allBytes = new byte[256];
        for (int i = 0; i < 256; i++) {
            allBytes[i] = (byte) i;
        }
        byte[] key = SigningSecret.parse(SPEC_SECRET).key();
        assertThat(WebhookSigner.signatureHeader(SPEC_ID, SPEC_TIMESTAMP, allBytes, List.of(key)))
                .isEqualTo("v1,sEcZ042G8Crqgxbybb3y0eDxQR3TcfYsk11I1XULhSI=");
    }

    @Test
    void sendsOneSpaceSeparatedSignaturePerActiveSecret() {
        byte[] first = SigningSecret.parse(SPEC_SECRET).key();
        byte[] second = SigningSecret.generate().key();
        String header = WebhookSigner.signatureHeader(SPEC_ID, SPEC_TIMESTAMP, SPEC_PAYLOAD, List.of(first, second));
        String[] signatures = header.split(" ");
        assertThat(signatures).hasSize(2);
        assertThat(signatures[0]).isEqualTo("v1,g0hM9SsE+OTPJTGt/tmIKtSyZlE3uFJELVlNIOLJ1OE=");
        assertThat(signatures[1]).startsWith("v1,").isNotEqualTo(signatures[0]);
    }

    @Test
    void aSingleChangedByteChangesTheSignature() {
        byte[] key = SigningSecret.parse(SPEC_SECRET).key();
        byte[] tampered = "{\"test\": 2432232315}".getBytes(StandardCharsets.UTF_8);
        assertThat(WebhookSigner.signatureHeader(SPEC_ID, SPEC_TIMESTAMP, tampered, List.of(key)))
                .isNotEqualTo("v1,g0hM9SsE+OTPJTGt/tmIKtSyZlE3uFJELVlNIOLJ1OE=");
    }

    @Test
    void refusesToSignWithoutASecret() {
        assertThatThrownBy(() -> WebhookSigner.signatureHeader(SPEC_ID, SPEC_TIMESTAMP, SPEC_PAYLOAD, List.of()))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void generatedSecretsAre32RandomBytesShownWithThePrefix() {
        SigningSecret a = SigningSecret.generate();
        SigningSecret b = SigningSecret.generate();
        assertThat(a.key()).hasSize(32);
        assertThat(a.display()).startsWith("whsec_");
        assertThat(Base64.getDecoder().decode(a.display().substring("whsec_".length()))).isEqualTo(a.key());
        assertThat(a.key()).isNotEqualTo(b.key());
        assertThat(SigningSecret.parse(a.display()).key()).isEqualTo(a.key());
    }

    @Test
    void secretToStringNeverRevealsTheKey() {
        SigningSecret secret = SigningSecret.parse(SPEC_SECRET);
        assertThat(secret.toString()).doesNotContain("MfKQ9r8GKYqrTwjUPD8ILPZIo2LaLaSw");
    }
}
