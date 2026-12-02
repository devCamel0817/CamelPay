package com.camelpay.infrastructure.web;

import com.camelpay.order.application.OrderService;
import com.camelpay.payment.application.PaymentApprovalService;
import com.camelpay.payment.application.PaymentCancelService;
import com.camelpay.payment.application.PaymentService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.util.UUID;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.mockito.BDDMockito.given;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest
class ApiExceptionHandlerTests {
    @Autowired MockMvc mvc;
    @MockitoBean OrderService orders;
    @MockitoBean PaymentService payments;
    @MockitoBean PaymentApprovalService approvals;
    @MockitoBean PaymentCancelService cancels;

    @Test
    void returnsProblemDetailWithCodeForSpringMvcErrors() throws Exception {
        mvc.perform(delete("/api/orders/" + UUID.randomUUID()))
                .andExpect(status().isMethodNotAllowed())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("METHOD_NOT_ALLOWED"));
        mvc.perform(post("/api/orders").contentType(MediaType.TEXT_PLAIN).content("x"))
                .andExpect(status().isUnsupportedMediaType())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("UNSUPPORTED_MEDIA_TYPE"));
        mvc.perform(get("/api/unknown"))
                .andExpect(status().isNotFound())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("NOT_FOUND"));
    }

    // 진입 계층 검증을 통과한 뒤의 인자 오류는 내부 불일치다. 400으로 가리지 않는다.
    @Test
    void treatsDomainArgumentErrorAsInternalAndHidesMessage() throws Exception {
        var paymentId = UUID.randomUUID();
        given(payments.find(paymentId)).willThrow(new IllegalArgumentException("internal-invariant-detail"));

        mvc.perform(get("/api/payments/" + paymentId))
                .andExpect(status().isInternalServerError())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("INTERNAL_ERROR"))
                .andExpect(content().string(not(containsString("internal-invariant-detail"))));
    }

    // 예상하지 못한 제약 위반을 409로 바꾸면 버그가 경합처럼 보인다.
    @Test
    void doesNotTranslateUnexpectedConstraintViolationIntoConflict() throws Exception {
        var orderId = UUID.randomUUID();
        given(payments.create(orderId)).willThrow(new DataIntegrityViolationException("uq_payments_order_id"));

        mvc.perform(post("/api/payments").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"orderId\":\"" + orderId + "\"}"))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.code").value("INTERNAL_ERROR"))
                .andExpect(content().string(not(containsString("uq_payments_order_id"))));
    }
}
