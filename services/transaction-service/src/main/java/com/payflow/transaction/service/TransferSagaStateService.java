package com.payflow.transaction.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.payflow.common.event.QrPaymentFinished;
import com.payflow.common.event.TransferCompleted;
import com.payflow.common.event.TransferFailed;
import com.payflow.common.exception.BusinessException;
import com.payflow.transaction.entity.*;
import com.payflow.transaction.repository.OutboxEventRepository;
import com.payflow.transaction.repository.SagaStepRepository;
import com.payflow.transaction.repository.TransferTransactionRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Service
@RequiredArgsConstructor
@Slf4j
public class TransferSagaStateService {

    private static final long QR_EXECUTION_SECONDS = 60;

    private final TransferTransactionRepository transactionRepository;
    private final SagaStepRepository sagaStepRepository;
    private final OutboxEventRepository outboxEventRepository;
    private final ObjectMapper objectMapper;

    @Transactional(readOnly = true)
    public Optional<TransferTransaction> findByIdempotencyKey(String idempotencyKey) {
        return transactionRepository.findByIdempotencyKey(idempotencyKey);
    }

    @Transactional(readOnly = true)
    public TransferTransaction getById(UUID transactionId) {
        return transactionRepository.findById(transactionId)
            .orElseThrow(() -> new BusinessException(
                HttpStatus.NOT_FOUND,
                "Transfer transaction not found"
            ));
    }

    @Transactional
    public TransferTransaction createPendingTransfer(
        UUID senderUserId,
        UUID receiverUserId,
        BigDecimal amount,
        String idempotencyKey
    ) {
        return savePending(new TransferTransaction(senderUserId, receiverUserId, amount, idempotencyKey));
    }

    @Transactional
    public TransferTransaction createPendingQrPayment(
        UUID senderUserId,
        UUID merchantId,
        UUID qrId,
        BigDecimal amount,
        String idempotencyKey
    ) {
        TransferTransaction payment = TransferTransaction.qrPayment(
            senderUserId, merchantId, qrId, amount, idempotencyKey
        );
        reserveQrExecution(payment);
        return savePending(payment);
    }

    // Only the short claim transaction holds a row lock. HTTP runs after commit.
    @Transactional
    public Optional<TransferTransaction> claimQrRecovery(UUID transactionId) {
        TransferTransaction payment = getForUpdate(transactionId);
        if (payment.getType() != TransactionType.QR_PAYMENT || isTerminal(payment)
            || (payment.getQrRecoveryAfter() != null && payment.getQrRecoveryAfter().isAfter(Instant.now()))) {
            return Optional.empty();
        }
        reserveQrExecution(payment);
        return Optional.of(payment);
    }

    private void reserveQrExecution(TransferTransaction payment) {
        // PostgreSQL timestamps have microsecond precision. Match it when comparing ownership.
        payment.reserveQrExecutionUntil(Instant.now().plusSeconds(QR_EXECUTION_SECONDS)
            .truncatedTo(ChronoUnit.MICROS));
    }

    @Transactional
    public void releaseQrExecution(TransferTransaction execution) {
        TransferTransaction payment = getForUpdate(execution.getId());
        if (execution.getQrRecoveryAfter().equals(payment.getQrRecoveryAfter())) {
            payment.releaseQrExecution();
        }
    }

    private TransferTransaction getForUpdate(UUID transactionId) {
        return transactionRepository.findForUpdate(transactionId)
            .orElseThrow(() -> new BusinessException(HttpStatus.NOT_FOUND, "Transaction not found"));
    }

    private TransferTransaction savePending(TransferTransaction payment) {
        TransferTransaction transaction = transactionRepository.save(payment);
        sagaStepRepository.save(new SagaStep(transaction.getId(), SagaStepName.DEBIT_SENDER));
        sagaStepRepository.save(new SagaStep(transaction.getId(), creditStepName(transaction)));
        return transaction;
    }

    private SagaStepName creditStepName(TransferTransaction transaction) {
        return transaction.getType() == TransactionType.QR_PAYMENT
            ? SagaStepName.CREDIT_MERCHANT_PENDING
            : SagaStepName.CREDIT_RECEIVER;
    }

    @Transactional
    public void markDebitSuccess(UUID transactionId) {
        TransferTransaction transaction = getForUpdate(transactionId);
        if (transaction.getStatus() != TransactionStatus.PENDING) {
            return;
        }
        getStep(transactionId, SagaStepName.DEBIT_SENDER).markSuccess();
    }

    @Transactional
    public void markDebitFailed(UUID transactionId) {
        TransferTransaction transaction = getForUpdate(transactionId);
        if (transaction.getStatus() != TransactionStatus.PENDING
            || getStep(transactionId, SagaStepName.DEBIT_SENDER).getStatus() != SagaStepStatus.PENDING) {
            return;
        }
        getStep(transactionId, SagaStepName.DEBIT_SENDER).markFailed();
        transaction.markFailed();
        writeTerminalEvent(transaction, "Sender wallet debit failed");
    }

