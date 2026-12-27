package com.banking.transactionservice.repository;

import com.banking.transactionservice.entity.Transaction;
import com.banking.transactionservice.entity.TransactionStatus;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;

import java.time.LocalDateTime;
import java.util.List;

public interface TransactionRepository extends JpaRepository<Transaction, String> {

    List<Transaction> findBySenderAccountNumberOrderByCreatedAtDesc(String accountNumber);

    /**
     * Changes the status only if it still is the expected one. When two threads try at the same time
     * the database lets exactly one of them win: it gets 1 (row changed), the other one gets 0.
     */
    @Modifying(clearAutomatically = true)
    @Query("update Transaction t set t.status = :next where t.id = :id and t.status = :expected")
    int changeStatus(String id, TransactionStatus expected, TransactionStatus next);

    //same idea for the refund: only one caller can finish it
    @Modifying(clearAutomatically = true)
    @Query("update Transaction t set t.refundPending = false where t.id = :id and t.refundPending = true")
    int finishRefund(String id);

    //---- searches of the recovery job ----

    List<Transaction> findByStatusAndCreatedAtBefore(TransactionStatus status, LocalDateTime limit);

    //coalesce = first value that is not null (old rows have no processingAt)
    @Query("select t from Transaction t where t.status = :status and coalesce(t.processingAt, t.createdAt) < :limit")
    List<Transaction> findProcessingSinceBefore(TransactionStatus status, LocalDateTime limit);

    @Query("""
            select t from Transaction t where t.status = :status
            and (t.verificationExpiresAt < :now or (t.verificationExpiresAt is null and t.createdAt < :oldRowLimit))
            """)
    List<Transaction> findVerificationExpired(TransactionStatus status, LocalDateTime now, LocalDateTime oldRowLimit);

    List<Transaction> findByRefundPendingTrue();
}
