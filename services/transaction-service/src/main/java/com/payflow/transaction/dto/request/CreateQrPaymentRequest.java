package com.payflow.transaction.dto.request;

import java.math.BigDecimal;
import java.util.UUID;

import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.NotNull;

public record CreateQrPaymentRequest(
    @NotNull UUID senderUserId,
    @NotNull UUID merchantId,
    @NotNull UUID qrId,
    @NotNull @DecimalMin("0.01") @Digits(integer = 10, fraction = 2) BigDecimal amount
) {
}
