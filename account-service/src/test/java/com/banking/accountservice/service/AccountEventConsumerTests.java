package com.banking.accountservice.service;

import com.banking.accountservice.TestAccounts;
import com.banking.accountservice.entity.AccountStatus;
import com.banking.accountservice.exception.AccountException;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.common.header.internals.RecordHeaders;
import org.apache.kafka.common.serialization.Deserializer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.BeanUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.util.ClassUtils;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

/** Feeds the JSON other services send through the configured deserializer into the listeners, without a broker. */
@SpringBootTest
class AccountEventConsumerTests {

    @Autowired
    private AccountEventConsumer consumer;
    @Autowired
    private AccountService accountService;
    @Autowired
    private ConsumerFactory<?, ?> consumerFactory;

    @ParameterizedTest
    @ValueSource(strings = {"\"40.50\"", "40.50"})
    void completedTransferCreditsTheReceiverOnce(String amount) {
        String sender = newAccount();
        String receiver = newAccount();
        String event = """
                {"transactionId":"%s","senderAccountNumber":"%s","receiverAccountNumber":"%s","amount":%s,"description":"rent"}
                """.formatted(UUID.randomUUID(), sender, receiver, amount);

        consumer.consumeTransactionCompleted(read(event));
        consumer.consumeTransactionCompleted(read(event));

        assertThat(accountService.getBalance(receiver)).isEqualByComparingTo("140.50");
        assertThat(accountService.getBalance(sender)).isEqualByComparingTo("100.00");
    }

    @Test
    void creditUsesTheAgreedOperationId() {
        String receiver = newAccount();
        String transactionId = UUID.randomUUID().toString();
        accountService.creditBalance(receiver, new BigDecimal("5.00"), transactionId + ":credit");

        consumer.consumeTransactionCompleted(Map.of(
                "transactionId", transactionId, "receiverAccountNumber", receiver, "amount", "5.00"));

        assertThat(accountService.getBalance(receiver)).isEqualByComparingTo("105.00");
    }

    @Test
    void detectedFraudBlocksTheAccount() {
        String account = newAccount();

        consumer.consumeFraudDetected(read("""
                {"transactionId":"t1","accountNumber":"%s","reason":"wrong OTP"}""".formatted(account)));

        assertThat(accountService.getAccount(account).getStatus()).isEqualTo(AccountStatus.BLOCKED);
    }

    @ParameterizedTest
    @ValueSource(strings = {"transactionId", "receiverAccountNumber", "amount"})
    void missingFieldIsAnInvalidEvent(String field) {
        Map<String, Object> event = new HashMap<>(Map.of(
                "transactionId", "t2", "receiverAccountNumber", newAccount(), "amount", "1.00"));
        event.remove(field);

        assertThatIllegalArgumentException().isThrownBy(() -> consumer.consumeTransactionCompleted(event))
                .withMessageContaining(field);
        assertThatIllegalArgumentException().isThrownBy(() -> consumer.consumeFraudDetected(Map.of()));
    }

    @Test
    void failuresReachTheKafkaErrorHandler() {
        assertThatExceptionOfType(AccountException.class).isThrownBy(() -> consumer.consumeTransactionCompleted(
                Map.of("transactionId", "t3", "receiverAccountNumber", "unknown", "amount", "1.00")));
        assertThatExceptionOfType(AccountException.class).isThrownBy(() -> consumer.consumeFraudDetected(
                Map.of("accountNumber", "unknown")));
        assertThatIllegalArgumentException().isThrownBy(() -> consumer.consumeTransactionCompleted(
                Map.of("transactionId", "t4", "receiverAccountNumber", newAccount(), "amount", "ten")));
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> read(String json) {
        Map<String, Object> config = consumerFactory.getConfigurationProperties();
        Object type = config.get(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG);
        Class<?> deserializerClass = type instanceof Class<?> c ? c : ClassUtils.resolveClassName(type.toString(), null);
        try (Deserializer<?> deserializer = (Deserializer<?>) BeanUtils.instantiateClass(deserializerClass)) {
            deserializer.configure(config, false);
            return (Map<String, Object>) deserializer.deserialize(
                    "topic", new RecordHeaders(), json.getBytes(StandardCharsets.UTF_8));
        }
    }

    private String newAccount() {
        return accountService.createAccount(TestAccounts.request("100.00")).getAccountNumber();
    }
}
