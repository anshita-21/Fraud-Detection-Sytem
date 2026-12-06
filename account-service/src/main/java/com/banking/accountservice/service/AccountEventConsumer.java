package com.banking.accountservice.service;

/*
Our transaction service will publish a transaction.initiated event this event will be
consumed by our accountEventConsumer so that it will hit a method to deduct balance(AccountService)
All money movement method will be under account service
*/
/**
 * Consume transaction completed event & fraud detection event
 */

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.messaging.handler.annotation.Payload;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.util.Map;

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
        try{
            String receiverAccount = (String) payload.get("receiverAccount");
            BigDecimal amount = new BigDecimal((String) payload.get("amount"));
            log.info("Crediting Account: {} & amount: {}", receiverAccount, amount);
            accountService.creditBalance(receiverAccount, amount);
        }
        catch (Exception e){
            log.error("Error while processing transaction completed : {}", e.getMessage());
        }
    }

    /**
     * consume fraud.detected event from kafka & block the flagged account
     * @param payload
     */
    @KafkaListener(topics = "fraud.detected")
    public void consumeFraudDetected(@Payload Map<String, Object> payload){
        try{
            String accountNumber = (String) payload.get("accountNumber");
            log.info("Fraud detected: {}", accountNumber);
            accountService.blockAccount(accountNumber);
        }
        catch (Exception e){
            log.error("Error blocking account : {}", e.getMessage());
        }
    }
}
