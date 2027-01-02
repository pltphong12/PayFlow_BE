package com.payflow.transaction.service;

import com.payflow.common.exception.BusinessException;
import com.payflow.transaction.client.MerchantServiceClient;
import com.payflow.transaction.client.WalletServiceClient;
import com.payflow.transaction.dto.request.CreateQrPaymentRequest;
import com.payflow.transaction.dto.response.QrPaymentResponse;
import com.payflow.transaction.entity.SagaStepName;
import com.payflow.transaction.entity.SagaStepStatus;
import com.payflow.transaction.entity.TransactionStatus;
import com.payflow.transaction.entity.TransactionType;
import com.payflow.transaction.entity.TransferTransaction;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.TransactionException;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClientException;

import java.util.UUID;

@Service
@Validated
@RequiredArgsConstructor
@Slf4j
public class QrPaymentSagaService {
    private final TransferSagaStateService state;
    private final WalletServiceClient wallet;
    private final MerchantServiceClient merchant;

    // Each state call commits locally before the next HTTP request.
    public QrPaymentResponse pay(
        @NotNull @Valid CreateQrPaymentRequest request,
        @NotBlank @Size(max = 255) String idempotencyKey
    ) {
        var existing = state.findByIdempotencyKey(idempotencyKey);
        if (existing.isPresent()) {
            return replay(existing.get(), request);
        }

        UUID walletId = resolveWallet(request.senderUserId());
        TransferTransaction payment;
        try {
            payment = state.createPendingQrPayment(
                request.senderUserId(), request.merchantId(), request.qrId(),
                request.amount(), idempotencyKey
            );
        } catch (DataIntegrityViolationException exception) {
            // Another request may have committed the same key during wallet lookup.
            var winner = state.findByIdempotencyKey(idempotencyKey).orElseThrow(() -> exception);
            return replay(winner, request);
        }

        // A participant may have committed even if our next local commit fails.
        try {
            try {
                debit(payment, walletId);
                creditMerchant(payment);
            } finally {
                state.releaseQrExecution(payment);
            }
            return result(state.getById(payment.getId()));
        } catch (DataAccessException | TransactionException exception) {
            throw unknown(payment.getId(), "PERSIST_PAYMENT", exception);
        }
    }

    // A caller may receive 503 before it learns the transaction ID.
    public QrPaymentResponse getPaymentStatus(@NotBlank @Size(max = 255) String idempotencyKey) {
        return state.findByIdempotencyKey(idempotencyKey)
            .filter(payment -> payment.getType() == TransactionType.QR_PAYMENT)
            .map(this::toResponse)
            .orElseThrow(() -> new BusinessException(HttpStatus.NOT_FOUND, "QR payment not found"));
    }

    public void resume(UUID transactionId) {
        var claimed = state.claimQrRecovery(transactionId);
        if (claimed.isEmpty()) {
            return;
        }
        var payment = claimed.get();
        try {
            if (payment.getStatus() == TransactionStatus.COMPENSATING) {
                refund(payment);
                return;
            }

            var debitStep = state.getSagaStep(transactionId, SagaStepName.DEBIT_SENDER);
            if (debitStep.getStatus() == SagaStepStatus.PENDING) {
                debit(payment, resolveWallet(payment.getSenderUserId()));
            } else if (debitStep.getStatus() != SagaStepStatus.SUCCESS) {
                throw new IllegalStateException("Unexpected debit step for pending QR payment");
            }
            creditMerchant(payment);
        } catch (BusinessException exception) {
            // The shared commands already persisted the outcome or left the step recoverable.
            log.info("[SAGA] step=RECOVERY status={} transactionId={} httpStatus={}",
                state.getById(transactionId).getStatus(), transactionId, exception.getStatus());
        } finally {
            state.releaseQrExecution(payment);
        }
    }

