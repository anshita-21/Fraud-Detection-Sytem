package com.banking.notificationservice.service;

import org.apache.kafka.common.header.internals.RecordHeaders;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.kafka.config.KafkaListenerEndpointRegistry;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.kafka.listener.AbstractMessageListenerContainer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.kafka.support.serializer.ErrorHandlingDeserializer;
import org.springframework.test.context.ActiveProfiles;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** JSON as the producers send it, read with the deserializer from application.yaml, to the logged alert. */
@SpringBootTest
@ActiveProfiles("test")
@ExtendWith(OutputCaptureExtension.class)
class NotificationServiceTests {

    @Autowired
    private NotificationService service;
    @Autowired
    private KafkaListenerEndpointRegistry registry;
    @Autowired
    private ConsumerFactory<?, ?> consumerFactory;

    @Test
    void listensToEveryTopicWithTheErrorHandler() {
        assertThat(registry.getListenerContainers())
                .allSatisfy(container -> assertThat(((AbstractMessageListenerContainer<?, ?>) container)
                        .getCommonErrorHandler()).isInstanceOf(DefaultErrorHandler.class))
                .flatExtracting(container -> List.of(container.getContainerProperties().getTopics()))
                .containsExactlyInAnyOrder("transaction.otp.generated", "transaction.completed", "fraud.detected",
                        "transaction.refunded", "payment.completed", "payment.failed");
    }

    @Test
    void otp(CapturedOutput output) {
        service.consumeOtpGenerated(json("""
                {"transactionId":"tx-1","accountNumber":"000000000001","amount":"1500.00",
                 "reason":"Too many transactions","otp":"012345"}"""));

        assertThat(output).contains("Sending Alert to account 000000000001",
                "Subject TRANSACTION VERIFICATION REQUIRED",
                "Message Suspicious activity detected on your account. Reason: Too many transactions. "
                        + "Transaction tx-1 of 1500.00 is pending verification. "
                        + "Your OTP is: 012345, valid for 5 minutes. "
                        + "If this wasn't you, do not share the OTP and ignore this message.");
    }

    @Test
    void completedAlertsSenderAndReceiver(CapturedOutput output) {
        service.consumeTransactionCompleted(json("""
                {"transactionId":"tx-1","senderAccountNumber":"000000000001",
                 "receiverAccountNumber":"000000000002","amount":"1500.00","description":null}"""));

        assertThat(output).contains(
                "Sending Alert to account 000000000001", "Subject DEBIT ALERT",
                "Message 1500.00 debited from account 000000000001",
                "Sending Alert to account 000000000002", "Subject CREDIT ALERT",
                "Message 1500.00 credited to account 000000000002");
    }

    @Test
    void amountMayBeANumber(CapturedOutput output) {
        service.consumeTransactionCompleted(json("""
                {"senderAccountNumber":"000000000001","receiverAccountNumber":"000000000002","amount":1500.5}"""));
        assertThat(output).contains("Message 1500.5 debited from account 000000000001");
    }

    @Test
    void fraudDetected(CapturedOutput output) {
        service.consumeFraudDetected(json("""
                {"transactionId":"tx-1","accountNumber":"000000000001","reason":"Wrong OTP"}"""));
        assertThat(output).contains("Subject SUSPICIOUS ACTIVITY DETECTED",
                "Message Your account 000000000001 has been blocked. Reason: Wrong OTP. Please contact your bank immediately.");
    }

    @Test
    void refunded(CapturedOutput output) {
        service.consumeTransactionRefunded(json("""
                {"transactionId":"tx-1","senderAccountNumber":"000000000001","amount":"1500.00","reason":"OTP expired"}"""));
        assertThat(output).contains("Subject REFUND PROCESSED",
                "Message Your transaction of 1500.00 was cancelled. Reason: OTP expired. "
                        + "1500.00 has been refunded to account 000000000001.");
    }

    @Test
    void paymentCompleted(CapturedOutput output) {
        service.consumePaymentCompleted(json("""
                {"paymentId":"p-1","accountNumber":"000000000001","amount":"500.50","razorpayPaymentId":"pay_1"}"""));
        assertThat(output).contains("Subject PAYMENT SUCCESSFUL",
                "Message Payment of 500.50 completed. Razorpay ID: pay_1");
    }

    @Test
    void paymentFailed(CapturedOutput output) {
        service.consumePaymentFailed(json("""
                {"paymentId":"p-1","accountNumber":"000000000001","amount":"500.50","reason":"Payment Failed via Razorpay"}"""));
        assertThat(output).contains("Subject PAYMENT FAILED",
                "Message Your payment of 500.50 could not be processed. Please try again or contact support.");
    }

    @Test
    void badPayloadIsNotSwallowedByAnyListener(CapturedOutput output) {
        List<Consumer<Map<String, Object>>> listeners = List.of(
                service::consumeOtpGenerated, service::consumeTransactionCompleted, service::consumeFraudDetected,
                service::consumeTransactionRefunded, service::consumePaymentCompleted, service::consumePaymentFailed);
        assertThat(listeners).allSatisfy(listener ->
                assertThatThrownBy(() -> listener.accept(Map.of())).isInstanceOf(IllegalArgumentException.class));
        assertThat(output).doesNotContain("Sending Alert");
    }

    private Map<String, Object> json(String json) {
        assertThat(consumerFactory.getConfigurationProperties().get("value.deserializer"))
                .isEqualTo(ErrorHandlingDeserializer.class);
        try (ErrorHandlingDeserializer<Map<String, Object>> deserializer = new ErrorHandlingDeserializer<>()) {
            deserializer.configure(consumerFactory.getConfigurationProperties(), false);
            return deserializer.deserialize("any", new RecordHeaders(), json.getBytes(StandardCharsets.UTF_8));
        }
    }
}
