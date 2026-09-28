package com.payflow.merchant.repository;

import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;

import com.payflow.merchant.entity.MerchantPendingCreditMutation;

public interface MerchantPendingCreditMutationRepository extends JpaRepository<MerchantPendingCreditMutation, UUID> {
    Optional<MerchantPendingCreditMutation> findByMerchantIdAndTransactionId(UUID merchantId, UUID transactionId);
}
