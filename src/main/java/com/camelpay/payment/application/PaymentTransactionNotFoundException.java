package com.camelpay.payment.application;

import com.camelpay.error.NotFoundException;

import java.util.UUID;

public class PaymentTransactionNotFoundException extends NotFoundException {
    public PaymentTransactionNotFoundException(UUID transactionId) {
        super("PAYMENT_TRANSACTION_NOT_FOUND", "결제 작업을 찾을 수 없습니다: " + transactionId);
    }
}
