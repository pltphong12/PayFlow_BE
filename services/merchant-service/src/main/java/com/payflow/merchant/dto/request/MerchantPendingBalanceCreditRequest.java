package com.payflow.merchant.dto.request;

import java.math.BigDecimal;
import java.util.UUID;

import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.NotNull;

public record MerchantPendingBalanceCreditRequest(
    @NotNull 
    UUID transactionId,

    @NotNull
    @DecimalMin (value = "0.01", message = "Amount must be greater than 0")
    @Digits (integer = 10, fraction = 2, message = "Amount must have at most 2 decimal places")
    BigDecimal amount
) {
}