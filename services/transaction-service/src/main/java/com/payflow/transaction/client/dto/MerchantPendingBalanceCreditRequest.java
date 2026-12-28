package com.payflow.transaction.client.dto;

import java.math.BigDecimal;
import java.util.UUID;

/** HTTP contract owned locally; matches the existing Merchant participant. */
public record MerchantPendingBalanceCreditRequest(UUID transactionId, BigDecimal amount) {
}
