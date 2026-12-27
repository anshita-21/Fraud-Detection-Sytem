package com.banking.paymentservice.service;

import com.banking.paymentservice.exception.PaymentException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Checks and reads a Razorpay webhook, PaymentService then applies it. */
@Service
@Slf4j
@RequiredArgsConstructor
public class WebhookService {

    private final WebhookSignatureVerifier signatureVerifier;
    private final PaymentService paymentService;
    private final JsonMapper jsonMapper;

    public void handleWebhook(byte[] rawBody, String signature) {
        // first of all: nothing in an unverified body can be trusted
        signatureVerifier.verify(rawBody, signature);

        JsonNode webhook = parse(rawBody);
        String event = requiredText(webhook, "event");
        log.info("Received Razorpay webhook : {}", event);

        JsonNode payment = webhook.path("payload").path("payment").path("entity");
        switch (event) {
            case "payment.captured" -> {
                JsonNode amount = payment.path("amount");
                Long paise = amount.isIntegralNumber() && amount.canConvertToLong() ? amount.longValue() : null;
                String currency = payment.path("currency").isString() ? payment.path("currency").stringValue() : null;
                paymentService.completePayment(
                        requiredText(payment, "order_id"), requiredText(payment, "id"), paise, currency);
            }
            case "payment.failed" -> paymentService.failPayment(requiredText(payment, "order_id"));
            default -> log.info("Ignoring Razorpay event {}", event);
        }
    }

    private JsonNode parse(byte[] rawBody) {
        try {
            return jsonMapper.readTree(rawBody);
        } catch (JacksonException e) {
            throw malformed("The webhook body is not valid JSON");
        }
    }

    private static String requiredText(JsonNode node, String field) {
        JsonNode value = node.path(field);
        if (!value.isString() || value.stringValue().isBlank()) {
            throw malformed("The webhook has no " + field);
        }
        return value.stringValue();
    }

    private static PaymentException malformed(String message) {
        return new PaymentException(HttpStatus.BAD_REQUEST, "MALFORMED_WEBHOOK", message);
    }
}
