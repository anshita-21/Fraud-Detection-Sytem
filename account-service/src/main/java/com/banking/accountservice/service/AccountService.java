package com.banking.accountservice.service;

import com.banking.accountservice.dto.AccountResponse;
import com.banking.accountservice.dto.CreateAccountRequest;
import com.banking.accountservice.entity.Account;
import com.banking.accountservice.entity.AccountStatus;
import com.banking.accountservice.entity.AccountType;
import com.banking.accountservice.entity.BalanceOperation;
import com.banking.accountservice.entity.OperationType;
import com.banking.accountservice.exception.AccountException;
import com.banking.accountservice.respository.AccountRepository;
import com.banking.accountservice.respository.BalanceOperationRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.security.SecureRandom;
import java.time.LocalDate;
import java.util.UUID;

@Slf4j
@Service
@RequiredArgsConstructor
public class AccountService {
    //now need to implement the endpoints we created in controller in here(service)

    private final AccountRepository accountRepository;
    private final BalanceOperationRepository balanceOperationRepository;
    private final SecureRandom secureRandom = new SecureRandom();

    public AccountResponse createAccount(CreateAccountRequest request){
        log.info("Creating account for: {}", request.getEmail());

        if(accountRepository.existsByEmail(request.getEmail())){
            throw AccountException.duplicateEmail(request.getEmail());
        }

        Account account = new Account();
        account.setEmail(request.getEmail());
        //--------> this is one way or else use Builder in Account entity
        //Account account = Account.builder().accountHolderName() [ and here all entity will come ]
        account.setAccountHolderName(request.getAccountHolderName());
        account.setPhone(request.getPhone());
        account.setAccountType(request.getAccountType());
        account.setStatus(AccountStatus.ACTIVE);
        account.setBalance(request.getInitialDeposit());
        account.setAccountNumber(generateAccountNumber());
        account.setDailyTransactionLimit(
                request.getAccountType() == AccountType.SAVINGS
                ? new BigDecimal("100000")
                        : new BigDecimal("500000")
        );

        Account savedAccount;
        try {
            savedAccount = accountRepository.saveAndFlush(account);
        } catch (DataIntegrityViolationException e) {
            //another request created the same email after our check above; the unique constraint caught it
            if (accountRepository.existsByEmail(request.getEmail())) {
                throw AccountException.duplicateEmail(request.getEmail());
            }
            throw e;
        }
        log.info("Account created: {}", savedAccount.getAccountNumber());
        return mapToResponse(savedAccount); //cause we need to return AccountResponse type but here its of type Account
    }

    public AccountResponse getAccount(String accountNumber){
        Account account = accountRepository.findByAccountNumber(accountNumber)
                .orElseThrow(() -> AccountException.accountNotFound(accountNumber));
        return mapToResponse(account);
    }

    public BigDecimal getBalance(String accountNumber){
        Account account = accountRepository.findByAccountNumber(accountNumber)
                .orElseThrow(() -> AccountException.accountNotFound(accountNumber));
        return account.getBalance();
    }

    /**
     * block account - called by the REST endpoint and by the fraud.detected listener
     * @param accountNumber
     */
    @Transactional
    public void blockAccount(String accountNumber){
        log.info("Blocking account for accountNumber: {}", accountNumber);
        Account account = lockAccount(accountNumber);
        account.setStatus(AccountStatus.BLOCKED);
        accountRepository.save(account);
        log.info("Account blocked for accountNumber: {}", accountNumber);
    }

    //methods same as under controller

    /**
     * deduct balance. Repeating a call with the same operationId changes nothing the second time.
     * @param operationId optional, unique id of this money movement chosen by the caller
     */
    @Transactional
    public void deductBalance(String accountNumber, BigDecimal requestedAmount, String operationId){
        BigDecimal amount = toMoney(requestedAmount);
        log.info("Deducting balance {} from account {}", amount, accountNumber);
        Account account = lockAccount(accountNumber);
        if(isAlreadyApplied(operationId, accountNumber, OperationType.DEBIT, amount)){
            return;
        }

        if(account.getStatus() != AccountStatus.ACTIVE){
            throw AccountException.accountNotActive(accountNumber);
        }

        if(account.getBalance().compareTo(amount) < 0){
            throw AccountException.insufficientBalance(accountNumber);
        }

        //debits that were refunded later still count towards the limit of the day they were made.
        //the day starts at midnight in the server's time zone
        BigDecimal debitedToday = balanceOperationRepository.sumAmountSince(
                accountNumber, OperationType.DEBIT, LocalDate.now().atStartOfDay());
        if(debitedToday.add(amount).compareTo(account.getDailyTransactionLimit()) > 0){
            throw AccountException.dailyLimitExceeded(account.getDailyTransactionLimit());
        }

        recordOperation(operationId, accountNumber, OperationType.DEBIT, amount);
        account.setBalance(account.getBalance().subtract(amount));
        accountRepository.save(account);
        log.info("Balance updated. new balance: {}", account.getBalance());
    }

