package com.camelpay.payment.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

@Entity
@Table(name = "payments")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class Payment {
    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    @Column(nullable = false, updatable = false, unique = true)
    private UUID orderId;

    @Column(nullable = false, updatable = false)
    private UUID merchantId;

    @Column(nullable = false, updatable = false)
    private long requestedAmount;

    @Column(nullable = false, updatable = false, length = 3)
    private String currency;

    @Column(nullable = false)
    private long approvedAmount;

    @Column(nullable = false)
    private long canceledAmount;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 30)
    private PaymentStatus status;

    @Version
    @Column(nullable = false)
    private Long version;

    @Column(nullable = false, updatable = false)
    private Instant createdAt;

    public static Payment create(UUID orderId, UUID merchantId, long requestedAmount,
                                 String currency, Instant createdAt) {
        if (orderId == null || merchantId == null) {
            throw new IllegalArgumentException("주문 ID와 판매자 ID가 필요합니다.");
        }
        if (requestedAmount <= 0) throw new IllegalArgumentException("결제 요청 금액은 0보다 커야 합니다.");
        if (!"KRW".equals(currency)) throw new IllegalArgumentException("KRW 결제만 지원합니다.");

        var payment = new Payment();
        payment.orderId = orderId;
        payment.merchantId = merchantId;
        payment.requestedAmount = requestedAmount;
        payment.currency = currency;
        payment.status = PaymentStatus.READY;
        payment.createdAt = Objects.requireNonNull(createdAt, "createdAt");
        return payment;
    }

    public long getRemainingAmount() {
        return Math.subtractExact(approvedAmount, canceledAmount);
    }
}
