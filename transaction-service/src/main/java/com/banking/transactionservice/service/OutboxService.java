package com.banking.transactionservice.service;

import com.banking.transactionservice.entity.OutboxEvent;
import com.banking.transactionservice.repository.OutboxEventRepository;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.Map;

@Service
@Slf4j
@RequiredArgsConstructor
public class OutboxService {

    private final OutboxEventRepository outboxEventRepository;
    private final EventSender eventSender;
    private final ObjectMapper objectMapper = new ObjectMapper();

    //MANDATORY: fails unless the caller already runs in the database transaction of the status change
    @Transactional(propagation = Propagation.MANDATORY)
    public void add(String topic, String key, Object event) {
        OutboxEvent outboxEvent = new OutboxEvent();
        outboxEvent.setTopic(topic);
        outboxEvent.setMessageKey(key);
        try {
            outboxEvent.setPayload(objectMapper.writeValueAsString(event));
        }
        catch (JsonProcessingException e) {
            throw new IllegalStateException("Cannot write event for " + topic, e);
        }
        outboxEventRepository.save(outboxEvent);
    }

    /**
     * Sends waiting events, oldest first. Stops at the first failure so the order is kept;
     * the next run starts again with the failed event.
     * A crash after sending but before saving publishedAt sends the event twice. That is safe:
     * consumers that change data ignore repeats; at worst an alert is logged twice.
     */
    @Scheduled(fixedDelayString = "${transaction.outbox.interval}")
    public void publishWaitingEvents() {
        for (OutboxEvent event : outboxEventRepository.findTop100ByPublishedAtIsNullOrderById()) {
            try {
                Map<String, Object> payload = objectMapper.readValue(event.getPayload(), new TypeReference<>() {});
                eventSender.sendAndWait(event.getTopic(), event.getMessageKey(), payload);
                event.setPublishedAt(LocalDateTime.now());
                outboxEventRepository.save(event);
                log.info("Published {} - key: {}", event.getTopic(), event.getMessageKey());
            }
            catch (Exception e) {
                log.error("Could not publish outbox event {} ({}), will try again", event.getId(), event.getTopic(), e);
                return;
            }
        }
    }
}
