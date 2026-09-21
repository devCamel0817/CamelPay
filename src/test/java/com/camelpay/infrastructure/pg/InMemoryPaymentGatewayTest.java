package com.camelpay.infrastructure.pg;

import com.camelpay.payment.application.ProviderContractConflictException;
import com.camelpay.payment.application.ProviderExecutionResult;
import com.camelpay.payment.application.ProviderExecutionResult.Declined;
import com.camelpay.payment.application.ProviderExecutionResult.Succeeded;
import com.camelpay.payment.application.ProviderExecutionResult.Unknown;
import com.camelpay.payment.application.ProviderLookupResult.NotFound;
import com.camelpay.payment.application.ProviderOperation;
import com.camelpay.payment.domain.TransactionType;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.IntFunction;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

class InMemoryPaymentGatewayTest {
    private final InMemoryPaymentGateway gateway = new InMemoryPaymentGateway(Clock.fixed(Instant.parse("2026-09-22T00:00:05Z"), ZoneOffset.UTC));
    private final UUID merchantId = UUID.randomUUID();
    private final UUID paymentId = UUID.randomUUID();

    @Test
    void approvesThenCancelsUntilBalanceIsExhausted() {
        var approvalId = succeededApprovalId(100_000);

        var partial = gateway.cancel(cancelOperation("cancel-1", 30_000), approvalId);
        var remaining = gateway.cancel(cancelOperation("cancel-2", 70_000), approvalId);
        var excessive = gateway.cancel(cancelOperation("cancel-3", 1), approvalId);

        assertThat(partial).isInstanceOf(Succeeded.class);
        assertThat(remaining).isInstanceOf(Succeeded.class);
        // 취소마다 별도 외부 거래 ID를 발급한다.
        assertThat(providerTransactionId(partial)).isNotEqualTo(providerTransactionId(remaining));
        assertThat(excessive).isInstanceOfSatisfying(Declined.class,
                declined -> assertThat(declined.declineCode()).isEqualTo("CANCEL_AMOUNT_EXCEEDS_BALANCE"));
        assertThat(gateway.appliedOperations()).isEqualTo(3);
    }

    @Test
    void rejectsCancelOfUnknownOrOtherPaymentsApproval() {
        var approvalId = succeededApprovalId(100_000);
        var otherPayment = new ProviderOperation("cancel-other", TransactionType.CANCEL,
                merchantId, UUID.randomUUID(), 10_000, "KRW");
        var otherMerchant = new ProviderOperation("cancel-merchant", TransactionType.CANCEL,
                UUID.randomUUID(), paymentId, 10_000, "KRW");

        assertThat(gateway.cancel(cancelOperation("cancel-missing", 10_000), "pg-tx-missing"))
                .isInstanceOfSatisfying(Declined.class,
                        declined -> assertThat(declined.declineCode()).isEqualTo("ORIGINAL_TRANSACTION_NOT_FOUND"));
        assertThat(gateway.cancel(otherPayment, approvalId))
                .isInstanceOfSatisfying(Declined.class,
                        declined -> assertThat(declined.declineCode()).isEqualTo("ORIGINAL_TRANSACTION_MISMATCH"));
        assertThat(gateway.cancel(otherMerchant, approvalId))
                .isInstanceOfSatisfying(Declined.class,
                        declined -> assertThat(declined.declineCode()).isEqualTo("ORIGINAL_TRANSACTION_MISMATCH"));
        // 거절에는 금액 효과가 없다. 승인 한 건만 적용되어 있다.
        assertThat(gateway.appliedOperations()).isEqualTo(1);
    }

    @Test
    void returnsStoredResultForRetransmissionOfSameKey() {
        var first = gateway.approve(approvalOperation("approval-1", 100_000));
        var retransmission = gateway.approve(approvalOperation("approval-1", 100_000));

        assertThat(retransmission).isEqualTo(first);
        assertThat(gateway.executionCalls()).isEqualTo(2);
        assertThat(gateway.appliedOperations()).isEqualTo(1);
    }

    @Test
    void rejectsSameKeyWithDifferentRequestAndKeepsStoredResult() {
        var stored = gateway.approve(approvalOperation("approval-1", 100_000));
        var approvalId = providerTransactionId(stored);
        gateway.cancel(cancelOperation("cancel-1", 30_000), approvalId);

        assertConflict(() -> gateway.approve(approvalOperation("approval-1", 99_999)));
        assertConflict(() -> gateway.approve(new ProviderOperation("approval-1", TransactionType.APPROVAL,
                UUID.randomUUID(), paymentId, 100_000, "KRW")));
        assertConflict(() -> gateway.approve(new ProviderOperation("approval-1", TransactionType.APPROVAL,
                merchantId, UUID.randomUUID(), 100_000, "KRW")));
        assertConflict(() -> gateway.cancel(cancelOperation("approval-1", 100_000), approvalId));
        assertConflict(() -> gateway.cancel(cancelOperation("cancel-1", 30_000), "pg-tx-other"));

        assertThat(gateway.approve(approvalOperation("approval-1", 100_000))).isEqualTo(stored);
        assertThat(gateway.appliedOperations()).isEqualTo(2);
    }

    @Test
    void declinesWithoutAmountEffectAndKeepsTheDecision() {
        gateway.decline("approval-1", "CARD_DECLINED");

        var declined = gateway.approve(approvalOperation("approval-1", 100_000));
        var retransmission = gateway.approve(approvalOperation("approval-1", 100_000));

        assertThat(declined).isInstanceOfSatisfying(Declined.class,
                result -> assertThat(result.declineCode()).isEqualTo("CARD_DECLINED"));
        assertThat(retransmission).isEqualTo(declined);
        assertThat(gateway.appliedOperations()).isZero();
        assertThat(gateway.lookup("approval-1")).isEqualTo(declined);
    }

