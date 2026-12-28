package com.payflow.transaction.dto.response;

import com.payflow.transaction.entity.TransactionStatus;
import com.payflow.transaction.entity.TransactionType;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/** Draft response; map only persisted Saga state when implemented. */
public record QrPaymentResponse(
    UUID id,
    TransactionType type,
    UUID senderUserId,
    UUID merchantId,
    UUID qrId,
    BigDecimal amount,
    TransactionStatus status,
    Instant createdAt
) {
}
