package com.camelpay;

import com.camelpay.infrastructure.pg.InMemoryPaymentGateway;
import com.camelpay.order.application.OrderService;
import com.camelpay.payment.application.PaymentService;
import com.camelpay.payment.application.PaymentView;
import com.camelpay.payment.application.ProviderExecutionResult.Succeeded;
import com.camelpay.payment.application.ProviderExecutionResult.Unknown;
import com.camelpay.payment.application.ProviderOperation;
import com.camelpay.payment.domain.PaymentStatus;
import com.camelpay.payment.domain.PaymentTransaction;
import com.camelpay.payment.domain.TransactionStatus;
import com.camelpay.payment.domain.TransactionType;
import com.camelpay.payment.infrastructure.PaymentTransactionRepository;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationVersion;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static com.camelpay.support.PostgresTestSupport.assertViolates;
import static com.camelpay.support.PostgresTestSupport.await;
import static com.camelpay.support.PostgresTestSupport.awaitBlockedSessions;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest
@ActiveProfiles("test")
@Import(TestcontainersConfiguration.class)
class PaymentTransactionIntegrationTests {
    private static final Instant REQUESTED_AT = Instant.parse("2026-09-22T00:00:00Z");
    private static final Instant CONFIRMED_AT = Instant.parse("2026-09-22T00:00:01Z");

    @Autowired OrderService orders;
    @Autowired PaymentService payments;
    @Autowired PaymentTransactionRepository transactions;
    @Autowired JdbcTemplate jdbc;
    @Autowired DataSource dataSource;
    @Autowired PlatformTransactionManager transactionManager;

    @Test
    void storesApprovalAndCancelHistoryOfOnePayment() {
        var payment = createPayment(100_000);
        var approval = transactions.save(approvalFor(payment));
        approval.startProcessing();
        approval.succeed("pg-tx-history-1", CONFIRMED_AT);
        transactions.save(approval);
        var cancel = transactions.save(PaymentTransaction.cancel(approval, 30_000, REQUESTED_AT.plusSeconds(10)));

        var reloaded = transactions.findById(approval.getId()).orElseThrow();
        assertThat(reloaded.getPaymentId()).isEqualTo(payment.id());
        assertThat(reloaded.getMerchantId()).isEqualTo(payment.merchantId());
        assertThat(reloaded.getType()).isEqualTo(TransactionType.APPROVAL);
        assertThat(reloaded.getAmount()).isEqualTo(100_000);
        assertThat(reloaded.getCurrency()).isEqualTo("KRW");
        assertThat(reloaded.getStatus()).isEqualTo(TransactionStatus.SUCCEEDED);
        assertThat(reloaded.getProviderOperationKey()).isEqualTo("camelpay:" + approval.getId());
        assertThat(reloaded.getProviderTransactionId()).isEqualTo("pg-tx-history-1");
        assertThat(reloaded.getRequestedAt()).isEqualTo(REQUESTED_AT);
        assertThat(reloaded.getConfirmedAt()).isEqualTo(CONFIRMED_AT);

        assertThat(transactions.findByPaymentIdOrderByRequestedAtAsc(payment.id()))
                .extracting(PaymentTransaction::getId)
                .containsExactly(approval.getId(), cancel.getId());
        // 비종단 작업은 취소 하나뿐이다.
        assertThat(transactions.findActiveByPaymentId(payment.id()))
                .hasValueSatisfying(active -> assertThat(active.getId()).isEqualTo(cancel.getId()));
        // 이번 단계는 작업만 저장한다. Payment 금액과 상태는 바꾸지 않는다.
        assertThat(payments.find(payment.id()).status()).isEqualTo(PaymentStatus.READY);
    }

    // 원승인을 getReferenceById 등으로 지연 로딩하면 Hibernate 프록시가 전달된다.
    // 프록시는 필드 직접 접근을 실제 엔티티로 위임하지 않으므로 도메인이 접근자를 사용해야 한다.
    @Test
    void createsCancelFromLazyProxyOfSucceededApproval() {
        var payment = createPayment(100_000);
        var approval = succeededApproval(payment);

        var cancel = new TransactionTemplate(transactionManager).execute(status ->
                PaymentTransaction.cancel(transactions.getReferenceById(approval.getId()),
                        30_000, REQUESTED_AT.plusSeconds(10)));

        assertThat(cancel.getType()).isEqualTo(TransactionType.CANCEL);
        assertThat(cancel.getOriginalApprovalId()).isEqualTo(approval.getId());
        assertThat(cancel.getPaymentId()).isEqualTo(payment.id());
        assertThat(cancel.getMerchantId()).isEqualTo(payment.merchantId());
        assertThat(cancel.getCurrency()).isEqualTo("KRW");
        assertThat(cancel.getAmount()).isEqualTo(30_000);
        // 복사한 소유자·원승인 참조가 실제 행과 맞아야 저장까지 통과한다.
        assertThat(transactions.save(cancel).getStatus()).isEqualTo(TransactionStatus.PENDING);
    }

