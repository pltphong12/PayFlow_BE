package com.payflow.transaction.controller;

import com.payflow.common.exception.GlobalExceptionHandler;
import com.payflow.transaction.service.QrPaymentSagaService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.UUID;

import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(controllers = InternalQrPaymentController.class)
@Import(GlobalExceptionHandler.class)
class InternalQrPaymentControllerTest {
    private static final String PATH = "/api/v1/transactions/internal/qr-payments";
    private static final String TOKEN = UUID.randomUUID().toString();

    @DynamicPropertySource
    static void configureToken(DynamicPropertyRegistry registry) {
        registry.add("QR_PAYMENT_INTERNAL_TOKEN", () -> TOKEN);
    }

    @Autowired MockMvc mvc;
    @MockitoBean QrPaymentSagaService saga;

    @Test
    void userHeadersCannotAuthorizeEitherInternalOperation() throws Exception {
        mvc.perform(payment("50000").header("Idempotency-Key", "payment-1")
                .header("X-User-Id", UUID.randomUUID()).header("X-User-Role", "ADMIN"))
            .andExpect(status().isUnauthorized())
            .andExpect(jsonPath("$.success").value(false));
        mvc.perform(get(PATH + "/status").header("X-Internal-Token", "wrong")
                .header("Idempotency-Key", "payment-1"))
            .andExpect(status().isUnauthorized())
            .andExpect(jsonPath("$.code").value(401));
        verifyNoInteractions(saga);
    }

    @Test
    void missingConfigurationDisablesPaymentEvenWithAnEmptyHeader() throws Exception {
        var disabled = MockMvcBuilders.standaloneSetup(new InternalQrPaymentController(saga, ""))
            .setControllerAdvice(new GlobalExceptionHandler()).build();
        disabled.perform(payment("50000").header("Idempotency-Key", "payment-1")
                .header("X-Internal-Token", ""))
            .andExpect(status().isServiceUnavailable());
        verifyNoInteractions(saga);
    }

    @Test
    void invalidKeysAreRejectedBeforeSaga() throws Exception {
        mvc.perform(payment("50000").header("X-Internal-Token", TOKEN))
            .andExpect(status().isBadRequest());
        mvc.perform(payment("50000").header("X-Internal-Token", TOKEN)
                .header("Idempotency-Key", "a".repeat(256)))
            .andExpect(status().isBadRequest());
        mvc.perform(get(PATH + "/status").header("X-Internal-Token", TOKEN)
                .header("Idempotency-Key", "  "))
            .andExpect(status().isBadRequest());
        verifyNoInteractions(saga);
    }

    @Test
    void invalidBodyIsRejectedBeforeSaga() throws Exception {
        mvc.perform(payment("1.001").header("X-Internal-Token", TOKEN)
                .header("Idempotency-Key", "payment-1"))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("amount")));
        mvc.perform(post(PATH).header("X-Internal-Token", TOKEN)
                .header("Idempotency-Key", "payment-1").contentType(MediaType.APPLICATION_JSON)
                .content("{}"))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.code").value(400));
        verifyNoInteractions(saga);
    }

    private MockHttpServletRequestBuilder payment(String amount) {
        return post(PATH).contentType(MediaType.APPLICATION_JSON).content("""
            {"senderUserId":"%s","merchantId":"%s","qrId":"%s","amount":%s}
            """.formatted(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), amount));
    }
}
