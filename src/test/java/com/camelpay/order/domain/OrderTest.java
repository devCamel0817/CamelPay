package com.camelpay.order.domain;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

class OrderTest {
    private final UUID merchantId = UUID.randomUUID();
    private final Instant now = Instant.parse("2026-09-16T00:00:00Z");

    @Test
    void createsOrderWithFixedKrwAmount() {
        var order = Order.create(merchantId, "buyer-1", 100_000, now);

        assertThat(order.getMerchantId()).isEqualTo(merchantId);
        assertThat(order.getOrderAmount()).isEqualTo(100_000);
        assertThat(order.getCurrency()).isEqualTo("KRW");
        assertThat(order.getCreatedAt()).isEqualTo(now);
    }

    @ParameterizedTest
    @ValueSource(longs = {0, -1, Long.MIN_VALUE})
    void rejectsNonPositiveAmounts(long amount) {
        assertThatIllegalArgumentException()
                .isThrownBy(() -> Order.create(merchantId, "buyer-1", amount, now));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " ", "\t"})
    void rejectsBlankBuyerReference(String buyerRef) {
        assertThatIllegalArgumentException()
                .isThrownBy(() -> Order.create(merchantId, buyerRef, 100_000, now));
    }

    @Test
    void acceptsLargestRepresentableAmountWithoutConversion() {
        assertThat(Order.create(merchantId, "buyer-1", Long.MAX_VALUE, now).getOrderAmount())
                .isEqualTo(Long.MAX_VALUE);
    }

    @Test
    void rejectsMissingMerchantAndOversizedBuyerReference() {
        assertThatIllegalArgumentException()
                .isThrownBy(() -> Order.create(null, "buyer-1", 100_000, now));
        assertThatIllegalArgumentException()
                .isThrownBy(() -> Order.create(merchantId, "x".repeat(101), 100_000, now));
    }
}
