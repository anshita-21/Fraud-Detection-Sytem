package com.banking.paymentservice.service;

import com.banking.paymentservice.exception.PaymentException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.HexFormat;

/**
 * Checks that a webhook really comes from Razorpay: X-Razorpay-Signature must be the
 * HMAC-SHA256 (hex) of the raw request body, made with the webhook secret.
 */
@Component
@Slf4j
public class WebhookSignatureVerifier {

    private final String webhookSecret;
    private final boolean allowUnsigned;

    public WebhookSignatureVerifier(@Value("${razorpay.webhook-secret}") String webhookSecret,
                                    @Value("${razorpay.allow-unsigned-webhooks}") boolean allowUnsigned) {
        this.webhookSecret = webhookSecret;
        // a configured secret is always enforced, whatever the flag says
        this.allowUnsigned = allowUnsigned && webhookSecret.isBlank();
        if (this.allowUnsigned) {
            log.warn("Razorpay webhooks are accepted WITHOUT a signature: anyone can mark an order as paid. Local testing only!");
        }
    }

    public void verify(byte[] rawBody, String signature) {
        if (allowUnsigned) {
            return;
        }
        if (webhookSecret.isBlank()) {
            throw new PaymentException(HttpStatus.SERVICE_UNAVAILABLE, "WEBHOOK_NOT_CONFIGURED",
                    "The Razorpay webhook secret is not configured");
        }
        if (signature == null || !MessageDigest.isEqual(
                hmac(rawBody).getBytes(StandardCharsets.UTF_8), signature.getBytes(StandardCharsets.UTF_8))) {
            throw new PaymentException(HttpStatus.UNAUTHORIZED, "INVALID_SIGNATURE",
                    "The webhook signature is missing or wrong");
        }
    }

    private String hmac(byte[] rawBody) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(webhookSecret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(rawBody));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HmacSHA256 is not available", e);
        }
    }
}
