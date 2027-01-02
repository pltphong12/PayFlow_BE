package com.payflow.merchant.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import java.math.BigDecimal;
import java.util.TimeZone;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpStatus;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import com.payflow.common.exception.BusinessException;
import com.payflow.merchant.MerchantServiceApplication;
import com.payflow.merchant.dto.request.RegisterMerchantRequest;
import com.payflow.merchant.dto.response.MerchantBalanceMutationResponse;
import com.payflow.merchant.dto.response.MerchantResponse;
import com.payflow.merchant.repository.MerchantBalanceRepository;
import com.payflow.merchant.repository.MerchantPendingCreditMutationRepository;
import com.payflow.merchant.repository.MerchantRepository;

@SpringBootTest(classes = MerchantServiceApplication.class)
@ActiveProfiles("test")
@Testcontainers
class MerchantBalanceMutationServiceJpaTest {

    static {
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
    }

    @Container
    static final PostgreSQLContainer<?> POSTGRES =
            new PostgreSQLContainer<>(DockerImageName.parse("postgres:16"))
                    .withDatabaseName("payflow_merchant_db")
                    .withUsername("payflow_user")
                    .withPassword("payflow_password");

    @DynamicPropertySource
    static void configureProperties(DynamicPropertyRegistry registry) {
        registry.add("POSTGRES_HOST", POSTGRES::getHost);
        registry.add("POSTGRES_PORT", () -> POSTGRES.getMappedPort(5432));
        registry.add("POSTGRES_DB", POSTGRES::getDatabaseName);
        registry.add("POSTGRES_USER", POSTGRES::getUsername);
        registry.add("POSTGRES_PASSWORD", POSTGRES::getPassword);
        registry.add("REDIS_HOST", () -> "localhost");
        registry.add("REDIS_PORT", () -> 6379);
        registry.add(
                "QR_HMAC_SECRET",
                () -> "test-qr-hmac-secret-minimum-256-bits");
    }

    @Autowired
    MerchantService merchantService;

    @Autowired
    MerchantBalanceMutationService merchantBalanceMutationService;

    @Autowired
    MerchantRepository merchantRepository;

    @Autowired
    MerchantBalanceRepository merchantBalanceRepository;

    @Autowired
    MerchantPendingCreditMutationRepository mutationRepository;

    @BeforeEach
    void cleanDatabase() {
        mutationRepository.deleteAll();
        merchantBalanceRepository.deleteAll();
        merchantRepository.deleteAll();
    }

    @Test
    void creditPending_approvedMerchant_increasesBalanceAndStoresMutation() {
        MerchantResponse merchant = approvedMerchant();
        UUID transactionId = UUID.randomUUID();

        MerchantBalanceMutationResponse response =
                merchantBalanceMutationService.creditPending(
                        merchant.id(),
                        transactionId,
                        new BigDecimal("125.50"));

        assertThat(response.merchantId()).isEqualTo(merchant.id());
        assertThat(response.pendingBalance())
                .isEqualByComparingTo("125.50");

        assertThat(merchantBalanceRepository.findByMerchantId(merchant.id())
                .orElseThrow()
                .getPendingBalance())
                .isEqualByComparingTo("125.50");

        assertThat(mutationRepository.count()).isEqualTo(1);
    }

    @Test
    void creditPending_sameTransactionId_doesNotCreditTwice() {
        MerchantResponse merchant = approvedMerchant();
        UUID transactionId = UUID.randomUUID();
        BigDecimal amount = new BigDecimal("50.00");

        merchantBalanceMutationService.creditPending(
                merchant.id(), transactionId, amount);

        merchantBalanceMutationService.creditPending(
                merchant.id(), transactionId, amount);

        assertThat(merchantBalanceRepository.findByMerchantId(merchant.id())
                .orElseThrow()
                .getPendingBalance())
                .isEqualByComparingTo("50.00");

        assertThat(mutationRepository.count()).isEqualTo(1);
    }

