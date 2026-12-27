package com.banking.accountservice.controller;

import com.banking.accountservice.dto.AccountResponse;
import com.banking.accountservice.dto.CreateAccountRequest;
import com.banking.accountservice.service.AccountService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.math.BigDecimal;

@RestController
@RequestMapping("/api/v1/accounts")
@Slf4j
@RequiredArgsConstructor
public class AccountController {

    private static final String AMOUNT_POSITIVE = "Amount must be positive";
    private static final String AMOUNT_DIGITS = "Amount must have at most 13 digits and 2 decimal places";
    private static final String OPERATION_ID_SIZE = "operationId must be at most 100 characters";

    private final AccountService accountService;
    /* Q) why above line gave error without @RequiredArgsConstructor?
    The final keyword means that this variable must be initialized exactly once.
        - Directly when declaring the variable.
        - Through a constructor.
    @RequireArgs constructor created constructor for you(lombok)
    */

    @PostMapping
    public ResponseEntity<AccountResponse> createAccount(
            @Valid @RequestBody CreateAccountRequest request){
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(accountService.createAccount(request));
    }

    @GetMapping("/{accountNumber}")
    public ResponseEntity<AccountResponse> getAccount(
            @PathVariable String accountNumber) {
        return ResponseEntity.ok(accountService.getAccount(accountNumber));

    }

    @GetMapping("/{accountNumber}/balance")
    public ResponseEntity<BigDecimal> getBalance(
            @PathVariable String accountNumber) {
        return ResponseEntity.ok(accountService.getBalance(accountNumber));

    }

    @PutMapping("/{accountNumber}/block")
    public ResponseEntity<String> blockAccount(
            @PathVariable String accountNumber){
        accountService.blockAccount(accountNumber);
        return ResponseEntity.ok("Account blocked successfully");
    }

    //SAGA Step1: Deduct balance
    //called by transaction service when transfer is initiated
    //repeating a call with the same operationId does not move the money again
    @PutMapping("/{accountNumber}/deduct")
    public  ResponseEntity<String> deductBalance(
            @PathVariable String accountNumber,
            @RequestParam @Positive(message = AMOUNT_POSITIVE)
            @Digits(integer = 13, fraction = 2, message = AMOUNT_DIGITS) BigDecimal amount,
            @RequestParam(required = false)
            @Size(max = 100, message = OPERATION_ID_SIZE) String operationId){
        accountService.deductBalance(accountNumber, amount, operationId);
        return ResponseEntity.ok("Balance deducted successfully");
    }

    //SAGA step4: a.credit receiver & b.Refund sender
    //1. Fraud detected --> refund (undo step 1), called by transaction service
    //2. transaction completed --> credit receiver, done by AccountEventConsumer via kafka, not through this endpoint
    @PutMapping("/{accountNumber}/credit")
    public ResponseEntity<String> creditBalance(
            @PathVariable String accountNumber,
            @RequestParam @Positive(message = AMOUNT_POSITIVE)
            @Digits(integer = 13, fraction = 2, message = AMOUNT_DIGITS) BigDecimal amount,
            @RequestParam(required = false)
            @Size(max = 100, message = OPERATION_ID_SIZE) String operationId){
        accountService.creditBalance(accountNumber, amount, operationId);
        return ResponseEntity.ok("Balance credited successfully");
    }
}
