package com.banking.transactionservice.entity;

/**
 * Transaction lifecycle:
 * pending -> processing -> completed (clean)
 * pending -> processing -> pending_verification(sus)
         *                          -> completed (yes) or
         *                          -> flagged (saga refund)
*                        -> failed
 *                       -> flagged
 *
 */
public enum TransactionStatus {
    PENDING,
    PROCESSING,
    PENDING_VERIFICATION,
    COMPLETED,
    FAILED,
    FLAGGED
}
