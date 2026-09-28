package com.payflow.merchant.controller;

import java.util.UUID;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.payflow.common.dto.ApiResponse;
import com.payflow.merchant.dto.request.MerchantPendingBalanceCreditRequest;
import com.payflow.merchant.dto.response.MerchantBalanceMutationResponse;
import com.payflow.merchant.service.MerchantBalanceMutationService;

import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;

@RestController
@RequestMapping("api/v1/merchants/internal")
@RequiredArgsConstructor
public class InternalMerchantBalanceController {

    private final MerchantBalanceMutationService merchantBalanceMutationService;

    @PutMapping ("/{merchantId}/balances/pending/credit")
    public ResponseEntity<ApiResponse<MerchantBalanceMutationResponse>> creditPendingBalance(
            @PathVariable("merchantId") UUID merchantId,
            @Valid @RequestBody MerchantPendingBalanceCreditRequest request) {
        MerchantBalanceMutationResponse response = merchantBalanceMutationService.creditPending(
                merchantId,
                request.transactionId(),
                request.amount());
        return ResponseEntity.ok(ApiResponse.ok(response));
    }
}
