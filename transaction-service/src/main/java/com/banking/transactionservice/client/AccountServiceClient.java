package com.banking.transactionservice.client;

import com.banking.transactionservice.dto.AccountSummary;
import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestParam;

import java.math.BigDecimal;

/**
 * operationId makes deduct and credit safe to repeat: account-service changes the balance
 * only once per operationId and simply answers 200 when it sees the same one again.
 */
@FeignClient(name = "account-service" , url = "${account.service.url}")
public interface AccountServiceClient {

    @GetMapping("/api/v1/accounts/{accountNumber}")
    AccountSummary getAccount(@PathVariable String accountNumber);

    @PutMapping("/api/v1/accounts/{accountNumber}/deduct")
    String deductAccount(@PathVariable String accountNumber, @RequestParam BigDecimal amount, @RequestParam String operationId);

    @PutMapping("/api/v1/accounts/{accountNumber}/credit")
    String creditBalance(@PathVariable String accountNumber, @RequestParam BigDecimal amount, @RequestParam String operationId); //same method we have in account controller credit balance
}
