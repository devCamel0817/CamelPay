package com.camelpay.payment.application;

import java.util.UUID;

public class PaymentNotFoundException extends RuntimeException {
    public PaymentNotFoundException(UUID paymentId) {
        super("결제를 찾을 수 없습니다: " + paymentId);
    }
}