    @Transactional
    public void markCreditSuccessAndComplete(UUID transactionId) {
        TransferTransaction transaction = getForUpdate(transactionId);
        if (transaction.getStatus() != TransactionStatus.PENDING) {
            return;
        }
        getStep(transactionId, creditStepName(transaction)).markSuccess();
        transaction.markCompleted();
        writeTerminalEvent(transaction, null);
    }

    @Transactional
    public boolean markCompensating(UUID transactionId) {
        TransferTransaction transaction = getForUpdate(transactionId);
        if (transaction.getStatus() != TransactionStatus.PENDING) {
            return false;
        }
        getStep(transactionId, creditStepName(transaction)).markFailed();
        transaction.markCompensating();
        return true;
    }

    @Transactional
    public void markCompensatedAndFailed(UUID transactionId) {
        TransferTransaction transaction = getForUpdate(transactionId);
        if (transaction.getStatus() != TransactionStatus.COMPENSATING) {
            return;
        }
        getStep(transactionId, SagaStepName.DEBIT_SENDER).markCompensated();
        transaction.markFailed();
        String reason = transaction.getType() == TransactionType.QR_PAYMENT
            ? "Merchant pending credit failed; sender was refunded"
            : "Receiver wallet credit failed; sender was refunded";
        writeTerminalEvent(transaction, reason);
    }

    @Transactional(readOnly = true)
    public List<TransferTransaction> findRecoverableTransactions() {
        return transactionRepository.findRecoverable(
            List.of(TransactionStatus.PENDING, TransactionStatus.COMPENSATING),
            Instant.now(), PageRequest.of(0, 100)
        );
    }
    @Transactional(readOnly = true)
    public SagaStep getSagaStep(
        UUID transactionId,
        SagaStepName stepName
    ) {
        return getStep(transactionId, stepName);
    }

    private SagaStep getStep(UUID transactionId, SagaStepName stepName) {
        return sagaStepRepository
            .findByTransactionIdAndStepName(transactionId, stepName)
            .orElseThrow(() -> new BusinessException(
                HttpStatus.INTERNAL_SERVER_ERROR,
                "Saga step not found: " + stepName
            ));
    }

    private void writeTerminalEvent(TransferTransaction transaction, String failureReason) {
        if (transaction.getType() == TransactionType.QR_PAYMENT) {
            QrPaymentFinished event = new QrPaymentFinished(
                UUID.randomUUID(), transaction.getId(), transaction.getSenderUserId(),
                transaction.getMerchantId(), transaction.getQrId(), transaction.getAmount(),
                transaction.getStatus().name(), failureReason, Instant.now()
            );
            saveOutboxEvent(transaction.getId(), QrPaymentFinished.class.getSimpleName(), serialize(event));
        } else if (transaction.getStatus() == TransactionStatus.COMPLETED) {
            createTransferCompletedOutboxIfAbsent(transaction);
        } else {
            createTransferFailedOutboxIfAbsent(transaction, failureReason);
        }
    }

    private void createTransferCompletedOutboxIfAbsent(
        TransferTransaction transaction
    ) {
        String eventType = TransferCompleted.class.getSimpleName();
        if (outboxEventRepository.existsByAggregateIdAndEventType(
            transaction.getId(),
            eventType
        )) {
            return;
        }
        TransferCompleted event = new TransferCompleted(
            UUID.randomUUID(),
            transaction.getId(),
            transaction.getSenderUserId(),
            transaction.getReceiverUserId(),
            transaction.getAmount(),
            Instant.now()
        );
        saveOutboxEvent(transaction.getId(), eventType, serialize(event));
    }

    private void createTransferFailedOutboxIfAbsent(
        TransferTransaction transaction,
        String failureReason
    ) {
        String eventType = TransferFailed.class.getSimpleName();
        if (outboxEventRepository.existsByAggregateIdAndEventType(
            transaction.getId(),
            eventType
        )) {
            return;
        }
        TransferFailed event = new TransferFailed(
            UUID.randomUUID(),
            transaction.getId(),
            transaction.getSenderUserId(),
            transaction.getReceiverUserId(),
            transaction.getAmount(),
            failureReason,
            Instant.now()
        );
        saveOutboxEvent(transaction.getId(), eventType, serialize(event));
    }

    private void saveOutboxEvent(
        UUID aggregateId,
        String eventType,
        String payload
    ) {
        try {
            outboxEventRepository.save(new OutboxEvent(
                aggregateId,
                eventType,
                payload
            ));
        } catch (DataIntegrityViolationException exception) {
            log.info(
                "Ignoring duplicate terminal outbox event, aggregateId={}, eventType={}",
                aggregateId,
                eventType
            );
        }
    }

    private boolean isTerminal(TransferTransaction transaction) {
        return transaction.getStatus() == TransactionStatus.COMPLETED
            || transaction.getStatus() == TransactionStatus.FAILED;
    }

    private String serialize(Object event) {
        try {
            return objectMapper.writeValueAsString(event);
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException(
                "Cannot serialize transaction outbox event",
                exception
            );
        }
    }
}