    @Test
    void creditPending_pendingOrRejectedMerchant_returnsConflict() {
        MerchantResponse pendingMerchant = merchantService.register(
                UUID.randomUUID(), registerRequest());

        Throwable pendingThrown = catchThrowable(() ->
                merchantBalanceMutationService.creditPending(
                        pendingMerchant.id(),
                        UUID.randomUUID(),
                        new BigDecimal("10.00")));

        MerchantResponse rejectedMerchant = merchantService.register(
                UUID.randomUUID(), registerRequest());

        merchantService.reject(
                rejectedMerchant.id(),
                new com.payflow.merchant.dto.request.RejectMerchantRequest(
                        "Invalid documents"));

        Throwable rejectedThrown = catchThrowable(() ->
                merchantBalanceMutationService.creditPending(
                        rejectedMerchant.id(),
                        UUID.randomUUID(),
                        new BigDecimal("10.00")));

        assertThat(pendingThrown).isInstanceOf(BusinessException.class);
        assertThat(((BusinessException) pendingThrown).getStatus())
                .isEqualTo(HttpStatus.CONFLICT);

        assertThat(rejectedThrown).isInstanceOf(BusinessException.class);
        assertThat(((BusinessException) rejectedThrown).getStatus())
                .isEqualTo(HttpStatus.CONFLICT);
    }

    @Test
    void concurrentRetriesWithSameTransactionCreditPendingOnlyOnce() throws Exception {
        UUID merchantId = approvedMerchant().id();
        UUID paymentId = UUID.randomUUID();
        var start = new CyclicBarrier(2);
        Callable<MerchantBalanceMutationResponse> credit = () -> {
            start.await(5, TimeUnit.SECONDS);
            return merchantBalanceMutationService.creditPending(
                    merchantId, paymentId, new BigDecimal("50000.00"));
        };

        try (var workers = Executors.newFixedThreadPool(2)) {
            var first = workers.submit(credit);
            var second = workers.submit(credit);
            assertThat(first.get(10, TimeUnit.SECONDS).pendingBalance()).isEqualByComparingTo("50000.00");
            assertThat(second.get(10, TimeUnit.SECONDS).pendingBalance()).isEqualByComparingTo("50000.00");
        }
        assertThat(merchantBalanceRepository.findByMerchantId(merchantId).orElseThrow().getPendingBalance())
                .isEqualByComparingTo("50000.00");
        assertThat(mutationRepository.count()).isEqualTo(1);
        assertThat(mutationRepository.findByMerchantIdAndTransactionId(merchantId, paymentId)).isPresent();
    }

    @Test
    void concurrentCredits_withDifferentTransactionIds_doNotLoseUpdates()
            throws Exception {

        MerchantResponse merchant = approvedMerchant();

        ExecutorService executor = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);

        Callable<MerchantBalanceMutationResponse> creditTask = () -> {
            ready.countDown();
            assertThat(start.await(5, TimeUnit.SECONDS)).isTrue();

            return merchantBalanceMutationService.creditPending(
                    merchant.id(),
                    UUID.randomUUID(),
                    new BigDecimal("100.00"));
        };

        try {
            Future<MerchantBalanceMutationResponse> first =
                    executor.submit(creditTask);
            Future<MerchantBalanceMutationResponse> second =
                    executor.submit(creditTask);

            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();

            assertThat(first.get(10, TimeUnit.SECONDS)).isNotNull();
            assertThat(second.get(10, TimeUnit.SECONDS)).isNotNull();

            assertThat(merchantBalanceRepository.findByMerchantId(merchant.id())
                    .orElseThrow()
                    .getPendingBalance())
                    .isEqualByComparingTo("200.00");

            assertThat(mutationRepository.count()).isEqualTo(2);
        } finally {
            executor.shutdownNow();
        }
    }

    private MerchantResponse approvedMerchant() {
        MerchantResponse registered = merchantService.register(
                UUID.randomUUID(),
                registerRequest());

        return merchantService.approve(registered.id());
    }

    private RegisterMerchantRequest registerRequest() {
        return new RegisterMerchantRequest(
                "PayFlow Shop",
                "RETAIL",
                "0123456789",
                "PayFlow Bank");
    }
}