    @Test
    void appliesOnceAfterTimeoutBeforeApply() {
        gateway.loseResponseBeforeApply("approval-1", 1);

        var timedOut = gateway.approve(approvalOperation("approval-1", 100_000));
        // 적용 전에 끊긴 호출은 제공자에 기록이 없다.
        var lookup = gateway.lookup("approval-1");
        var resent = gateway.approve(approvalOperation("approval-1", 100_000));

        assertThat(timedOut).isInstanceOf(Unknown.class);
        assertThat(lookup).isInstanceOf(NotFound.class);
        assertThat(resent).isInstanceOf(Succeeded.class);
        assertThat(gateway.executionCalls()).isEqualTo(2);
        assertThat(gateway.appliedOperations()).isEqualTo(1);
    }

    @Test
    void keepsSingleEffectWhenResponseIsLostAfterApply() {
        gateway.loseResponseAfterApply("approval-1");

        var timedOut = gateway.approve(approvalOperation("approval-1", 100_000));
        var lookup = gateway.lookup("approval-1");
        var resent = gateway.approve(approvalOperation("approval-1", 100_000));

        assertThat(timedOut).isInstanceOf(Unknown.class);
        assertThat(lookup).isInstanceOf(Succeeded.class);
        assertThat(resent).isEqualTo(lookup);
        assertThat(gateway.appliedOperations()).isEqualTo(1);
    }

    @Test
    void returnsNotFoundUntilLookupDelayPasses() {
        gateway.delayLookup("approval-1", 2);
        var approved = gateway.approve(approvalOperation("approval-1", 100_000));

        assertThat(gateway.lookup("approval-1")).isInstanceOf(NotFound.class);
        assertThat(gateway.lookup("approval-1")).isInstanceOf(NotFound.class);
        assertThat(gateway.lookup("approval-1")).isEqualTo(approved);
        assertThat(gateway.lookupCalls()).isEqualTo(3);
        assertThat(gateway.appliedOperations()).isEqualTo(1);
    }

    @Test
    void appliesSameKeyOnlyOnceUnderConcurrentRetransmission() throws Exception {
        var operation = approvalOperation("approval-1", 100_000);

        var results = runConcurrently(8, index -> gateway.approve(operation));

        assertThat(results).allMatch(result -> result instanceof Succeeded);
        assertThat(results).containsOnly(results.getFirst());
        assertThat(gateway.executionCalls()).isEqualTo(8);
        assertThat(gateway.appliedOperations()).isEqualTo(1);
    }

    @Test
    void doesNotExceedApprovedAmountUnderConcurrentCancelsWithDifferentKeys() throws Exception {
        var approvalId = succeededApprovalId(100_000);

        // 서로 다른 취소 키 4개가 동시에 60,000원씩 요청해도 승인액을 넘어 취소되지 않는다.
        var results = runConcurrently(4, index -> gateway.cancel(cancelOperation("cancel-" + index, 60_000), approvalId));

        assertThat(results).filteredOn(result -> result instanceof Succeeded).hasSize(1);
        assertThat(results).filteredOn(result -> result instanceof Declined).hasSize(3);
        assertThat(results).filteredOn(result -> result instanceof Declined)
                .allSatisfy(result -> assertThat(((Declined) result).declineCode())
                        .isEqualTo("CANCEL_AMOUNT_EXCEEDS_BALANCE"));
        // 승인 1회 + 취소 1회만 금액 효과가 있다.
        assertThat(gateway.appliedOperations()).isEqualTo(2);
    }

    @Test
    void resetClearsRecordsAndCounters() {
        gateway.approve(approvalOperation("approval-1", 100_000));

        gateway.reset();

        assertThat(gateway.executionCalls()).isZero();
        assertThat(gateway.appliedOperations()).isZero();
        assertThat(gateway.lookup("approval-1")).isInstanceOf(NotFound.class);
    }

    private String succeededApprovalId(long amount) {
        return providerTransactionId(gateway.approve(approvalOperation("approval-1", amount)));
    }

    private ProviderOperation approvalOperation(String key, long amount) {
        return new ProviderOperation(key, TransactionType.APPROVAL, merchantId, paymentId, amount, "KRW");
    }

    private ProviderOperation cancelOperation(String key, long amount) {
        return new ProviderOperation(key, TransactionType.CANCEL, merchantId, paymentId, amount, "KRW");
    }

    private static String providerTransactionId(ProviderExecutionResult result) {
        return ((Succeeded) result).providerTransactionId();
    }

    private static void assertConflict(Runnable call) {
        assertThatExceptionOfType(ProviderContractConflictException.class).isThrownBy(call::run);
    }

    private static List<ProviderExecutionResult> runConcurrently(
            int threads, IntFunction<ProviderExecutionResult> call) throws Exception {
        // 우연한 겹침을 기대하지 않는다. 모든 스레드가 barrier에서 만난 뒤 동시에 호출한다.
        var barrier = new CyclicBarrier(threads);
        try (ExecutorService executor = Executors.newFixedThreadPool(threads)) {
            List<Future<ProviderExecutionResult>> futures = new ArrayList<>();
            for (var index = 0; index < threads; index++) {
                var current = index;
                futures.add(executor.submit((Callable<ProviderExecutionResult>) () -> {
                    barrier.await(10, TimeUnit.SECONDS);
                    return call.apply(current);
                }));
            }
            List<ProviderExecutionResult> results = new ArrayList<>();
            for (var future : futures) results.add(future.get(15, TimeUnit.SECONDS));
            return results;
        }
    }
}
