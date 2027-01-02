package com.payflow.transaction.client;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import java.math.BigDecimal;
import java.net.SocketTimeoutException;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withException;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class MerchantServiceClientTest {
    private final UUID merchantId = UUID.randomUUID();
    private final UUID transactionId = UUID.randomUUID();
    private final String baseUrl = "http://localhost:8084";
    private final String creditUrl = baseUrl + "/api/v1/merchants/internal/"
        + merchantId + "/balances/pending/credit";
    private final RestClient.Builder builder = RestClient.builder().baseUrl(baseUrl);
    private final MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
    private final MerchantServiceClient client = new MerchantServiceClient(builder.build());

    @Test
    void creditPendingSendsTransactionIdAndAmountAndReturnsMerchantBalance() {
        server.expect(requestTo(creditUrl))
            .andExpect(method(HttpMethod.PUT))
            .andExpect(content().contentType(MediaType.APPLICATION_JSON))
            .andExpect(content().json("""
                {"transactionId":"%s","amount":50000.00}
                """.formatted(transactionId), true))
            .andRespond(withSuccess("""
                {"success":true,"code":200,"data":{
                    "merchantId":"%s","pendingBalance":120000.00,"version":3
                }}
                """.formatted(merchantId), MediaType.APPLICATION_JSON));

        var balance = client.creditPending(merchantId, transactionId, new BigDecimal("50000.00"));

        assertThat(balance.merchantId()).isEqualTo(merchantId);
        assertThat(balance.pendingBalance()).isEqualByComparingTo("120000.00");
        assertThat(balance.version()).isEqualTo(3);
        server.verify();
    }

    @Test
    void merchantRejectionPreservesConflictStatus() {
        server.expect(requestTo(creditUrl)).andRespond(withStatus(HttpStatus.CONFLICT));

        assertThatThrownBy(() -> client.creditPending(merchantId, transactionId, BigDecimal.ONE))
            .isInstanceOf(HttpClientErrorException.Conflict.class);
    }

    @Test
    void merchantServerErrorPreservesStatus() {
        server.expect(requestTo(creditUrl)).andRespond(withStatus(HttpStatus.INTERNAL_SERVER_ERROR));

        assertThatThrownBy(() -> client.creditPending(merchantId, transactionId, BigDecimal.ONE))
            .isInstanceOf(HttpServerErrorException.InternalServerError.class);
    }

    @Test
    void timeoutPreservesNetworkFailure() {
        server.expect(requestTo(creditUrl)).andRespond(withException(new SocketTimeoutException()));

        assertThatThrownBy(() -> client.creditPending(merchantId, transactionId, BigDecimal.ONE))
            .isInstanceOf(ResourceAccessException.class)
            .hasCauseInstanceOf(SocketTimeoutException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "",
        "{\"success\":false,\"code\":200}",
        "{\"success\":true,\"code\":200,\"data\":null}",
        "{\"success\":true,\"code\":200,\"data\":{\"merchantId\":\"%s\",\"pendingBalance\":50000}}",
        "{\"success\":true,\"code\":200,\"data\":{\"merchantId\":\"%s\",\"pendingBalance\":-1,\"version\":1}}",
        "{\"success\":true,\"code\":200,\"data\":{\"merchantId\":\"00000000-0000-0000-0000-000000000000\",\"pendingBalance\":50000,\"version\":1}}",
        "invalid json"
    })
    void invalidResponseCannotConfirmCredit(String body) {
        server.expect(requestTo(creditUrl))
            .andRespond(withSuccess(body.formatted(merchantId), MediaType.APPLICATION_JSON));

        assertThatThrownBy(() -> client.creditPending(merchantId, transactionId, BigDecimal.ONE))
            .isInstanceOf(RestClientException.class);
    }
}
