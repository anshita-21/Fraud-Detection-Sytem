package com.banking.transactionservice.dto;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

//The part of account-service's AccountResponse that a transfer needs
@Data
@AllArgsConstructor
@NoArgsConstructor
public class AccountSummary {
    private String accountNumber;
    private String status;
}
