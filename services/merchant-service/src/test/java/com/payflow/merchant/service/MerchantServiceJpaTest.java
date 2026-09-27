package com.payflow.merchant.service;

import com.payflow.common.exception.BusinessException;
import com.payflow.merchant.MerchantServiceApplication;
import com.payflow.merchant.dto.request.RegisterMerchantRequest;
import com.payflow.merchant.dto.request.RejectMerchantRequest;
import com.payflow.merchant.dto.response.MerchantResponse;
import com.payflow.merchant.entity.MerchantStatus;
import com.payflow.merchant.repository.MerchantBalanceRepository;
import com.payflow.merchant.repository.MerchantRepository;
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

import java.math.BigDecimal;
import java.util.TimeZone;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

@SpringBootTest(classes = MerchantServiceApplication.class)
@ActiveProfiles("test")
@Testcontainers
class MerchantServiceJpaTest {
    static {
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
    }
    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>(DockerImageName.parse("postgres:16"))
            .withDatabaseName("payflow_merchant_db")
            .withUsername("payflow_user")
            .withPassword("payflow_password");

    @DynamicPropertySource
    static void configureProperties(DynamicPropertyRegistry registry) {
        registry.add("POSTGRES_HOST", POSTGRES::getHost);
        registry.add(
                "POSTGRES_PORT",
                () -> POSTGRES.getMappedPort(5432));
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
    MerchantRepository merchantRepository;

    @Autowired
    MerchantBalanceRepository balanceRepository;

    @BeforeEach
    void cleanDatabase() {
        balanceRepository.deleteAll();
        merchantRepository.deleteAll();
    }

    @Test
    void register_createsPendingMerchantWithoutBalance() {
        UUID userId = UUID.randomUUID();

        MerchantResponse response = merchantService.register(
                userId,
                registerRequest());

        assertThat(response.status())
                .isEqualTo(MerchantStatus.PENDING_APPROVAL);
        assertThat(balanceRepository.existsByMerchantId(response.id()))
                .isFalse();
    }

    @Test
    void register_sameUserTwice_returnsConflict() {
        UUID userId = UUID.randomUUID();
        merchantService.register(userId, registerRequest());

        Throwable thrown = catchThrowable(
                () -> merchantService.register(userId, registerRequest()));

        assertThat(thrown).isInstanceOf(BusinessException.class);
        assertThat(((BusinessException) thrown).getStatus())
                .isEqualTo(HttpStatus.CONFLICT);
    }

    @Test
    void approve_createsExactlyOneZeroBalance() {
        MerchantResponse registered = merchantService.register(
                UUID.randomUUID(),
                registerRequest());

        MerchantResponse approved = merchantService.approve(registered.id());

        assertThat(approved.status()).isEqualTo(MerchantStatus.APPROVED);
        assertThat(approved.approvedAt()).isNotNull();

        var balance = balanceRepository.findByMerchantId(registered.id())
                .orElseThrow();

        assertThat(balance.getPendingBalance())
                .isEqualByComparingTo(BigDecimal.ZERO);
        assertThat(balance.getSettledBalance())
                .isEqualByComparingTo(BigDecimal.ZERO);
        assertThat(balanceRepository.count()).isEqualTo(1);
    }

    @Test
    void approveOrReject_nonPendingMerchant_returnsConflict() {
        MerchantResponse registered = merchantService.register(
                UUID.randomUUID(),
                registerRequest());
        merchantService.approve(registered.id());

        Throwable approveThrown = catchThrowable(
                () -> merchantService.approve(registered.id()));

        Throwable rejectThrown = catchThrowable(
                () -> merchantService.reject(
                        registered.id(),
                        new RejectMerchantRequest("Invalid documents")));

        assertThat(approveThrown).isInstanceOf(BusinessException.class);
        assertThat(((BusinessException) approveThrown).getStatus())
                .isEqualTo(HttpStatus.CONFLICT);

        assertThat(rejectThrown).isInstanceOf(BusinessException.class);
        assertThat(((BusinessException) rejectThrown).getStatus())
                .isEqualTo(HttpStatus.CONFLICT);
    }

    @Test
    void concurrentApprove_createsOneBalanceAndOneConflict() throws Exception {
        MerchantResponse registered = merchantService.register(
                UUID.randomUUID(),
                registerRequest());

        ExecutorService executor = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);

        Callable<HttpStatus> approveTask = () -> {
            ready.countDown();
            assertThat(start.await(5, TimeUnit.SECONDS)).isTrue();

            try {
                merchantService.approve(registered.id());
                return HttpStatus.OK;
            } catch (BusinessException exception) {
                return exception.getStatus();
            }
        };

        try {
            Future<HttpStatus> first = executor.submit(approveTask);
            Future<HttpStatus> second = executor.submit(approveTask);

            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();

            assertThat(first.get(10, TimeUnit.SECONDS))
                    .isIn(HttpStatus.OK, HttpStatus.CONFLICT);
            assertThat(second.get(10, TimeUnit.SECONDS))
                    .isIn(HttpStatus.OK, HttpStatus.CONFLICT);

            long successCount = java.util.stream.Stream.of(
                    first.get(),
                    second.get()).filter(HttpStatus.OK::equals).count();

            assertThat(successCount).isEqualTo(1);
            assertThat(balanceRepository.count()).isEqualTo(1);
        } finally {
            executor.shutdownNow();
        }
    }

    private RegisterMerchantRequest registerRequest() {
        return new RegisterMerchantRequest(
                "PayFlow Shop",
                "RETAIL",
                "0123456789",
                "PayFlow Bank");
    }
}