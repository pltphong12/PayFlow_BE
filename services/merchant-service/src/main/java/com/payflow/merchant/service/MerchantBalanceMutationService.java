package com.payflow.merchant.service;

import java.math.BigDecimal;
import java.util.Objects;
import java.util.UUID;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import com.payflow.common.exception.BusinessException;
import com.payflow.merchant.dto.response.MerchantBalanceMutationResponse;
import com.payflow.merchant.entity.Merchant;
import com.payflow.merchant.entity.MerchantBalance;
import com.payflow.merchant.entity.MerchantPendingCreditMutation;
import com.payflow.merchant.entity.MerchantStatus;
import com.payflow.merchant.repository.MerchantBalanceRepository;
import com.payflow.merchant.repository.MerchantPendingCreditMutationRepository;
import com.payflow.merchant.repository.MerchantRepository;

import lombok.RequiredArgsConstructor;

@Service
@RequiredArgsConstructor
public class MerchantBalanceMutationService {

    private static final int MAX_RETRIES = 3;

    private final MerchantRepository merchantRepository;
    private final MerchantBalanceRepository merchantBalanceRepository;
    private final MerchantPendingCreditMutationRepository mutationRepository;
    private final TransactionTemplate transactionTemplate;

    public MerchantBalanceMutationResponse creditPending(
            UUID merchantId,
            UUID transactionId,
            BigDecimal amount) {
        for (int attempt = 1; attempt <= MAX_RETRIES; attempt++) {
            try {
                return Objects.requireNonNull(transactionTemplate.execute(
                        status -> applyCredit(merchantId, transactionId, amount)));
            } catch (AlreadyProcessedException exception) {
                return exception.response;
            } catch (OptimisticLockingFailureException exception) {
                if (attempt == MAX_RETRIES) {
                    throw new BusinessException(
                            HttpStatus.CONFLICT,
                            "Merchant balance changed concurrently. Please retry.");
                }
            } catch (DataIntegrityViolationException exception) {
                return resolveExistingMutation(merchantId, transactionId, amount);
            }
        }
        throw new IllegalStateException("Unreachable code");
    }

    private MerchantBalanceMutationResponse applyCredit(
            UUID merchantId,
            UUID transactionId,
            BigDecimal amount) {
        Merchant merchant = merchantRepository.findById(merchantId)
                .orElseThrow(() -> new BusinessException(
                        HttpStatus.NOT_FOUND,
                        "Merchant not found"));
        if (merchant.getStatus() != MerchantStatus.APPROVED) {
            throw new BusinessException(
                    HttpStatus.CONFLICT,
                    "Merchant is not approved");
        }
        MerchantBalance balance = merchantBalanceRepository.findByMerchantId(merchantId)
                .orElseThrow(() -> new BusinessException(
                        HttpStatus.CONFLICT,
                        "Merchant balance not found"));
        mutationRepository.findByMerchantIdAndTransactionId(merchantId, transactionId)
                .ifPresent(existingMutation -> {
                    ensureSameAmount(existingMutation, amount);
                    throw new AlreadyProcessedException(toResponse(balance));
                });
        balance.creditPending(amount);
        mutationRepository.save(new MerchantPendingCreditMutation(
                merchantId,
                transactionId,
                amount));
        merchantBalanceRepository.flush();
        return toResponse(balance);
    }

    private MerchantBalanceMutationResponse resolveExistingMutation(
            UUID merchantId,
            UUID transactionId,
            BigDecimal amount) {
        return Objects.requireNonNull(transactionTemplate.execute(status -> {
            MerchantPendingCreditMutation existingMutation = mutationRepository
                    .findByMerchantIdAndTransactionId(merchantId, transactionId)
                    .orElseThrow(() -> new BusinessException(
                            HttpStatus.CONFLICT,
                            "Merchant credit mutation conflicted. Please retry."));
            ensureSameAmount(existingMutation, amount);
            MerchantBalance balance = merchantBalanceRepository.findByMerchantId(merchantId)
                    .orElseThrow(() -> new BusinessException(
                            HttpStatus.CONFLICT,
                            "Merchant balance not found"));
            return toResponse(balance);
        }));
    }

    private void ensureSameAmount(
            MerchantPendingCreditMutation existingMutation,
            BigDecimal amount) {
        if (existingMutation.getAmount().compareTo(amount) != 0) {
            throw new BusinessException(
                    HttpStatus.CONFLICT,
                    "Transaction ID was already used with a different amount");
        }
    }

    private MerchantBalanceMutationResponse toResponse(MerchantBalance balance) {
        return new MerchantBalanceMutationResponse(
                balance.getMerchantId(),
                balance.getPendingBalance(),
                balance.getVersion());
    }

    private static class AlreadyProcessedException extends RuntimeException {
        private final MerchantBalanceMutationResponse response;

        private AlreadyProcessedException(MerchantBalanceMutationResponse response) {
            this.response = response;
        }
    }

}
