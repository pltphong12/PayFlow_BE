package com.payflow.transaction.dto.response;

import com.payflow.transaction.entity.TransactionStatus;
import com.payflow.transaction.entity.TransactionType;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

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
