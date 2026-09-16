package com.camelpay.payment.application;

import com.camelpay.payment.domain.Payment;
import com.camelpay.payment.domain.PaymentStatus;

import java.time.Instant;
import java.util.UUID;

public record PaymentView(UUID id, UUID orderId, UUID merchantId, long requestedAmount, String currency,
                          long approvedAmount, long canceledAmount, long remainingAmount,
                          PaymentStatus status, Instant createdAt) {
    static PaymentView from(Payment payment) {
        return new PaymentView(payment.getId(), payment.getOrderId(), payment.getMerchantId(),
                payment.getRequestedAmount(), payment.getCurrency(), payment.getApprovedAmount(),
                payment.getCanceledAmount(), payment.getRemainingAmount(), payment.getStatus(), payment.getCreatedAt());
    }
}
