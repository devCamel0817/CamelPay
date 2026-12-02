package com.camelpay.payment.domain;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;

class PaymentTest {
    private final UUID orderId = UUID.randomUUID();
    private final UUID merchantId = UUID.randomUUID();
    private final Instant now = Instant.parse("2026-09-16T00:00:00Z");

    @Test
    void startsReadyWithNoApprovedOrCanceledAmount() {
        var payment = Payment.create(orderId, merchantId, 100_000, "KRW", now);

        assertThat(payment.getOrderId()).isEqualTo(orderId);
        assertThat(payment.getMerchantId()).isEqualTo(merchantId);
        assertThat(payment.getRequestedAmount()).isEqualTo(100_000);
        assertThat(payment.getStatus()).isEqualTo(PaymentStatus.READY);
        assertThat(payment.getApprovedAmount()).isZero();
        assertThat(payment.getCanceledAmount()).isZero();
        assertThat(payment.getRemainingAmount()).isZero();
    }

    @ParameterizedTest
    @ValueSource(longs = {0, -1})
    void rejectsNonPositiveRequestedAmount(long amount) {
        assertThatIllegalArgumentException()
                .isThrownBy(() -> Payment.create(orderId, merchantId, amount, "KRW", now));
    }

    @Test
    void rejectsUnsupportedCurrencyOrMissingOrder() {
        assertThatIllegalArgumentException()
                .isThrownBy(() -> Payment.create(orderId, merchantId, 100_000, "USD", now));
        assertThatIllegalArgumentException()
                .isThrownBy(() -> Payment.create(null, merchantId, 100_000, "KRW", now));
    }

    @Test
    void cancelsPartiallyThenRemainingBalance() {
        var payment = approved(100_000);

        payment.cancel(30_000);
        assertThat(payment.getStatus()).isEqualTo(PaymentStatus.PARTIALLY_CANCELED);
        assertThat(payment.getCanceledAmount()).isEqualTo(30_000);
        assertThat(payment.getRemainingAmount()).isEqualTo(70_000);

        // 전체취소는 잔액 전부다. 승인액 전체를 다시 취소하지 않는다.
        payment.cancel(70_000);
        assertThat(payment.getStatus()).isEqualTo(PaymentStatus.CANCELED);
        assertThat(payment.getCanceledAmount()).isEqualTo(100_000);
        assertThat(payment.getRemainingAmount()).isZero();
        // 승인액은 취소 후에도 그대로다.
        assertThat(payment.getApprovedAmount()).isEqualTo(100_000);
    }

    @Test
    void cancelsWholeAmountAtOnce() {
        var payment = approved(100_000);

        payment.cancel(100_000);

        assertThat(payment.getStatus()).isEqualTo(PaymentStatus.CANCELED);
        assertThat(payment.canCancel(1)).isFalse();
    }

    @Test
    void rejectsCancelBeyondRemainingOrBeforeApproval() {
        var ready = Payment.create(orderId, merchantId, 100_000, "KRW", now);
        assertThat(ready.canCancel(1)).isFalse();
        assertThatIllegalStateException().isThrownBy(() -> ready.cancel(1));

        var payment = approved(100_000);
        payment.cancel(30_000);
        assertThat(payment.canCancel(70_001)).isFalse();
        assertThat(payment.canCancel(0)).isFalse();
        assertThatIllegalStateException().isThrownBy(() -> payment.cancel(70_001));
        // 거절된 취소는 누계를 바꾸지 않는다.
        assertThat(payment.getCanceledAmount()).isEqualTo(30_000);
        assertThat(payment.getStatus()).isEqualTo(PaymentStatus.PARTIALLY_CANCELED);
    }

    private Payment approved(long amount) {
        var payment = Payment.create(orderId, merchantId, amount, "KRW", now);
        payment.approve(amount);
        return payment;
    }
}