    @Test
    void databaseRejectsImpossibleTransactionRows() {
        var payment = createPayment(100_000);
        var failed = failedApproval(payment);

        // 계약 필드는 UPDATE로 바꿀 수 없으므로(불변성 트리거) 잘못된 행을 직접 INSERT해 CHECK를 확인한다.
        assertViolates("ck_payment_transactions_positive_amount", () -> row(payment).set("amount", 0L).insert());
        assertViolates("ck_payment_transactions_currency", () -> row(payment).set("currency", "USD").insert());
        assertViolates("ck_payment_transactions_type", () -> row(payment).set("type", "REFUND").insert());
        assertViolates("ck_payment_transactions_status",
                () -> row(payment).set("status", "DONE").set("failure_code", null)
                        .set("confirmed_at", null).insert());
        // 취소만 원승인을 참조한다. 참조 없는 취소도, 참조를 가진 승인도 저장할 수 없다.
        assertViolates("ck_payment_transactions_original_approval",
                () -> row(payment).set("type", "CANCEL").insert());
        assertViolates("ck_payment_transactions_original_approval",
                () -> row(payment).set("original_approval_id", failed.getId()).insert());
        // 성공에는 외부 거래 ID가, 확정 거절에는 거절 코드가 있어야 한다.
        assertViolates("ck_payment_transactions_result",
                () -> row(payment).set("status", "SUCCEEDED").set("failure_code", null).insert());
        assertViolates("ck_payment_transactions_result",
                () -> row(payment).set("status", "PENDING").insert());
        // 외부 키는 작업 ID에서 만든 값만 저장할 수 있다. 이 규칙이 키의 전역 유일성도 보장한다.
        assertViolates("ck_payment_transactions_provider_operation_key",
                () -> row(payment).set("provider_operation_key", "camelpay:" + UUID.randomUUID()).insert());
    }

    @Test
    void databaseRejectsForeignKeyAndDuplicateViolations() {
        var payment = createPayment(100_000);
        var approval = succeededApproval(payment);
        var otherPayment = createPayment(100_000);
        var otherApproval = succeededApproval(otherPayment);

        assertViolates("fk_payment_transactions_payment",
                () -> row(payment).set("merchant_id", UUID.randomUUID()).insert());
        // 원승인 참조는 같은 Payment의 작업만 가리킬 수 있다.
        assertViolates("fk_payment_transactions_original_approval",
                () -> row(payment).set("type", "CANCEL").set("original_approval_id", otherApproval.getId()).insert());
        // 발급된 외부 거래 ID는 하나의 작업에만 속한다.
        assertViolates("uq_payment_transactions_provider_transaction_id",
                () -> row(payment).set("type", "CANCEL").set("original_approval_id", approval.getId())
                        .set("status", "SUCCEEDED").set("failure_code", null)
                        .set("provider_transaction_id", approval.getProviderTransactionId()).insert());
        // Payment마다 성공 승인은 하나뿐이다. 취소 이후 재승인도 막는다.
        assertViolates("uq_payment_transactions_succeeded_approval",
                () -> row(payment).set("status", "SUCCEEDED").set("failure_code", null)
                        .set("provider_transaction_id", "pg-tx-duplicate-approval").insert());
    }

    @Test
    void databaseKeepsConfirmedTransactionsImmutable() {
        var payment = createPayment(100_000);
        var approval = succeededApproval(payment);

        assertViolates("tg_payment_transactions_no_delete",
                () -> jdbc.update("delete from payment_transactions where id = ?", approval.getId()));
        assertViolates("tg_payment_transactions_immutable_contract",
                () -> jdbc.update("update payment_transactions set amount = 1 where id = ?", approval.getId()));
        assertViolates("tg_payment_transactions_immutable_contract",
                () -> jdbc.update("update payment_transactions set requested_at = now() where id = ?", approval.getId()));
        assertViolates("tg_payment_transactions_immutable_result",
                () -> jdbc.update("update payment_transactions set provider_transaction_id = 'pg-tx-other' where id = ?",
                        approval.getId()));
        assertViolates("tg_payment_transactions_immutable_result",
                () -> jdbc.update("update payment_transactions set status = 'UNKNOWN' where id = ?", approval.getId()));
        // 낙관적 잠금 version은 결과 불변성 검사에서 제외한다.
        assertThat(jdbc.update("update payment_transactions set version = version + 1 where id = ?", approval.getId()))
                .isEqualTo(1);
    }

