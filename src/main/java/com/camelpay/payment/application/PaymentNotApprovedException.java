package com.camelpay.payment.application;

import com.camelpay.error.BusinessRuleException;

import java.util.UUID;

// 성공한 승인이 없는 결제는 취소할 수 없다. 승인이 진행 중이어도 확정 전에는 취소 대상이 아니다.
public class PaymentNotApprovedException extends BusinessRuleException {
    public PaymentNotApprovedException(UUID paymentId) {
        super("PAYMENT_NOT_APPROVED", "승인되지 않은 결제는 취소할 수 없습니다: " + paymentId);
    }
}
