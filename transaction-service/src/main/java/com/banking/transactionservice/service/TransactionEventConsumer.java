package com.banking.transactionservice.service;

import com.banking.transactionservice.entity.Transaction;
import com.banking.transactionservice.entity.TransactionStatus;
import com.banking.transactionservice.repository.TransactionRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.messaging.handler.annotation.Payload;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

@Service
@Slf4j //gave log
@RequiredArgsConstructor

public class TransactionEventConsumer {
    // will come here to when FDS detects fraud && publishes verification required event

    private final TransactionRepository transactionRepository;
    private final RedisTemplate<String, String> redisTemplate;
    private final TransactionService transactionService;
    private static final long OTP_EXPIRY_MINUTE = 5;

    private final KafkaTemplate<String, Object> kafkaTemplate;
    private static final String TRANSACTION_OTP_GENERATED_TOPIC = "transaction.otp.generated";

    /**
     * Consumes verification.required
     * genrate OTP and ask user to verify
     * we are only verifying when the transaction is in processing (or else it is completed or flagged)
     * @param payload
     */
    @KafkaListener(topics = "verification.required")
    public void consumeVerificationRequired(@Payload Map<String, Object> payload) {
        try {
            String transactionId = (String) payload.get("transactionId");
            String accountNumber = (String) payload.get("accountNumber");
            String reason = (String) payload.get("reason");
            log.info("Verification required - transaction :{} reason: {}", transactionId, reason);

            Transaction  transaction = transactionRepository.findById(transactionId).orElseThrow(
                    () -> new RuntimeException("Transaction not found - transactionId: " + transactionId)
            );
            
            //idempotency card - to prevent two time credit to receiver /sender
            if(transaction.getStatus() != TransactionStatus.PROCESSING) {
                log.warn("transaction: {} not processing - skipping", transactionId);
                return;
            }
            // if processing generate 6 digit otp
            String otp = String.format("%06d", (int) (Math.random() * 900000) + 100000);
            
            //store otp in redis -  expire in 5 mins ( stored in redis so that we can compare it with user enters)
            String otpKey = "verification:otp" + transactionId;
            redisTemplate.opsForValue().set(otpKey, otp, OTP_EXPIRY_MINUTE, TimeUnit.MINUTES);
            //update status from processing to pending verification
            transaction.setStatus(TransactionStatus.PENDING_VERIFICATION);
            transactionRepository.save(transaction);
            log.info("OTP generated for transaction: {} expires in {} min", transactionId, OTP_EXPIRY_MINUTE);
            
            //notify user
            //publish generated.otp event to notification service and then it will use vberify orp method from transaction
            Map<String, Object> otpEvent = new HashMap<>();
            otpEvent.put("transactionId", transactionId);
            otpEvent.put("accountNumber", accountNumber);
            otpEvent.put("reason", reason);
            otpEvent.put("otp", otp);
            otpEvent.put("amount", payload.get("amount"));
            
            kafkaTemplate.send(TRANSACTION_OTP_GENERATED_TOPIC, transactionId, otpEvent);
        }
        catch (Exception e) {
            log.error("Error handling verification required: {}", e.getMessage());
        }
    }

    //if no fraud detected -> transaction need to consume  checkClean event from detection service
    @KafkaListener(topics = "fraud.check.clean")
    public void consumeFraudCheckCleanResult(@Payload Map<String, Object> payload) {
        try {
            String transactionId = (String) payload.get("transactionId");
            transactionService.processCleanResult(transactionId);
        }
        catch (Exception e) {
            log.error("Error processing fraud check result: {}", e.getMessage());
        }
    }
}
