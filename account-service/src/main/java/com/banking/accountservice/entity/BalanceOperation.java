package com.banking.accountservice.entity;

import jakarta.persistence.*;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;
import org.hibernate.annotations.CreationTimestamp;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * One row per debit or credit, saved in the same DB transaction as the new balance.
 * The unique operationId is what makes a repeated request or kafka event harmless.
 */
@Entity
@Table(name = "balance_operations",
        uniqueConstraints = @UniqueConstraint(name = "uk_balance_operations_operation_id", columnNames = "operationId"),
        indexes = @Index(name = "idx_balance_operations_account_created", columnList = "accountNumber, createdAt"))
@Data
@NoArgsConstructor
@AllArgsConstructor
public class BalanceOperation {
    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private String id;

    @Column( nullable = false, length = 100)
    private String operationId;

    @Column( nullable = false)
    private String accountNumber;

    @Enumerated(EnumType.STRING)
    @Column( nullable = false)
    private OperationType type;

    @Column( nullable = false, precision = 15, scale = 2)
    private BigDecimal amount;

    @CreationTimestamp
    @Column( nullable = false)
    private LocalDateTime createdAt;
}
