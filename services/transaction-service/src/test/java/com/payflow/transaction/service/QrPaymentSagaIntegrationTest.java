package com.payflow.transaction.service;

/** Test plan scaffold, not executable test coverage. */
class QrPaymentSagaIntegrationTest {
    // TODO: Follow SagaOrchestratorIntegrationTest: PostgreSQL Testcontainers + mocked HTTP clients.
    // TODO: Disable Kafka listeners, pollers and recovery scheduling using existing test properties.
    // TODO: Validate migration/entity mapping and conditional TRANSFER/QR_PAYMENT constraints.
    // TODO: Success debits once, credits Merchant pending once, writes one terminal outbox event.
    // TODO: Credit 4xx refunds Customer; transaction is FAILED only after confirmed refund.
    // TODO: Timeout/5xx leaves recoverable state; recovery can complete without duplicate mutation.
    // TODO: Refund failure retains COMPENSATING; retry never refunds twice.
    // TODO: Same-key replay returns same transaction; different payload/type conflicts.
    // TODO: Crash after participant success but before local state update remains retry-safe.
    // TODO: Use latch/barrier for concurrent retries; verify DB uniqueness and stable transactionId.
    // TODO: Run existing P2P and outbox regression tests alongside these cases.
}
