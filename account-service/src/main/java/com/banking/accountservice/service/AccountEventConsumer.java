package com.banking.accountservice.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.messaging.handler.annotation.Payload;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.util.Map;

/**
 * Consume transaction completed event & fraud detection event.
 * The sender was already debited by transaction service through the REST endpoint; here we only credit the receiver.
 * All money movement methods are in AccountService.
 *
 * Exceptions are not caught here on purpose: KafkaConfig retries the event and then moves it to a dead-letter topic.
 */
@Service
@Slf4j
@RequiredArgsConstructor

public class AccountEventConsumer {

    private final AccountService accountService;

    /**
     * consume transaction.completed event from kafka
     * credit receiver amount
     * @param payload
     */
    @KafkaListener(topics = "transaction.completed")
    public void consumeTransactionCompleted(
            @Payload Map<String, Object> payload){
        String transactionId = required(payload, "transactionId");
        String receiverAccountNumber = required(payload, "receiverAccountNumber");
        BigDecimal amount = new BigDecimal(required(payload, "amount"));
        log.info("Crediting Account: {} & amount: {}", receiverAccountNumber, amount);
        //kafka can deliver an event twice, the operationId makes sure we credit only once
        accountService.creditBalance(receiverAccountNumber, amount, transactionId + ":credit");
    }

    /**
     * consume fraud.detected event from kafka & block the flagged account
     * @param payload
     */
    @KafkaListener(topics = "fraud.detected")
    public void consumeFraudDetected(@Payload Map<String, Object> payload){
        String accountNumber = required(payload, "accountNumber");
        log.info("Fraud detected: {}", accountNumber);
        accountService.blockAccount(accountNumber);
    }

    private String required(Map<String, Object> payload, String field){
        Object value = payload.get(field);
        if(value == null || value.toString().isBlank()){
            throw new IllegalArgumentException("Event has no " + field);
        }
        return value.toString();
    }
}
