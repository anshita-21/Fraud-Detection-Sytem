package com.banking.transactionservice;

import com.banking.transactionservice.client.AccountServiceClient;
import com.banking.transactionservice.entity.OutboxEvent;
import com.banking.transactionservice.entity.Transaction;
import com.banking.transactionservice.entity.TransactionStatus;
import com.banking.transactionservice.exception.ApiException;
import com.banking.transactionservice.repository.OutboxEventRepository;
import com.banking.transactionservice.repository.TransactionRepository;
import com.banking.transactionservice.service.OutboxService;
import com.banking.transactionservice.service.TransactionEventConsumer;
import com.banking.transactionservice.service.TransactionRecoveryJob;
import com.banking.transactionservice.service.TransactionService;
import com.banking.transactionservice.service.TransactionStateService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;

import static com.banking.transactionservice.FakeAccounts.Failure.*;
import static com.banking.transactionservice.entity.TransactionStatus.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

//The whole service with a real (H2) database; account-service, Kafka and Redis are replaced
@SpringBootTest
@AutoConfigureMockMvc
class TransactionSagaTests {

    private static final String SENDER = "000000000001";
    private static final String RECEIVER = "000000000002";
    private static final String BLOCKED = "000000000003";

    @Autowired MockMvc mockMvc;
    @Autowired TransactionService transactionService;
    @Autowired TransactionStateService stateService;
    @Autowired TransactionEventConsumer consumer;
    @Autowired TransactionRecoveryJob recoveryJob;
    @Autowired OutboxService outboxService;
    @Autowired TransactionRepository transactions;
    @Autowired OutboxEventRepository outbox;
    @Autowired JdbcTemplate jdbc;

    @MockitoBean AccountServiceClient accountServiceClient;
    @MockitoBean KafkaTemplate<String, Object> kafkaTemplate;
    @MockitoBean StringRedisTemplate redisTemplate;

    private final ObjectMapper json = new ObjectMapper();
    private final Map<String, String> redis = new ConcurrentHashMap<>();
    private FakeAccounts accounts;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        outbox.deleteAll();
        transactions.deleteAll();
        redis.clear();

        accounts = new FakeAccounts();
        accounts.open(SENDER, "1000.00", "ACTIVE");
        accounts.open(RECEIVER, "0.00", "ACTIVE");
        accounts.open(BLOCKED, "0.00", "BLOCKED");
        when(accountServiceClient.getAccount(any())).thenAnswer(i -> accounts.getAccount(i.getArgument(0)));
        when(accountServiceClient.deductAccount(any(), any(), any()))
                .thenAnswer(i -> accounts.deductAccount(i.getArgument(0), i.getArgument(1), i.getArgument(2)));
        when(accountServiceClient.creditBalance(any(), any(), any()))
                .thenAnswer(i -> accounts.creditBalance(i.getArgument(0), i.getArgument(1), i.getArgument(2)));

        ValueOperations<String, String> values = mock(ValueOperations.class);
        when(redisTemplate.opsForValue()).thenReturn(values);
        when(values.get(any())).thenAnswer(i -> redis.get((String) i.getArgument(0)));
        when(values.setIfAbsent(any(), any(), any(Duration.class)))
                .thenAnswer(i -> redis.putIfAbsent(i.getArgument(0), i.getArgument(1)) == null);
        when(redisTemplate.delete(anyString())).thenAnswer(i -> redis.remove((String) i.getArgument(0)) != null);

