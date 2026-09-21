package com.camelpay.payment.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

// 클라이언트 멱등키 하나가 가리키는 작업이다. 최종 응답은 작업 행에서 읽으므로 따로 복제하지 않는다.
@Entity
@Table(name = "idempotency_records")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class IdempotencyRecord {
    @Id
    private UUID id;

    @Column(nullable = false, updatable = false)
    private UUID merchantId;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, updatable = false, length = 20)
    private TransactionType operationType;

    @Column(nullable = false, updatable = false, length = 100)
    private String idempotencyKey;

    // 같은 키의 재요청인지 판단하는 고정 항목이다. 요청마다 달라지는 값은 넣지 않는다.
    @Column(nullable = false, updatable = false)
    private UUID paymentId;

    @Column(nullable = false, updatable = false)
    private long amount;

    @Column(nullable = false, updatable = false, length = 3)
    private String currency;

    @Column(nullable = false, updatable = false)
    private UUID transactionId;

    @Column(nullable = false, updatable = false)
    private Instant createdAt;

    @Version
    @Column(nullable = false)
    private Long version;

    public static IdempotencyRecord of(String idempotencyKey, PaymentTransaction transaction, Instant createdAt) {
        Objects.requireNonNull(transaction, "transaction");
        if (idempotencyKey == null || !idempotencyKey.matches("[A-Za-z0-9_-]{1,100}")) {
            throw new IllegalArgumentException("멱등키 형식이 올바르지 않습니다.");
        }
        var record = new IdempotencyRecord();
        record.id = UUID.randomUUID();
        record.merchantId = transaction.getMerchantId();
        record.operationType = transaction.getType();
        record.idempotencyKey = idempotencyKey;
        record.paymentId = transaction.getPaymentId();
        record.amount = transaction.getAmount();
        record.currency = transaction.getCurrency();
        record.transactionId = transaction.getId();
        record.createdAt = Objects.requireNonNull(createdAt, "createdAt");
        return record;
    }

    // 같은 키로 들어온 요청이 같은 작업을 뜻하는지 확인한다. 다르면 키 충돌이다.
    public boolean matches(UUID paymentId, TransactionType operationType, long amount, String currency) {
        return this.paymentId.equals(paymentId)
                && this.operationType == operationType
                && this.amount == amount
                && this.currency.equals(currency);
    }
}
