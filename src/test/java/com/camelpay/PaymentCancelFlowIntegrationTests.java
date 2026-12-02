package com.camelpay;

import com.camelpay.infrastructure.pg.InMemoryPaymentGateway;
import com.camelpay.order.application.OrderService;
import com.camelpay.payment.application.PaymentCancelService;
import com.camelpay.payment.application.PaymentOperationInProgressException;
import com.camelpay.payment.application.PaymentOperationWorker;
import com.camelpay.payment.application.PaymentService;
import com.camelpay.payment.application.PaymentView;
import com.camelpay.payment.domain.PaymentStatus;
import com.camelpay.support.MutableClock;
import com.camelpay.support.TestClockConfiguration;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

// 취소 접수·실행·확정과 같은 키 재전송을 실제 PostgreSQL에서 검증한다. (ADR-0010)
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Import({TestcontainersConfiguration.class, TestClockConfiguration.class})
class PaymentCancelFlowIntegrationTests {
    @Autowired MockMvc mvc;
    @Autowired OrderService orders;
    @Autowired PaymentService payments;
    @Autowired PaymentCancelService cancels;
    @Autowired PaymentOperationWorker worker;
    @Autowired InMemoryPaymentGateway gateway;
    @Autowired MutableClock clock;
    @Autowired JdbcTemplate jdbc;

    @BeforeEach
    void resetProviderClockAndQueue() {
        gateway.reset();
        clock.setTo(TestClockConfiguration.START);
        // 다른 테스트가 남긴 대기 작업이 작업자 한 회 실행에 섞이지 않게 한다.
        jdbc.update("""
                update payment_operation_outbox
                set stage = 'DONE', lease_token = null, lease_expires_at = null
                where stage <> 'DONE'
                """);
    }

    @Test
    void partiallyCancelsThenCancelsRemainingWithBalancedJournals() throws Exception {
        var payment = approvedPayment(100_000);

        var partial = acceptCancel(payment.id(), 30_000, "cancel-partial");
        worker.runOnce();

        assertThat(transactionStatus(partial)).isEqualTo("SUCCEEDED");
        var afterPartial = payments.find(payment.id());
        assertThat(afterPartial.status()).isEqualTo(PaymentStatus.PARTIALLY_CANCELED);
        assertThat(afterPartial.canceledAmount()).isEqualTo(30_000);
        assertThat(afterPartial.remainingAmount()).isEqualTo(70_000);
        assertThat(entriesOf(partial)).containsExactlyInAnyOrder(
                "DEBIT:MERCHANT_PENDING:30000", "CREDIT:PG_CLEARING:30000");

        // 전체취소는 잔액 전부를 금액으로 보낸다.
        var remaining = acceptCancel(payment.id(), 70_000, "cancel-remaining");
        worker.runOnce();

        var canceled = payments.find(payment.id());
        assertThat(canceled.status()).isEqualTo(PaymentStatus.CANCELED);
        assertThat(canceled.approvedAmount()).isEqualTo(100_000);
        assertThat(canceled.canceledAmount()).isEqualTo(100_000);
        assertThat(entriesOf(remaining)).containsExactlyInAnyOrder(
                "DEBIT:MERCHANT_PENDING:70000", "CREDIT:PG_CLEARING:70000");
        // 승인 1 + 취소 2. 전액 취소 후 이 결제의 PG_CLEARING·MERCHANT_PENDING 순잔액은 0이다.
        assertThat(journalCount(payment.id())).isEqualTo(3);
        assertThat(netBalance(payment.id(), "PG_CLEARING")).isZero();
        assertThat(netBalance(payment.id(), "MERCHANT_PENDING")).isZero();
        assertThat(gateway.appliedOperations()).isEqualTo(3);

        // 잔액이 0이면 새 키의 취소는 접수하지 않는다.
        mvc.perform(cancel(payment.id(), 1, "cancel-after-full"))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.code").value("CANCEL_AMOUNT_EXCEEDS_REMAINING"))
                .andExpect(jsonPath("$.remainingAmount").value(0));
    }

