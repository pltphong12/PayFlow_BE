package com.payflow.transaction.service;

/** Phase 5 step 4 scaffold; wire dependencies only after the state model is ready. */
public class QrPaymentSagaService {
    // TODO: Reuse existing Saga persistence/compensation patterns, avoid a second scheduler.
    // TODO: Resolve idempotency before money mutation; compare type, sender, merchant, QR, amount.
    // TODO: Persist QR_PAYMENT + DEBIT_SENDER/CREDIT_MERCHANT_PENDING steps atomically.
    // TODO: Debit Customer with stable transactionId, then credit Merchant pending balance.
    // TODO: Keep HTTP calls outside local DB transactions.
    // TODO: Confirm Merchant credit before atomically completing transaction + terminal outbox.
    // TODO: On determinate credit 4xx, persist COMPENSATING before refunding Customer.
    // TODO: Mark FAILED only after confirmed refund; retry refund with the same transactionId.
    // TODO: On timeout/5xx/invalid response keep recoverable state and return 503.
    // TODO: Extend SagaRecoveryService to dispatch by transaction type before enabling QR creation.
}