        when(kafkaTemplate.send(any(), any(), any())).thenReturn(CompletableFuture.completedFuture(null));
    }

    // ---------- transfer ----------

    @Test
    void transferDebitsSenderAndStartsFraudCheck() throws Exception {
        postTransfer(SENDER, RECEIVER, "100.5").andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("PROCESSING"))
                .andExpect(jsonPath("$.amount").value(100.5))
                .andExpect(jsonPath("$.referenceNumber").isNotEmpty())
                .andExpect(jsonPath("$.refundPending").isEmpty());

        Transaction transaction = onlyTransaction();
        assertThat(accounts.balance(SENDER)).isEqualByComparingTo("899.50");
        assertThat(accounts.operations()).containsExactly(transaction.getId() + ":debit");
        assertThat(onlyEvent("transaction.initiated")).isEqualTo(json.readTree("""
                {"transactionId":"%s","senderAccountNumber":"%s","receiverAccountNumber":"%s",
                 "amount":"100.50","description":"rent"}""".formatted(transaction.getId(), SENDER, RECEIVER)));
    }

    @Test
    void sameAccountIsRejectedBeforeAnythingHappens() throws Exception {
        expectProblem(postTransfer(SENDER, SENDER, "1"), 400, "SAME_ACCOUNT");
        assertNothingHappened();
    }

    @Test
    void receiverMustExistAndBeActive() throws Exception {
        expectProblem(postTransfer(SENDER, "999999999999", "1"), 404, "RECEIVER_NOT_FOUND");
        expectProblem(postTransfer(SENDER, BLOCKED, "1"), 409, "RECEIVER_NOT_ACTIVE");
        assertNothingHappened();
    }

    @Test
    void accountServiceDownBeforeSavingIs503() throws Exception {
        accounts.down = true;
        expectProblem(postTransfer(SENDER, RECEIVER, "1"), 503, "ACCOUNT_SERVICE_UNAVAILABLE");
        assertNothingHappened();
    }

    @Test
    void refusedDebitIsFailedAndPassesOnTheReason() throws Exception {
        ResultActions result = postTransfer(SENDER, RECEIVER, "1000.01");

        Transaction transaction = onlyTransaction();
        expectProblem(result, 422, "INSUFFICIENT_BALANCE")
                .andExpect(jsonPath("$.detail").value("Not enough money"))
                .andExpect(jsonPath("$.transactionId").value(transaction.getId()));
        assertThat(transaction.getStatus()).isEqualTo(FAILED);
        assertThat(transaction.getFailureReason()).isEqualTo("Not enough money");
        assertThat(transaction.getRefundPending()).isNull();
        assertThat(outbox.findAll()).isEmpty();
        assertThat(accounts.balance(SENDER)).isEqualByComparingTo("1000");
    }

    @Test
    void unknownDebitStaysPendingAndIsRepeatedWithSameOperationId() throws Exception {
        accounts.debitFailure = AFTER_CHANGE; //debited, but the answer got lost
        postTransfer(SENDER, RECEIVER, "100").andExpect(status().isAccepted())
                .andExpect(jsonPath("$.status").value("PENDING"));
        String id = onlyTransaction().getId();
        accounts.debitFailure = NONE;

        recoveryJob.recover(); //too young
        assertThat(statusOf(id)).isEqualTo(PENDING);

        makeOlder(id, "created_at", 3);
        recoveryJob.recover();
        recoveryJob.recover();

        assertThat(statusOf(id)).isEqualTo(PROCESSING);
        assertThat(accounts.balance(SENDER)).isEqualByComparingTo("900");
        verify(accountServiceClient, times(2)).deductAccount(SENDER, new BigDecimal("100.00"), id + ":debit");
        assertThat(events("transaction.initiated")).hasSize(1);
    }

    @Test
    void recoveryMarksDebitFailedWhenItIsRefusedLater() throws Exception {
        accounts.debitFailure = BEFORE_CHANGE;
        postTransfer(SENDER, RECEIVER, "100").andExpect(status().isAccepted());
        accounts.debitFailure = NONE;
        accounts.open(SENDER, "50.00", "ACTIVE");
        String id = onlyTransaction().getId();
        makeOlder(id, "created_at", 3);

        recoveryJob.recover();

        assertThat(statusOf(id)).isEqualTo(FAILED);
        assertThat(accounts.balance(SENDER)).isEqualByComparingTo("50");
    }

    @Test
    void debitThatSucceedsAfterAParallelRefusalIsGivenBack() {
        Transaction pending = pendingTransaction();
        stateService.markFailed(pending.getId(), "refused by the other attempt");

        transactionService.debitSender(pending);

        assertRefunded(pending.getId());
    }

    // ---------- clean result ----------

    @Test
    void cleanResultCompletesOnceEvenWhenDelivered3Times() throws Exception {
        String id = processingTransaction();
        for (int i = 0; i < 3; i++) {
            consumer.consumeFraudCheckCleanResult(Map.of("transactionId", id, "isFraud", false));
        }
        assertCompletedOnce(id);
        assertThat(transactions.findById(id).orElseThrow().getCompletedAt()).isNotNull();
        assertThat(onlyEvent("transaction.completed")).isEqualTo(json.readTree("""
                {"transactionId":"%s","senderAccountNumber":"%s","receiverAccountNumber":"%s",
                 "amount":"100.00","description":"rent"}""".formatted(id, SENDER, RECEIVER)));
    }

    @Test
    void lateCleanResultAfterTimeoutChangesNothing() {
        String id = processingTransaction();
        makeOlder(id, "processing_at", 11);
        recoveryJob.recover();
        assertRefunded(id);
        assertThat(transactions.findById(id).orElseThrow().getFailureReason()).contains("Fraud check timed out");

        consumer.consumeFraudCheckCleanResult(Map.of("transactionId", id));
        consumer.consumeVerificationRequired(verificationRequired(id));

        assertRefunded(id);
        assertThat(redis).isEmpty();
    }

    @Test
    void oldRowsWithoutTheNewColumnsAreRecoveredToo() {
        String processing = processingTransaction();
        String verifying = waitingForOtp();
        jdbc.update("update transactions set processing_at = null, verification_expires_at = null");
        recoveryJob.recover();
        assertThat(statusOf(processing)).isEqualTo(PROCESSING);
        assertThat(statusOf(verifying)).isEqualTo(PENDING_VERIFICATION);

        makeOlder(processing, "created_at", 11);
        makeOlder(verifying, "created_at", 11);
        recoveryJob.recover();
        assertRefunded(processing);
        assertRefunded(verifying);
    }

    // ---------- verification ----------

    @Test
    void verificationRequiredSendsOtpWithoutStoringItInTheDatabase() {
        String id = processingTransaction();
        consumer.consumeVerificationRequired(verificationRequired(id));

        Transaction transaction = transactions.findById(id).orElseThrow();
        assertThat(transaction.getStatus()).isEqualTo(PENDING_VERIFICATION);
        assertThat(transaction.getVerificationExpiresAt()).isAfter(LocalDateTime.now().plusMinutes(4));
        String otp = redis.get("verification:otp" + id);
        assertThat(otp).matches("\\d{6}");
        verify(kafkaTemplate).send("transaction.otp.generated", id, Map.of(
                "transactionId", id, "accountNumber", SENDER, "amount", "100.00", "reason", "too fast", "otp", otp));
        assertThat(outbox.findAll()).noneMatch(event -> event.getTopic().contains("otp"));
    }

    @Test
    void failedOtpMessageIsThrownAndTheRetrySendsTheSameOtp() {
        String id = processingTransaction();
        when(kafkaTemplate.send(eq("transaction.otp.generated"), any(), any()))
                .thenReturn(CompletableFuture.failedFuture(new RuntimeException("kafka down")))
                .thenReturn(CompletableFuture.completedFuture(null));

        assertThatThrownBy(() -> consumer.consumeVerificationRequired(verificationRequired(id)))
                .isInstanceOf(IllegalStateException.class);
        String otp = redis.get("verification:otp" + id);
        consumer.consumeVerificationRequired(verificationRequired(id));

        verify(kafkaTemplate, times(2)).send(eq("transaction.otp.generated"), eq(id),
                argThat(event -> ((Map<?, ?>) event).get("otp").equals(otp)));
        assertThat(redis).containsEntry("verification:otp" + id, otp);
    }

    @Test
    void correctOtpCompletes() throws Exception {
        String id = waitingForOtp();
        verifyOtp(id, otpOf(id)).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("COMPLETED"));
        assertCompletedOnce(id);
        assertThat(redis).isEmpty();
    }

    @Test
    void wrongOtpBlocksAndRefunds() throws Exception {
        String id = waitingForOtp();
        String correctOtp = otpOf(id);
        verifyOtp(id, wrongOtp(id)).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("FLAGGED"))
                .andExpect(jsonPath("$.refundPending").value(false))
                .andExpect(jsonPath("$.refundedAt").isNotEmpty());

        assertRefunded(id);
        String reason = transactions.findById(id).orElseThrow().getFailureReason();
        assertThat(onlyEvent("fraud.detected")).isEqualTo(json.valueToTree(
                Map.of("transactionId", id, "accountNumber", SENDER, "reason", reason)));
        assertThat(onlyEvent("transaction.refunded")).isEqualTo(json.valueToTree(
                Map.of("transactionId", id, "senderAccountNumber", SENDER, "amount", "100.00", "reason", reason)));

        //there is no second attempt
        expectProblem(verifyOtp(id, correctOtp), 409, "INVALID_STATE");
        assertRefunded(id);
    }

    @Test
    void missingOtpRefundsWithoutBlocking() throws Exception {
        String id = waitingForOtp();
        redis.clear();
        verifyOtp(id, "123456").andExpect(status().isOk()).andExpect(jsonPath("$.status").value("FLAGGED"));
        assertRefunded(id);
        assertThat(events("fraud.detected")).isEmpty();
    }

    @Test
    void malformedOtpDoesNotUseUpTheAttempt() throws Exception {
        String id = waitingForOtp();
        for (String otp : List.of("", "12345", "1234567", "12a456")) {
            expectProblem(verifyOtp(id, otp), 400, "VALIDATION_FAILED")
                    .andExpect(jsonPath("$.errors.otp").value("OTP must be exactly 6 digits"));
        }
        expectProblem(mockMvc.perform(post("/api/v1/transactions/{id}/verify", id)), 400, "VALIDATION_FAILED");
        verifyOtp(id, otpOf(id)).andExpect(jsonPath("$.status").value("COMPLETED"));
    }

    @Test
    void verifyOnFinishedOrProcessingTransferMovesNoMoney() throws Exception {
        String id = processingTransaction();
        expectProblem(verifyOtp(id, "123456"), 409, "INVALID_STATE");
        consumer.consumeFraudCheckCleanResult(Map.of("transactionId", id));
        expectProblem(verifyOtp(id, "123456"), 409, "INVALID_STATE");
        assertCompletedOnce(id);
    }

    @Test
    void redisDownDuringVerifyKeepsTheAttempt() throws Exception {
        String id = waitingForOtp();
        when(redisTemplate.opsForValue()).thenThrow(new RedisConnectionFailureException("down"));
        expectProblem(verifyOtp(id, "123456"), 503, "SERVICE_UNAVAILABLE");
        assertThat(statusOf(id)).isEqualTo(PENDING_VERIFICATION);
    }

    @Test
    void expiredVerificationIsRefundedByTheRecoveryJob() {
        String id = waitingForOtp();
        recoveryJob.recover();
        assertThat(statusOf(id)).isEqualTo(PENDING_VERIFICATION);

        makeOlder(id, "verification_expires_at", 6);
        recoveryJob.recover();
        assertRefunded(id);
        assertThat(events("fraud.detected")).isEmpty();
    }

    // ---------- concurrency ----------

    @RepeatedTest(10)
    void concurrentCorrectOtpCompletesOnce() throws Exception {
        String id = waitingForOtp();
        String otp = otpOf(id);
        AtomicInteger succeeded = new AtomicInteger();
        AtomicInteger rejected = new AtomicInteger();
        Runnable verify = () -> {
            try {
                transactionService.verifyOTP(id, otp);
                succeeded.incrementAndGet();
            }
            catch (ApiException e) {
                assertThat(e.getCode()).isEqualTo("INVALID_STATE");
                rejected.incrementAndGet();
            }
        };
        runTogether(verify, verify, verify, verify);
        assertThat(succeeded).hasValue(1);
        assertThat(rejected).hasValue(3);
        assertCompletedOnce(id);
    }

    @RepeatedTest(10)
    void correctOtpAndExpiryAtTheSameTimeHaveOneOutcome() throws Exception {
        String id = waitingForOtp();
        String otp = otpOf(id);
        makeOlder(id, "verification_expires_at", 6);
        runTogether(() -> ignoringInvalidState(() -> transactionService.verifyOTP(id, otp)), recoveryJob::recover);
        assertOneOutcome(id);
    }

    @RepeatedTest(10)
    void cleanResultAndTimeoutAtTheSameTimeHaveOneOutcome() throws Exception {
        String id = processingTransaction();
        makeOlder(id, "processing_at", 11);
        runTogether(() -> transactionService.processCleanResult(id), recoveryJob::recover);
        assertOneOutcome(id);
    }

    @RepeatedTest(10)
    void liveDebitAndRecoveryAtTheSameTimeDebitOnce() throws Exception {
        Transaction pending = pendingTransaction();
        makeOlder(pending.getId(), "created_at", 3);
        runTogether(() -> transactionService.debitSender(pending), recoveryJob::recover);
        assertThat(statusOf(pending.getId())).isEqualTo(PROCESSING);
        assertThat(accounts.balance(SENDER)).isEqualByComparingTo("900");
        assertThat(events("transaction.initiated")).hasSize(1);
    }

    // ---------- refund ----------

    @Test
    void failedRefundIsShownAsPendingAndRetried() throws Exception {
        String id = waitingForOtp();
        accounts.creditFailure = BEFORE_CHANGE;
        verifyOtp(id, wrongOtp(id)).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("FLAGGED"))
                .andExpect(jsonPath("$.refundPending").value(true))
                .andExpect(jsonPath("$.refundedAt").isEmpty())
                .andExpect(jsonPath("$.failureReason").value(org.hamcrest.Matchers.not(
                        org.hamcrest.Matchers.containsStringIgnoringCase("refund"))));
        assertThat(events("transaction.refunded")).isEmpty();
        assertThat(events("fraud.detected")).hasSize(1);

        accounts.creditFailure = AFTER_CHANGE; //credited, but we crash or time out before saving it
        recoveryJob.recover();
        assertThat(transactions.findById(id).orElseThrow().getRefundPending()).isTrue();

        accounts.creditFailure = NONE;
        recoveryJob.recover();
        recoveryJob.recover();
        assertRefunded(id);
    }

    @Test
    void oneFailingRowDoesNotStopTheOthers() {
        String first = processingTransaction();
        String second = processingTransaction();
        makeOlder(first, "processing_at", 11);
        makeOlder(second, "processing_at", 11);
        doThrow(new IllegalStateException("broken")).when(accountServiceClient)
                .creditBalance(any(), any(), eq(first + ":refund"));

        recoveryJob.recover();

        assertThat(transactions.findById(first).orElseThrow().getRefundPending()).isTrue();
        assertThat(transactions.findById(second).orElseThrow().getRefundPending()).isFalse();
    }

    // ---------- outbox ----------

    @Test
    void outboxPublishesInOrderAndOnlyOnce() {
        String id = processingTransaction();
        consumer.consumeFraudCheckCleanResult(Map.of("transactionId", id));

        outboxService.publishWaitingEvents();
        outboxService.publishWaitingEvents();

        var inOrder = inOrder(kafkaTemplate);
        Map<String, String> payload = Map.of("transactionId", id, "senderAccountNumber", SENDER,
                "receiverAccountNumber", RECEIVER, "amount", "100.00", "description", "rent");
        inOrder.verify(kafkaTemplate).send("transaction.initiated", id, payload);
        inOrder.verify(kafkaTemplate).send("transaction.completed", id, payload);
        verify(kafkaTemplate, times(2)).send(any(), any(), any());
        assertThat(outbox.findAll()).allMatch(event -> event.getPublishedAt() != null);
    }

    @Test
    void outboxStopsAtAFailureAndContinuesThereNextTime() {
        String id = processingTransaction();
        consumer.consumeFraudCheckCleanResult(Map.of("transactionId", id));
        when(kafkaTemplate.send(eq("transaction.initiated"), any(), any()))
                .thenReturn(CompletableFuture.failedFuture(new RuntimeException("kafka down")))
                .thenReturn(CompletableFuture.completedFuture(null));

        outboxService.publishWaitingEvents();
        verify(kafkaTemplate, never()).send(eq("transaction.completed"), any(), any());
        assertThat(outbox.findAll()).allMatch(event -> event.getPublishedAt() == null);

        outboxService.publishWaitingEvents();
        verify(kafkaTemplate).send(eq("transaction.completed"), any(), any());
        assertThat(outbox.findAll()).allMatch(event -> event.getPublishedAt() != null);
    }

    // ---------- listeners and errors ----------

    @Test
    void listenersDoNotSwallowExceptions() {
        assertThatThrownBy(() -> consumer.consumeFraudCheckCleanResult(Map.of()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> consumer.consumeVerificationRequired(Map.of("transactionId", " ")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> consumer.consumeFraudCheckCleanResult(Map.of("transactionId", "unknown")))
                .isInstanceOf(ApiException.class);

        String id = processingTransaction();
        when(redisTemplate.opsForValue()).thenThrow(new RedisConnectionFailureException("down"));
        assertThatThrownBy(() -> consumer.consumeVerificationRequired(verificationRequired(id)))
                .isInstanceOf(RedisConnectionFailureException.class);
        assertThat(statusOf(id)).isEqualTo(PROCESSING); //so the retry can start again
    }

    @Test
    void invalidRequestsExplainTheFields() throws Exception {
        expectProblem(postTransfer("", RECEIVER, "10.005"), 400, "VALIDATION_FAILED")
                .andExpect(jsonPath("$.errors.senderAccountNumber").value("Sender account number is required"))
                .andExpect(jsonPath("$.errors.amount").value("Amount can have at most 13 digits and 2 decimals"));
        expectProblem(postTransfer(SENDER, RECEIVER, "-1"), 400, "VALIDATION_FAILED")
                .andExpect(jsonPath("$.errors.amount").value("Amount must be positive"));
        expectProblem(mockMvc.perform(post("/api/v1/transactions/transfer")
                .contentType(MediaType.APPLICATION_JSON).content("{")), 400, "VALIDATION_FAILED");
        assertNothingHappened();
    }

    @Test
    void readingTransactions() throws Exception {
        String id = processingTransaction();
        mockMvc.perform(get("/api/v1/transactions/{id}", id)).andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(id));
        mockMvc.perform(get("/api/v1/transactions/account/{n}", SENDER)).andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1));
        expectProblem(mockMvc.perform(get("/api/v1/transactions/unknown")), 404, "TRANSACTION_NOT_FOUND");
        expectProblem(verifyOtp("unknown", "123456"), 404, "TRANSACTION_NOT_FOUND");
    }

    // ---------- helpers ----------

    private ResultActions postTransfer(String sender, String receiver, String amount) throws Exception {
        return mockMvc.perform(post("/api/v1/transactions/transfer").contentType(MediaType.APPLICATION_JSON).content("""
                {"senderAccountNumber":"%s","receiverAccountNumber":"%s","amount":%s,"description":"rent"}"""
                .formatted(sender, receiver, amount)));
    }

    private ResultActions verifyOtp(String id, String otp) throws Exception {
        return mockMvc.perform(post("/api/v1/transactions/{id}/verify", id).param("otp", otp));
    }

    private ResultActions expectProblem(ResultActions result, int status, String code) throws Exception {
        return result.andExpect(status().is(status))
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value(code))
                .andExpect(jsonPath("$.detail").isNotEmpty());
    }

    private Transaction pendingTransaction() {
        return stateService.createPending(new com.banking.transactionservice.dto.TransferRequest(
                SENDER, RECEIVER, new BigDecimal("100"), "rent"));
    }

    private String processingTransaction() {
        Transaction pending = pendingTransaction();
        transactionService.debitSender(pending);
        return pending.getId();
    }

    private String waitingForOtp() {
        String id = processingTransaction();
        consumer.consumeVerificationRequired(verificationRequired(id));
        return id;
    }

    private Map<String, Object> verificationRequired(String id) {
        return Map.of("transactionId", id, "accountNumber", SENDER, "amount", "100.00", "reason", "too fast");
    }

    private String otpOf(String id) {
        return redis.get("verification:otp" + id);
    }

    private String wrongOtp(String id) {
        return otpOf(id).equals("000000") ? "000001" : "000000";
    }

    private TransactionStatus statusOf(String id) {
        return transactions.findById(id).orElseThrow().getStatus();
    }

    private Transaction onlyTransaction() {
        assertThat(transactions.findAll()).hasSize(1);
        return transactions.findAll().get(0);
    }

    private void makeOlder(String id, String column, int minutes) {
        jdbc.update("update transactions set " + column + " = ? where id = ?", LocalDateTime.now().minusMinutes(minutes), id);
    }

    private List<OutboxEvent> events(String topic) {
        return outbox.findAll().stream().filter(event -> event.getTopic().equals(topic)).toList();
    }

    private JsonNode onlyEvent(String topic) throws Exception {
        assertThat(events(topic)).hasSize(1);
        return json.readTree(events(topic).get(0).getPayload());
    }

    private void assertNothingHappened() {
        assertThat(transactions.findAll()).isEmpty();
        assertThat(outbox.findAll()).isEmpty();
        assertThat(accounts.operations()).isEmpty();
    }

    private void assertCompletedOnce(String id) {
        assertThat(statusOf(id)).isEqualTo(COMPLETED);
        assertThat(accounts.operations()).contains(id + ":debit").doesNotContain(id + ":refund");
        assertThat(eventsOf("transaction.completed", id)).isEqualTo(1);
        assertThat(eventsOf("transaction.refunded", id)).isZero();
    }

    private void assertRefunded(String id) {
        Transaction transaction = transactions.findById(id).orElseThrow();
        assertThat(transaction.getStatus()).isEqualTo(FLAGGED);
        assertThat(transaction.getRefundPending()).isFalse();
        assertThat(transaction.getRefundedAt()).isNotNull();
        assertThat(accounts.balance(SENDER)).isEqualByComparingTo("1000");
        assertThat(eventsOf("transaction.refunded", id)).isEqualTo(1);
        assertThat(eventsOf("transaction.completed", id)).isZero();
    }

    private long eventsOf(String topic, String id) {
        return events(topic).stream().filter(event -> event.getPayload().contains(id)).count();
    }

    private void assertOneOutcome(String id) {
        if (statusOf(id) == COMPLETED) {
            assertCompletedOnce(id);
        }
        else {
            assertRefunded(id);
        }
    }

    private void ignoringInvalidState(Runnable action) {
        try {
            action.run();
        }
        catch (ApiException e) {
            assertThat(e.getCode()).isEqualTo("INVALID_STATE");
        }
    }

    //starts all actions at the same moment and passes on their exceptions
    private void runTogether(Runnable... actions) throws Exception {
        CountDownLatch start = new CountDownLatch(1);
        List<CompletableFuture<Void>> running = java.util.Arrays.stream(actions)
                .map(action -> CompletableFuture.runAsync(() -> {
                    try {
                        start.await();
                    }
                    catch (InterruptedException e) {
                        throw new IllegalStateException(e);
                    }
                    action.run();
                }, command -> new Thread(command).start())).toList();
        start.countDown();
        for (CompletableFuture<Void> action : running) {
            action.get(30, java.util.concurrent.TimeUnit.SECONDS);
        }
    }
}
