package com.camelpay.payment.application;

import com.camelpay.payment.domain.PaymentTransaction;
import com.camelpay.payment.domain.TransactionType;

import java.util.Objects;
import java.util.UUID;

// 제공자에게 보내는 작업 내용이자, 제공자 결과를 요청과 대조할 때 쓰는 값이다.
public record ProviderOperation(String providerOperationKey, TransactionType type, UUID merchantId,
                                UUID paymentId, long amount, String currency) {
    public ProviderOperation {
        if (providerOperationKey == null || providerOperationKey.isBlank()) {
            throw new IllegalArgumentException("외부 작업 키가 필요합니다.");
        }
        Objects.requireNonNull(type, "type");
        Objects.requireNonNull(merchantId, "merchantId");
        Objects.requireNonNull(paymentId, "paymentId");
        if (amount <= 0) throw new IllegalArgumentException("외부 호출 금액은 0보다 커야 합니다: " + amount);
        if (!"KRW".equals(currency)) throw new IllegalArgumentException("KRW 결제만 지원합니다: " + currency);
    }

    // 저장한 작업과 외부 호출 내용이 어긋나지 않도록 변환을 한곳에 둔다.
    public static ProviderOperation from(PaymentTransaction transaction) {
        return new ProviderOperation(transaction.getProviderOperationKey(), transaction.getType(),
                transaction.getMerchantId(), transaction.getPaymentId(),
                transaction.getAmount(), transaction.getCurrency());
    }
}
