package com.payflow.common.event;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

public record QrPaymentFinished(
    UUID eventId,
    UUID transactionId,
    UUID senderUserId,
    UUID merchantId,
    UUID qrId,
    BigDecimal amount,
    String status,
    String failureReason,
    Instant occurredAt
) {
}
