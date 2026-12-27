package com.banking.transactionservice.service;

import com.banking.transactionservice.entity.Transaction;
import com.banking.transactionservice.entity.TransactionStatus;
import com.banking.transactionservice.exception.ApiException;
import com.banking.transactionservice.repository.TransactionRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Finishes transactions that got stuck: the service crashed, account-service was down, the fraud
 * check never answered or the user never entered the OTP. Without it the sender's money would stay
 * debited forever. Every step may run twice or in parallel with a live request.
 */
@Component
@Slf4j
@RequiredArgsConstructor
public class TransactionRecoveryJob {

    private final TransactionRepository transactionRepository;
    private final TransactionService transactionService;

    @Value("${transaction.recovery.pending-age}")
    private Duration pendingAge;
    @Value("${transaction.recovery.processing-age}")
    private Duration processingAge;

    @Scheduled(fixedDelayString = "${transaction.recovery.interval}")
    public void recover() {
        LocalDateTime now = LocalDateTime.now();
        LocalDateTime processingLimit = now.minus(processingAge);

        forEach("repeat debit",
                () -> transactionRepository.findByStatusAndCreatedAtBefore(TransactionStatus.PENDING, now.minus(pendingAge)),
                this::repeatDebit);
        forEach("expired OTP",
                () -> transactionRepository.findVerificationExpired(TransactionStatus.PENDING_VERIFICATION, now, processingLimit),
                transactionService::expireVerification);
        forEach("fraud check timeout",
                () -> transactionRepository.findProcessingSinceBefore(TransactionStatus.PROCESSING, processingLimit),
                transactionService::expireFraudCheck);
        forEach("repeat refund",
                transactionRepository::findByRefundPendingTrue,
                transactionService::refund);
    }

    private void repeatDebit(Transaction transaction) {
        try {
            transactionService.debitSender(transaction);
        }
        catch (ApiException e) {
            log.info("Debit of transaction {} refused: {}", transaction.getId(), e.getCode());
        }
    }

    //one failing transaction (or search) must not stop the others
    private void forEach(String step, Supplier<List<Transaction>> search, Consumer<Transaction> action) {
        try {
            for (Transaction transaction : search.get()) {
                try {
                    log.info("Recovery - {}: transaction {}", step, transaction.getId());
                    action.accept(transaction);
                }
                catch (RuntimeException e) {
                    log.error("Recovery - {} failed for transaction {}", step, transaction.getId(), e);
                }
            }
        }
        catch (RuntimeException e) {
            log.error("Recovery - {} failed", step, e);
        }
    }
}