    /**
     * credit balance: receiver of a completed transfer (via kafka) or refund of the sender (via REST).
     * Allowed on a blocked account too, because its owner must still get refunds.
     * @param operationId optional, unique id of this money movement chosen by the caller
     */
    @Transactional
    public void creditBalance(String accountNumber, BigDecimal requestedAmount, String operationId){
        BigDecimal amount = toMoney(requestedAmount);
        log.info("Crediting {} to account {}", amount, accountNumber);
        Account account = lockAccount(accountNumber);
        if(isAlreadyApplied(operationId, accountNumber, OperationType.CREDIT, amount)){
            return;
        }

        recordOperation(operationId, accountNumber, OperationType.CREDIT, amount);
        account.setBalance(account.getBalance().add(amount));
        accountRepository.save(account);
        log.info("Balance credited successfully. New Balance: {}" , account.getBalance());
    }

    //must be the first query of the transaction: MySQL fixes what later plain reads can see at the first
    //plain read, so reading before we own the lock could miss an operation that was just committed
    private Account lockAccount(String accountNumber){
        return accountRepository.findByAccountNumberForUpdate(accountNumber)
                .orElseThrow(() -> AccountException.accountNotFound(accountNumber));
    }

    private boolean isAlreadyApplied(String operationId, String accountNumber, OperationType type, BigDecimal amount){
        if(!StringUtils.hasText(operationId)){
            return false;
        }
        BalanceOperation existing = balanceOperationRepository.findByOperationId(operationId).orElse(null);
        if(existing == null){
            return false;
        }
        if(!existing.getAccountNumber().equals(accountNumber)
                || existing.getType() != type
                || existing.getAmount().compareTo(amount) != 0){
            throw AccountException.operationConflict(operationId);
        }
        log.info("Operation {} was already applied, nothing to do", operationId);
        return true;
    }

    private void recordOperation(String operationId, String accountNumber, OperationType type, BigDecimal amount){
        BalanceOperation operation = new BalanceOperation();
        operation.setOperationId(StringUtils.hasText(operationId) ? operationId : UUID.randomUUID().toString());
        operation.setAccountNumber(accountNumber);
        operation.setType(type);
        operation.setAmount(amount);
        try {
            balanceOperationRepository.saveAndFlush(operation);
        } catch (DataIntegrityViolationException e) {
            //requests for the same account wait on the row lock, so only another account can have used this id meanwhile
            throw AccountException.operationConflict(operationId);
        }
    }

    //the controller validates too, but kafka events also reach this service
    private BigDecimal toMoney(BigDecimal amount){
        if(amount.signum() <= 0 || amount.precision() - amount.scale() > 13 || amount.scale() > 2){
            throw new IllegalArgumentException("Amount must be positive with at most 13 digits and 2 decimal places");
        }
        return amount.setScale(2);
    }

    //generate unique 12 digit number
    private String generateAccountNumber(){
        String accountNumber;
        do {
            long number = secureRandom.nextLong(1_000_000_000_000L);
            accountNumber = String.format("%012d", number);
        }while (accountRepository.existsByAccountNumber(accountNumber));
        return accountNumber;
    }

    private AccountResponse mapToResponse(Account account){
        AccountResponse response = new AccountResponse();
        response.setId(account.getId());
        response.setEmail(account.getEmail());
        response.setAccountHolderName(account.getAccountHolderName());
        response.setPhone(account.getPhone());
        response.setAccountType(account.getAccountType());
        response.setAccountNumber(account.getAccountNumber());
        response.setStatus(account.getStatus());
        response.setBalance(account.getBalance());
        response.setDailyTransactionLimit(account.getDailyTransactionLimit());
        response.setCreatedAt(account.getCreatedAt());

        return response;
    }
}
