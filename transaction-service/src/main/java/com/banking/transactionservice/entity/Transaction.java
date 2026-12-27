package com.banking.transactionservice.entity;

import jakarta.persistence.*;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;
import org.hibernate.annotations.CreationTimestamp;

import java.math.BigDecimal;
import java.time.LocalDateTime;

@Entity
@Table(name = "transactions", indexes = @Index(name = "idx_transactions_status", columnList = "status"))
@Data
@AllArgsConstructor
@NoArgsConstructor
public class Transaction {
    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private String id;

    @Column(nullable = false)
    private String senderAccountNumber;

    @Column(nullable = false)
    private String receiverAccountNumber;

    @Column(nullable = false, precision = 15, scale = 2)
    private BigDecimal amount;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private TransactionType type;

    @Enumerated(EnumType.STRING)
    private TransactionStatus status;

    private String description;
    private  String failureReason;
    private String referenceNumber;

    @CreationTimestamp
    private LocalDateTime createdAt;
    private LocalDateTime completedAt;

    //The columns below are nullable: rows created before they existed have no value

    //when the debit was confirmed and the fraud check started
    private LocalDateTime processingAt;
    //after this moment the OTP is no longer accepted and the sender is refunded
    private LocalDateTime verificationExpiresAt;
    //true = the sender must get the money back, but account-service has not confirmed the credit yet
    private Boolean refundPending;
    private LocalDateTime refundedAt;
}
