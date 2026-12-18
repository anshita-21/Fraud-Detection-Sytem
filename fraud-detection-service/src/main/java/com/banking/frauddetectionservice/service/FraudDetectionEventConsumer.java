package com.banking.frauddetectionservice.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.messaging.handler.annotation.Payload;
import org.springframework.stereotype.Service;

import java.util.Map;

@Service
@Slf4j
@RequiredArgsConstructor
public class FraudDetectionEventConsumer {
    
    private final FraudDetectionService fraudDetectionService;

    /**
     * Listens tp transaction.initiated topic
     * Every transaction goes through fraud check before completing
     * @param payload
     */
    
    public void consumeTransactionInitiated ( @Payload Map<String, Object> payload){
        log.info("Received transaction initiated event for fraud check: {}", payload.get("transactionId"));
        
        try{
            //this method is responsible to check the payload from @payload object payload received from kakfa 
            fraudDetectionService.checkTransaction(payload);
        }
        catch (Exception e){}
    }
}
