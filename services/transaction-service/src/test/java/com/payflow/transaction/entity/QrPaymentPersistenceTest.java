package com.payflow.transaction.entity;

import com.payflow.transaction.repository.SagaStepRepository;
import com.payflow.transaction.repository.TransferTransactionRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.util.TimeZone;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Testcontainers
class QrPaymentPersistenceTest {
    static {
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
    }

    @Container
    static final PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16");

    @DynamicPropertySource
    static void configureDatabase(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
    }

    @Autowired
    TransferTransactionRepository transactions;

    @Autowired
    SagaStepRepository steps;

    @Autowired
    JdbcTemplate jdbc;

    @Test
    void qrPaymentStoresMerchantAndQrInsteadOfReceiverWallet() {
        UUID merchantId = UUID.randomUUID();
        UUID qrId = UUID.randomUUID();
        TransferTransaction payment = transactions.saveAndFlush(TransferTransaction.qrPayment(
            UUID.randomUUID(), merchantId, qrId, new BigDecimal("50000.00"), "payment-1"
        ));
        steps.saveAndFlush(new SagaStep(payment.getId(), SagaStepName.CREDIT_MERCHANT_PENDING));

        // Read the stored row directly, bypassing the JPA persistence context.
        var row = jdbc.queryForMap("SELECT * FROM transactions WHERE id = ?", payment.getId());
        assertThat(row.get("type")).isEqualTo("QR_PAYMENT");
        assertThat(row.get("status")).isEqualTo("PENDING");
        assertThat(row.get("receiver_user_id")).isNull();
        assertThat(row.get("merchant_id")).isEqualTo(merchantId);
        assertThat(row.get("qr_id")).isEqualTo(qrId);
    }

    @Test
    void databaseRejectsQrPaymentWithBothMerchantAndUserReceiver() {
        assertThatThrownBy(() -> jdbc.update("""
            INSERT INTO transactions (id, type, sender_user_id, receiver_user_id,
                merchant_id, qr_id, amount, status, idempotency_key)
            VALUES (?, 'QR_PAYMENT', ?, ?, ?, ?, 50000, 'PENDING', 'payment-2')
            """, UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
            UUID.randomUUID(), UUID.randomUUID()))
            .isInstanceOf(DataIntegrityViolationException.class)
            .hasMessageContaining("transactions_receiver_check");
    }

    @Test
    void databaseRejectsTransferWithoutReceiver() {
        assertThatThrownBy(() -> jdbc.update("""
            INSERT INTO transactions (id, type, sender_user_id, amount, status, idempotency_key)
            VALUES (?, 'TRANSFER', ?, 50000, 'PENDING', 'transfer-1')
            """, UUID.randomUUID(), UUID.randomUUID()))
            .isInstanceOf(DataIntegrityViolationException.class)
            .hasMessageContaining("transactions_receiver_check");
    }
}
