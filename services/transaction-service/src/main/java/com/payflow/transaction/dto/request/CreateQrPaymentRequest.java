package com.payflow.transaction.dto.request;

import java.math.BigDecimal;
import java.util.UUID;

/** Draft internal command; validation will be added during step 4. */
public record CreateQrPaymentRequest(UUID senderUserId, UUID merchantId, UUID qrId, BigDecimal amount) {
    // TODO: Require all fields; amount >= 0.01, at most two decimal places.
    // TODO: Align the amount limit with Merchant's current @Digits(integer = 10, fraction = 2).
    // TODO: Accept Idempotency-Key separately; bind it to this operation and payload.
    // TODO: Caller must derive sender identity and QR data from trusted context in step 6.
}
