package com.banking.transactionservice.entity;

import jakarta.persistence.*;
import lombok.Data;
import lombok.NoArgsConstructor;
import org.hibernate.annotations.CreationTimestamp;

import java.time.LocalDateTime;

/**
 * A Kafka message waiting to be sent. It is saved in the same database transaction as the status
 * change it announces, so either both exist or neither does. OutboxService sends it afterwards.
 */
@Entity
@Table(name = "outbox_events", indexes = @Index(name = "idx_outbox_unpublished", columnList = "publishedAt, id"))
@Data
@NoArgsConstructor
public class OutboxEvent {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id; //counts up, so it is also the sending order

    @Column(nullable = false)
    private String topic;

    @Column(nullable = false)
    private String messageKey;

    @Column(nullable = false, length = 4000)
    private String payload; //JSON

    @CreationTimestamp
    private LocalDateTime createdAt;
    private LocalDateTime publishedAt; //null = not sent yet
}
