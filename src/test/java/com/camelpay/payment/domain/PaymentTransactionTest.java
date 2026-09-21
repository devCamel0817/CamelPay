package com.camelpay.payment.domain;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;

class PaymentTransactionTest {
    private final UUID paymentId = UUID.randomUUID();
    private final UUID merchantId = UUID.randomUUID();
    private final Instant requestedAt = Instant.parse("2026-09-22T00:00:00Z");
    private final Instant confirmedAt = Instant.parse("2026-09-22T00:00:01Z");

    @Test
    void approvalStartsPendingWithGeneratedProviderKey() {
        var approval = PaymentTransaction.approval(paymentId, merchantId, 100_000, "KRW", requestedAt);

        assertThat(approval.getId()).isNotNull();
        assertThat(approval.getProviderOperationKey()).isEqualTo("camelpay:" + approval.getId());
        assertThat(approval.getType()).isEqualTo(TransactionType.APPROVAL);
        assertThat(approval.getStatus()).isEqualTo(TransactionStatus.PENDING);
        assertThat(approval.isActive()).isTrue();
        assertThat(approval.getOriginalApprovalId()).isNull();
        assertThat(approval.getProviderTransactionId()).isNull();
        assertThat(approval.getFailureCode()).isNull();
        assertThat(approval.getConfirmedAt()).isNull();
        assertThat(approval.getRequestedAt()).isEqualTo(requestedAt);
    }

    @ParameterizedTest
    @ValueSource(longs = {0, -1})
    void rejectsNonPositiveAmount(long amount) {
        assertThatIllegalArgumentException()
                .isThrownBy(() -> PaymentTransaction.approval(paymentId, merchantId, amount, "KRW", requestedAt));
    }

    @Test
    void rejectsUnsupportedCurrencyOrMissingOwner() {
        assertThatIllegalArgumentException()
                .isThrownBy(() -> PaymentTransaction.approval(paymentId, merchantId, 100_000, "USD", requestedAt));
        assertThatIllegalArgumentException()
                .isThrownBy(() -> PaymentTransaction.approval(null, merchantId, 100_000, "KRW", requestedAt));
        assertThatIllegalArgumentException()
                .isThrownBy(() -> PaymentTransaction.approval(paymentId, null, 100_000, "KRW", requestedAt));
    }

    @Test
    void cancelCopiesOwnerFromSucceededApproval() {
        var approval = succeededApproval(100_000);

        var cancel = PaymentTransaction.cancel(approval, 30_000, requestedAt);

        assertThat(cancel.getType()).isEqualTo(TransactionType.CANCEL);
        assertThat(cancel.getOriginalApprovalId()).isEqualTo(approval.getId());
        assertThat(cancel.getPaymentId()).isEqualTo(approval.getPaymentId());
        assertThat(cancel.getMerchantId()).isEqualTo(approval.getMerchantId());
        assertThat(cancel.getCurrency()).isEqualTo(approval.getCurrency());
        assertThat(cancel.getAmount()).isEqualTo(30_000);
        assertThat(cancel.getStatus()).isEqualTo(TransactionStatus.PENDING);
        assertThat(cancel.getId()).isNotEqualTo(approval.getId());
    }

    @Test
    void cancelRejectsInvalidOriginalApproval() {
        var pendingApproval = PaymentTransaction.approval(paymentId, merchantId, 100_000, "KRW", requestedAt);
        var succeededApproval = succeededApproval(100_000);
        var cancel = PaymentTransaction.cancel(succeededApproval, 30_000, requestedAt);

        // 아직 성공하지 않은 승인, 취소 작업, 확정 거절된 승인은 취소의 근거가 아니다.
        assertThatIllegalArgumentException()
                .isThrownBy(() -> PaymentTransaction.cancel(pendingApproval, 30_000, requestedAt));
        assertThatIllegalArgumentException()
                .isThrownBy(() -> PaymentTransaction.cancel(cancel, 10_000, requestedAt));
        assertThatIllegalArgumentException()
                .isThrownBy(() -> PaymentTransaction.cancel(failedApproval(), 10_000, requestedAt));
        // 원승인액을 넘는 취소는 만들 수 없다. 누적 취소 잔액은 Payment 잠금 안에서 따로 검사한다.
        assertThatIllegalArgumentException()
                .isThrownBy(() -> PaymentTransaction.cancel(succeededApproval, 100_001, requestedAt));
    }

    @Test
    void confirmsSuccessAfterProcessing() {
        var approval = PaymentTransaction.approval(paymentId, merchantId, 100_000, "KRW", requestedAt);

        approval.startProcessing();
        assertThat(approval.getStatus()).isEqualTo(TransactionStatus.PROCESSING);

        approval.succeed("pg-tx-1", confirmedAt);
        assertThat(approval.getStatus()).isEqualTo(TransactionStatus.SUCCEEDED);
        assertThat(approval.getProviderTransactionId()).isEqualTo("pg-tx-1");
        assertThat(approval.getConfirmedAt()).isEqualTo(confirmedAt);
        assertThat(approval.isActive()).isFalse();
    }

