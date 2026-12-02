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

// 작업 하나의 실행 큐 행이다. 작업자는 lease로 한 번에 하나만 다루고, 확정은 작업 행이 기준이다.
@Entity
@Table(name = "payment_operation_outbox")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class PaymentOperationOutbox {
    @Id
    private UUID transactionId;

    @Column(nullable = false, updatable = false)
    private UUID paymentId;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private OutboxStage stage;

    @Column(nullable = false)
    private Instant nextAttemptAt;

    private UUID leaseToken;

    private Instant leaseExpiresAt;

    @Column(nullable = false)
    private int attemptCount;

    @Column(length = 40)
    private String lastErrorKind;

    // 연속으로 NOT_FOUND를 받은 조회 횟수다. 같은 키 재전송 여부를 정하는 근거다. (ADR-0010)
    @Column(nullable = false)
    private int consecutiveNotFoundLookups;

    @Column(nullable = false)
    private Instant updatedAt;

    @Version
    @Column(nullable = false)
    private Long version;

    public static PaymentOperationOutbox forExecution(PaymentTransaction transaction, Instant now) {
        Objects.requireNonNull(transaction, "transaction");
        var outbox = new PaymentOperationOutbox();
        outbox.transactionId = transaction.getId();
        outbox.paymentId = transaction.getPaymentId();
        outbox.stage = OutboxStage.EXECUTE;
        outbox.nextAttemptAt = Objects.requireNonNull(now, "now");
        outbox.updatedAt = now;
        return outbox;
    }

    // 작업자가 이 행을 선점한다. 만료된 lease는 다른 작업자가 다시 가져갈 수 있다.
    public UUID lease(UUID token, Instant expiresAt, Instant now) {
        this.leaseToken = Objects.requireNonNull(token, "token");
        this.leaseExpiresAt = Objects.requireNonNull(expiresAt, "expiresAt");
        this.attemptCount++;
        this.updatedAt = Objects.requireNonNull(now, "now");
        return token;
    }

    // 확정 직전에 확인한다. 만료된 lease로 돌아온 응답은 다른 작업자가 이미 진행 중일 수 있으므로 반영하지 않는다.
    public boolean holdsLease(UUID token, Instant now) {
        return leaseToken != null && leaseToken.equals(token) && leaseExpiresAt.isAfter(now);
    }

    public boolean isLeaseExpired(Instant now) {
        return leaseExpiresAt == null || !leaseExpiresAt.isAfter(now);
    }

    // 결과를 모르는 작업은 조회 단계로 넘긴다. NOT_FOUND가 아닌 결과는 연속 횟수를 끊는다.
    public void scheduleLookup(Instant nextAttemptAt, String errorKind, Instant now) {
        this.consecutiveNotFoundLookups = 0;
        moveToLookup(nextAttemptAt, errorKind, now);
    }

    // 제공자에 기록이 없다는 조회 결과다. 실패의 증거가 아니므로 횟수만 센다.
    public void scheduleLookupAfterNotFound(Instant nextAttemptAt, Instant now) {
        this.consecutiveNotFoundLookups++;
        moveToLookup(nextAttemptAt, "NOT_FOUND", now);
    }

    // 제공자의 키 멱등 보장 안에서 같은 키로 다시 보낸다. 새 작업을 만들지 않는다. (ADR-0010)
    public void resumeExecutionWithSameKey(Instant now) {
        this.stage = OutboxStage.EXECUTE;
        this.consecutiveNotFoundLookups = 0;
        this.updatedAt = Objects.requireNonNull(now, "now");
    }

    private void moveToLookup(Instant nextAttemptAt, String errorKind, Instant now) {
        this.stage = OutboxStage.LOOKUP;
        this.nextAttemptAt = Objects.requireNonNull(nextAttemptAt, "nextAttemptAt");
        this.lastErrorKind = errorKind;
        releaseLease(now);
    }

    // 아직 외부에 보내지 않은 작업만 다시 실행 대기로 되돌린다.
    public void rescheduleExecution(Instant nextAttemptAt, String errorKind, Instant now) {
        if (stage != OutboxStage.EXECUTE) {
            throw new IllegalStateException("실행 단계가 아닌 작업은 재실행 대기로 되돌릴 수 없습니다: " + stage);
        }
        this.nextAttemptAt = Objects.requireNonNull(nextAttemptAt, "nextAttemptAt");
        this.lastErrorKind = errorKind;
        releaseLease(now);
    }

    public void complete(Instant now) {
        this.stage = OutboxStage.DONE;
        this.lastErrorKind = null;
        releaseLease(now);
    }

    public void releaseLease(Instant now) {
        this.leaseToken = null;
        this.leaseExpiresAt = null;
        this.updatedAt = Objects.requireNonNull(now, "now");
    }
}
