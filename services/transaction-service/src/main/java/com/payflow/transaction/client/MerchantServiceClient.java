package com.payflow.transaction.client;

import com.payflow.common.dto.ApiResponse;
import com.payflow.transaction.client.dto.MerchantBalanceMutationResponse;
import com.payflow.transaction.client.dto.MerchantPendingBalanceCreditRequest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.UUID;

@Component
public class MerchantServiceClient {
    private final RestClient restClient;

    @Autowired
    public MerchantServiceClient(
        RestClient.Builder builder,
        @Value("${MERCHANT_SERVICE_URI:http://localhost:8084}") String merchantServiceUrl
    ) {
        var requestFactory = new SimpleClientHttpRequestFactory();
        requestFactory.setConnectTimeout(Duration.ofSeconds(2));
        requestFactory.setReadTimeout(Duration.ofSeconds(5));
        this.restClient = builder
            .baseUrl(merchantServiceUrl)
            .requestFactory(requestFactory)
            .build();
    }

    MerchantServiceClient(RestClient restClient) {
        this.restClient = restClient;
    }

    public MerchantBalanceMutationResponse creditPending(
        UUID merchantId,
        UUID transactionId,
        BigDecimal amount
    ) {
        ApiResponse<MerchantBalanceMutationResponse> response = restClient.put()
            .uri("/api/v1/merchants/internal/{merchantId}/balances/pending/credit", merchantId)
            .contentType(MediaType.APPLICATION_JSON)
            .body(new MerchantPendingBalanceCreditRequest(transactionId, amount))
            .retrieve()
            .body(new ParameterizedTypeReference<>() {});

        if (response == null || !response.success() || response.code() != 200) {
            throw new RestClientException("Merchant pending credit was not confirmed");
        }

        MerchantBalanceMutationResponse balance = response.data();
        if (balance == null || !merchantId.equals(balance.merchantId())
            || balance.pendingBalance() == null || balance.pendingBalance().signum() < 0
            || balance.version() == null || balance.version() < 0) {
            throw new RestClientException("Invalid merchant pending credit response");
        }
        return balance;
    }
}
