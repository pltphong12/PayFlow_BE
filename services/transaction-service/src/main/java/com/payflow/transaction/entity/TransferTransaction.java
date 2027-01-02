package com.payflow.transaction.entity;

import jakarta.persistence.*;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

@Entity
@Table(name = "transactions")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class TransferTransaction {

    @Id
    private UUID id;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private TransactionType type;

    @Column(name = "sender_user_id", nullable = false)
    private UUID senderUserId;

    @Column(name = "receiver_user_id")
    private UUID receiverUserId;

    @Column(name = "merchant_id")
    private UUID merchantId;

    @Column(name = "qr_id")
    private UUID qrId;

    @Column(nullable = false, precision = 19, scale = 2)
    private BigDecimal amount;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private TransactionStatus status;

    @Column(name = "idempotency_key", nullable = false, unique = true)
    private String idempotencyKey;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "qr_recovery_after")
    private Instant qrRecoveryAfter;

    public TransferTransaction(
        UUID senderUserId,
        UUID receiverUserId,
        BigDecimal amount,
        String idempotencyKey
    ) {
        this(TransactionType.TRANSFER, senderUserId, amount, idempotencyKey);
        this.receiverUserId = Objects.requireNonNull(receiverUserId);
    }

    public static TransferTransaction qrPayment(
        UUID senderUserId,
        UUID merchantId,
        UUID qrId,
        BigDecimal amount,
        String idempotencyKey
    ) {
        TransferTransaction payment = new TransferTransaction(
            TransactionType.QR_PAYMENT, senderUserId, amount, idempotencyKey
        );
        payment.merchantId = Objects.requireNonNull(merchantId);
        payment.qrId = Objects.requireNonNull(qrId);
        return payment;
    }

    private TransferTransaction(
        TransactionType type,
        UUID senderUserId,
        BigDecimal amount,
        String idempotencyKey
    ) {
        this.id = UUID.randomUUID();
        this.type = type;
        this.senderUserId = senderUserId;
        this.amount = amount;
        this.status = TransactionStatus.PENDING;
        this.idempotencyKey = idempotencyKey;
        this.createdAt = Instant.now();
    }

    public void markCompleted() {
        this.status = TransactionStatus.COMPLETED;
    }
    public void markFailed() {
        this.status = TransactionStatus.FAILED;
    }
    public void markCompensating() {
        this.status = TransactionStatus.COMPENSATING;
    }

    public void reserveQrExecutionUntil(Instant deadline) {
        if (type != TransactionType.QR_PAYMENT) {
            throw new IllegalStateException("Only QR payments use a recovery deadline");
        }
        this.qrRecoveryAfter = deadline;
    }

    public void releaseQrExecution() {
        this.qrRecoveryAfter = null;
    }
}
