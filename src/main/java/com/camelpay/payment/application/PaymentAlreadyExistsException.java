package com.camelpay.payment.application;

import com.camelpay.error.ConflictException;

import java.util.Map;
import java.util.Objects;
import java.util.UUID;

public class PaymentAlreadyExistsException extends ConflictException {
    private final UUID paymentId;

    public PaymentAlreadyExistsException(UUID orderId, UUID paymentId) {
        super("PAYMENT_ALREADY_EXISTS", "이미 결제가 생성된 주문입니다: " + orderId);
        this.paymentId = Objects.requireNonNull(paymentId, "paymentId");
    }

    // 최초 응답을 잃은 클라이언트가 기존 결제를 조회할 수 있게 한다.
    @Override
    public Map<String, Object> details() {
        return Map.of("paymentId", paymentId);
    }
}
