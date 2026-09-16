package com.camelpay.payment.application;

import com.camelpay.error.NotFoundException;

import java.util.UUID;

public class PaymentNotFoundException extends NotFoundException {
    public PaymentNotFoundException(UUID paymentId) {
        super("PAYMENT_NOT_FOUND", "결제를 찾을 수 없습니다: " + paymentId);
    }
}
