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

// 한 행은 논리적 승인 또는 취소 작업 하나다. 네트워크 재전송은 같은 행을 다시 사용한다. (ADR-0002)
@Entity
@Table(name = "payment_transactions")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class PaymentTransaction {
    // 외부 제공자가 같은 작업의 재전송을 알아보는 키다. 클라이언트 멱등키를 그대로 넘기지 않는다.
    private static final String PROVIDER_KEY_PREFIX = "camelpay:";

    @Id
    private UUID id;

    @Column(nullable = false, updatable = false)
    private UUID paymentId;

    @Column(nullable = false, updatable = false)
    private UUID merchantId;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, updatable = false, length = 20)
    private TransactionType type;

    @Column(nullable = false, updatable = false)
    private long amount;

    @Column(nullable = false, updatable = false, length = 3)
    private String currency;

    @Column(updatable = false)
    private UUID originalApprovalId;

    @Column(nullable = false, updatable = false, length = 100)
    private String providerOperationKey;

    @Column(length = 100)
    private String providerTransactionId;

    @Column(length = 50)
    private String failureCode;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private TransactionStatus status;

    @Column(nullable = false, updatable = false)
    private Instant requestedAt;

    private Instant confirmedAt;

    @Version
    @Column(nullable = false)
    private Long version;

    public static PaymentTransaction approval(UUID paymentId, UUID merchantId, long amount,
                                              String currency, Instant requestedAt) {
        return create(paymentId, merchantId, TransactionType.APPROVAL, amount, currency, requestedAt);
    }

    // 취소는 같은 Payment의 성공한 승인만 참조한다. 누적 취소 잔액 검사는 Payment 잠금 안에서 따로 한다.
    // 지연 로딩한 원승인은 Hibernate 프록시일 수 있다. 프록시는 필드 직접 접근을 실제 엔티티로 위임하지 않으므로 접근자로 읽는다.
    public static PaymentTransaction cancel(PaymentTransaction originalApproval, long amount, Instant requestedAt) {
        Objects.requireNonNull(originalApproval, "originalApproval");
        if (originalApproval.getType() != TransactionType.APPROVAL
                || originalApproval.getStatus() != TransactionStatus.SUCCEEDED) {
            throw new IllegalArgumentException("취소는 성공한 승인 작업만 참조할 수 있습니다: " + originalApproval.getId());
        }
        if (amount > originalApproval.getAmount()) {
            throw new IllegalArgumentException("취소 금액이 원승인 금액을 초과합니다: " + amount);
        }
        var transaction = create(originalApproval.getPaymentId(), originalApproval.getMerchantId(),
                TransactionType.CANCEL, amount, originalApproval.getCurrency(), requestedAt);
        transaction.originalApprovalId = originalApproval.getId();
        return transaction;
    }

    private static PaymentTransaction create(UUID paymentId, UUID merchantId, TransactionType type,
                                             long amount, String currency, Instant requestedAt) {
        if (paymentId == null || merchantId == null) {
            throw new IllegalArgumentException("결제 ID와 판매자 ID가 필요합니다.");
        }
        if (amount <= 0) throw new IllegalArgumentException("작업 금액은 0보다 커야 합니다: " + amount);
        if (!"KRW".equals(currency)) throw new IllegalArgumentException("KRW 결제만 지원합니다: " + currency);

        var transaction = new PaymentTransaction();
        transaction.id = UUID.randomUUID();
        transaction.paymentId = paymentId;
        transaction.merchantId = merchantId;
        transaction.type = type;
        transaction.amount = amount;
        transaction.currency = currency;
        transaction.providerOperationKey = PROVIDER_KEY_PREFIX + transaction.id;
        transaction.status = TransactionStatus.PENDING;
        transaction.requestedAt = Objects.requireNonNull(requestedAt, "requestedAt");
        return transaction;
    }

    public void startProcessing() {
        if (status == TransactionStatus.PROCESSING) return;
        if (status != TransactionStatus.PENDING) {
            throw new IllegalStateException("접수한 작업만 실행할 수 있습니다: " + status);
        }
        status = TransactionStatus.PROCESSING;
    }

    // 제공자가 같은 작업 키의 재전송을 보장할 때만 UNKNOWN을 다시 실행한다. 보장이 없으면 조회·대사로 확정한다.
    public void resumeWithProviderIdempotencyGuarantee() {
        if (status != TransactionStatus.UNKNOWN) {
            throw new IllegalStateException("결과 불명인 작업만 재전송할 수 있습니다: " + status);
        }
        status = TransactionStatus.PROCESSING;
    }

    // 타임아웃과 일반적인 5xx는 실패의 증거가 아니다. 활성 작업으로 남겨 후속 작업을 막는다.
    public void markResultUnknown() {
        if (status == TransactionStatus.UNKNOWN) return;
        if (status != TransactionStatus.PROCESSING) {
            throw new IllegalStateException("실행 중인 작업만 결과 불명으로 남길 수 있습니다: " + status);
        }
        status = TransactionStatus.UNKNOWN;
    }

    public void succeed(String providerTransactionId, Instant confirmedAt) {
        requireProviderTransactionId(providerTransactionId);
        Objects.requireNonNull(confirmedAt, "confirmedAt");
        if (status == TransactionStatus.SUCCEEDED) {
            // 웹훅과 조회가 같은 성공을 다시 전달할 수 있다. 같은 결과의 재적용은 아무것도 바꾸지 않는다.
            if (!this.providerTransactionId.equals(providerTransactionId)) {
                throw new IllegalStateException("이미 다른 외부 거래로 성공 확정된 작업입니다: " + this.providerTransactionId);
            }
            return;
        }
        requireConfirmable(TransactionStatus.SUCCEEDED);
        this.providerTransactionId = providerTransactionId;
        this.status = TransactionStatus.SUCCEEDED;
        this.confirmedAt = confirmedAt;
    }

    // 제공자가 실행하지 않았음을 확정한 거절이다. 금액 누계는 바뀌지 않는다.
    public void fail(String failureCode, Instant confirmedAt) {
        if (failureCode == null || failureCode.isBlank()) {
            throw new IllegalArgumentException("확정 거절에는 거절 코드가 필요합니다.");
        }
        Objects.requireNonNull(confirmedAt, "confirmedAt");
        if (status == TransactionStatus.FAILED) {
            if (!this.failureCode.equals(failureCode)) {
                throw new IllegalStateException("이미 다른 코드로 확정 거절된 작업입니다: " + this.failureCode);
            }
            return;
        }
        requireConfirmable(TransactionStatus.FAILED);
        this.failureCode = failureCode;
        this.status = TransactionStatus.FAILED;
        this.confirmedAt = confirmedAt;
    }

    public boolean isActive() {
        return !status.isTerminal();
    }

    private void requireConfirmable(TransactionStatus target) {
        if (status.isTerminal()) {
            throw new IllegalStateException("종단 상태의 결과는 덮어쓸 수 없습니다: " + status + " -> " + target);
        }
        if (status != TransactionStatus.PROCESSING && status != TransactionStatus.UNKNOWN) {
            throw new IllegalStateException("실행하지 않은 작업은 확정할 수 없습니다: " + status);
        }
    }

    private static void requireProviderTransactionId(String providerTransactionId) {
        if (providerTransactionId == null || providerTransactionId.isBlank()) {
            throw new IllegalArgumentException("성공 확정에는 외부 거래 ID가 필요합니다.");
        }
    }
}
