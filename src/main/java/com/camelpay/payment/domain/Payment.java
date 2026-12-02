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

    // 승인 확정. 성공한 승인 작업 하나가 확정될 때만 호출하며 금액은 주문에서 고정한 요청 금액이어야 한다.
    public void approve(long amount) {
        if (status != PaymentStatus.READY) {
            throw new IllegalStateException("승인할 수 없는 결제 상태입니다: " + status);
        }
        if (amount != requestedAmount) {
            throw new IllegalArgumentException("승인 금액이 요청 금액과 다릅니다: " + amount);
        }
        approvedAmount = amount;
        status = PaymentStatus.APPROVED;
    }

    // 취소 확정. 성공한 취소 작업 하나가 확정될 때만 호출한다. 잔액을 넘는 취소는 불변식 위반이다.
    public void cancel(long amount) {
        if (!canCancel(amount)) {
            throw new IllegalStateException("취소할 수 없는 결제입니다: status=" + status
                    + ", 잔액=" + getRemainingAmount() + ", 요청=" + amount);
        }
        canceledAmount = Math.addExact(canceledAmount, amount);
        status = canceledAmount == approvedAmount ? PaymentStatus.CANCELED : PaymentStatus.PARTIALLY_CANCELED;
    }

    // 확정 전에 먼저 확인한다. 외부에서 이미 성공한 취소를 예외로 롤백만 반복하지 않기 위해서다.
    public boolean canCancel(long amount) {
        var cancelable = status == PaymentStatus.APPROVED || status == PaymentStatus.PARTIALLY_CANCELED;
        return cancelable && amount > 0 && amount <= getRemainingAmount();
    }

    public long getRemainingAmount() {
        return Math.subtractExact(approvedAmount, canceledAmount);
    }
}
