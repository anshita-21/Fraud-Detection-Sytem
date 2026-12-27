package com.banking.accountservice.exception;

import lombok.Getter;
import org.springframework.http.HttpStatus;

import java.math.BigDecimal;

/**
 * An expected business error. The message is shown to the user, the code is for other programs.
 */
@Getter
public class AccountException extends RuntimeException {

    private final HttpStatus status;
    private final String code;

    private AccountException(HttpStatus status, String code, String message) {
        super(message);
        this.status = status;
        this.code = code;
    }

    public static AccountException accountNotFound(String accountNumber) {
        return new AccountException(HttpStatus.NOT_FOUND, "ACCOUNT_NOT_FOUND",
                "Account not found for accountNumber: " + accountNumber);
    }

    public static AccountException duplicateEmail(String email) {
        return new AccountException(HttpStatus.CONFLICT, "DUPLICATE_EMAIL",
                "Account already exists for email: " + email);
    }

    public static AccountException accountNotActive(String accountNumber) {
        return new AccountException(HttpStatus.CONFLICT, "ACCOUNT_NOT_ACTIVE",
                "Account not active for accountNumber: " + accountNumber);
    }

    public static AccountException insufficientBalance(String accountNumber) {
        return new AccountException(HttpStatus.UNPROCESSABLE_CONTENT, "INSUFFICIENT_BALANCE",
                "Insufficient balance for account " + accountNumber);
    }

    public static AccountException dailyLimitExceeded(BigDecimal limit) {
        return new AccountException(HttpStatus.UNPROCESSABLE_CONTENT, "DAILY_LIMIT_EXCEEDED",
                "This would exceed the daily transaction limit of " + limit.toPlainString());
    }

    public static AccountException operationConflict(String operationId) {
        return new AccountException(HttpStatus.CONFLICT, "OPERATION_CONFLICT",
                "Operation " + operationId + " was already used for a different account, type or amount");
    }
}
