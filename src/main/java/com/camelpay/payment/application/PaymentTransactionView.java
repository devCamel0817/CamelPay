package com.camelpay.payment.application;

import com.camelpay.payment.domain.PaymentTransaction;
import com.camelpay.payment.domain.TransactionStatus;
import com.camelpay.payment.domain.TransactionType;

import java.time.Instant;
import java.util.UUID;

// 작업 응답 계약. 내부 PG 키, lease, 오류 상세는 노출하지 않는다.
public record PaymentTransactionView(UUID id, UUID paymentId, TransactionType type, long amount, String currency,
                                     TransactionStatus status, String providerTransactionId, String failureCode,
                                     Instant requestedAt, Instant confirmedAt) {
    static PaymentTransactionView from(PaymentTransaction transaction) {
        return new PaymentTransactionView(transaction.getId(), transaction.getPaymentId(), transaction.getType(),
                transaction.getAmount(), transaction.getCurrency(), transaction.getStatus(),
                transaction.getProviderTransactionId(), transaction.getFailureCode(),
                transaction.getRequestedAt(), transaction.getConfirmedAt());
    }
}
