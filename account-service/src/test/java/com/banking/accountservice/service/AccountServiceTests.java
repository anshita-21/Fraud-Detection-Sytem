package com.banking.accountservice.service;

import com.banking.accountservice.TestAccounts;
import com.banking.accountservice.dto.CreateAccountRequest;
import com.banking.accountservice.entity.AccountStatus;
import com.banking.accountservice.entity.BalanceOperation;
import com.banking.accountservice.exception.AccountException;
import com.banking.accountservice.respository.BalanceOperationRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

@SpringBootTest
class AccountServiceTests {

    @Autowired
    private AccountService accountService;
    @Autowired
    private BalanceOperationRepository operations;
    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Test
    void repeatedDeductChangesTheBalanceOnce() {
        String account = newAccount("100.00");
        String operationId = newOperationId();

        accountService.deductBalance(account, new BigDecimal("30"), operationId);
        accountService.deductBalance(account, new BigDecimal("30.00"), operationId);

        assertBalance(account, "70.00");
        assertThat(operationsOf(account)).hasSize(1);
    }

    @Test
    void repeatedCreditChangesTheBalanceOnce() {
        String account = newAccount("100.00");
        String operationId = newOperationId();

        accountService.creditBalance(account, new BigDecimal("30.00"), operationId);
        accountService.creditBalance(account, new BigDecimal("30.00"), operationId);

        assertBalance(account, "130.00");
    }

    @Test
    void repeatedDeductSucceedsEvenIfTheAccountWasBlockedMeanwhile() {
        String account = newAccount("100.00");
        String operationId = newOperationId();
        accountService.deductBalance(account, new BigDecimal("100.00"), operationId);
        accountService.blockAccount(account);

        accountService.deductBalance(account, new BigDecimal("100.00"), operationId);

        assertBalance(account, "0.00");
    }

    @Test
    void sameOperationIdForSomethingElseIsAConflict() {
        String account = newAccount("100.00");
        String otherAccount = newAccount("100.00");
        String operationId = newOperationId();
        accountService.deductBalance(account, new BigDecimal("10.00"), operationId);

        assertCode("OPERATION_CONFLICT", () -> accountService.deductBalance(account, new BigDecimal("11.00"), operationId));
        assertCode("OPERATION_CONFLICT", () -> accountService.creditBalance(account, new BigDecimal("10.00"), operationId));
        assertCode("OPERATION_CONFLICT", () -> accountService.deductBalance(otherAccount, new BigDecimal("10.00"), operationId));

        assertBalance(account, "90.00");
        assertBalance(otherAccount, "100.00");
    }

    @Test
    void withoutOperationIdEveryCallCounts() {
        String account = newAccount("100.00");

        accountService.deductBalance(account, new BigDecimal("10.00"), null);
        accountService.deductBalance(account, new BigDecimal("10.00"), "");
        accountService.creditBalance(account, new BigDecimal("5.00"), null);

        assertBalance(account, "85.00");
        assertThat(operationsOf(account)).extracting(BalanceOperation::getOperationId)
                .doesNotContainNull().doesNotContain("").doesNotHaveDuplicates().hasSize(3);
    }

    @Test
    void fullBalanceCanBeDeductedButNotMore() {
        String account = newAccount("100.00");

        assertCode("INSUFFICIENT_BALANCE", () -> accountService.deductBalance(account, new BigDecimal("100.01"), null));
        accountService.deductBalance(account, new BigDecimal("100.00"), null);

        assertBalance(account, "0.00");
        assertThat(operationsOf(account)).hasSize(1);
    }

    @Test
    void blockedAccountCannotBeDebitedButCanBeRefunded() {
        String account = newAccount("100.00");
        accountService.blockAccount(account);

        assertThat(accountService.getAccount(account).getStatus()).isEqualTo(AccountStatus.BLOCKED);
        assertCode("ACCOUNT_NOT_ACTIVE", () -> accountService.deductBalance(account, BigDecimal.ONE, null));
        accountService.creditBalance(account, BigDecimal.ONE, null);

        assertBalance(account, "101.00");
    }

    @ParameterizedTest
    @ValueSource(strings = {"-1", "0", "0.001", "10000000000000", "1E+1000000"})
    void invalidAmountIsRejected(String amount) {
        String account = newAccount("100.00");

        assertThatIllegalArgumentException()
                .isThrownBy(() -> accountService.deductBalance(account, new BigDecimal(amount), null));
        assertThatIllegalArgumentException()
                .isThrownBy(() -> accountService.creditBalance(account, new BigDecimal(amount), null));

        assertBalance(account, "100.00");
    }

