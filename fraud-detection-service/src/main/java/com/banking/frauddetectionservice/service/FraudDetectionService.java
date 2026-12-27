package com.banking.frauddetectionservice.service;

import com.banking.frauddetectionservice.client.AccountServiceClient;
import com.banking.frauddetectionservice.model.FraudCheckResult;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

@Service
@Slf4j
@RequiredArgsConstructor
public class FraudDetectionService {

    private final AccountServiceClient accountServiceClient;
    private final KafkaTemplate<String, Object> kafkaTemplate;
    private final StringRedisTemplate redisTemplate;

    // all below 3 these config are stored in application.yml file
    @Value("${fraud.max-transactions-per-minute}")
    private int maxTransactionsPerMinute;

    @Value("${fraud.suspicious-amount-multiplier}")
    private BigDecimal suspiciousAmountMultiplier;

    @Value("${fraud.max-balance-percentage}")
    private BigDecimal maxBalancePercentage;

    //create topic variable
    private static final String VERIFICATION_REQUIRED_TOPIC = "verification.required";
    private static final String FRAUD_CHECK_CLEAN_RESULT_TOPIC = "fraud.check.clean";

    private static final int VELOCITY_WINDOW_SECONDS = 60;
    private static final Duration DECISION_TTL = Duration.ofHours(24);
    private static final String CLEAN = "CLEAN";
    private static final String SUSPICIOUS_PREFIX = "SUSPICIOUS:";

    // INCR and EXPIRE in one atomic step, so a counter can never be left without an expiry
    private static final RedisScript<Long> INCREMENT_WITH_EXPIRY = RedisScript.of("""
            local count = redis.call('INCR', KEYS[1])
            if redis.call('TTL', KEYS[1]) < 0 then
                redis.call('EXPIRE', KEYS[1], ARGV[1])
            end
            return count
            """, Long.class);

    public void checkTransaction(Map<String, Object> payload) {
        String transactionId = required(payload, "transactionId");
        String accountNumber = required(payload, "senderAccountNumber");
        BigDecimal amount = new BigDecimal(required(payload, "amount"));

        FraudCheckResult result = decide(transactionId, accountNumber, amount);

        if(result.isFraud()){
            log.info("Suspicious activity detected - account : {} " +
                    "reason : {} - requesting OTP verification",
                    accountNumber, result.getReason());

            //we need to publish the event of verification.required
            //this will be consumed by transaction that some verification is required
            //transaction will be verified via a otp
            //so transaction service will consume this event and generate otp
            //transaction service will publish event transaction.otp.generated
            //transaction.otp.generated event will be consumed by notification service
            //notification will notify to user, who then calls api: verifyOTP (transaction controller)
            Map<String, Object> verificationEvent = new HashMap<>();
            verificationEvent.put("transactionId", transactionId);
            verificationEvent.put("accountNumber", accountNumber);
            verificationEvent.put("amount", amount.toPlainString());
            verificationEvent.put("reason", result.getReason());

            publish(VERIFICATION_REQUIRED_TOPIC, transactionId, verificationEvent);

        }else{
            log.info("Transaction is clean");

            Map<String, Object> transactionCleanEvent = new HashMap<>();
            transactionCleanEvent.put("transactionId", transactionId);
            transactionCleanEvent.put("isFraud", false);

            publish(FRAUD_CHECK_CLEAN_RESULT_TOPIC, transactionId, transactionCleanEvent);
        }
    }

    /**
     * Kafka can deliver the same event twice. The decision is remembered per transaction, so a
     * redelivery publishes the same result again and is not counted twice.
     */
    private FraudCheckResult decide(String transactionId, String accountNumber, BigDecimal amount) {
        String decisionKey = "fraud:decision:" + transactionId;
        String decision = redisTemplate.opsForValue().get(decisionKey);
        if(decision != null){
            log.info("Transaction {} was already checked", transactionId);
            return CLEAN.equals(decision)
                    ? new FraudCheckResult(false, null)
                    : new FraudCheckResult(true, decision.substring(SUSPICIOUS_PREFIX.length()));
        }

        /* Feign Client
        is used for communication between microservices.
        It allows one microservice to call another microservice's REST API using a
        simple Java interface instead of writing HTTP request code manually. */

        //Fetch real balance from account service( getBalance()) via feign client
        //the transfer is already debited at this point, so add it back to get the balance before it
        BigDecimal balanceBeforeDebit = accountServiceClient.getBalance(accountNumber).add(amount);

        log.info("Checking transaction: {} account: {} amount: {} balance before debit: {}" , transactionId, accountNumber, amount, balanceBeforeDebit);

        FraudCheckResult result = performFraudChecks(accountNumber, amount, balanceBeforeDebit);

        redisTemplate.opsForValue().set(decisionKey,
                result.isFraud() ? SUSPICIOUS_PREFIX + result.getReason() : CLEAN, DECISION_TTL);
        if(!result.isFraud()){
            //suspicious amounts must not raise the average, otherwise the next one looks normal
            updateAverage(accountNumber, amount);
        }
        return result;
    }

