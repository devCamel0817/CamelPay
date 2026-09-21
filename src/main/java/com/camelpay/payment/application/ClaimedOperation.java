package com.camelpay.payment.application;

import java.util.Objects;
import java.util.UUID;

// 작업자가 lease로 선점한 작업이다. 확정 트랜잭션은 이 토큰이 아직 유효할 때만 결과를 반영한다.
public record ClaimedOperation(UUID transactionId, UUID paymentId, UUID leaseToken) {
    public ClaimedOperation {
        Objects.requireNonNull(transactionId, "transactionId");
        Objects.requireNonNull(paymentId, "paymentId");
        Objects.requireNonNull(leaseToken, "leaseToken");
    }
}
