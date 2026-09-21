package com.camelpay;

import com.camelpay.ledger.application.LedgerPostingService;
import com.camelpay.ledger.application.PaymentApprovalPosting;
import com.camelpay.order.application.OrderService;
import com.camelpay.payment.application.PaymentService;
import com.camelpay.payment.application.PaymentView;
import com.camelpay.payment.domain.PaymentTransaction;
import com.camelpay.payment.infrastructure.PaymentTransactionRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.UUID;

import static com.camelpay.support.PostgresTestSupport.assertViolates;
import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
@ActiveProfiles("test")
@Import(TestcontainersConfiguration.class)
class LedgerIntegrationTests {
    private static final Instant OCCURRED_AT = Instant.parse("2026-09-22T00:00:03Z");

    @Autowired OrderService orders;
    @Autowired PaymentService payments;
    @Autowired PaymentTransactionRepository transactions;
    @Autowired LedgerPostingService ledger;
    @Autowired JdbcTemplate jdbc;
    @Autowired PlatformTransactionManager transactionManager;

    @Test
    void postsApprovalJournalInsideCallerTransaction() {
        var approval = succeededApproval(createPayment(100_000));

        // 게시 서비스는 호출자의 트랜잭션에 참여한다. 트랜잭션 없이 부르면 거절한다.
        assertThat(catchThrowable(() -> ledger.postPaymentApproval(posting(approval))))
                .isNotNull();

        inTransaction(() -> ledger.postPaymentApproval(posting(approval)));

        assertThat(journalCount(approval.getId())).isEqualTo(1);
        assertThat(jdbc.queryForObject("""
                select count(*) from ledger_entries e join ledger_journals j on j.id = e.journal_id
                where j.source_id = ?
                """, Long.class, approval.getId())).isEqualTo(2);
    }

    @Test
    void rejectsDuplicatePostingOfSameOperation() {
        var approval = succeededApproval(createPayment(100_000));
        inTransaction(() -> ledger.postPaymentApproval(posting(approval)));

        // 웹훅과 조회가 같은 작업을 동시에 확정해도 분개는 하나여야 한다.
        assertViolates("uq_ledger_journals_source",
                () -> inTransaction(() -> ledger.postPaymentApproval(posting(approval))));
        assertThat(journalCount(approval.getId())).isEqualTo(1);
    }

    // 여러 행의 균형은 커밋 시점에 검사한다. 트랜잭션 자동 롤백으로 실패를 가리지 않도록 실제로 커밋한다.
    @Test
    void rejectsUnbalancedJournalAtCommit() {
        var approval = succeededApproval(createPayment(100_000));
        var soloEntryJournal = UUID.randomUUID();
        var unbalancedJournal = UUID.randomUUID();

        assertViolates("tg_ledger_balanced", () -> inTransaction(() -> {
            insertJournal(soloEntryJournal, approval);
            insertEntry(soloEntryJournal, "PG_CLEARING", "DEBIT", 100_000);
        }));
        assertViolates("tg_ledger_balanced", () -> inTransaction(() -> {
            insertJournal(unbalancedJournal, approval);
            insertEntry(unbalancedJournal, "PG_CLEARING", "DEBIT", 100_000);
            insertEntry(unbalancedJournal, "MERCHANT_PENDING", "CREDIT", 99_999);
        }));
        // Entry가 전혀 없는 분개도 커밋되지 않는다.
        assertViolates("tg_ledger_balanced",
                () -> inTransaction(() -> insertJournal(UUID.randomUUID(), approval)));

        assertThat(journalCount(approval.getId())).isZero();
    }

    @Test
    void rejectsChangesToPostedLedger() {
        var approval = succeededApproval(createPayment(100_000));
        inTransaction(() -> ledger.postPaymentApproval(posting(approval)));
        var journalId = jdbc.queryForObject("select id from ledger_journals where source_id = ?",
                UUID.class, approval.getId());

        assertViolates("tg_ledger_journals_immutable",
                () -> jdbc.update("update ledger_journals set merchant_id = ? where id = ?",
                        UUID.randomUUID(), journalId));
        assertViolates("tg_ledger_journals_immutable",
                () -> jdbc.update("delete from ledger_journals where id = ?", journalId));
        assertViolates("tg_ledger_entries_immutable",
                () -> jdbc.update("update ledger_entries set amount = 1 where journal_id = ?", journalId));
        assertViolates("tg_ledger_entries_immutable",
                () -> jdbc.update("delete from ledger_entries where journal_id = ?", journalId));
        // 이미 커밋된 분개에 Entry를 덧붙여 금액을 바꾸는 우회도 막는다.
        assertViolates("tg_ledger_entries_same_transaction",
                () -> insertEntry(journalId, "CASH", "DEBIT", 1));
    }

    @Test
    void appliesLedgerAndOutboxMigrations() {
        assertThat(jdbc.queryForObject("""
                select count(*) from flyway_schema_history where version in ('3', '4') and success
                """, Long.class)).isEqualTo(2);
    }

    private void insertJournal(UUID journalId, PaymentTransaction approval) {
        jdbc.update("""
                insert into ledger_journals
                (id, source_type, source_id, posting_role, merchant_id, payment_id, currency, occurred_at, recorded_at)
                values (?, 'PAYMENT', ?, 'APPROVAL', ?, ?, 'KRW', now(), now())
                """, journalId, approval.getId(), approval.getMerchantId(), approval.getPaymentId());
    }

    private void insertEntry(UUID journalId, String account, String side, long amount) {
        jdbc.update("insert into ledger_entries (id, journal_id, account, side, amount) values (?, ?, ?, ?, ?)",
                UUID.randomUUID(), journalId, account, side, amount);
    }

    private PaymentApprovalPosting posting(PaymentTransaction approval) {
        return new PaymentApprovalPosting(approval.getId(), approval.getMerchantId(), approval.getPaymentId(),
                approval.getAmount(), approval.getCurrency(), OCCURRED_AT);
    }

    private void inTransaction(Runnable work) {
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> work.run());
    }

    private static Throwable catchThrowable(Runnable work) {
        try {
            work.run();
            return null;
        } catch (RuntimeException failure) {
            return failure;
        }
    }

    private long journalCount(UUID transactionId) {
        return jdbc.queryForObject("select count(*) from ledger_journals where source_id = ?",
                Long.class, transactionId);
    }

    private PaymentView createPayment(long amount) {
        var order = orders.create(UUID.randomUUID(), "buyer-1", amount);
        return payments.create(order.id());
    }

    private PaymentTransaction succeededApproval(PaymentView payment) {
        var approval = transactions.save(PaymentTransaction.approval(payment.id(), payment.merchantId(),
                payment.requestedAmount(), payment.currency(), OCCURRED_AT));
        approval.startProcessing();
        approval.succeed("pg-tx-" + approval.getId(), OCCURRED_AT);
        return transactions.save(approval);
    }
}
