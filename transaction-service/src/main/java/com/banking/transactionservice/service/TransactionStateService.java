package com.banking.transactionservice.service;

import com.banking.transactionservice.dto.TransferRequest;
import com.banking.transactionservice.entity.Transaction;
import com.banking.transactionservice.entity.TransactionStatus;
import com.banking.transactionservice.entity.TransactionType;
import com.banking.transactionservice.event.TransactionCompletedEvent;
import com.banking.transactionservice.event.TransactionInitiatedEvent;
import com.banking.transactionservice.repository.TransactionRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.RoundingMode;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * Every status change of a transaction. Each public method is one short database transaction that
 * saves the new status together with the event announcing it. No remote calls in here.
 *
 * The methods return false when the transaction was no longer in the expected status: somebody else
 * was faster and the caller must not act.
 *
 * This is a separate class from TransactionService because @Transactional only works when the
 * method is called from another class (the call has to go through Spring's proxy).
 */
@Service
@Slf4j
@RequiredArgsConstructor
@Transactional
public class TransactionStateService {

    //Event topic defined
    static final String TRANSACTION_INITIATED_TOPIC = "transaction.initiated";
    static final String TRANSACTION_COMPLETED_TOPIC = "transaction.completed";
    static final String TRANSACTION_REFUNDED_TOPIC = "transaction.refunded";
    static final String FRAUD_DETECTED_TOPIC = "fraud.detected";

    private static final int MAX_REASON_LENGTH = 255; //size of the failureReason column

    private final TransactionRepository transactionRepository;
    private final OutboxService outboxService;

    public Transaction createPending(TransferRequest request) {
        Transaction transaction = new Transaction();
        transaction.setSenderAccountNumber(request.getSenderAccountNumber());
        transaction.setReceiverAccountNumber(request.getReceiverAccountNumber());
        transaction.setAmount(request.getAmount().setScale(2, RoundingMode.UNNECESSARY));
        transaction.setType(TransactionType.TRANSFER);
        transaction.setStatus(TransactionStatus.PENDING);
        transaction.setDescription(request.getDescription());
        transaction.setReferenceNumber(UUID.randomUUID().toString());
        return transactionRepository.save(transaction);
    }

    //the sender was debited: start the fraud check
    public boolean markProcessing(String transactionId) {
        return changeStatus(transactionId, TransactionStatus.PENDING, TransactionStatus.PROCESSING, transaction -> {
            transaction.setProcessingAt(LocalDateTime.now());
            outboxService.add(TRANSACTION_INITIATED_TOPIC, transactionId, new TransactionInitiatedEvent(
                    transactionId,
                    transaction.getSenderAccountNumber(),
                    transaction.getReceiverAccountNumber(),
                    transaction.getAmount().toPlainString(),
                    transaction.getDescription()));
        });
    }

    //the debit was refused: no money moved, so nothing to refund
    public boolean markFailed(String transactionId, String reason) {
        return changeStatus(transactionId, TransactionStatus.PENDING, TransactionStatus.FAILED,
                transaction -> transaction.setFailureReason(shorten(reason)));
    }

    public boolean markPendingVerification(String transactionId, LocalDateTime expiresAt) {
        return changeStatus(transactionId, TransactionStatus.PROCESSING, TransactionStatus.PENDING_VERIFICATION,
                transaction -> transaction.setVerificationExpiresAt(expiresAt));
    }

    //account-service credits the receiver when it reads transaction.completed
    public boolean markCompleted(String transactionId, TransactionStatus expected) {
        return changeStatus(transactionId, expected, TransactionStatus.COMPLETED, transaction -> {
            transaction.setCompletedAt(LocalDateTime.now());
            outboxService.add(TRANSACTION_COMPLETED_TOPIC, transactionId, new TransactionCompletedEvent(
                    transactionId,
                    transaction.getSenderAccountNumber(),
                    transaction.getReceiverAccountNumber(),
                    transaction.getAmount().toPlainString(),
                    transaction.getDescription()));
        });
    }

    //cancels the transfer and notes that the sender must get the money back
    public boolean markFlagged(String transactionId, TransactionStatus expected, String reason, boolean blockSender) {
        return changeStatus(transactionId, expected, TransactionStatus.FLAGGED, transaction -> {
            transaction.setFailureReason(shorten(reason));
            transaction.setRefundPending(true);
            if (blockSender) {
                //account service (accountEventConsumer) consumes fraud.detected and blocks the account
                Map<String, Object> fraudEvent = new LinkedHashMap<>();
                fraudEvent.put("transactionId", transactionId);
                fraudEvent.put("accountNumber", transaction.getSenderAccountNumber());
                fraudEvent.put("reason", reason);
                outboxService.add(FRAUD_DETECTED_TOPIC, transaction.getSenderAccountNumber(), fraudEvent);
            }
        });
    }

    //account-service confirmed the refund: notification service will tell the user
    public boolean markRefunded(String transactionId) {
        if (transactionRepository.finishRefund(transactionId) == 0) {
            return false;
        }
        Transaction transaction = transactionRepository.findById(transactionId).orElseThrow();
        transaction.setRefundedAt(LocalDateTime.now());
        Map<String, Object> refundEvent = new LinkedHashMap<>();
        refundEvent.put("transactionId", transactionId);
        refundEvent.put("senderAccountNumber", transaction.getSenderAccountNumber());
        refundEvent.put("amount", transaction.getAmount().toPlainString());
        refundEvent.put("reason", transaction.getFailureReason());
        outboxService.add(TRANSACTION_REFUNDED_TOPIC, transactionId, refundEvent);
        return true;
    }

    /**
     * After the update this database transaction holds the row lock, so the loaded entity is
     * up to date and nobody else can change it until we are done.
     */
    private boolean changeStatus(String transactionId, TransactionStatus expected, TransactionStatus next,
                                 Consumer<Transaction> alsoChange) {
        if (transactionRepository.changeStatus(transactionId, expected, next) == 0) {
            log.warn("Transaction {} is no longer {} - not changed to {}", transactionId, expected, next);
            return false;
        }
        alsoChange.accept(transactionRepository.findById(transactionId).orElseThrow());
        log.info("Transaction {}: {} -> {}", transactionId, expected, next);
        return true;
    }

    private String shorten(String reason) {
        return reason.length() <= MAX_REASON_LENGTH ? reason : reason.substring(0, MAX_REASON_LENGTH);
    }
}