    @Test
    void returnsStoredResultForSameKeyAndRejectsSameKeyWithDifferentAmount() throws Exception {
        var payment = approvedPayment(100_000);
        var transactionId = acceptCancel(payment.id(), 100_000, "cancel-retry");
        worker.runOnce();
        assertThat(payments.find(payment.id()).status()).isEqualTo(PaymentStatus.CANCELED);

        // 응답을 잃은 클라이언트의 재요청이다. 잔액은 0이지만 '잔액 초과'가 아니라 저장된 결과를 받는다.
        mvc.perform(cancel(payment.id(), 100_000, "cancel-retry"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(transactionId.toString()))
                .andExpect(jsonPath("$.status").value("SUCCEEDED"));
        mvc.perform(cancel(payment.id(), 50_000, "cancel-retry"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("IDEMPOTENCY_KEY_CONFLICT"));

        assertThat(countCancels(payment.id())).isEqualTo(1);
        assertThat(journalCount(payment.id())).isEqualTo(2);
    }

    @Test
    void rejectsCancelBeforeApprovalBeyondRemainingAndMalformedRequests() throws Exception {
        var ready = createPayment(100_000);
        mvc.perform(cancel(ready.id(), 10_000, "cancel-ready"))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.code").value("PAYMENT_NOT_APPROVED"));

        var payment = approvedPayment(100_000);
        acceptCancel(payment.id(), 30_000, "cancel-first");
        worker.runOnce();

        mvc.perform(cancel(payment.id(), 70_001, "cancel-too-much"))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.code").value("CANCEL_AMOUNT_EXCEEDS_REMAINING"))
                .andExpect(jsonPath("$.remainingAmount").value(70_000));
        // 승인액을 넘는 금액도 같은 거절이다.
        mvc.perform(cancel(payment.id(), 100_001, "cancel-over-approved"))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.code").value("CANCEL_AMOUNT_EXCEEDS_REMAINING"));
        mvc.perform(post("/api/payments/{id}/cancels", payment.id()).header("Idempotency-Key", "cancel-bad")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"amount\":0}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
        mvc.perform(post("/api/payments/{id}/cancels", payment.id())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"amount\":1000}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));

        // 거절된 요청은 작업도 멱등 기록도 남기지 않는다.
        assertThat(countCancels(payment.id())).isEqualTo(1);
        assertThat(countCancels(ready.id())).isZero();
    }

    @Test
    void acceptsOnlyOneOfConcurrentCancelsWithDifferentKeys() throws Exception {
        var payment = approvedPayment(100_000);
        var threads = 4;
        var barrier = new CyclicBarrier(threads);

        var accepted = 0;
        var inProgress = 0;
        try (var executor = Executors.newFixedThreadPool(threads)) {
            var futures = new ArrayList<Future<String>>();
            for (var index = 0; index < threads; index++) {
                var key = "cancel-concurrent-" + index;
                futures.add(executor.submit((Callable<String>) () -> {
                    barrier.await(10, TimeUnit.SECONDS);
                    try {
                        // 각 요청은 혼자서는 잔액 안이지만 합치면 잔액을 넘는다.
                        cancels.cancel(payment.id(), 70_000, key);
                        return "ACCEPTED";
                    } catch (PaymentOperationInProgressException conflict) {
                        return "IN_PROGRESS";
                    }
                }));
            }
            for (var future : futures) {
                if (future.get(20, TimeUnit.SECONDS).equals("ACCEPTED")) accepted++;
                else inProgress++;
            }
        }

        // Payment 행 잠금으로 직렬화되어 하나만 접수되고 나머지는 진행 중 충돌이다.
        assertThat(accepted).isEqualTo(1);
        assertThat(inProgress).isEqualTo(threads - 1);
        assertThat(countCancels(payment.id())).isEqualTo(1);

        worker.runOnce();
        // 앞선 취소가 끝나면 남은 잔액 30,000원으로 다시 판정한다.
        mvc.perform(cancel(payment.id(), 70_000, "cancel-concurrent-late"))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.remainingAmount").value(30_000));
    }

    @Test
    void keepsPaymentUnchangedWhenProviderDeclinesCancel() throws Exception {
        var payment = approvedPayment(100_000);
        var declined = acceptCancel(payment.id(), 30_000, "cancel-decline");
        gateway.decline(providerKey(declined), "CANCEL_NOT_ALLOWED");

        worker.runOnce();

        assertThat(transactionStatus(declined)).isEqualTo("FAILED");
        assertThat(payments.find(payment.id()).status()).isEqualTo(PaymentStatus.APPROVED);
        assertThat(payments.find(payment.id()).canceledAmount()).isZero();
        assertThat(journalCount(payment.id())).isEqualTo(1);

        // 확정 거절 뒤에는 새 키로 다시 요청할 수 있다.
        acceptCancel(payment.id(), 30_000, "cancel-decline-retry");
    }

    @Test
    void recoversLostCancelResponseThroughLookupWithoutResending() throws Exception {
        var payment = approvedPayment(100_000);
        var executionsBefore = gateway.executionCalls();
        var transactionId = acceptCancel(payment.id(), 30_000, "cancel-lost-response");
        gateway.loseResponseAfterApply(providerKey(transactionId));

        worker.runOnce();

        assertThat(transactionStatus(transactionId)).isEqualTo("UNKNOWN");
        assertThat(payments.find(payment.id()).canceledAmount()).isZero();
        // 결과를 모르는 취소가 있는 동안 다른 취소는 접수하지 않는다.
        mvc.perform(cancel(payment.id(), 10_000, "cancel-lost-response-other"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("PAYMENT_OPERATION_IN_PROGRESS"))
                .andExpect(jsonPath("$.transactionId").value(transactionId.toString()));

        clock.advance(Duration.ofSeconds(6));
        worker.runOnce();

        assertThat(transactionStatus(transactionId)).isEqualTo("SUCCEEDED");
        assertThat(payments.find(payment.id()).canceledAmount()).isEqualTo(30_000);
        assertThat(cancelJournalCount(transactionId)).isEqualTo(1);
        // 조회로 확정했다. 취소 호출은 한 번뿐이다.
        assertThat(gateway.executionCalls() - executionsBefore).isEqualTo(1);
        assertThat(gateway.appliedOperations()).isEqualTo(2);
    }

    @Test
    void resendsCancelWithSameKeyAfterRepeatedNotFoundAndAppliesOnce() throws Exception {
        var payment = approvedPayment(100_000);
        var executionsBefore = gateway.executionCalls();
        var transactionId = acceptCancel(payment.id(), 30_000, "cancel-not-found");
        // 적용 전 타임아웃이다. 제공자에 기록이 없어 조회로는 끝까지 확인할 수 없다.
        gateway.loseResponseBeforeApply(providerKey(transactionId), 1);

        worker.runOnce();
        assertThat(transactionStatus(transactionId)).isEqualTo("UNKNOWN");

        // 기준(3회) 전까지는 조회만 한다.
        runLookups(3);
        assertThat(gateway.executionCalls() - executionsBefore).isEqualTo(1);
        assertThat(notFoundLookups(transactionId)).isEqualTo(3);

        // 기준에 도달하면 같은 작업 키로 재전송한다. 새 작업을 만들지 않는다.
        clock.advance(Duration.ofMinutes(1));
        worker.runOnce();

        assertThat(transactionStatus(transactionId)).isEqualTo("SUCCEEDED");
        assertThat(payments.find(payment.id()).status()).isEqualTo(PaymentStatus.PARTIALLY_CANCELED);
        assertThat(payments.find(payment.id()).canceledAmount()).isEqualTo(30_000);
        assertThat(cancelJournalCount(transactionId)).isEqualTo(1);
        assertThat(countCancels(payment.id())).isEqualTo(1);
        assertThat(gateway.executionCalls() - executionsBefore).isEqualTo(2);
        // 금액 효과는 승인 1 + 취소 1이다.
        assertThat(gateway.appliedOperations()).isEqualTo(2);
    }

    @Test
    void doesNotResendAfterProviderIdempotencyWindowExpires() throws Exception {
        var payment = approvedPayment(100_000);
        var executionsBefore = gateway.executionCalls();
        var transactionId = acceptCancel(payment.id(), 30_000, "cancel-window-expired");
        gateway.loseResponseBeforeApply(providerKey(transactionId), 1);
        worker.runOnce();

        // 제공자가 같은 키의 중복 방지를 보장하는 기간(24시간)이 지났다.
        clock.advance(Duration.ofHours(25));
        runLookups(5);

        // 보장이 없으면 다시 보내지 않는다. 결과 불명으로 남겨 후속 작업을 막고 운영 확인을 기다린다.
        assertThat(transactionStatus(transactionId)).isEqualTo("UNKNOWN");
        assertThat(gateway.executionCalls() - executionsBefore).isEqualTo(1);
        assertThat(payments.find(payment.id()).canceledAmount()).isZero();
        assertThat(cancelJournalCount(transactionId)).isZero();
    }

    @Test
    void resendsApprovalWithSameKeyAfterRepeatedNotFound() throws Exception {
        var payment = createPayment(100_000);
        var transactionId = accept(post("/api/payments/{id}/approvals", payment.id())
                .header("Idempotency-Key", "approval-not-found"));
        gateway.loseResponseBeforeApply(providerKey(transactionId), 1);

        worker.runOnce();
        runLookups(3);
        clock.advance(Duration.ofMinutes(1));
        worker.runOnce();

        // 승인도 같은 경로로 미해결 상태를 벗어난다. 승인은 한 번만 적용된다.
        assertThat(transactionStatus(transactionId)).isEqualTo("SUCCEEDED");
        assertThat(payments.find(payment.id()).status()).isEqualTo(PaymentStatus.APPROVED);
        assertThat(gateway.executionCalls()).isEqualTo(2);
        assertThat(gateway.appliedOperations()).isEqualTo(1);
        assertThat(journalCount(payment.id())).isEqualTo(1);
    }

    @Test
    void isolatesProviderSuccessThatBreaksInternalBalance() throws Exception {
        var payment = approvedPayment(100_000);
        var transactionId = acceptCancel(payment.id(), 30_000, "cancel-invariant");
        // 접수 이후 내부 잔액이 다른 경로로 바뀐 상황을 만든다. 정상 흐름에서는 생기지 않는 내부 불일치다.
        jdbc.update("update payments set canceled_amount = 99000, status = 'PARTIALLY_CANCELED' where id = ?",
                payment.id());

        worker.runOnce();

        // 외부는 이미 취소했으므로 실패로 확정하지 않는다. 결과 불명으로 격리하고 금액·원장을 바꾸지 않는다.
        assertThat(transactionStatus(transactionId)).isEqualTo("UNKNOWN");
        assertThat(lastErrorKind(transactionId)).isEqualTo("INVARIANT_VIOLATION");
        assertThat(payments.find(payment.id()).canceledAmount()).isEqualTo(99_000);
        assertThat(cancelJournalCount(transactionId)).isZero();
        // 불일치 격리는 NOT_FOUND가 아니므로 같은 키 재전송 대상이 되지 않는다.
        assertThat(notFoundLookups(transactionId)).isZero();
    }

    private void runLookups(int times) {
        for (var index = 0; index < times; index++) {
            // 조회 간격은 최대 5분이다. 그보다 길게 움직여 매번 실행 시각이 되게 한다.
            clock.advance(Duration.ofMinutes(6));
            worker.runOnce();
        }
    }

    private PaymentView approvedPayment(long amount) throws Exception {
        var payment = createPayment(amount);
        accept(post("/api/payments/{id}/approvals", payment.id())
                .header("Idempotency-Key", "approve-" + payment.id()));
        worker.runOnce();
        assertThat(payments.find(payment.id()).status()).isEqualTo(PaymentStatus.APPROVED);
        return payment;
    }

    private PaymentView createPayment(long amount) {
        var order = orders.create(UUID.randomUUID(), "buyer-1", amount);
        return payments.create(order.id());
    }

    private MockHttpServletRequestBuilder cancel(UUID paymentId, long amount, String idempotencyKey) {
        return post("/api/payments/{id}/cancels", paymentId)
                .header("Idempotency-Key", idempotencyKey)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"amount\":" + amount + "}");
    }

    private UUID acceptCancel(UUID paymentId, long amount, String idempotencyKey) throws Exception {
        return accept(cancel(paymentId, amount, idempotencyKey));
    }

    private UUID accept(MockHttpServletRequestBuilder request) throws Exception {
        var body = mvc.perform(request)
                .andExpect(status().isAccepted())
                .andReturn().getResponse().getContentAsString();
        return UUID.fromString(com.jayway.jsonpath.JsonPath.read(body, "$.id"));
    }

    private static String providerKey(UUID transactionId) {
        return "camelpay:" + transactionId;
    }

    private String transactionStatus(UUID transactionId) {
        return jdbc.queryForObject("select status from payment_transactions where id = ?", String.class, transactionId);
    }

    private String lastErrorKind(UUID transactionId) {
        return jdbc.queryForObject("select last_error_kind from payment_operation_outbox where transaction_id = ?",
                String.class, transactionId);
    }

    private int notFoundLookups(UUID transactionId) {
        return jdbc.queryForObject("""
                select consecutive_not_found_lookups from payment_operation_outbox where transaction_id = ?
                """, Integer.class, transactionId);
    }

    private long countCancels(UUID paymentId) {
        return jdbc.queryForObject("select count(*) from payment_transactions where payment_id = ? and type = 'CANCEL'",
                Long.class, paymentId);
    }

    private long journalCount(UUID paymentId) {
        return jdbc.queryForObject("select count(*) from ledger_journals where payment_id = ?", Long.class, paymentId);
    }

    private long cancelJournalCount(UUID transactionId) {
        return jdbc.queryForObject("""
                select count(*) from ledger_journals
                where source_type = 'PAYMENT' and posting_role = 'CANCEL' and source_id = ?
                """, Long.class, transactionId);
    }

    // 차변을 양수로 본 계정 순잔액이다.
    private long netBalance(UUID paymentId, String account) {
        return jdbc.queryForObject("""
                select coalesce(sum(case when e.side = 'DEBIT' then e.amount else -e.amount end), 0)
                from ledger_entries e join ledger_journals j on j.id = e.journal_id
                where j.payment_id = ? and e.account = ?
                """, Long.class, paymentId, account);
    }

    private List<String> entriesOf(UUID transactionId) {
        return jdbc.queryForList("""
                select e.side || ':' || e.account || ':' || e.amount
                from ledger_entries e join ledger_journals j on j.id = e.journal_id
                where j.source_id = ?
                """, String.class, transactionId);
    }
}
