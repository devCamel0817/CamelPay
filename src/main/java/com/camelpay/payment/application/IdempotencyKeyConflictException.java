package com.camelpay.payment.application;

import com.camelpay.error.ConflictException;

import java.util.Map;
import java.util.Objects;
import java.util.UUID;

// 같은 멱등 범위의 키를 다른 요청에 재사용했다. 기존 요청은 그대로 유지한다.
public class IdempotencyKeyConflictException extends ConflictException {
    private final UUID paymentId;

    public IdempotencyKeyConflictException(String idempotencyKey, UUID paymentId) {
        super("IDEMPOTENCY_KEY_CONFLICT", "이미 다른 요청에 사용한 멱등키입니다: " + idempotencyKey);
        this.paymentId = Objects.requireNonNull(paymentId, "paymentId");
    }

    // 클라이언트가 이 키로 접수한 원래 결제를 찾을 수 있게 한다.
    @Override
    public Map<String, Object> details() {
        return Map.of("paymentId", paymentId);
    }
}
