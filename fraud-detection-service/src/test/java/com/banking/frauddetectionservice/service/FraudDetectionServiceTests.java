package com.banking.frauddetectionservice.service;

import com.banking.frauddetectionservice.client.AccountServiceClient;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.kafka.KafkaException;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@SuppressWarnings("unchecked")
class FraudDetectionServiceTests {

    private static final String ACCOUNT = "000000000001";
    private static final String VELOCITY_KEY = "fraud:velocity" + ACCOUNT;
    private static final String AVERAGE_KEY = "fraud:avg_amount" + ACCOUNT;

    private final AccountServiceClient accounts = mock(AccountServiceClient.class);
    private final KafkaTemplate<String, Object> kafka = mock(KafkaTemplate.class);
    private final Map<String, String> redis = new HashMap<>();
    private final ValueOperations<String, String> values = mock(ValueOperations.class);
    private final FraudDetectionService service = new FraudDetectionService(accounts, kafka, redisBackedByMap());

    @BeforeEach
    void setUp() {
        ReflectionTestUtils.setField(service, "maxTransactionsPerMinute", 5);
        ReflectionTestUtils.setField(service, "suspiciousAmountMultiplier", new BigDecimal("5"));
        ReflectionTestUtils.setField(service, "maxBalancePercentage", new BigDecimal("0.90"));
        when(kafka.send(anyString(), anyString(), any())).thenReturn(CompletableFuture.completedFuture(null));
        balanceAfterDebit("1000000");
    }

    // ---------- payload ----------

    @Test
    void cleanTransactionPublishesTheCleanEvent() {
        service.checkTransaction(event("tx-1", "100.50"));

        verify(accounts).getBalance(ACCOUNT);
        verify(kafka).send("fraud.check.clean", "tx-1", Map.of("transactionId", "tx-1", "isFraud", false));
    }

    @Test
    void amountMayBeANumber() {
        service.checkTransaction(event("tx-1", 100.5));
        service.checkTransaction(event("tx-2", 100));

        verify(kafka, times(2)).send(eq("fraud.check.clean"), anyString(), any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"transactionId", "senderAccountNumber", "amount"})
    void missingFieldIsRejected(String field) {
        Map<String, Object> event = event("tx-1", "100");
        event.remove(field);

        assertThatThrownBy(() -> service.checkTransaction(event))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining(field);
        verifyNoInteractions(kafka);
    }

    // ---------- rules, each exactly at and just above its limit ----------

    @Test
    void velocityAllowsFiveAndFlagsTheSixth() {
        for (int i = 1; i <= 5; i++) {
            service.checkTransaction(event("tx-" + i, "100"));
        }
        verify(kafka, times(5)).send(eq("fraud.check.clean"), anyString(), any());

        service.checkTransaction(event("tx-6", "100"));
        assertThat(verificationRequired("tx-6")).isEqualTo(Map.of("transactionId", "tx-6", "accountNumber", ACCOUNT,
                "amount", "100", "reason", "Too many transactions in 60 sec - velocity limit exceeded"));
    }

    @Test
    void amountUpToFiveTimesTheAverageIsNormal() {
        redis.put(AVERAGE_KEY, "100");
        service.checkTransaction(event("tx-1", "500.00"));
        verify(kafka).send(eq("fraud.check.clean"), eq("tx-1"), any());
    }

    @Test
    void amountAboveFiveTimesTheAverageIsSuspicious() {
        redis.put(AVERAGE_KEY, "100");
        service.checkTransaction(event("tx-1", "500.01"));
        assertThat(verificationRequired("tx-1"))
                .containsEntry("amount", "500.01")
                .containsEntry("reason", "Unusual transaction amount - more than 5x of your average");
    }

    @Test
    void reasonShowsTheConfiguredLimits() {
        ReflectionTestUtils.setField(service, "suspiciousAmountMultiplier", new BigDecimal("2.50"));
        redis.put(AVERAGE_KEY, "100");
        service.checkTransaction(event("tx-1", "250.01"));
        assertThat(verificationRequired("tx-1").get("reason").toString()).contains("more than 2.5x");
    }

    @Test
    void ninetyPercentOfTheBalanceBeforeTheDebitIsAllowed() {
        balanceAfterDebit("100.00"); // 1000 before the debit of 900
        service.checkTransaction(event("tx-1", "900.00"));
        verify(kafka).send(eq("fraud.check.clean"), eq("tx-1"), any());
    }

    @Test
    void moreThanNinetyPercentOfTheBalanceBeforeTheDebitIsSuspicious() {
        balanceAfterDebit("99.99"); // 1000 before the debit of 900.01
        service.checkTransaction(event("tx-1", "900.01"));
        assertThat(verificationRequired("tx-1"))
                .containsEntry("reason", "Transaction exceeds 90% of your account balance");
    }

    @Test
    void emptyingTheAccountIsSuspicious() {
        balanceAfterDebit("0.00");
        service.checkTransaction(event("tx-1", "1000"));
        assertThat(verificationRequired("tx-1")).isNotNull();
    }

