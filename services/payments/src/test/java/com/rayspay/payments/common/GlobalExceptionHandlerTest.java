package com.rayspay.payments.common;

import com.rayspay.payments.domain.IllegalPaymentTransitionException;
import com.rayspay.payments.domain.PaymentStatus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class GlobalExceptionHandlerTest {

    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        mockMvc = MockMvcBuilders.standaloneSetup(new FailingController())
                .addFilters(new RequestIdFilter())
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
    }

    @Test
    void returns409WithStandardErrorShapeOnIllegalTransition() throws Exception {
        mockMvc.perform(get("/test/illegal").header(RequestIdFilter.HEADER_NAME, "req-409-check"))
                .andExpect(status().isConflict())
                .andExpect(header().string(RequestIdFilter.HEADER_NAME, "req-409-check"))
                .andExpect(jsonPath("$.code").value("INVALID_STATE_TRANSITION"))
                .andExpect(jsonPath("$.requestId").value("req-409-check"));
    }

    @Test
    void generatesRequestIdAndHidesStackTracesOn500() throws Exception {
        mockMvc.perform(get("/test/boom"))
                .andExpect(status().isInternalServerError())
                .andExpect(header().exists(RequestIdFilter.HEADER_NAME))
                .andExpect(jsonPath("$.code").value("INTERNAL_ERROR"))
                .andExpect(jsonPath("$.message").value("An unexpected internal error occurred"))
                .andExpect(jsonPath("$.requestId").isNotEmpty())
                .andExpect(content().string(not(containsString("secret-db-detail"))))
                .andExpect(content().string(not(containsString("RuntimeException"))));
    }

    @RestController
    static class FailingController {
        @GetMapping("/test/illegal")
        void illegal() {
            throw new IllegalPaymentTransitionException(PaymentStatus.CREATED, PaymentStatus.REFUNDED);
        }

        @GetMapping("/test/boom")
        void boom() {
            throw new RuntimeException("secret-db-detail");
        }
    }
}
