package com.banking.frauddetectionservice.model;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

//Model is the structure of a data
@Data
@AllArgsConstructor
@NoArgsConstructor
public class FraudCheckResult {
    private boolean fraud;
    private String reason;
}