    @Test
    void dailyLimitCountsTodaysDebitsOnly() {
        //savings accounts have a limit of 100000 per day
        String account = newAccount("500000.00");
        accountService.deductBalance(account, new BigDecimal("60000.00"), null);
        accountService.creditBalance(account, new BigDecimal("60000.00"), null);

        assertCode("DAILY_LIMIT_EXCEEDED", () -> accountService.deductBalance(account, new BigDecimal("40000.01"), null));
        accountService.deductBalance(account, new BigDecimal("40000.00"), null);
        assertCode("DAILY_LIMIT_EXCEEDED", () -> accountService.deductBalance(account, new BigDecimal("0.01"), null));

        jdbcTemplate.update("update balance_operations set created_at = ? where account_number = ?",
                LocalDateTime.now().minusDays(1), account);
        accountService.deductBalance(account, new BigDecimal("100000.00"), null);
        assertBalance(account, "360000.00");
    }

    @Test
    void unknownAccount() {
        assertCode("ACCOUNT_NOT_FOUND", () -> accountService.getAccount("nope"));
        assertCode("ACCOUNT_NOT_FOUND", () -> accountService.getBalance("nope"));
        assertCode("ACCOUNT_NOT_FOUND", () -> accountService.blockAccount("nope"));
        assertCode("ACCOUNT_NOT_FOUND", () -> accountService.deductBalance("nope", BigDecimal.ONE, null));
        assertCode("ACCOUNT_NOT_FOUND", () -> accountService.creditBalance("nope", BigDecimal.ONE, null));
    }

    //The concurrency tests use real threads and transactions, but H2's row locks only approximate MySQL's
    //(isolation level, gap locks and deadlock handling differ), so they do not prove the behaviour on MySQL.

    @Test
    void concurrentDebitsLoseNoUpdate() throws Exception {
        String account = newAccount("100.00");

        List<String> results = runAtTheSameTime(30, () -> deduct(account, "5.00", null));

        assertThat(results).filteredOn("OK"::equals).hasSize(20);
        assertThat(results).filteredOn("INSUFFICIENT_BALANCE"::equals).hasSize(10);
        assertBalance(account, "0.00");
        assertThat(operationsOf(account)).hasSize(20);
    }

    @Test
    void concurrentRepeatsOfOneOperationDebitOnce() throws Exception {
        String account = newAccount("100.00");
        String operationId = newOperationId();

        List<String> results = runAtTheSameTime(10, () -> deduct(account, "5.00", operationId));

        assertThat(results).containsOnly("OK");
        assertBalance(account, "95.00");
    }

    @Test
    void concurrentUseOfOneOperationIdByTwoAccountsIsAConflict() throws Exception {
        String first = newAccount("100.00");
        String second = newAccount("100.00");
        String operationId = newOperationId();
        AtomicInteger next = new AtomicInteger();

        List<String> results = runAtTheSameTime(2,
                () -> deduct(next.getAndIncrement() == 0 ? first : second, "5.00", operationId));

        assertThat(results).containsExactlyInAnyOrder("OK", "OPERATION_CONFLICT");
        assertThat(accountService.getBalance(first).add(accountService.getBalance(second)))
                .isEqualByComparingTo("195.00");
    }

    @Test
    void concurrentRegistrationsWithOneEmailCreateOneAccount() throws Exception {
        CreateAccountRequest request = TestAccounts.request("100.00");

        List<String> results = runAtTheSameTime(8, () -> codeOf(() -> accountService.createAccount(request)));

        assertThat(results).filteredOn("OK"::equals).hasSize(1);
        assertThat(results).filteredOn("DUPLICATE_EMAIL"::equals).hasSize(7);
    }

    private String deduct(String account, String amount, String operationId) {
        return codeOf(() -> accountService.deductBalance(account, new BigDecimal(amount), operationId));
    }

    private String codeOf(Runnable call) {
        try {
            call.run();
            return "OK";
        } catch (AccountException e) {
            return e.getCode();
        }
    }

    private List<String> runAtTheSameTime(int threads, Callable<String> call) throws Exception {
        CyclicBarrier start = new CyclicBarrier(threads);
        ExecutorService executor = Executors.newFixedThreadPool(threads);
        try {
            List<Future<String>> futures = IntStream.range(0, threads)
                    .mapToObj(i -> executor.submit(() -> {
                        start.await();
                        return call.call();
                    })).toList();
            List<String> results = new ArrayList<>();
            for (Future<String> future : futures) {
                results.add(future.get());
            }
            return results;
        } finally {
            executor.shutdownNow();
        }
    }

    private void assertCode(String code, Runnable call) {
        assertThatExceptionOfType(AccountException.class).isThrownBy(call::run)
                .extracting(AccountException::getCode).isEqualTo(code);
    }

    private void assertBalance(String account, String expected) {
        assertThat(accountService.getBalance(account)).isEqualByComparingTo(expected);
    }

    private List<BalanceOperation> operationsOf(String account) {
        return operations.findAll().stream().filter(o -> o.getAccountNumber().equals(account)).toList();
    }

    private String newAccount(String balance) {
        return accountService.createAccount(TestAccounts.request(balance)).getAccountNumber();
    }

    private String newOperationId() {
        return UUID.randomUUID() + ":debit";
    }
}
