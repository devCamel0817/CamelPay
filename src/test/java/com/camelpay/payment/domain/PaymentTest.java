package com.camelpay.payment.domain;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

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
}
