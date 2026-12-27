package com.banking.paymentservice.service;

import com.banking.paymentservice.exception.PaymentException;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

class WebhookSignatureVerifierTests {

    // well-known HMAC-SHA256 example, so the algorithm is checked against a value we did not compute
    private static final byte[] BODY = "The quick brown fox jumps over the lazy dog".getBytes(StandardCharsets.UTF_8);
    private static final String SIGNATURE = "f7bc83f430538424b13298e6aa6fb143ef4d59a14946175997479dbc2d1a3cd8";

    @Test
    void acceptsTheRightSignature() {
        assertThatCode(() -> new WebhookSignatureVerifier("key", false).verify(BODY, SIGNATURE))
                .doesNotThrowAnyException();
    }

    @Test
    void aConfiguredSecretIsEnforcedEvenWhenUnsignedIsAllowed() {
        assertRejected(new WebhookSignatureVerifier("key", true), null, HttpStatus.UNAUTHORIZED, "INVALID_SIGNATURE");
        assertRejected(new WebhookSignatureVerifier("key", true), "00", HttpStatus.UNAUTHORIZED, "INVALID_SIGNATURE");
    }

    @Test
    void withoutASecretEverythingIsRefused() {
        assertRejected(new WebhookSignatureVerifier("", false), SIGNATURE,
                HttpStatus.SERVICE_UNAVAILABLE, "WEBHOOK_NOT_CONFIGURED");
    }

    @Test
    void unsignedModeAcceptsWithoutASignature() {
        assertThatCode(() -> new WebhookSignatureVerifier("", true).verify(BODY, null)).doesNotThrowAnyException();
    }

    private static void assertRejected(WebhookSignatureVerifier verifier, String signature, HttpStatus status, String code) {
        PaymentException e = catchThrowableOfType(PaymentException.class, () -> verifier.verify(BODY, signature));
        assertThat(e.getStatus()).isEqualTo(status);
        assertThat(e.getCode()).isEqualTo(code);
    }
}
