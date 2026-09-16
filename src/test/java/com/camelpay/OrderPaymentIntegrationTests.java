package com.camelpay;

import com.camelpay.order.application.OrderService;
import com.camelpay.payment.application.PaymentAlreadyExistsException;
import com.camelpay.payment.application.PaymentService;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;

import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class OrderPaymentIntegrationTests {
    @Autowired MockMvc mvc;
    @Autowired OrderService orders;
    @Autowired PaymentService payments;
    @Autowired JdbcTemplate jdbc;

    @Test
    void createsAndReadsOrderThroughApi() throws Exception {
        var result = mvc.perform(post("/api/orders").contentType("application/json").content("""
                {"merchantId":"%s","buyerRef":"buyer-1","amount":100000}
                """.formatted(UUID.randomUUID())))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.orderAmount").value(100_000))
                .andExpect(jsonPath("$.currency").value("KRW"))
                .andReturn();

        mvc.perform(get(result.getResponse().getHeader("Location")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.orderAmount").value(100_000));
    }

    @Test
    void createsPaymentFromStoredOrderAndRejectsDuplicate() throws Exception {
        var order = orders.create(UUID.randomUUID(), "buyer-1", 100_000);
        var request = "{\"orderId\":\"" + order.id() + "\"}";

        var result = mvc.perform(post("/api/payments").contentType("application/json").content(request))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.merchantId").value(order.merchantId().toString()))
                .andExpect(jsonPath("$.requestedAmount").value(100_000))
                .andExpect(jsonPath("$.status").value("READY"))
                .andExpect(jsonPath("$.approvedAmount").value(0))
                .andExpect(jsonPath("$.canceledAmount").value(0))
                .andExpect(jsonPath("$.remainingAmount").value(0))
                .andReturn();

        var location = result.getResponse().getHeader("Location");
        var paymentId = location.substring(location.lastIndexOf('/') + 1);

        mvc.perform(get(location))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.orderId").value(order.id().toString()));
        // 최초 응답을 잃은 클라이언트가 기존 결제를 찾을 수 있어야 한다.
        mvc.perform(post("/api/payments").contentType("application/json").content(request))
                .andExpect(status().isConflict())
                .andExpect(content().contentTypeCompatibleWith("application/problem+json"))
                .andExpect(jsonPath("$.code").value("PAYMENT_ALREADY_EXISTS"))
                .andExpect(jsonPath("$.paymentId").value(paymentId));
        assertThat(countPayments(order.id())).isEqualTo(1);
    }

    @Test
    void doesNotAcceptClientSuppliedPaymentAmount() throws Exception {
        var order = orders.create(UUID.randomUUID(), "buyer-1", 100_000);
        mvc.perform(post("/api/payments").contentType("application/json").content("""
                {"orderId":"%s","requestedAmount":1}
                """.formatted(order.id())))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
        assertThat(countPayments(order.id())).isZero();
    }

    @Test
    void rejectsInvalidInputAndMissingResources() throws Exception {
        mvc.perform(post("/api/orders").contentType("application/json").content("""
                {"merchantId":"%s","buyerRef":"buyer-1","amount":0}
                """.formatted(UUID.randomUUID())))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
        mvc.perform(post("/api/orders").contentType("application/json").content("{}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
        mvc.perform(post("/api/payments").contentType("application/json").content("{}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
        mvc.perform(get("/api/payments/not-a-uuid"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
        mvc.perform(post("/api/payments").contentType("application/json").content("""
                {"orderId":"%s"}
                """.formatted(UUID.randomUUID())))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("ORDER_NOT_FOUND"));
        mvc.perform(get("/api/orders/" + UUID.randomUUID()))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("ORDER_NOT_FOUND"));
        mvc.perform(get("/api/payments/" + UUID.randomUUID()))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("PAYMENT_NOT_FOUND"));
    }

    @Test
    void concurrentCreationCommitsExactlyOnePayment() throws Exception {
        var order = orders.create(UUID.randomUUID(), "buyer-1", 100_000);
        var ready = new CountDownLatch(2);
        var start = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var task = (java.util.concurrent.Callable<String>) () -> {
                ready.countDown();
                if (!start.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("start timeout");
                try {
                    payments.create(order.id());
                    return "created";
                } catch (PaymentAlreadyExistsException expected) {
                    return "conflict";
                }
            };
            var first = executor.submit(task);
            var second = executor.submit(task);
            try {
                assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            } finally {
                start.countDown();
            }
            assertThat(java.util.List.of(first.get(15, TimeUnit.SECONDS), second.get(15, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder("created", "conflict");
        }
        assertThat(countPayments(order.id())).isEqualTo(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"100000.5", "9223372036854775808"})
    void rejectsFractionalAndOverflowingAmounts(String amount) throws Exception {
        mvc.perform(post("/api/orders").contentType("application/json").content("""
                {"merchantId":"%s","buyerRef":"buyer-1","amount":%s}
                """.formatted(UUID.randomUUID(), amount)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
    }

    @Test
    void databaseRejectsDuplicateAndMismatchedOrderSnapshots() {
        var order = orders.create(UUID.randomUUID(), "buyer-1", 100_000);
        var payment = payments.create(order.id());

        assertViolates("uq_payments_order_id", () -> jdbc.update("""
                insert into payments
                (id, order_id, merchant_id, requested_amount, currency, approved_amount,
                 canceled_amount, status, version, created_at)
                select ?, order_id, merchant_id, requested_amount, currency, approved_amount,
                       canceled_amount, status, version, created_at from payments where id = ?
                """, UUID.randomUUID(), payment.id()));
        assertViolates("fk_payments_order_snapshot",
                () -> jdbc.update("update payments set requested_amount = 1 where id = ?", payment.id()));
        assertViolates("fk_payments_order_snapshot",
                () -> jdbc.update("update payments set merchant_id = ? where id = ?", UUID.randomUUID(), payment.id()));
        assertViolates("fk_payments_order_snapshot",
                () -> jdbc.update("update payments set order_id = ? where id = ?", UUID.randomUUID(), payment.id()));
        // 결제가 복사한 주문 계약은 주문 쪽에서도 바꾸거나 지울 수 없다. 금액은 CHECK를 통과하는 값으로 바꾼다.
        assertViolates("fk_payments_order_snapshot",
                () -> jdbc.update("update orders set order_amount = 200000 where id = ?", order.id()));
        assertViolates("fk_payments_order_snapshot",
                () -> jdbc.update("delete from orders where id = ?", order.id()));
    }

    @Test
    void databaseRejectsImpossibleAmountsAndPaymentStates() {
        var order = orders.create(UUID.randomUUID(), "buyer-1", 100_000);
        var payment = payments.create(order.id());

        assertViolates("ck_orders_positive_amount",
                () -> jdbc.update("update orders set order_amount = 0 where id = ?", order.id()));
        // PostgreSQL은 CHECK를 이름순으로 검사한다. 이 변경은 ck_payments_state도 위반하지만 취소 한도가 먼저 보고된다.
        assertViolates("ck_payments_canceled_amount",
                () -> jdbc.update("update payments set canceled_amount = 1 where id = ?", payment.id()));
        // 금액 CHECK는 모두 통과하고 상태와 금액의 조합만 틀린 변경이다.
        assertViolates("ck_payments_state",
                () -> jdbc.update("update payments set status = 'APPROVED' where id = ?", payment.id()));
    }

    @Test
    void appliesVersionOneMigrationToRealPostgres() {
        assertThat(jdbc.queryForObject("select count(*) from flyway_schema_history where version = '1' and success", Long.class))
                .isEqualTo(1);
    }

    private long countPayments(UUID orderId) {
        return jdbc.queryForObject("select count(*) from payments where order_id = ?", Long.class, orderId);
    }

    // 예외 타입만 확인하면 다른 제약이 대신 막아도 통과한다. 실제로 위반한 제약 이름까지 확인한다.
    private static void assertViolates(String constraint, ThrowingCallable statement) {
        assertThatThrownBy(statement)
                .isInstanceOf(DataIntegrityViolationException.class)
                .rootCause()
                .hasMessageContaining("\"" + constraint + "\"");
    }
}
