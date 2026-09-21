package com.camelpay.payment.application;

import com.camelpay.error.ConflictException;

import java.util.Map;
import java.util.Objects;
import java.util.UUID;

// 결제마다 진행 중인 작업은 하나다. 결과 불명인 작업도 끝날 때까지 자리를 지킨다.
public class PaymentOperationInProgressException extends ConflictException {
    private final UUID transactionId;

    public PaymentOperationInProgressException(UUID paymentId, UUID transactionId) {
        super("PAYMENT_OPERATION_IN_PROGRESS", "이미 진행 중인 결제 작업이 있습니다: " + paymentId);
        this.transactionId = Objects.requireNonNull(transactionId, "transactionId");
    }

    // 진행 중인 작업을 조회해 결과를 기다릴 수 있게 한다.
    @Override
    public Map<String, Object> details() {
        return Map.of("transactionId", transactionId);
    }
}
