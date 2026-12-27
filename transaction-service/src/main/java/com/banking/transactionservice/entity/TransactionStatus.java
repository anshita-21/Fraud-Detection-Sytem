package com.banking.transactionservice.entity;

/**
 * Transaction lifecycle:
 * pending -> processing -> completed (clean)
 * pending -> processing -> pending_verification(sus)
         *                          -> completed (yes) or
         *                          -> flagged (saga refund)
*                       -> flagged (no fraud result in time, saga refund)
 * pending -> failed (debit refused, no money moved)
 *
 * A flagged transaction also has refundPending = true until the refund is confirmed.
 */
public enum TransactionStatus {
    PENDING,
    PROCESSING,
    PENDING_VERIFICATION,
    COMPLETED,
    FAILED,
    FLAGGED
}
