package com.banking.notificationservice.service;

import lombok.extern.slf4j.Slf4j;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.messaging.handler.annotation.Payload;
import org.springframework.stereotype.Service;

import java.util.Map;

/**
 * Tells the customer what happened to their money.
 * Delivery is log-only: nothing is sent by email or SMS yet, the alert (including the OTP) is
 * written to this service's log.
 * Exceptions are not caught here: KafkaErrorHandlingConfig retries and then dead-letters the record.
 */
@Service
@Slf4j
public class NotificationService {

    @KafkaListener(topics = "transaction.otp.generated")
    public void consumeOtpGenerated(@Payload Map<String, Object> payload) {
        String accountNumber = required(payload, "accountNumber");
        String otp = required(payload, "otp");
        String transactionId = required(payload, "transactionId");
        String amount = required(payload, "amount");
        String reason = required(payload, "reason");

        sendAlert(accountNumber, "TRANSACTION VERIFICATION REQUIRED", String.format(
                "Suspicious activity detected on your account. " +
                        "Reason: %s. " +
                        "Transaction %s of %s is pending verification. " +
                        "Your OTP is: %s, valid for 5 minutes. " +
                        "If this wasn't you, do not share the OTP and ignore this message.",
                reason, transactionId, amount, otp
        ));
    }

    @KafkaListener(topics = "transaction.completed")
    public void consumeTransactionCompleted(@Payload Map<String, Object> payload) {
        String senderAccount = required(payload, "senderAccountNumber");
        String receiverAccount = required(payload, "receiverAccountNumber");
        String amount = required(payload, "amount");

        //send debit alert
        sendAlert(senderAccount, "DEBIT ALERT",
                String.format("%s debited from account %s", amount, senderAccount));
        //send credit alert
        sendAlert(receiverAccount, "CREDIT ALERT",
                String.format("%s credited to account %s", amount, receiverAccount));
    }

    @KafkaListener(topics = "fraud.detected")
    public void consumeFraudDetected(@Payload Map<String, Object> payload) {
        String accountNumber = required(payload, "accountNumber");
        String reason = required(payload, "reason");

        sendAlert(accountNumber, "SUSPICIOUS ACTIVITY DETECTED", String.format(
                "Your account %s has been blocked. Reason: %s. Please contact your bank immediately.",
                accountNumber, reason
        ));
    }

    @KafkaListener(topics = "transaction.refunded")
    public void consumeTransactionRefunded(@Payload Map<String, Object> payload) {
        String senderAccount = required(payload, "senderAccountNumber");
        String amount = required(payload, "amount");
        String reason = required(payload, "reason");

        sendAlert(senderAccount, "REFUND PROCESSED", String.format(
                "Your transaction of %s was cancelled. Reason: %s. %s has been refunded to account %s.",
                amount, reason, amount, senderAccount
        ));
    }

    @KafkaListener(topics = "payment.completed")
    public void consumePaymentCompleted(@Payload Map<String, Object> payload) {
        String accountNumber = required(payload, "accountNumber");
        String amount = required(payload, "amount");
        String razorpayPaymentId = required(payload, "razorpayPaymentId");

        sendAlert(accountNumber, "PAYMENT SUCCESSFUL", String.format(
                "Payment of %s completed. Razorpay ID: %s", amount, razorpayPaymentId
        ));
    }

    @KafkaListener(topics = "payment.failed")
    public void consumePaymentFailed(@Payload Map<String, Object> payload) {
        String accountNumber = required(payload, "accountNumber");
        String amount = required(payload, "amount");

        sendAlert(accountNumber, "PAYMENT FAILED", String.format(
                "Your payment of %s could not be processed. Please try again or contact support.", amount
        ));
    }

    private static String required(Map<String, Object> payload, String field) {
        Object value = payload.get(field);
        if (value == null || value.toString().isBlank()) {
            throw new IllegalArgumentException("Event has no " + field);
        }
        return value.toString();
    }

    private void sendAlert(String accountNumber, String subject, String message) {
        log.info("-------------------------------------------------");
        log.info("Sending Alert to account {}", accountNumber);
        log.info("Subject {}", subject);
        log.info("Message {}", message);
        log.info("----------------------------------------------");
    }
}
