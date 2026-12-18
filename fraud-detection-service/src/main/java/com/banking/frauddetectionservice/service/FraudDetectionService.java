package com.banking.frauddetectionservice.service;

import com.banking.frauddetectionservice.client.AccountServiceClient;
import com.banking.frauddetectionservice.model.FraudCheckResult;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

@Service
@Slf4j
@RequiredArgsConstructor
public class FraudDetectionService {

    private final AccountServiceClient accountServiceClient;
    private final KafkaTemplate<String, Object> kafkaTemplate;
    private final RedisTemplate<String, Object> redisTemplate;
    
    // all below 3 these config are stored in application.yml file
    @Value(("${fraud.max-transactions-per-minute}"))
    private int maxTransactionsPerMinute;

    @Value("${fraud.suspicious-amount-multiplier}")
    private double suspiciousAmountMultiplier;
    
    @Value("${fraud.max-balance-percentage}")
    private double maxBalancePercentage;
    
    
    
    //create topic variable
    private static final String VERIFICATION_REQUIRED_TOPIC = "verification.required";
    private static final String FRAUD_CHECK_CLEAN_RESULT_TOPIC = "fraud.check.clean";
    
    public void checkTransaction(Map<String, Object> payload) {
        String transactionId = (String) payload.get("transactionId");
        String accountNumber = (String) payload.get("accountNumber");
        BigDecimal amount = new BigDecimal((String) payload.get("amount"));
        
        /* Feign Client
        is used for communication between microservices.
        It allows one microservice to call another microservice's REST API using a
        simple Java interface instead of writing HTTP request code manually. */

        //Fetch real balance from account service( getBAlance()) via fiegn client
        BigDecimal senderBalance = accountServiceClient.getBalance(accountNumber);
        
        log.info("Checking transaction: {} account: {} amount: {} balance: {}" , transactionId, accountNumber, amount, senderBalance);

        FraudCheckResult result = performFraudChecks(accountNumber, amount, senderBalance);
        
        if(result.isFraud()){
            log.info("Suspicious activity detected - account : {}" +
                    "reason : {} - requesting OTP verification",
                    accountNumber, result.getReason());
            
            //we need to publish the event of verification.required
            //this will be consumed by transaction that some verification is required
            //transaction will be verified via a otp
            //so transaction service will consume this event and generate otp
            //transaction service will publish event otp.generated
            //otp.generateed event will be consumed by notification service
            //notification will notify to user via sms/email and call api: verifyOTP (transaction controller)
            Map<String, Object> verificationEvent = new HashMap<>();
            verificationEvent.put("transactionId", transactionId);
            verificationEvent.put("accountNumber", accountNumber);
            verificationEvent.put("amount", amount);
            verificationEvent.put("reason", result.getReason());

            kafkaTemplate.send(VERIFICATION_REQUIRED_TOPIC, transactionId, verificationEvent);

        }else{
            log.info("Transaction is clean");
            
            Map<String, Object> transactionCleanEvent = new HashMap<>();
            transactionCleanEvent.put("transactionId", transactionId);
            transactionCleanEvent.put("isFraud", false);
            transactionCleanEvent.put("reason", null);

            kafkaTemplate.send(FRAUD_CHECK_CLEAN_RESULT_TOPIC, transactionId, transactionCleanEvent);
        }
    }


    private FraudCheckResult performFraudChecks(String accountNumber, BigDecimal amount, BigDecimal senderBalance) {
        // 3 checks pattern will perform fraud detection
        //a. Velocity: sus if 5 transactions are performed within 60 sec
        if(isVelocityExceeded(accountNumber)){
            return new FraudCheckResult(true, "Too many transaction in 60 sec - velocity limit exceeded");
        }
        
        //b. if a transaction is 3x or 5x of this average transaction
        if(isAmountSuspicious(accountNumber, amount)){
            return new FraudCheckResult(true, "Unusual transaction amount - 3x of your avg");
        }

        //c. if the 90% of this balance is being attempted to be withdrawn
        if(senderBalance.compareTo(BigDecimal.ZERO) > 0 && isBalanceCheckFailed(senderBalance, amount)){
            return new FraudCheckResult(true, "transaction exceeds 90 % of your account balance");
            
        }
        
        return new FraudCheckResult(false, null);
        
    }
    
    private Boolean isVelocityExceeded(String accountNumber) {
        //redis is the best way to keep the count
        String key = "fraud:velocity" + accountNumber;
        Long count = redisTemplate.opsForValue().increment(key);
        
        if(count != null && count == 1){
            redisTemplate.expire(key, 60, TimeUnit.SECONDS);
        }
        
        log.info("Velocity check - account: {} count : {}/{}", accountNumber, count, maxTransactionsPerMinute);
        return count != null &&  count > maxTransactionsPerMinute;
    }

    private boolean isAmountSuspicious(String accountNumber, BigDecimal amount) {
        String avgKey = "fraud:avg_amount" + accountNumber;
        String avgStr = redisTemplate.opsForValue().get(avgKey);

        if(avgStr == null){
            redisTemplate.opsForValue().set(avgKey, amount.toString());
            return false;
        }
        
        BigDecimal avgAmount = new BigDecimal(avgStr);
        BigDecimal threshold = avgAmount.multiply(BigDecimal.valueOf(suspiciousAmountMultiplier));

        //update running avg
        BigDecimal newAvg = avgAmount.add(amount).divide(BigDecimal.valueOf(2) , 2 , RoundingMode.HALF_UP);
        
        redisTemplate.opsForValue().set(avgKey, newAvg.toString());
        
        log.info("Amount check -amount :{} threshold: {} suspicious: {}", amount, threshold, amount.compareTo(threshold) > 0);
        return  amount.compareTo(threshold) > 0;
    }

    private boolean isBalanceCheckFailed(BigDecimal senderBalance, BigDecimal amount){
        BigDecimal maxAllowed  = senderBalance.multiply(BigDecimal.valueOf(maxBalancePercentage));
        log.info("Balance check - amount : {} maxAllowed : {} suspicious : {}",amount,maxAllowed, amount.compareTo(maxAllowed) > 0);
        return amount.compareTo(maxAllowed) > 0;
    }
}
