package com.payflow.transaction.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.payflow.common.event.QrPaymentFinished;
import com.payflow.common.exception.BusinessException;
import com.payflow.transaction.client.MerchantServiceClient;
import com.payflow.transaction.client.WalletServiceClient;
import com.payflow.transaction.client.dto.MerchantBalanceMutationResponse;
import com.payflow.transaction.client.dto.WalletLookupResponse;
import com.payflow.transaction.client.dto.WalletMutationResponse;
import com.payflow.transaction.dto.request.CreateQrPaymentRequest;
import com.payflow.transaction.entity.SagaStepStatus;
import com.payflow.transaction.entity.TransactionStatus;
import com.payflow.transaction.repository.OutboxEventRepository;
import com.payflow.transaction.repository.SagaStepRepository;
import com.payflow.transaction.repository.TransferTransactionRepository;
import com.payflow.transaction.saga.SagaRecoverySchedule;
import jakarta.validation.ConstraintViolationException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClientException;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.util.List;
import java.util.TimeZone;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static com.payflow.transaction.entity.SagaStepName.*;
import static com.payflow.transaction.entity.SagaStepStatus.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {
    "KAFKA_BOOTSTRAP_SERVERS=localhost:9092",
    "WALLET_SERVICE_URI=http://localhost:8082",
    "payflow.outbox.poller-enabled=false"
})
@Testcontainers
@AutoConfigureMockMvc
class QrPaymentSagaIntegrationTest {
    private static final String PAYMENT_PATH = "/api/v1/transactions/internal/qr-payments";
    private static final String TOKEN = UUID.randomUUID().toString();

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
        registry.add("QR_PAYMENT_INTERNAL_TOKEN", () -> TOKEN);
    }

    @Autowired QrPaymentSagaService saga;
    @Autowired TransferSagaService transfers;
    @Autowired TransferSagaStateService state;
    @Autowired TransferTransactionRepository transactions;
    @Autowired SagaStepRepository steps;
    @Autowired OutboxEventRepository outbox;
    @Autowired ObjectMapper mapper;
    @Autowired SagaRecoveryService recovery;
    @Autowired JdbcTemplate jdbc;
    @Autowired MockMvc mvc;
    @MockitoBean WalletServiceClient wallet;
    @MockitoBean MerchantServiceClient merchant;
    @MockitoBean SagaRecoverySchedule scheduler;

    private final UUID senderId = UUID.randomUUID();
    private final UUID walletId = UUID.randomUUID();
    private final UUID merchantId = UUID.randomUUID();
    private final UUID qrId = UUID.randomUUID();
    private final BigDecimal amount = new BigDecimal("50000.00");
    private final CreateQrPaymentRequest request = new CreateQrPaymentRequest(senderId, merchantId, qrId, amount);
    private final String key = "qr-payment-1";

    @BeforeEach
    void setUp() {
        outbox.deleteAll();
        steps.deleteAll();
        transactions.deleteAll();
        when(wallet.getWalletByUserId(senderId))
            .thenReturn(new WalletLookupResponse(walletId, senderId, new BigDecimal("80000"), "VND", "ACTIVE"));
        when(wallet.debit(eq(walletId), any(), eq(amount)))
            .thenReturn(new WalletMutationResponse(walletId, new BigDecimal("30000"), 1));
    }

    @Test
    void simultaneousPostsWithSameKeyMoveMoneyOnlyOnce() throws Exception {
        // Both requests have missed the initial key lookup before either can insert.
        var bothLookups = new CyclicBarrier(2);
        when(wallet.getWalletByUserId(senderId)).thenAnswer(call -> {
            bothLookups.await(5, TimeUnit.SECONDS);
            return new WalletLookupResponse(walletId, senderId, new BigDecimal("80000"), "VND", "ACTIVE");
        });
        confirmCredit();
        try (var workers = Executors.newFixedThreadPool(2)) {
            var first = workers.submit(() -> mvc.perform(postPayment(request)).andReturn().getResponse());
            var second = workers.submit(() -> mvc.perform(postPayment(request)).andReturn().getResponse());
            var responses = List.of(first.get(10, TimeUnit.SECONDS), second.get(10, TimeUnit.SECONDS));
            var payment = state.findByIdempotencyKey(key).orElseThrow();
            // The losing request may see either the in-flight row or the completed result.
            assertThat(responses).extracting(response -> response.getStatus())
                .contains(200).allMatch(code -> code == 200 || code == 503);
            for (var response : responses) {
                if (response.getStatus() == 200) {
                    assertThat(mapper.readTree(response.getContentAsByteArray()).at("/data/id").asText())
                        .isEqualTo(payment.getId().toString());
                }
            }
            assertThat(transactions.count()).isEqualTo(1);
            assertState(TransactionStatus.COMPLETED, SUCCESS, SUCCESS);
            verify(wallet).debit(walletId, payment.getId(), amount);
            verify(merchant).creditPending(merchantId, payment.getId(), amount);
            verify(wallet, never()).credit(any(), any(), any());
            assertThat(outbox.count()).isEqualTo(1);
        }
    }

    @Test
    void outboxWriteFailureAfterMerchantConfirmationRollsBackCompletionAndRecovers() throws Exception {
        confirmCredit();
        // Reject the terminal event in the isolated test database, after the HTTP call succeeded.
        jdbc.execute("""
            ALTER TABLE outbox_events ADD CONSTRAINT test_reject_qr_event
            CHECK (event_type <> 'QrPaymentFinished')
            """);
        try {
            mvc.perform(postPayment(request)).andExpect(status().isServiceUnavailable());
            assertState(TransactionStatus.PENDING, SUCCESS, PENDING);
            assertThat(outbox.count()).isZero();
            verify(wallet, never()).credit(any(), any(), any());
        } finally {
            jdbc.execute("ALTER TABLE outbox_events DROP CONSTRAINT test_reject_qr_event");
        }

        var pending = state.findRecoverableTransactions().getFirst();
        recovery.resume(pending);
        recovery.resume(pending);
        assertState(TransactionStatus.COMPLETED, SUCCESS, SUCCESS);
        verify(wallet).debit(walletId, pending.getId(), amount);
        verify(merchant, times(2)).creditPending(merchantId, pending.getId(), amount);
        verify(wallet, never()).credit(any(), any(), any());
        assertThat(outbox.findAll()).singleElement().satisfies(row -> {
            assertThat(row.getAggregateId()).isEqualTo(pending.getId());
            assertThat(row.getEventType()).isEqualTo("QrPaymentFinished");
        });
    }

    @Test
    void failedCommitAfterRefundRecoversWithoutRetryingMerchantCredit() throws Exception {
        rejectCredit();
        when(wallet.credit(eq(walletId), any(), eq(amount)))
            .thenReturn(new WalletMutationResponse(walletId, new BigDecimal("80000"), 2));
        jdbc.execute("""
            ALTER TABLE outbox_events ADD CONSTRAINT test_reject_refund_event
            CHECK (event_type <> 'QrPaymentFinished')
            """);
        try {
            mvc.perform(postPayment(request)).andExpect(status().isServiceUnavailable());
            assertState(TransactionStatus.COMPENSATING, SUCCESS, FAILED);
            assertThat(outbox.count()).isZero();
        } finally {
            jdbc.execute("ALTER TABLE outbox_events DROP CONSTRAINT test_reject_refund_event");
        }
        var pending = state.findRecoverableTransactions().getFirst();
        recovery.resume(pending);
        recovery.resume(pending);
        assertState(TransactionStatus.FAILED, COMPENSATED, FAILED);
        verify(wallet).debit(walletId, pending.getId(), amount);
        verify(merchant).creditPending(merchantId, pending.getId(), amount);
        verify(wallet, times(2)).credit(walletId, pending.getId(), amount);
        assertThat(outbox.count()).isEqualTo(1);
        var event = mapper.readValue(outbox.findAll().getFirst().getPayload(), QrPaymentFinished.class);
        assertThat(event.status()).isEqualTo("FAILED");
        assertThat(event.transactionId()).isEqualTo(pending.getId());
    }

    @Test
    void debitCommitFailureAfterWalletConfirmationRetriesWithSameTransactionId() throws Exception {
        confirmCredit();
        jdbc.execute("""
            ALTER TABLE saga_steps ADD CONSTRAINT test_reject_debit_success
            CHECK (step_name <> 'DEBIT_SENDER' OR status <> 'SUCCESS')
            """);
        try {
            mvc.perform(postPayment(request)).andExpect(status().isServiceUnavailable());
            assertState(TransactionStatus.PENDING, PENDING, PENDING);
            verifyNoInteractions(merchant);
            assertThat(outbox.count()).isZero();
        } finally {
            jdbc.execute("ALTER TABLE saga_steps DROP CONSTRAINT test_reject_debit_success");
        }
        var pending = state.findRecoverableTransactions().getFirst();
        recovery.resume(pending);
        assertState(TransactionStatus.COMPLETED, SUCCESS, SUCCESS);
        verify(wallet, times(2)).debit(walletId, pending.getId(), amount);
        verify(merchant).creditPending(merchantId, pending.getId(), amount);
        assertThat(outbox.count()).isEqualTo(1);
    }

    @Test
    void internalApiReturnsSamePaymentOnReplayAndRejectsChangedPayload() throws Exception {
        confirmCredit();
        mvc.perform(postPayment(request))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.success").value(true))
            .andExpect(jsonPath("$.data.type").value("QR_PAYMENT"))
            .andExpect(jsonPath("$.data.status").value("COMPLETED"));
        var id = state.findByIdempotencyKey(key).orElseThrow().getId();
        mvc.perform(postPayment(request))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.id").value(id.toString()));
        mvc.perform(postPayment(new CreateQrPaymentRequest(senderId, merchantId, qrId, BigDecimal.ONE)))
            .andExpect(status().isConflict())
            .andExpect(jsonPath("$.code").value(409));
        verify(wallet).debit(walletId, id, amount);
        verify(merchant).creditPending(merchantId, id, amount);
    }

    @Test
    void statusByKeyTracksRecoveryAfter503WithoutRunningAnotherPayment() throws Exception {
        when(merchant.creditPending(eq(merchantId), any(), eq(amount)))
            .thenThrow(new ResourceAccessException("response lost"))
            .thenReturn(new MerchantBalanceMutationResponse(merchantId, new BigDecimal("120000"), 3));
        mvc.perform(postPayment(request))
            .andExpect(status().isServiceUnavailable())
            .andExpect(jsonPath("$.code").value(503))
            .andExpect(jsonPath("$.data").doesNotExist());
        var pending = state.findRecoverableTransactions().getFirst();
        mvc.perform(readStatus())
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.id").value(pending.getId().toString()))
            .andExpect(jsonPath("$.data.status").value("PENDING"));
        recovery.resume(pending);
        mvc.perform(readStatus())
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.status").value("COMPLETED"));
        verify(wallet).debit(walletId, pending.getId(), amount);
        verify(merchant, times(2)).creditPending(merchantId, pending.getId(), amount);
    }

    @Test
    void statusDoesNotExposeTransfersOrUnknownKeys() throws Exception {
        mvc.perform(readStatus()).andExpect(status().isNotFound());
        state.createPendingTransfer(senderId, UUID.randomUUID(), amount, key);
        mvc.perform(readStatus()).andExpect(status().isNotFound())
            .andExpect(jsonPath("$.code").value(404));
        verifyNoInteractions(wallet, merchant);
    }

    @Test
    void failedWalletLookupDuringRefundIsStillRecoverable() throws Exception {
        rejectCredit();
        when(wallet.getWalletByUserId(senderId))
            .thenReturn(new WalletLookupResponse(walletId, senderId, new BigDecimal("80000"), "VND", "ACTIVE"))
            .thenThrow(new HttpClientErrorException(HttpStatus.NOT_FOUND));
        mvc.perform(postPayment(request)).andExpect(status().isServiceUnavailable());
        mvc.perform(readStatus()).andExpect(status().isOk())
            .andExpect(jsonPath("$.data.status").value("COMPENSATING"));
        verify(wallet, never()).credit(any(), any(), any());
        assertThat(outbox.count()).isZero();
    }

    private MockHttpServletRequestBuilder postPayment(CreateQrPaymentRequest command) throws Exception {
        return post(PAYMENT_PATH).header("X-Internal-Token", TOKEN).header("Idempotency-Key", key)
            .contentType(MediaType.APPLICATION_JSON).content(mapper.writeValueAsBytes(command));
    }

    private MockHttpServletRequestBuilder readStatus() {
        return get(PAYMENT_PATH + "/status").header("X-Internal-Token", TOKEN).header("Idempotency-Key", key);
    }

    @Test
    void paymentCommitsEachStepBeforeTheNextCallAndReplayDoesNotMoveMoney() throws Exception {
        when(wallet.debit(eq(walletId), any(), eq(amount))).thenAnswer(call -> {
            assertState(TransactionStatus.PENDING, PENDING, PENDING);
            return new WalletMutationResponse(walletId, new BigDecimal("30000"), 1);
        });
        when(merchant.creditPending(eq(merchantId), any(), eq(amount))).thenAnswer(call -> {
            assertState(TransactionStatus.PENDING, SUCCESS, PENDING);
            assertThat(outbox.count()).isZero();
            return new MerchantBalanceMutationResponse(merchantId, new BigDecimal("120000"), 3);
        });

        var payment = saga.pay(request, key);
        assertState(TransactionStatus.COMPLETED, SUCCESS, SUCCESS);
        assertThat(saga.pay(request, key)).isEqualTo(payment);
        verify(wallet).debit(walletId, payment.id(), amount);
        verify(merchant).creditPending(merchantId, payment.id(), amount);
        verify(wallet, never()).credit(any(), any(), any());
        assertThat(outbox.findAll()).hasSize(1);
        var event = mapper.readValue(outbox.findAll().getFirst().getPayload(), QrPaymentFinished.class);
        assertThat(event.transactionId()).isEqualTo(payment.id());
        assertThat(event.status()).isEqualTo("COMPLETED");
        assertThat(event.merchantId()).isEqualTo(merchantId);
        assertThat(event.qrId()).isEqualTo(qrId);

        assertError(() -> saga.pay(new CreateQrPaymentRequest(senderId, merchantId, UUID.randomUUID(), amount), key),
            HttpStatus.CONFLICT);
        assertError(() -> transfers.transfer(senderId, UUID.randomUUID(), amount, key), HttpStatus.CONFLICT);
        assertError(() -> transfers.getTransfer(senderId, payment.id()), HttpStatus.NOT_FOUND);
    }

    @Test
    void debitRejectionStopsBeforeCredit() {
        when(wallet.debit(eq(walletId), any(), eq(amount))).thenThrow(new HttpClientErrorException(HttpStatus.CONFLICT));
        assertError(() -> saga.pay(request, key), HttpStatus.CONFLICT);
        assertState(TransactionStatus.FAILED, FAILED, PENDING);
        verifyNoInteractions(merchant);
        verify(wallet, never()).credit(any(), any(), any());
        assertThat(outbox.count()).isEqualTo(1);
    }

    @Test
    void merchantRejectionRefundsSenderBeforeFailure() {
        rejectCredit();
        when(wallet.credit(eq(walletId), any(), eq(amount))).thenAnswer(call -> {
            assertState(TransactionStatus.COMPENSATING, SUCCESS, FAILED);
            assertThat(outbox.count()).isZero();
            return new WalletMutationResponse(walletId, new BigDecimal("80000"), 2);
        });
        assertError(() -> saga.pay(request, key), HttpStatus.CONFLICT);
        assertState(TransactionStatus.FAILED, COMPENSATED, FAILED);
        assertError(() -> saga.pay(request, key), HttpStatus.CONFLICT);
        verify(wallet).credit(walletId, state.findByIdempotencyKey(key).orElseThrow().getId(), amount);
        assertThat(outbox.count()).isEqualTo(1);
    }

    @Test
    void refundTimeoutLeavesCompensationOpen() {
        rejectCredit();
        when(wallet.credit(eq(walletId), any(), eq(amount)))
            .thenThrow(new ResourceAccessException("timeout"))
            .thenReturn(new WalletMutationResponse(walletId, new BigDecimal("80000"), 2));
        assertError(() -> saga.pay(request, key), HttpStatus.SERVICE_UNAVAILABLE);
        assertState(TransactionStatus.COMPENSATING, SUCCESS, FAILED);
        assertThat(outbox.count()).isZero();

        var pending = state.findRecoverableTransactions().getFirst();
        recovery.resume(pending);
        recovery.resume(pending);
        assertState(TransactionStatus.FAILED, COMPENSATED, FAILED);
        verify(wallet).debit(walletId, pending.getId(), amount);
        verify(merchant).creditPending(merchantId, pending.getId(), amount);
        verify(wallet, times(2)).credit(walletId, pending.getId(), amount);
        assertThat(outbox.count()).isEqualTo(1);
    }

    @Test
    void debitTimeoutLeavesBothStepsPending() {
        when(wallet.debit(eq(walletId), any(), eq(amount)))
            .thenThrow(new ResourceAccessException("timeout"))
            .thenReturn(new WalletMutationResponse(walletId, new BigDecimal("30000"), 1));
        assertError(() -> saga.pay(request, key), HttpStatus.SERVICE_UNAVAILABLE);
        assertState(TransactionStatus.PENDING, PENDING, PENDING);
        verifyNoInteractions(merchant);
        assertThat(outbox.count()).isZero();

        var pending = state.findRecoverableTransactions().getFirst();
        confirmCredit();
        recovery.resume(pending);
        assertState(TransactionStatus.COMPLETED, SUCCESS, SUCCESS);
        verify(wallet, times(2)).debit(walletId, pending.getId(), amount);
        verify(merchant).creditPending(merchantId, pending.getId(), amount);
        assertThat(outbox.count()).isEqualTo(1);
    }

    @Test
    void creditTimeoutDoesNotTriggerRefundOrRepeatDebit() {
        checkUnknownCredit(new ResourceAccessException("timeout"));
    }

    @Test
    void creditServerErrorDoesNotTriggerRefund() {
        checkUnknownCredit(new HttpServerErrorException(HttpStatus.INTERNAL_SERVER_ERROR));
    }

    @Test
    void invalidCreditResponseDoesNotConfirmPayment() {
        checkUnknownCredit(new RestClientException("invalid response"));
    }

    @Test
    void recoveryRetriesOnlyMerchantCreditAndIgnoresStaleSnapshot() {
        checkUnknownCredit(new ResourceAccessException("response lost"));
        var pending = state.findRecoverableTransactions().getFirst();
        confirmCredit();

        // Run the real scheduler once, without depending on the background timer.
        new SagaRecoverySchedule(state, recovery).recoverIncompleteSagas();
        recovery.resume(pending);

        assertState(TransactionStatus.COMPLETED, SUCCESS, SUCCESS);
        assertThat(saga.pay(request, key).id()).isEqualTo(pending.getId());
        verify(wallet).getWalletByUserId(senderId);
        verify(wallet).debit(walletId, pending.getId(), amount);
        verify(merchant, times(2)).creditPending(merchantId, pending.getId(), amount);
        verify(wallet, never()).credit(any(), any(), any());
        assertThat(outbox.count()).isEqualTo(1);
        assertThat(state.findRecoverableTransactions()).isEmpty();
    }

    @Test
    void recoveryKeepsPendingOnServerErrorThenRefundsOnDefiniteRejection() {
        checkUnknownCredit(new ResourceAccessException("timeout"));
        var pending = state.findRecoverableTransactions().getFirst();
        doThrow(new HttpServerErrorException(HttpStatus.BAD_GATEWAY))
            .doThrow(new HttpClientErrorException(HttpStatus.CONFLICT))
            .when(merchant).creditPending(merchantId, pending.getId(), amount);
        when(wallet.credit(walletId, pending.getId(), amount))
            .thenReturn(new WalletMutationResponse(walletId, new BigDecimal("80000"), 2));

        recovery.resume(pending);
        assertState(TransactionStatus.PENDING, SUCCESS, PENDING);
        verify(wallet, never()).credit(any(), any(), any());
        assertThat(outbox.count()).isZero();

        recovery.resume(pending);
        assertState(TransactionStatus.FAILED, COMPENSATED, FAILED);
        verify(wallet).credit(walletId, pending.getId(), amount);
        verify(wallet).debit(walletId, pending.getId(), amount);
        assertThat(outbox.count()).isEqualTo(1);
    }

    @Test
    void expiredExecutionAfterCrashResumesFromPersistedDebit() {
        var payment = state.createPendingQrPayment(senderId, merchantId, qrId, amount, key);
        state.markDebitSuccess(payment.getId());
        assertThat(state.findRecoverableTransactions()).isEmpty();
        recovery.resume(payment);
        verifyNoInteractions(wallet, merchant);

        // Simulate the clock passing the abandoned execution deadline without sleeping.
        jdbc.update("UPDATE transactions SET qr_recovery_after = NOW() - INTERVAL '1 second' WHERE id = ?",
            payment.getId());
        confirmCredit();
        recovery.resume(state.findRecoverableTransactions().getFirst());
        assertState(TransactionStatus.COMPLETED, SUCCESS, SUCCESS);
        verifyNoInteractions(wallet);
        verify(merchant).creditPending(merchantId, payment.getId(), amount);
        assertThat(outbox.count()).isEqualTo(1);
    }

    @Test
    void concurrentRecoveryWorkersCannotBothSendCredit() throws Exception {
        checkUnknownCredit(new ResourceAccessException("timeout"));
        var pending = state.findRecoverableTransactions().getFirst();
        var creditStarted = new CountDownLatch(1);
        var allowCredit = new CountDownLatch(1);
        doAnswer(call -> {
            creditStarted.countDown();
            assertThat(allowCredit.await(10, TimeUnit.SECONDS)).isTrue();
            return new MerchantBalanceMutationResponse(merchantId, new BigDecimal("120000"), 3);
        }).when(merchant).creditPending(merchantId, pending.getId(), amount);
        try (var workers = Executors.newFixedThreadPool(2)) {
            var first = workers.submit(() -> recovery.resume(pending));
            try {
                assertThat(creditStarted.await(5, TimeUnit.SECONDS)).isTrue();
                workers.submit(() -> recovery.resume(pending)).get(5, TimeUnit.SECONDS);
                assertThat(state.findRecoverableTransactions()).isEmpty();
            } finally {
                allowCredit.countDown();
            }
            first.get(5, TimeUnit.SECONDS);
        }
        assertState(TransactionStatus.COMPLETED, SUCCESS, SUCCESS);
        verify(merchant, times(2)).creditPending(merchantId, pending.getId(), amount);
        assertThat(outbox.count()).isEqualTo(1);
    }

    @Test
    void excessDecimalPlacesAreRejectedBeforeDebit() {
        var invalid = new CreateQrPaymentRequest(senderId, merchantId, qrId, new BigDecimal("1.001"));
        assertThatThrownBy(() -> saga.pay(invalid, key)).isInstanceOf(ConstraintViolationException.class);
        verifyNoInteractions(wallet, merchant);
        assertThat(transactions.count()).isZero();
    }

    private void checkUnknownCredit(RestClientException error) {
        when(merchant.creditPending(eq(merchantId), any(), eq(amount))).thenThrow(error);
        assertError(() -> saga.pay(request, key), HttpStatus.SERVICE_UNAVAILABLE);
        assertState(TransactionStatus.PENDING, SUCCESS, PENDING);
        assertError(() -> saga.pay(request, key), HttpStatus.SERVICE_UNAVAILABLE);
        verify(wallet).debit(eq(walletId), any(), eq(amount));
        verify(merchant).creditPending(eq(merchantId), any(), eq(amount));
        verify(wallet, never()).credit(any(), any(), any());
        assertThat(outbox.count()).isZero();
        assertThat(state.findRecoverableTransactions()).hasSize(1);
    }

    private void confirmCredit() {
        when(merchant.creditPending(eq(merchantId), any(), eq(amount)))
            .thenReturn(new MerchantBalanceMutationResponse(merchantId, new BigDecimal("120000"), 3));
    }

    private void rejectCredit() {
        when(merchant.creditPending(eq(merchantId), any(), eq(amount)))
            .thenThrow(new HttpClientErrorException(HttpStatus.CONFLICT));
    }

    private void assertState(TransactionStatus status, SagaStepStatus debit, SagaStepStatus credit) {
        var payment = transactions.findByIdempotencyKey(key).orElseThrow();
        assertThat(payment.getStatus()).isEqualTo(status);
        assertThat(steps.count()).isEqualTo(2);
        assertThat(state.getSagaStep(payment.getId(), DEBIT_SENDER).getStatus()).isEqualTo(debit);
        assertThat(state.getSagaStep(payment.getId(), CREDIT_MERCHANT_PENDING).getStatus()).isEqualTo(credit);
    }

    private void assertError(Runnable command, HttpStatus status) {
        assertThatThrownBy(command::run).isInstanceOfSatisfying(BusinessException.class,
            error -> assertThat(error.getStatus()).isEqualTo(status));
    }
}