    @Test
    void allowsNewTransactionAfterFailureButNotWhileResultIsUnknown() {
        var payment = createPayment(100_000);
        failedApproval(payment);

        // 확정 거절 이후에는 새 승인 작업을 만들 수 있다.
        var retry = transactions.save(approvalFor(payment));
        retry.startProcessing();
        retry.markResultUnknown();
        transactions.save(retry);

        // 결과 불명인 동안에는 후속 작업을 접수하지 못한다.
        var blocked = approvalFor(payment);
        assertThatThrownBy(() -> transactions.save(blocked))
                .isInstanceOf(DataIntegrityViolationException.class)
                .rootCause()
                .hasMessageContaining("\"uq_payment_transactions_active\"");
    }

    // 두 요청이 우연히 겹치기를 기대하지 않는다. 첫 요청이 활성 슬롯을 잡은 동안 두 번째 요청이 DB에서 대기하는지 확인한다.
    @Test
    void concurrentActiveTransactionsCommitExactlyOne() throws Exception {
        var payment = createPayment(100_000);
        var firstInserted = new CountDownLatch(1);
        var releaseFirst = new CountDownLatch(1);
        var transaction = new TransactionTemplate(transactionManager);

        try (var executor = Executors.newFixedThreadPool(2)) {
            var first = executor.submit(() -> transaction.execute(status -> {
                var saved = transactions.save(approvalFor(payment));
                transactions.flush();
                firstInserted.countDown();
                await(releaseFirst);
                return saved.getId();
            }));
            try {
                assertThat(firstInserted.await(10, TimeUnit.SECONDS)).isTrue();
                var second = executor.submit(() -> transactions.save(approvalFor(payment)).getId());

                assertThat(awaitBlockedSessions(jdbc, 1))
                        .as("두 번째 접수는 첫 접수가 잡은 활성 슬롯을 기다려야 한다")
                        .isTrue();
                assertThat(second).isNotDone();

                releaseFirst.countDown();
                var committed = first.get(15, TimeUnit.SECONDS);
                assertThatThrownBy(() -> second.get(15, TimeUnit.SECONDS))
                        .isInstanceOf(ExecutionException.class)
                        .rootCause()
                        .hasMessageContaining("\"uq_payment_transactions_active\"");
                assertThat(transactions.findActiveByPaymentId(payment.id()))
                        .hasValueSatisfying(active -> assertThat(active.getId()).isEqualTo(committed));
            } finally {
                releaseFirst.countDown();
            }
        }
        assertThat(countTransactions(payment.id())).isEqualTo(1);
    }

    // 저장한 작업 → 가짜 PG의 성공 응답 유실 → UNKNOWN 저장 → 조회로 같은 작업 확정까지의 기반 연결이다.
    // Payment 금액과 원장 반영은 다음 단계에서 구현한다.
    @Test
    void confirmsUnknownTransactionFromProviderLookup() {
        var gateway = new InMemoryPaymentGateway(Clock.fixed(Instant.parse("2026-09-22T00:00:05Z"), ZoneOffset.UTC));
        var payment = createPayment(100_000);
        var approval = transactions.save(approvalFor(payment));
        approval.startProcessing();
        // 저장할 때마다 반환된 인스턴스를 이어서 사용한다. 분리된 인스턴스를 다시 저장하면 낙관적 잠금이 충돌한다.
        approval = transactions.save(approval);

        gateway.loseResponseAfterApply(approval.getProviderOperationKey());
        var execution = gateway.approve(ProviderOperation.from(approval));
        assertThat(execution).isInstanceOf(Unknown.class);
        approval.markResultUnknown();
        approval = transactions.save(approval);
        assertThat(transactions.findActiveByPaymentId(payment.id())).isPresent();

        var lookup = gateway.lookup(approval.getProviderOperationKey());
        assertThat(lookup).isInstanceOf(Succeeded.class);
        var succeeded = (Succeeded) lookup;
        // 확정 전에 외부 결과가 같은 작업·금액·통화인지 대조한다.
        assertThat(succeeded.operation()).isEqualTo(ProviderOperation.from(approval));
        approval.succeed(succeeded.providerTransactionId(), CONFIRMED_AT);
        approval = transactions.save(approval);

        var confirmed = transactions.findById(approval.getId()).orElseThrow();
        assertThat(confirmed.getStatus()).isEqualTo(TransactionStatus.SUCCEEDED);
        assertThat(confirmed.getProviderTransactionId()).isNotBlank();
        assertThat(transactions.findActiveByPaymentId(payment.id())).isEmpty();
        // 응답을 잃었어도 외부 금액 효과는 한 번뿐이다.
        assertThat(gateway.appliedOperations()).isEqualTo(1);
        assertThat(payments.find(payment.id()).status()).isEqualTo(PaymentStatus.READY);
    }

