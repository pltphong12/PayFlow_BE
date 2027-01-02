package com.payflow.transaction.controller;

import com.payflow.common.dto.ApiResponse;
import com.payflow.common.exception.BusinessException;
import com.payflow.transaction.dto.request.CreateQrPaymentRequest;
import com.payflow.transaction.dto.response.QrPaymentResponse;
import com.payflow.transaction.service.QrPaymentSagaService;
import jakarta.validation.Valid;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.util.StringUtils;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

@RestController
@RequestMapping("/api/v1/transactions/internal/qr-payments")
public class InternalQrPaymentController {
    private final QrPaymentSagaService saga;
    private final byte[] merchantToken;

    public InternalQrPaymentController(
        QrPaymentSagaService saga,
        @Value("${QR_PAYMENT_INTERNAL_TOKEN:}") String merchantToken
    ) {
        this.saga = saga;
        this.merchantToken = StringUtils.hasText(merchantToken)
            ? merchantToken.getBytes(StandardCharsets.UTF_8) : new byte[0];
    }

    @PostMapping
    public ApiResponse<QrPaymentResponse> pay(
        @RequestHeader(value = "X-Internal-Token", required = false) String token,
        @RequestHeader(value = "Idempotency-Key", required = false) String key,
        @Valid @RequestBody CreateQrPaymentRequest request
    ) {
        validateHeaders(token, key);
        return ApiResponse.ok(saga.pay(request, key));
    }

    @GetMapping("/status")
    public ApiResponse<QrPaymentResponse> status(
        @RequestHeader(value = "X-Internal-Token", required = false) String token,
        @RequestHeader(value = "Idempotency-Key", required = false) String key
    ) {
        validateHeaders(token, key);
        return ApiResponse.ok(saga.getPaymentStatus(key));
    }

    private void validateHeaders(String token, String key) {
        if (merchantToken.length == 0) {
            throw new BusinessException(HttpStatus.SERVICE_UNAVAILABLE, "QR payment API unavailable");
        }
        if (token == null || !MessageDigest.isEqual(merchantToken, token.getBytes(StandardCharsets.UTF_8))) {
            throw new BusinessException(HttpStatus.UNAUTHORIZED, "Unauthorized internal caller");
        }
        if (!StringUtils.hasText(key) || key.length() > 255) {
            throw new BusinessException(HttpStatus.BAD_REQUEST, "Idempotency-Key must contain 1 to 255 characters");
        }
    }
}
