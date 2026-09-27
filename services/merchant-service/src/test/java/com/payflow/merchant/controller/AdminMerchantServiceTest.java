package com.payflow.merchant.controller;

import static org.mockito.Mockito.verifyNoInteractions;

import java.util.UUID;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.test.web.servlet.MockMvc;

import org.junit.jupiter.api.Test;
import com.payflow.common.exception.GlobalExceptionHandler;
import com.payflow.merchant.config.RequestUser;
import com.payflow.merchant.service.MerchantService;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(controllers = AdminMerchantController.class)
@Import(GlobalExceptionHandler.class)
class AdminMerchantServiceTest {
    @Autowired
    MockMvc mockMvc;

    @MockBean
    MerchantService merchantService;

    @Test 
    void approve_whenRequesterIsNotAdmin_returnsForbidden() throws Exception {
        mockMvc.perform(put("/api/v1/admin/merchants/{merchantId}/approve", UUID.randomUUID())
                .header(RequestUser.HEADER_USER_ID, UUID.randomUUID().toString())
                .header(RequestUser.HEADER_USER_ROLE, "USER"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.code").value(403));
        verifyNoInteractions(merchantService);
    }

    @Test
    void reject_whenReasonIsBlank_returnsBadRequest() throws Exception {
        mockMvc.perform(put("/api/v1/admin/merchants/{merchantId}/reject", UUID.randomUUID())
                .header(RequestUser.HEADER_USER_ID, UUID.randomUUID().toString())
                .header(RequestUser.HEADER_USER_ROLE, "ADMIN")
                .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                .content("""
                        {"reason": " "}
                        """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.code").value(400));
    }
}
