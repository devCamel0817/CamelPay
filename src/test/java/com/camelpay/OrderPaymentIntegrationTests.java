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
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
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
    @Autowired PlatformTransactionManager transactionManager;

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

    // 두 요청이 우연히 겹치기를 기대하지 않는다. 첫 요청이 잠금을 쥔 동안 두 번째 요청이 DB에서 대기하는지 확인한다.
    @Test
    void concurrentCreationWaitsForOrderLockAndCommitsExactlyOnePayment() throws Exception {
        var order = orders.create(UUID.randomUUID(), "buyer-1", 100_000);
        var firstHoldsLock = new CountDownLatch(1);
        var releaseFirst = new CountDownLatch(1);
        var transaction = new TransactionTemplate(transactionManager);

        try (var executor = Executors.newFixedThreadPool(2)) {
            // 커밋 직전에 멈추기 위해 결제 생성을 감싼 트랜잭션 안에서 대기한다.
            var first = executor.submit(() -> transaction.execute(status -> {
                var created = payments.create(order.id());
                firstHoldsLock.countDown();
                await(releaseFirst);
                return created;
            }));
            try {
                assertThat(firstHoldsLock.await(10, TimeUnit.SECONDS)).isTrue();
                var second = executor.submit(() -> payments.create(order.id()));

                assertThat(awaitBlockedSessions(1))
                        .as("두 번째 요청은 첫 요청이 잡은 주문 행 잠금을 기다려야 한다")
                        .isTrue();
                assertThat(second).isNotDone();

                releaseFirst.countDown();
                var created = first.get(15, TimeUnit.SECONDS);
                assertThatThrownBy(() -> second.get(15, TimeUnit.SECONDS))
                        .isInstanceOf(ExecutionException.class)
                        .cause()
                        .isInstanceOfSatisfying(PaymentAlreadyExistsException.class, conflict ->
                                assertThat(conflict.details()).containsEntry("paymentId", created.id()));
            } finally {
                releaseFirst.countDown();
            }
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

    // 실행 순서를 sleep으로 가정하지 않는다. 다른 세션에 막힌 DB 세션이 실제로 생길 때까지 상태를 확인한다.
    private boolean awaitBlockedSessions(long expected) throws InterruptedException {
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            var blocked = jdbc.queryForObject("""
                    select count(*) from pg_stat_activity
                    where datname = current_database() and cardinality(pg_blocking_pids(pid)) > 0
                    """, Long.class);
            if (blocked == expected) return true;
            TimeUnit.MILLISECONDS.sleep(20);
        }
        return false;
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(30, TimeUnit.SECONDS)) throw new IllegalStateException("latch timeout");
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(exception);
        }
    }

    // 예외 타입만 확인하면 다른 제약이 대신 막아도 통과한다. 실제로 위반한 제약 이름까지 확인한다.
    private static void assertViolates(String constraint, ThrowingCallable statement) {
        assertThatThrownBy(statement)
                .isInstanceOf(DataIntegrityViolationException.class)
                .rootCause()
                .hasMessageContaining("\"" + constraint + "\"");
    }
}