    // ---------- average ----------

    @Test
    void averageFollowsNormalAmounts() {
        service.checkTransaction(event("tx-1", "100"));
        assertThat(redis).containsEntry(AVERAGE_KEY, "100");
        service.checkTransaction(event("tx-2", "200"));
        assertThat(redis).containsEntry(AVERAGE_KEY, "150.00");
    }

    @Test
    void suspiciousAmountsDoNotChangeTheAverage() {
        redis.put(AVERAGE_KEY, "100");
        service.checkTransaction(event("tx-1", "100000"));
        service.checkTransaction(event("tx-2", "100000"));

        assertThat(redis).containsEntry(AVERAGE_KEY, "100");
        assertThat(verificationRequired("tx-2")).isNotNull();
    }

    // ---------- redelivery and failures ----------

    @Test
    void repeatedCleanEventRepublishesWithoutCountingAgain() {
        service.checkTransaction(event("tx-1", "100"));
        Map<String, String> before = Map.copyOf(redis);
        balanceAfterDebit("0"); // would now be suspicious, but the decision stands

        service.checkTransaction(event("tx-1", "100"));

        assertThat(redis).isEqualTo(before).containsEntry(VELOCITY_KEY, "1");
        verify(kafka, times(2)).send("fraud.check.clean", "tx-1", Map.of("transactionId", "tx-1", "isFraud", false));
        verify(values).set("fraud:decision:tx-1", "CLEAN", Duration.ofHours(24));
    }

    @Test
    void repeatedSuspiciousEventRepublishesTheSameReason() {
        balanceAfterDebit("0");
        service.checkTransaction(event("tx-1", "100"));
        balanceAfterDebit("1000000");
        service.checkTransaction(event("tx-1", "100"));

        ArgumentCaptor<Object> sent = ArgumentCaptor.forClass(Object.class);
        verify(kafka, times(2)).send(eq("verification.required"), eq("tx-1"), sent.capture());
        assertThat(sent.getAllValues().get(1)).isEqualTo(sent.getAllValues().get(0));
        assertThat(redis).containsEntry(VELOCITY_KEY, "1");
    }

    @Test
    void accountServiceFailurePropagatesAndCountsNothing() {
        when(accounts.getBalance(ACCOUNT)).thenThrow(new IllegalStateException("account-service is down"));

        assertThatThrownBy(() -> service.checkTransaction(event("tx-1", "100"))).hasMessageContaining("down");
        assertThat(redis).isEmpty();
        verifyNoInteractions(kafka);
    }

    @Test
    void missingKafkaAckPropagatesAndTheRetryDoesNotCountAgain() {
        when(kafka.send(anyString(), anyString(), any()))
                .thenReturn(CompletableFuture.failedFuture(new KafkaException("no ack")))
                .thenReturn(CompletableFuture.completedFuture(null));

        assertThatThrownBy(() -> service.checkTransaction(event("tx-1", "100"))).hasRootCauseMessage("no ack");
        service.checkTransaction(event("tx-1", "100"));

        assertThat(redis).containsEntry(VELOCITY_KEY, "1");
        verify(kafka, times(2)).send(eq("fraud.check.clean"), eq("tx-1"), any());
    }

    // ---------- helpers ----------

    private Map<String, Object> event(String transactionId, Object amount) {
        Map<String, Object> event = new HashMap<>();
        event.put("transactionId", transactionId);
        event.put("senderAccountNumber", ACCOUNT);
        event.put("receiverAccountNumber", "000000000002");
        event.put("amount", amount);
        event.put("description", "rent");
        return event;
    }

    private void balanceAfterDebit(String balance) {
        when(accounts.getBalance(ACCOUNT)).thenReturn(new BigDecimal(balance));
    }

    private Map<String, Object> verificationRequired(String transactionId) {
        ArgumentCaptor<Object> sent = ArgumentCaptor.forClass(Object.class);
        verify(kafka).send(eq("verification.required"), eq(transactionId), sent.capture());
        return (Map<String, Object>) sent.getValue();
    }

    /** get, set and the increment script work on a map instead of a Redis server. */
    private StringRedisTemplate redisBackedByMap() {
        StringRedisTemplate template = mock(StringRedisTemplate.class);
        when(template.opsForValue()).thenReturn(values);
        when(values.get(any())).thenAnswer(call -> redis.get(call.<String>getArgument(0)));
        doAnswer(call -> redis.put(call.getArgument(0), call.getArgument(1))).when(values).set(anyString(), anyString());
        doAnswer(call -> redis.put(call.getArgument(0), call.getArgument(1)))
                .when(values).set(anyString(), anyString(), any(Duration.class));
        when(template.execute(any(RedisScript.class), any(List.class), eq("60"))).thenAnswer(call ->
                Long.valueOf(redis.merge(call.<List<String>>getArgument(1).get(0), "1",
                        (count, one) -> String.valueOf(Long.parseLong(count) + 1))));
        return template;
    }
}