    private FraudCheckResult performFraudChecks(String accountNumber, BigDecimal amount, BigDecimal balanceBeforeDebit) {
        // 3 checks pattern will perform fraud detection
        //a. Velocity: sus if more than the allowed transactions (5) are performed within 60 sec
        if(isVelocityExceeded(accountNumber)){
            return new FraudCheckResult(true, "Too many transactions in " + VELOCITY_WINDOW_SECONDS + " sec - velocity limit exceeded");
        }

        //b. if a transaction is more than 5x (configured multiplier) of the average transaction
        if(isAmountSuspicious(accountNumber, amount)){
            return new FraudCheckResult(true, "Unusual transaction amount - more than " + plain(suspiciousAmountMultiplier) + "x of your average");
        }

        //c. if more than 90% (configured) of the balance is being attempted to be withdrawn
        if(isBalanceCheckFailed(balanceBeforeDebit, amount)){
            return new FraudCheckResult(true, "Transaction exceeds " + plain(maxBalancePercentage.movePointRight(2)) + "% of your account balance");
        }

        return new FraudCheckResult(false, null);
    }

    private boolean isVelocityExceeded(String accountNumber) {
        //redis is the best way to keep the count
        String key = "fraud:velocity" + accountNumber;
        Long count = redisTemplate.execute(INCREMENT_WITH_EXPIRY, List.of(key), String.valueOf(VELOCITY_WINDOW_SECONDS));

        log.info("Velocity check - account: {} count : {}/{}", accountNumber, count, maxTransactionsPerMinute);
        return count != null && count > maxTransactionsPerMinute;
    }

    private boolean isAmountSuspicious(String accountNumber, BigDecimal amount) {
        String avgValue = redisTemplate.opsForValue().get(averageKey(accountNumber));
        if(avgValue == null){
            return false;
        }

        BigDecimal threshold = new BigDecimal(avgValue).multiply(suspiciousAmountMultiplier);
        log.info("Amount check -amount :{} threshold: {} suspicious: {}", amount, threshold, amount.compareTo(threshold) > 0);
        return amount.compareTo(threshold) > 0;
    }

    private void updateAverage(String accountNumber, BigDecimal amount) {
        String avgKey = averageKey(accountNumber);
        String avgValue = redisTemplate.opsForValue().get(avgKey);

        BigDecimal newAvg = avgValue == null
                ? amount
                : new BigDecimal(avgValue).add(amount).divide(BigDecimal.valueOf(2), 2, RoundingMode.HALF_UP);
        redisTemplate.opsForValue().set(avgKey, newAvg.toPlainString());
    }

    private String averageKey(String accountNumber) {
        return "fraud:avg_amount" + accountNumber;
    }

    private boolean isBalanceCheckFailed(BigDecimal balanceBeforeDebit, BigDecimal amount){
        BigDecimal maxAllowed  = balanceBeforeDebit.multiply(maxBalancePercentage);
        log.info("Balance check - amount : {} maxAllowed : {} suspicious : {}",amount,maxAllowed, amount.compareTo(maxAllowed) > 0);
        return amount.compareTo(maxAllowed) > 0;
    }

    //wait for the kafka ack: a failed send must fail the listener, so that the event is retried
    private void publish(String topic, String transactionId, Map<String, Object> event) {
        kafkaTemplate.send(topic, transactionId, event).orTimeout(30, TimeUnit.SECONDS).join();
    }

    private static String required(Map<String, Object> payload, String field) {
        Object value = payload.get(field);
        if(value == null || value.toString().isBlank()){
            throw new IllegalArgumentException("transaction.initiated event has no " + field);
        }
        return value.toString();
    }

    private static String plain(BigDecimal value) {
        return value.stripTrailingZeros().toPlainString();
    }
}
