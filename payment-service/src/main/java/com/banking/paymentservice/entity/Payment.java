package com.banking.paymentservice.entity;

import jakarta.persistence.*;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;
import org.hibernate.annotations.CreationTimestamp;
import org.hibernate.annotations.UpdateTimestamp;

import java.math.BigDecimal;
import java.time.LocalDateTime;

@Entity
@Table(name = "payments")
@Data
@NoArgsConstructor
@AllArgsConstructor
public class Payment {
    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private String id;

    // unique also gives the index that keeps the webhook's row lock to one row
    @Column(unique = true)
    private String razorpayOrderId;
    private String razorpayPaymentId;
    
    @Column(nullable = false)
    private String accountNumber;

    @Column(nullable = false , precision = 15, scale = 2)
    private BigDecimal amount;

    @Column(nullable = false)
    private String currency;
    
    @Enumerated(EnumType.STRING)
    private PaymentStatus status;
    
    
    private String description;
    private String failureReason;

    @CreationTimestamp
    private LocalDateTime createdDate;
    
    @UpdateTimestamp
    private LocalDateTime updatedDate;
    
}
