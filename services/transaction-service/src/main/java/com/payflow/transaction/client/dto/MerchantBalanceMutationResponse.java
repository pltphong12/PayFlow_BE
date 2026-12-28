package com.payflow.transaction.client.dto;

import java.math.BigDecimal;
import java.util.UUID;

public record MerchantBalanceMutationResponse(
    UUID merchantId,
    BigDecimal pendingBalance,
    Integer version
) {
}
