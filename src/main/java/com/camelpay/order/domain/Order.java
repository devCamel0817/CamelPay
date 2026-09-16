package com.camelpay.order.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

@Entity(name = "PurchaseOrder")
@Table(name = "orders")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class Order {
    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    @Column(nullable = false, updatable = false)
    private UUID merchantId;

    @Column(nullable = false, updatable = false, length = 100)
    private String buyerRef;

    @Column(nullable = false, updatable = false)
    private long orderAmount;

    @Column(nullable = false, updatable = false, length = 3)
    private String currency;

    @Column(nullable = false, updatable = false)
    private Instant createdAt;

    public static Order create(UUID merchantId, String buyerRef, long amount, Instant createdAt) {
        if (merchantId == null) throw new IllegalArgumentException("판매자 ID가 필요합니다.");
        if (buyerRef == null || buyerRef.isBlank() || buyerRef.length() > 100) {
            throw new IllegalArgumentException("구매자 참조는 공백이 아닌 1~100자여야 합니다.");
        }
        if (amount <= 0) throw new IllegalArgumentException("주문 금액은 0보다 커야 합니다.");

        var order = new Order();
        order.merchantId = merchantId;
        order.buyerRef = buyerRef;
        order.orderAmount = amount;
        order.currency = "KRW";
        order.createdAt = Objects.requireNonNull(createdAt, "createdAt");
        return order;
    }
}
