package com.camelpay;

import com.camelpay.order.application.OrderService;
import com.camelpay.payment.application.PaymentService;
import com.camelpay.payment.application.PaymentView;
import com.camelpay.support.TestClockConfiguration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Import({TestcontainersConfiguration.class, TestClockConfiguration.class})
class PaymentApprovalIntegrationTests {
    @Autowired MockMvc mvc;
    @Autowired OrderService orders;
    @Autowired PaymentService payments;
    @Autowired JdbcTemplate jdbc;

    @Test
    void acceptsApprovalAndReturnsPendingTransaction() throws Exception {
        var payment = createPayment(100_000);

        var result = mvc.perform(approve(payment.id(), "key-accept-1"))
                .andExpect(status().isAccepted())
                .andExpect(header().exists("Location"))
                .andExpect(jsonPath("$.paymentId").value(payment.id().toString()))
                .andExpect(jsonPath("$.type").value("APPROVAL"))
                .andExpect(jsonPath("$.amount").value(100_000))
                .andExpect(jsonPath("$.currency").value("KRW"))
                .andExpect(jsonPath("$.status").value("PENDING"))
                .andExpect(jsonPath("$.providerTransactionId").doesNotExist())
                .andExpect(jsonPath("$.confirmedAt").doesNotExist())
                .andReturn();

        var location = result.getResponse().getHeader("Location");
        var transactionId = location.substring(location.lastIndexOf('/') + 1);
        mvc.perform(get(location))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(transactionId))
                .andExpect(jsonPath("$.status").value("PENDING"));

        // 접수는 작업과 실행 큐, 멱등 레코드를 각각 하나씩만 남긴다. 금액은 아직 바뀌지 않는다.
        assertThat(countTransactions(payment.id())).isEqualTo(1);
        assertThat(countOutbox(payment.id())).isEqualTo(1);
        assertThat(outboxStage(transactionId)).isEqualTo("EXECUTE");
        assertThat(countIdempotencyRecords(payment.merchantId())).isEqualTo(1);
        assertThat(payments.find(payment.id()).status().name()).isEqualTo("READY");
    }

    @Test
    void returnsExistingTransactionForSameKeyAndRequest() throws Exception {
        var payment = createPayment(100_000);
        var first = approveAndReadId(payment.id(), "key-retry-1");

        // 응답을 잃은 클라이언트가 같은 키로 재요청해도 새 작업을 만들지 않는다.
        mvc.perform(approve(payment.id(), "key-retry-1"))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.id").value(first));

        assertThat(countTransactions(payment.id())).isEqualTo(1);
        assertThat(countOutbox(payment.id())).isEqualTo(1);
    }

    @Test
    void rejectsSameKeyUsedForAnotherPayment() throws Exception {
        var payment = createPayment(100_000);
        var otherPayment = createPaymentForMerchant(payment.merchantId(), 100_000);
        approveAndReadId(payment.id(), "key-conflict-1");

        mvc.perform(approve(otherPayment.id(), "key-conflict-1"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("IDEMPOTENCY_KEY_CONFLICT"))
                .andExpect(jsonPath("$.paymentId").value(payment.id().toString()));

        // 충돌한 요청은 흔적을 남기지 않는다.
        assertThat(countTransactions(otherPayment.id())).isZero();
        assertThat(countOutbox(otherPayment.id())).isZero();
        assertThat(countIdempotencyRecords(payment.merchantId())).isEqualTo(1);
    }

    @Test
    void rejectsNewKeyWhileAnotherOperationIsActive() throws Exception {
        var payment = createPayment(100_000);
        var active = approveAndReadId(payment.id(), "key-active-1");

        mvc.perform(approve(payment.id(), "key-active-2"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("PAYMENT_OPERATION_IN_PROGRESS"))
                .andExpect(jsonPath("$.transactionId").value(active));

        // 접수에 실패한 두 번째 키의 멱등 레코드도 롤백되어야 한다.
        assertThat(countTransactions(payment.id())).isEqualTo(1);
        assertThat(countIdempotencyRecords(payment.merchantId())).isEqualTo(1);
    }

    @Test
    void rejectsInvalidKeyAndMissingPayment() throws Exception {
        var payment = createPayment(100_000);

        mvc.perform(post("/api/payments/{id}/approvals", payment.id()))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
        mvc.perform(approve(payment.id(), "키-한글"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
        mvc.perform(approve(payment.id(), ""))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
        mvc.perform(approve(UUID.randomUUID(), "key-missing-1"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("PAYMENT_NOT_FOUND"));
        mvc.perform(get("/api/payment-transactions/{id}", UUID.randomUUID()))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("PAYMENT_TRANSACTION_NOT_FOUND"));

        assertThat(countTransactions(payment.id())).isZero();
    }

    @ParameterizedTest
    @ValueSource(ints = {2, 6})
    void acceptsSameKeyConcurrentlyAsOneOperation(int threads) throws Exception {
        var payment = createPayment(100_000);
        var barrier = new CyclicBarrier(threads);

        try (var executor = Executors.newFixedThreadPool(threads)) {
            var futures = new java.util.ArrayList<java.util.concurrent.Future<String>>();
            for (var index = 0; index < threads; index++) {
                futures.add(executor.submit((Callable<String>) () -> {
                    barrier.await(10, TimeUnit.SECONDS);
                    return approveAndReadId(payment.id(), "key-concurrent-" + threads);
                }));
            }
            var ids = new java.util.ArrayList<String>();
            for (var future : futures) ids.add(future.get(20, TimeUnit.SECONDS));

            // 동시 재전송은 모두 같은 작업을 받는다.
            assertThat(List.copyOf(ids)).containsOnly(ids.getFirst());
        }
        assertThat(countTransactions(payment.id())).isEqualTo(1);
        assertThat(countOutbox(payment.id())).isEqualTo(1);
    }

    private org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder approve(
            UUID paymentId, String idempotencyKey) {
        return post("/api/payments/{id}/approvals", paymentId).header("Idempotency-Key", idempotencyKey);
    }

    private String approveAndReadId(UUID paymentId, String idempotencyKey) throws Exception {
        var response = mvc.perform(approve(paymentId, idempotencyKey))
                .andExpect(status().isAccepted())
                .andReturn().getResponse().getContentAsString();
        return com.jayway.jsonpath.JsonPath.read(response, "$.id");
    }

    private PaymentView createPayment(long amount) {
        return createPaymentForMerchant(UUID.randomUUID(), amount);
    }

    private PaymentView createPaymentForMerchant(UUID merchantId, long amount) {
        var order = orders.create(merchantId, "buyer-1", amount);
        return payments.create(order.id());
    }

    private long countTransactions(UUID paymentId) {
        return jdbc.queryForObject("select count(*) from payment_transactions where payment_id = ?",
                Long.class, paymentId);
    }

    private long countOutbox(UUID paymentId) {
        return jdbc.queryForObject("select count(*) from payment_operation_outbox where payment_id = ?",
                Long.class, paymentId);
    }

    private long countIdempotencyRecords(UUID merchantId) {
        return jdbc.queryForObject("select count(*) from idempotency_records where merchant_id = ?",
                Long.class, merchantId);
    }

    private String outboxStage(String transactionId) {
        return jdbc.queryForObject("select stage from payment_operation_outbox where transaction_id = ?::uuid",
                String.class, transactionId);
    }
}
