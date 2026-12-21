package com.banking.transactionservice.entity;

/**
 * Transaction LifeCycle Flow:
 *
 * PENDING -> PROCESSING -> COMPLETED (in case of clean transaction)
 * PENDING -> PROCESSING -> PENDING_VERIFICATION (in case something suspicious found)
 * bank need to verify user; if user verified then we complete transaction -> COMPLETED (verified)
 * if not verified -> FLAGGED THE TRANSACTION AND BLOCK ACCOUNT (SAGA REFUND)
 * THESE TWO UNDER VERIFICATION
 *
 * PENDING -> PROCESSING -> FAILED (in case of processing failed)
 *                       -> FLAGGED
 */

public enum TransactionStatus {

    PENDING,
    PROCESSING,
    PENDING_VERIFICATION,
    COMPLETED,
    FAILED,
    FLAGGED

}
