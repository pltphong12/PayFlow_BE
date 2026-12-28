package com.payflow.transaction.client;

/**
 * Phase 5 step 4 scaffold; register as a Spring component after implementation.
 */
public class MerchantServiceClient {
    // TODO: Build RestClient from MERCHANT_SERVICE_URI, following WalletServiceClient.
    // TODO: creditPending(UUID merchantId, UUID transactionId, BigDecimal amount).
    // PUT /api/v1/merchants/internal/{merchantId}/balances/pending/credit
    // Body: MerchantPendingBalanceCreditRequest; unwrap ApiResponse<MerchantBalanceMutationResponse>.
    // TODO: Preserve 4xx versus timeout/5xx errors for Saga classification.
    // TODO: Treat missing/invalid response data as an unknown outcome, never success.
}
