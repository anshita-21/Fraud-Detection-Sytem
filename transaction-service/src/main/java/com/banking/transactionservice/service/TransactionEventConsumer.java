package com.banking.transactionservice.service;

import com.banking.transactionservice.entity.Transaction;
import com.banking.transactionservice.entity.TransactionStatus;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.messaging.handler.annotation.Payload;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Exceptions are not caught here on purpose: the error handler in KafkaConfig retries the message
 * and finally moves it to the dead-letter topic.
 */
@Service
@Slf4j //gave log
@RequiredArgsConstructor

public class TransactionEventConsumer {
    // will come here to when FDS detects fraud && publishes verification required event

    private final TransactionService transactionService;
    private final TransactionStateService stateService;
    private final OtpService otpService;
    private final EventSender eventSender;

    static final String TRANSACTION_OTP_GENERATED_TOPIC = "transaction.otp.generated";

    /**
     * Consumes verification.required
     * genrate OTP and ask user to verify
     * we are only verifying when the transaction is in processing (or else it is completed or flagged)
     * @param payload
     */
    @KafkaListener(topics = "verification.required")
    public void consumeVerificationRequired(@Payload Map<String, Object> payload) {
        String transactionId = requiredTransactionId(payload);
        String reason = (String) payload.get("reason");
        log.info("Verification required - transaction :{} reason: {}", transactionId, reason);

        Transaction transaction = transactionService.findTransaction(transactionId);
        String otp;
        if(transaction.getStatus() == TransactionStatus.PROCESSING) {
            //store otp in redis first: if we crash before the status changes, this event simply comes again
            otp = otpService.getOrCreate(transactionId);
            //update status from processing to pending verification
            if(!stateService.markPendingVerification(transactionId, LocalDateTime.now().plus(OtpService.OTP_VALIDITY))) {
                return; //timed out or handled in the meantime
            }
        }
        else if(transaction.getStatus() == TransactionStatus.PENDING_VERIFICATION) {
            //delivered again, probably because sending the OTP failed: send the same OTP once more
            otp = otpService.find(transactionId);
        }
        else {
            //idempotency guard - a finished transaction must not be opened again
            log.warn("transaction: {} is {} - skipping", transactionId, transaction.getStatus());
            return;
        }
        if(otp == null) {
            log.warn("OTP of transaction {} already expired - skipping", transactionId);
            return;
        }
        sendOtp(transaction, reason, otp);
    }

    //notify user
    //publish generated.otp event to notification service and then it will use verify otp method from transaction
    //Sent directly and not through the outbox, so that the OTP is never written to MySQL.
    //If it gets lost, the OTP expires and the sender is refunded.
    private void sendOtp(Transaction transaction, String reason, String otp) {
        Map<String, Object> otpEvent = new LinkedHashMap<>();
        otpEvent.put("transactionId", transaction.getId());
        otpEvent.put("accountNumber", transaction.getSenderAccountNumber());
        otpEvent.put("amount", transaction.getAmount().toPlainString());
        otpEvent.put("reason", reason);
        otpEvent.put("otp", otp);
        eventSender.sendAndWait(TRANSACTION_OTP_GENERATED_TOPIC, transaction.getId(), otpEvent);
    }

    //if no fraud detected -> transaction need to consume  checkClean event from detection service
    @KafkaListener(topics = "fraud.check.clean")
    public void consumeFraudCheckCleanResult(@Payload Map<String, Object> payload) {
        transactionService.processCleanResult(requiredTransactionId(payload));
    }

    private String requiredTransactionId(Map<String, Object> payload) {
        if(payload.get("transactionId") instanceof String transactionId && !transactionId.isBlank()) {
            return transactionId;
        }
        throw new IllegalArgumentException("Event has no transactionId");
    }
}
