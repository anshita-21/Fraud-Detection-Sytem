package com.banking.transactionservice.service;

import lombok.RequiredArgsConstructor;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Component;

import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

@Component
@RequiredArgsConstructor
public class EventSender {

    private static final long ACK_TIMEOUT_SECONDS = 15;

    private final KafkaTemplate<String, Object> kafkaTemplate;

    //send() alone returns before Kafka has the message, so wait for the answer. Throws if it was not stored.
    public void sendAndWait(String topic, String key, Object event) {
        try {
            kafkaTemplate.send(topic, key, event).get(ACK_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        }
        catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while sending to " + topic, e);
        }
        catch (ExecutionException | TimeoutException e) {
            throw new IllegalStateException("Kafka did not confirm the message for " + topic, e);
        }
    }
}
