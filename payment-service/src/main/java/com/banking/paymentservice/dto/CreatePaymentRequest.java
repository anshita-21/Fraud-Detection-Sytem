package com.banking.paymentservice.dto;

import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.math.BigDecimal;

@Data
@NoArgsConstructor
@AllArgsConstructor
public class CreatePaymentRequest {
    
    @NotBlank(message = "Account no is required")
    @Size(max = 255, message = "Account no is too long")
    private String accountNumber;

    @NotNull(message = "Amount required")
    @Positive(message = "Amount must be positive")
    @Digits(integer = 13, fraction = 2, message = "Amount can have at most 13 digits and 2 decimals")
    private BigDecimal amount;

    @Size(max = 255, message = "Description can have at most 255 characters")
    private String description;
    
}
