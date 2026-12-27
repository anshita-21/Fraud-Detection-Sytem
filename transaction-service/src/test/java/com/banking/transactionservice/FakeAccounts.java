package com.banking.transactionservice;

import com.banking.transactionservice.client.AccountServiceClient;
import com.banking.transactionservice.dto.AccountSummary;
import feign.FeignException;
import feign.Request;
import feign.Response;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * In-memory account-service: applies each operationId once, so tests can check where the money is.
 * The "next..." switches produce the failures a real network can produce.
 */
public class FakeAccounts implements AccountServiceClient {

    public enum Failure { NONE, BEFORE_CHANGE, AFTER_CHANGE }

    private final Map<String, BigDecimal> balances = new HashMap<>();
    private final Map<String, String> statuses = new HashMap<>();
    private final Set<String> operations = new HashSet<>();

    public Failure debitFailure = Failure.NONE;
    public Failure creditFailure = Failure.NONE;
    public boolean down;

    public synchronized void open(String accountNumber, String balance, String status) {
        balances.put(accountNumber, new BigDecimal(balance));
        statuses.put(accountNumber, status);
    }

    public synchronized BigDecimal balance(String accountNumber) {
        return balances.get(accountNumber);
    }

    public synchronized Set<String> operations() {
        return Set.copyOf(operations);
    }

    @Override
    public synchronized AccountSummary getAccount(String accountNumber) {
        if (down) throw error(503, "");
        if (!statuses.containsKey(accountNumber)) throw problem(404, "ACCOUNT_NOT_FOUND", "Account not found");
        return new AccountSummary(accountNumber, statuses.get(accountNumber));
    }

    @Override
    public synchronized String deductAccount(String accountNumber, BigDecimal amount, String operationId) {
        if (debitFailure == Failure.BEFORE_CHANGE) throw error(503, "");
        if (!operations.contains(operationId)) {
            if (balances.get(accountNumber).compareTo(amount) < 0) {
                throw problem(422, "INSUFFICIENT_BALANCE", "Not enough money");
            }
            operations.add(operationId);
            balances.merge(accountNumber, amount.negate(), BigDecimal::add);
        }
        if (debitFailure == Failure.AFTER_CHANGE) throw error(500, "");
        return "ok";
    }

    @Override
    public synchronized String creditBalance(String accountNumber, BigDecimal amount, String operationId) {
        if (creditFailure == Failure.BEFORE_CHANGE) throw error(503, "");
        if (operations.add(operationId)) {
            balances.merge(accountNumber, amount, BigDecimal::add);
        }
        if (creditFailure == Failure.AFTER_CHANGE) throw error(500, "");
        return "ok";
    }

    public static FeignException problem(int status, String code, String detail) {
        return error(status, "{\"status\":" + status + ",\"code\":\"" + code + "\",\"detail\":\"" + detail + "\"}");
    }

    public static FeignException error(int status, String body) {
        Request request = Request.create(Request.HttpMethod.PUT, "/test", Map.of(), null, StandardCharsets.UTF_8, null);
        return FeignException.errorStatus("test", Response.builder().request(request).status(status)
                .headers(Map.of()).body(body, StandardCharsets.UTF_8).build());
    }
}
