package com.camelpay.ledger.application;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

// payment 모듈이 원장에 넘기는 값이다. 모듈 사이는 ID와 값으로만 협력한다.
public record PaymentApprovalPosting(UUID transactionId, UUID merchantId, UUID paymentId,
                                     long amount, String currency, Instant occurredAt) {
    public PaymentApprovalPosting {
        Objects.requireNonNull(transactionId, "transactionId");
        Objects.requireNonNull(merchantId, "merchantId");
        Objects.requireNonNull(paymentId, "paymentId");
        Objects.requireNonNull(occurredAt, "occurredAt");
        if (amount <= 0) throw new IllegalArgumentException("게시 금액은 0보다 커야 합니다: " + amount);
        if (!"KRW".equals(currency)) throw new IllegalArgumentException("KRW만 지원합니다: " + currency);
    }
}