    @Test
    void unknownKeepsTransactionActiveUntilConfirmed() {
        var approval = PaymentTransaction.approval(paymentId, merchantId, 100_000, "KRW", requestedAt);
        approval.startProcessing();

        approval.markResultUnknown();

        assertThat(approval.getStatus()).isEqualTo(TransactionStatus.UNKNOWN);
        assertThat(approval.isActive()).isTrue();
        assertThat(approval.getConfirmedAt()).isNull();

        approval.succeed("pg-tx-1", confirmedAt);
        assertThat(approval.getStatus()).isEqualTo(TransactionStatus.SUCCEEDED);
    }

    @Test
    void resendsUnknownOnlyThroughExplicitGuaranteeMethod() {
        var approval = PaymentTransaction.approval(paymentId, merchantId, 100_000, "KRW", requestedAt);
        approval.startProcessing();
        approval.markResultUnknown();

        // 제공자 보장 없이 UNKNOWN을 다시 실행 중으로 되돌리지 않는다.
        assertThatIllegalStateException().isThrownBy(approval::startProcessing);

        approval.resumeWithProviderIdempotencyGuarantee();
        assertThat(approval.getStatus()).isEqualTo(TransactionStatus.PROCESSING);
    }

    @Test
    void rejectsTransitionsOutsideTheStateMachine() {
        var pending = PaymentTransaction.approval(paymentId, merchantId, 100_000, "KRW", requestedAt);
        assertThatIllegalStateException().isThrownBy(() -> pending.succeed("pg-tx-1", confirmedAt));
        assertThatIllegalStateException().isThrownBy(() -> pending.fail("DECLINED", confirmedAt));
        assertThatIllegalStateException().isThrownBy(pending::markResultUnknown);
        assertThatIllegalStateException().isThrownBy(pending::resumeWithProviderIdempotencyGuarantee);

        var succeeded = succeededApproval(100_000);
        assertThatIllegalStateException().isThrownBy(() -> succeeded.fail("DECLINED", confirmedAt));
        assertThatIllegalStateException().isThrownBy(succeeded::markResultUnknown);
        assertThatIllegalStateException().isThrownBy(succeeded::startProcessing);

        var failed = failedApproval();
        assertThatIllegalStateException().isThrownBy(() -> failed.succeed("pg-tx-1", confirmedAt));
        assertThatIllegalStateException().isThrownBy(failed::markResultUnknown);
    }

    @Test
    void reappliesSameConfirmedResultWithoutChange() {
        var approval = succeededApproval(100_000);

        // 웹훅과 조회가 같은 성공을 다시 전달해도 확정 시각과 외부 거래 ID는 바뀌지 않는다.
        approval.succeed("pg-tx-1", confirmedAt.plusSeconds(60));

        assertThat(approval.getProviderTransactionId()).isEqualTo("pg-tx-1");
        assertThat(approval.getConfirmedAt()).isEqualTo(confirmedAt);

        var failed = failedApproval();
        failed.fail("DECLINED", confirmedAt.plusSeconds(60));
        assertThat(failed.getConfirmedAt()).isEqualTo(confirmedAt);
    }

    @Test
    void rejectsConflictingConfirmedResult() {
        var approval = succeededApproval(100_000);
        assertThatIllegalStateException().isThrownBy(() -> approval.succeed("pg-tx-2", confirmedAt));

        var failed = failedApproval();
        assertThatIllegalStateException().isThrownBy(() -> failed.fail("INSUFFICIENT_FUNDS", confirmedAt));
    }

    @Test
    void requiresEvidenceForTerminalResults() {
        var approval = PaymentTransaction.approval(paymentId, merchantId, 100_000, "KRW", requestedAt);
        approval.startProcessing();

        assertThatIllegalArgumentException().isThrownBy(() -> approval.succeed(" ", confirmedAt));
        assertThatIllegalArgumentException().isThrownBy(() -> approval.fail(null, confirmedAt));
        assertThatNullPointerException().isThrownBy(() -> approval.succeed("pg-tx-1", null));
        assertThatNullPointerException().isThrownBy(() -> approval.fail("DECLINED", null));
        assertThat(approval.getStatus()).isEqualTo(TransactionStatus.PROCESSING);
    }

    private PaymentTransaction succeededApproval(long amount) {
        var approval = PaymentTransaction.approval(paymentId, merchantId, amount, "KRW", requestedAt);
        approval.startProcessing();
        approval.succeed("pg-tx-1", confirmedAt);
        return approval;
    }

    private PaymentTransaction failedApproval() {
        var approval = PaymentTransaction.approval(paymentId, merchantId, 100_000, "KRW", requestedAt);
        approval.startProcessing();
        approval.fail("DECLINED", confirmedAt);
        return approval;
    }
}
