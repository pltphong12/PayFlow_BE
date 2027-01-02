package com.payflow.gateway;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.reactive.server.WebTestClient;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
    "spring.profiles.active=test",
    "USER_SERVICE_URI=http://localhost:8081",
    "WALLET_SERVICE_URI=http://localhost:8082",
    "TRANSACTION_SERVICE_URI=http://localhost:8083",
    "MERCHANT_SERVICE_URI=http://localhost:8084",
    "JWT_SECRET=${random.uuid}"
})
class InternalQrPaymentRouteTest {
    @Autowired WebTestClient gateway;

    @Test
    void gatewayDoesNotRouteInternalPaymentOrStatus() {
        gateway.post().uri("/api/v1/transactions/internal/qr-payments")
            .exchange().expectStatus().isNotFound();
        gateway.get().uri("/api/v1/transactions/internal/qr-payments/status")
            .exchange().expectStatus().isNotFound();
        // A routed request without JWT is rejected by the gateway filter.
        gateway.post().uri("/api/v1/transfers")
            .exchange().expectStatus().isUnauthorized();
    }
}
