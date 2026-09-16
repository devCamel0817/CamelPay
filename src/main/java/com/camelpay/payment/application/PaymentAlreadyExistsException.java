package com.camelpay.payment.application;

import java.util.UUID;

public class PaymentAlreadyExistsException extends RuntimeException {
    public PaymentAlreadyExistsException(UUID orderId) {
        super("이미 결제가 생성된 주문입니다: " + orderId);
    }
}