    private UUID resolveWallet(UUID senderId) {
        try {
            var sender = wallet.getWalletByUserId(senderId);
            if (sender.id() == null || !senderId.equals(sender.userId())) {
                throw new IllegalStateException("Unexpected sender wallet");
            }
            return sender.id();
        } catch (HttpClientErrorException exception) {
            throw new BusinessException(HttpStatus.CONFLICT, "Sender wallet unavailable");
        } catch (RestClientException | IllegalStateException exception) {
            throw new BusinessException(HttpStatus.SERVICE_UNAVAILABLE, "Cannot resolve sender wallet");
        }
    }

    private void debit(TransferTransaction payment, UUID walletId) {
        UUID id = payment.getId();
        try {
            wallet.debit(walletId, id, payment.getAmount());
        } catch (HttpClientErrorException exception) {
            state.markDebitFailed(id);
            throw new BusinessException(HttpStatus.CONFLICT, "QR payment failed: debit rejected");
        } catch (RestClientException | IllegalStateException exception) {
            throw unknown(id, "DEBIT_SENDER", exception);
        }
        state.markDebitSuccess(id);
        log.info("[SAGA] step=DEBIT_SENDER status=SUCCESS transactionId={}", id);
    }

    private void creditMerchant(TransferTransaction payment) {
        UUID id = payment.getId();
        try {
            merchant.creditPending(payment.getMerchantId(), id, payment.getAmount());
        } catch (HttpClientErrorException exception) {
            if (state.markCompensating(id)) {
                refund(payment);
            }
            throw new BusinessException(HttpStatus.CONFLICT, "QR payment failed: sender refunded");
        } catch (RestClientException exception) {
            throw unknown(id, "CREDIT_MERCHANT_PENDING", exception);
        }
        state.markCreditSuccessAndComplete(id);
        log.info("[SAGA] step=CREDIT_MERCHANT_PENDING status=SUCCESS transactionId={}", id);
    }

    private void refund(TransferTransaction payment) {
        UUID id = payment.getId();
        try {
            UUID walletId = resolveWallet(payment.getSenderUserId());
            wallet.credit(walletId, id, payment.getAmount());
        } catch (RestClientException | IllegalStateException | BusinessException exception) {
            throw unknown(id, "COMPENSATE_SENDER", exception);
        }
        state.markCompensatedAndFailed(id);
        log.info("[SAGA] step=COMPENSATE_SENDER status=SUCCESS transactionId={}", id);
    }

    private BusinessException unknown(UUID id, String step, Exception exception) {
        log.warn("[SAGA] step={} status=UNKNOWN transactionId={} cause={}",
            step, id, exception.getClass().getSimpleName());
        return new BusinessException(HttpStatus.SERVICE_UNAVAILABLE, "QR payment outcome pending");
    }

    private QrPaymentResponse replay(TransferTransaction payment, CreateQrPaymentRequest request) {
        if (payment.getType() != TransactionType.QR_PAYMENT
            || !payment.getSenderUserId().equals(request.senderUserId())
            || !payment.getMerchantId().equals(request.merchantId())
            || !payment.getQrId().equals(request.qrId())
            || payment.getAmount().compareTo(request.amount()) != 0) {
            throw new BusinessException(HttpStatus.CONFLICT, "Idempotency-Key used with different payment data");
        }
        return result(payment);
    }

    private QrPaymentResponse result(TransferTransaction payment) {
        return switch (payment.getStatus()) {
            case COMPLETED -> toResponse(payment);
            case FAILED -> throw new BusinessException(HttpStatus.CONFLICT, "QR payment failed");
            case PENDING, COMPENSATING -> throw new BusinessException(
                HttpStatus.SERVICE_UNAVAILABLE, "QR payment outcome pending"
            );
        };
    }

    private QrPaymentResponse toResponse(TransferTransaction payment) {
        return new QrPaymentResponse(
            payment.getId(), payment.getType(), payment.getSenderUserId(),
            payment.getMerchantId(), payment.getQrId(), payment.getAmount(),
            payment.getStatus(), payment.getCreatedAt()
        );
    }
}