    @Test
    void appliesVersionTwoMigrationToRealPostgres() {
        assertThat(jdbc.queryForObject("""
                select count(*) from flyway_schema_history where version = '2' and success
                """, Long.class)).isEqualTo(1);
    }

    // 빈 DB뿐 아니라 직전 스키마와 데이터가 있는 DB에서도 적용되어야 한다.
    @Test
    void appliesVersionTwoToDatabaseThatAlreadyHasVersionOneData() {
        var schema = "migration_check";
        var orderId = UUID.randomUUID();
        var paymentId = UUID.randomUUID();
        var merchantId = UUID.randomUUID();
        jdbc.execute("drop schema if exists " + schema + " cascade");
        try {
            var configuration = Flyway.configure().dataSource(dataSource).schemas(schema).createSchemas(true);
            configuration.target(MigrationVersion.fromVersion("1")).load().migrate();
            jdbc.update("insert into " + schema + ".orders"
                    + " (id, merchant_id, buyer_ref, order_amount, currency, created_at)"
                    + " values (?, ?, 'buyer-1', 100000, 'KRW', now())", orderId, merchantId);
            jdbc.update("insert into " + schema + ".payments"
                    + " (id, order_id, merchant_id, requested_amount, currency, approved_amount,"
                    + " canceled_amount, status, version, created_at)"
                    + " values (?, ?, ?, 100000, 'KRW', 0, 0, 'READY', 0, now())", paymentId, orderId, merchantId);

            configuration.target(MigrationVersion.LATEST).load().migrate();

            assertThat(jdbc.queryForObject("select count(*) from " + schema + ".flyway_schema_history"
                    + " where version = '2' and success", Long.class)).isEqualTo(1);
            assertThat(jdbc.queryForObject("select requested_amount from " + schema + ".payments where id = ?",
                    Long.class, paymentId)).isEqualTo(100_000);
            assertThat(jdbc.queryForObject("select count(*) from " + schema + ".payment_transactions",
                    Long.class)).isZero();
        } finally {
            jdbc.execute("drop schema if exists " + schema + " cascade");
        }
    }

    private PaymentView createPayment(long amount) {
        var order = orders.create(UUID.randomUUID(), "buyer-1", amount);
        return payments.create(order.id());
    }

    private PaymentTransaction approvalFor(PaymentView payment) {
        return PaymentTransaction.approval(payment.id(), payment.merchantId(),
                payment.requestedAmount(), payment.currency(), REQUESTED_AT);
    }

    private PaymentTransaction succeededApproval(PaymentView payment) {
        var approval = transactions.save(approvalFor(payment));
        approval.startProcessing();
        approval.succeed("pg-tx-" + approval.getId(), CONFIRMED_AT);
        return transactions.save(approval);
    }

    private PaymentTransaction failedApproval(PaymentView payment) {
        var approval = transactions.save(approvalFor(payment));
        approval.startProcessing();
        approval.fail("CARD_DECLINED", CONFIRMED_AT);
        return transactions.save(approval);
    }

    private long countTransactions(UUID paymentId) {
        return jdbc.queryForObject("select count(*) from payment_transactions where payment_id = ?",
                Long.class, paymentId);
    }

    private TransactionRow row(PaymentView payment) {
        return new TransactionRow(payment);
    }

    // 기본값은 유효한 확정 거절 행이다. 검증할 열만 바꿔 INSERT한다.
    private final class TransactionRow {
        private final Map<String, Object> values = new LinkedHashMap<>();

        private TransactionRow(PaymentView payment) {
            var id = UUID.randomUUID();
            values.put("id", id);
            values.put("payment_id", payment.id());
            values.put("merchant_id", payment.merchantId());
            values.put("type", "APPROVAL");
            values.put("amount", payment.requestedAmount());
            values.put("currency", payment.currency());
            values.put("original_approval_id", null);
            values.put("provider_operation_key", "camelpay:" + id);
            values.put("provider_transaction_id", null);
            values.put("failure_code", "CARD_DECLINED");
            values.put("status", "FAILED");
            values.put("requested_at", REQUESTED_AT.atOffset(ZoneOffset.UTC));
            values.put("confirmed_at", CONFIRMED_AT.atOffset(ZoneOffset.UTC));
            values.put("version", 0L);
        }

        private TransactionRow set(String column, Object value) {
            if (!values.containsKey(column)) throw new IllegalArgumentException("없는 열입니다: " + column);
            values.put(column, value);
            return this;
        }

        private void insert() {
            var columns = new ArrayList<>(values.keySet());
            var placeholders = columns.stream().map(column -> "?").toList();
            jdbc.update("insert into payment_transactions (" + String.join(", ", columns) + ") values ("
                            + String.join(", ", placeholders) + ")",
                    values.values().toArray());
        }
    }
}
