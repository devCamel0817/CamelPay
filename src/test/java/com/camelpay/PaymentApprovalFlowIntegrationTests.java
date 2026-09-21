package com.camelpay;

import com.camelpay.infrastructure.pg.InMemoryPaymentGateway;
import com.camelpay.order.application.OrderService;
import com.camelpay.payment.application.ClaimedOperation;
import com.camelpay.payment.application.OperationConfirmation;
import com.camelpay.payment.application.PaymentOperationConfirmationService;
import com.camelpay.payment.application.PaymentOperationWorker;
import com.camelpay.payment.application.PaymentService;
import com.camelpay.payment.application.PaymentView;
import com.camelpay.payment.application.ProviderExecutionResult.Succeeded;
import com.camelpay.payment.application.ProviderOperation;
import com.camelpay.payment.domain.PaymentStatus;
import com.camelpay.payment.infrastructure.PaymentTransactionRepository;
import com.camelpay.support.MutableClock;
import com.camelpay.support.TestClockConfiguration;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.time.Duration;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Import({TestcontainersConfiguration.class, TestClockConfiguration.class})
class PaymentApprovalFlowIntegrationTests {
    @Autowired MockMvc mvc;
    @Autowired OrderService orders;
    @Autowired PaymentService payments;
    @Autowired PaymentTransactionRepository transactions;
    @Autowired PaymentOperationWorker worker;
    @Autowired PaymentOperationConfirmationService confirmation;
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
    void approvesPaymentAndPostsBalancedJournalInOneTransaction() throws Exception {
        var payment = createPayment(100_000);
        var transactionId = accept(payment.id(), "flow-ok");

        assertThat(worker.runOnce()).isEqualTo(1);

        assertThat(transactionStatus(transactionId)).isEqualTo("SUCCEEDED");
        assertThat(payments.find(payment.id()).status()).isEqualTo(PaymentStatus.APPROVED);
        assertThat(payments.find(payment.id()).approvedAmount()).isEqualTo(100_000);
        assertThat(payments.find(payment.id()).remainingAmount()).isEqualTo(100_000);
        // 성공 작업 하나에 분개 하나, Entry 둘. 차변과 대변이 같다.
        assertThat(journalCount(transactionId)).isEqualTo(1);
        assertThat(entriesOf(transactionId)).containsExactlyInAnyOrder(
                "DEBIT:PG_CLEARING:100000", "CREDIT:MERCHANT_PENDING:100000");
        assertThat(outboxStage(transactionId)).isEqualTo("DONE");
        assertThat(gateway.appliedOperations()).isEqualTo(1);

        // 종단 상태가 된 뒤 같은 키로 재요청하면 저장된 결과를 200으로 돌려준다.
        mvc.perform(approve(payment.id(), "flow-ok"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(transactionId.toString()))
                .andExpect(jsonPath("$.status").value("SUCCEEDED"))
                .andExpect(jsonPath("$.providerTransactionId").isNotEmpty());
        assertThat(journalCount(transactionId)).isEqualTo(1);
    }

    @Test
    void keepsPaymentReadyWhenProviderDeclines() throws Exception {
        var payment = createPayment(100_000);
        var declined = accept(payment.id(), "flow-decline");
        gateway.decline(providerKey(declined), "CARD_DECLINED");

        worker.runOnce();

        assertThat(transactionStatus(declined)).isEqualTo("FAILED");
        assertThat(payments.find(payment.id()).status()).isEqualTo(PaymentStatus.READY);
        // 확정 거절에는 성공 분개를 게시하지 않는다.
        assertThat(journalCount(declined)).isZero();
        assertThat(gateway.appliedOperations()).isZero();

        // 확정 거절도 정상 처리된 작업이므로 200 + FAILED로 전달한다.
        mvc.perform(approve(payment.id(), "flow-decline"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("FAILED"))
                .andExpect(jsonPath("$.failureCode").value("CARD_DECLINED"));
        // 거절 뒤에는 새 키로 다시 시도할 수 있다.
        mvc.perform(approve(payment.id(), "flow-decline-retry"))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.status").value("PENDING"));
    }

    @Test
    void recoversLostSuccessResponseThroughLookupWithoutResendingApproval() throws Exception {
        var payment = createPayment(100_000);
        var transactionId = accept(payment.id(), "flow-lost-response");
        gateway.loseResponseAfterApply(providerKey(transactionId));

        worker.runOnce();

        // 외부에서는 성공했지만 응답을 잃었다. 실패로 바꾸지 않고 활성 작업으로 남긴다.
        assertThat(transactionStatus(transactionId)).isEqualTo("UNKNOWN");
        assertThat(payments.find(payment.id()).status()).isEqualTo(PaymentStatus.READY);
        assertThat(journalCount(transactionId)).isZero();
        assertThat(outboxStage(transactionId)).isEqualTo("LOOKUP");
        mvc.perform(approve(payment.id(), "flow-lost-response-other"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("PAYMENT_OPERATION_IN_PROGRESS"))
                .andExpect(jsonPath("$.transactionId").value(transactionId.toString()));

        clock.advance(Duration.ofSeconds(6));
        worker.runOnce();

        assertThat(transactionStatus(transactionId)).isEqualTo("SUCCEEDED");
        assertThat(payments.find(payment.id()).status()).isEqualTo(PaymentStatus.APPROVED);
        assertThat(journalCount(transactionId)).isEqualTo(1);
        // 외부 금액 효과와 승인 호출은 각각 한 번뿐이다.
        assertThat(gateway.appliedOperations()).isEqualTo(1);
        assertThat(gateway.executionCalls()).isEqualTo(1);
    }

    @Test
    void rollsBackWholeConfirmationWhenLedgerPostingFailsAndRecoversByLookup() {
        var payment = createPayment(100_000);
        var transactionId = accept(payment.id(), "flow-ledger-failure");

        // 원장 게시만 실패시킨다. 결제 확정과 같은 트랜잭션이므로 전체가 롤백되어야 한다.
        jdbc.execute("alter table ledger_entries add constraint ck_ledger_failure_injection check (false) not valid");
        try {
            worker.runOnce();
        } finally {
            jdbc.execute("alter table ledger_entries drop constraint ck_ledger_failure_injection");
        }

        assertThat(transactionStatus(transactionId)).isEqualTo("PROCESSING");
        assertThat(payments.find(payment.id()).status()).isEqualTo(PaymentStatus.READY);
        assertThat(journalCount(transactionId)).isZero();
        // 외부는 이미 성공했다. 내부 실패를 이유로 외부 성공을 버리지 않는다.
        assertThat(gateway.appliedOperations()).isEqualTo(1);

        // lease가 만료되면 승인을 다시 보내지 않고 조회로 복구한다.
        clock.advance(Duration.ofSeconds(31));
        worker.runOnce();

        assertThat(transactionStatus(transactionId)).isEqualTo("SUCCEEDED");
        assertThat(payments.find(payment.id()).status()).isEqualTo(PaymentStatus.APPROVED);
        assertThat(journalCount(transactionId)).isEqualTo(1);
        assertThat(gateway.executionCalls()).isEqualTo(1);
        assertThat(gateway.lookupCalls()).isEqualTo(1);
    }

    @Test
    void keepsUnknownWhenProviderHasNoRecordAndBlocksFurtherApprovals() throws Exception {
        var payment = createPayment(100_000);
        var transactionId = accept(payment.id(), "flow-not-found");
        // 적용 전에 끊긴 호출이다. 제공자에 기록이 없어 조회로도 확인할 수 없다.
        gateway.loseResponseBeforeApply(providerKey(transactionId), 3);

        worker.runOnce();
        assertThat(transactionStatus(transactionId)).isEqualTo("UNKNOWN");

        clock.advance(Duration.ofSeconds(6));
        worker.runOnce();

        // NOT_FOUND는 실패의 증거가 아니다. 미해결로 남기고 후속 승인을 계속 막는다.
        assertThat(transactionStatus(transactionId)).isEqualTo("UNKNOWN");
        assertThat(outboxStage(transactionId)).isEqualTo("LOOKUP");
        assertThat(payments.find(payment.id()).status()).isEqualTo(PaymentStatus.READY);
        assertThat(journalCount(transactionId)).isZero();
        assertThat(gateway.appliedOperations()).isZero();
        mvc.perform(approve(payment.id(), "flow-not-found-other"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("PAYMENT_OPERATION_IN_PROGRESS"));
    }

    @Test
    void ignoresResponsesFromExpiredOrCompletedLease() {
        var payment = createPayment(100_000);
        var transactionId = accept(payment.id(), "flow-stale-lease");
        var operation = ProviderOperation.from(transactions.findById(transactionId).orElseThrow());

        // 선점하지 않은 토큰의 응답은 반영하지 않는다.
        var stale = confirmation.confirm(new ClaimedOperation(transactionId, payment.id(), UUID.randomUUID()),
                new Succeeded(operation, "pg-tx-stale", clock.instant()));

        assertThat(stale).isEqualTo(OperationConfirmation.STALE_LEASE);
        assertThat(transactionStatus(transactionId)).isEqualTo("PENDING");
        assertThat(journalCount(transactionId)).isZero();

        worker.runOnce();
        assertThat(transactionStatus(transactionId)).isEqualTo("SUCCEEDED");

        // 확정이 끝난 뒤 도착한 늦은 응답도 분개를 늘리지 않는다.
        var late = confirmation.confirm(new ClaimedOperation(transactionId, payment.id(), UUID.randomUUID()),
                new Succeeded(operation, "pg-tx-late", clock.instant()));

        assertThat(late).isEqualTo(OperationConfirmation.STALE_LEASE);
        assertThat(journalCount(transactionId)).isEqualTo(1);
        assertThat(payments.find(payment.id()).approvedAmount()).isEqualTo(100_000);
    }

    private MockHttpServletRequestBuilder approve(UUID paymentId, String idempotencyKey) {
        return post("/api/payments/{id}/approvals", paymentId).header("Idempotency-Key", idempotencyKey);
    }

    private UUID accept(UUID paymentId, String idempotencyKey) {
        try {
            var body = mvc.perform(approve(paymentId, idempotencyKey))
                    .andExpect(status().isAccepted())
                    .andReturn().getResponse().getContentAsString();
            return UUID.fromString(com.jayway.jsonpath.JsonPath.read(body, "$.id"));
        } catch (Exception failure) {
            throw new IllegalStateException(failure);
        }
    }

    private PaymentView createPayment(long amount) {
        var order = orders.create(UUID.randomUUID(), "buyer-1", amount);
        return payments.create(order.id());
    }

    private static String providerKey(UUID transactionId) {
        return "camelpay:" + transactionId;
    }

    private String transactionStatus(UUID transactionId) {
        return jdbc.queryForObject("select status from payment_transactions where id = ?", String.class, transactionId);
    }

    private String outboxStage(UUID transactionId) {
        return jdbc.queryForObject("select stage from payment_operation_outbox where transaction_id = ?",
                String.class, transactionId);
    }

    private long journalCount(UUID transactionId) {
        return jdbc.queryForObject("""
                select count(*) from ledger_journals
                where source_type = 'PAYMENT' and posting_role = 'APPROVAL' and source_id = ?
                """, Long.class, transactionId);
    }

    private List<String> entriesOf(UUID transactionId) {
        return jdbc.queryForList("""
                select e.side || ':' || e.account || ':' || e.amount
                from ledger_entries e join ledger_journals j on j.id = e.journal_id
                where j.source_id = ?
                """, String.class, transactionId);
    }
}
