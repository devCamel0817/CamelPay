package com.camelpay.payment.application;

import com.camelpay.error.ConflictException;

import java.util.UUID;

// 결제당 성공 승인은 하나다. 취소한 뒤에도 재승인하지 않는다.
public class PaymentAlreadyApprovedException extends ConflictException {
    public PaymentAlreadyApprovedException(UUID paymentId) {
        super("PAYMENT_ALREADY_APPROVED", "이미 승인된 결제입니다: " + paymentId);
    }
}
