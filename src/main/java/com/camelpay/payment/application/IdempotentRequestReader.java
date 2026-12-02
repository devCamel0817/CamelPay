package com.camelpay.payment.application;

import com.camelpay.payment.domain.TransactionType;
import com.camelpay.payment.infrastructure.IdempotencyRecordRepository;
import com.camelpay.payment.infrastructure.PaymentRepository;
import com.camelpay.payment.infrastructure.PaymentTransactionRepository;
import org.hibernate.exception.ConstraintViolationException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

// 키 선점이 충돌한 뒤 기존 요청을 읽는다. 유일 제약으로 실패한 트랜잭션에서 계속 조회하지 않기 위해 분리했다.
@Service
class IdempotentRequestReader {
    // 예상한 경합만 기존 결과 조회로 바꾼다. 다른 제약 위반은 내부 오류로 그대로 올린다. (ADR-0007)
    private static final String IDEMPOTENCY_SCOPE_CONSTRAINT = "uq_idempotency_records_scope";

    private final PaymentRepository payments;
    private final PaymentTransactionRepository transactions;
    private final IdempotencyRecordRepository idempotencyRecords;

    IdempotentRequestReader(PaymentRepository payments, PaymentTransactionRepository transactions,
                            IdempotencyRecordRepository idempotencyRecords) {
        this.payments = payments;
        this.transactions = transactions;
        this.idempotencyRecords = idempotencyRecords;
    }

    // 승인 요청의 금액은 저장된 Payment의 요청 금액이다.
    @Transactional(propagation = Propagation.REQUIRES_NEW, readOnly = true)
    PaymentTransactionView resolveApproval(UUID paymentId, String idempotencyKey) {
        var payment = payments.findById(paymentId)
                .orElseThrow(() -> new PaymentNotFoundException(paymentId));
        return resolve(payment.getMerchantId(), paymentId, TransactionType.APPROVAL,
                payment.getRequestedAmount(), payment.getCurrency(), idempotencyKey);
    }

    // 취소 요청의 금액은 클라이언트가 보낸 명시적 금액이다. 같은 키로 다른 금액을 보내면 충돌이다.
    @Transactional(propagation = Propagation.REQUIRES_NEW, readOnly = true)
    PaymentTransactionView resolveCancel(UUID paymentId, long amount, String idempotencyKey) {
        var payment = payments.findById(paymentId)
                .orElseThrow(() -> new PaymentNotFoundException(paymentId));
        return resolve(payment.getMerchantId(), paymentId, TransactionType.CANCEL,
                amount, payment.getCurrency(), idempotencyKey);
    }

    static boolean violatesIdempotencyScope(DataIntegrityViolationException violation) {
        if (violation.getCause() instanceof ConstraintViolationException constraint
                && IDEMPOTENCY_SCOPE_CONSTRAINT.equals(constraint.getConstraintName())) {
            return true;
        }
        // 제약 이름을 추출하지 못한 드라이버·언어 설정에 대비해 원인 메시지도 확인한다.
        var cause = violation.getMostSpecificCause().getMessage();
        return cause != null && cause.contains(IDEMPOTENCY_SCOPE_CONSTRAINT);
    }

    private PaymentTransactionView resolve(UUID merchantId, UUID paymentId, TransactionType type,
                                           long amount, String currency, String idempotencyKey) {
        var record = idempotencyRecords
                .findByMerchantIdAndOperationTypeAndIdempotencyKey(merchantId, type, idempotencyKey)
                .orElseThrow(() -> new IllegalStateException(
                        "선점에 실패한 멱등키의 기존 기록을 찾지 못했습니다: " + idempotencyKey));

        // 같은 키가 다른 요청을 가리키면 기존 기록을 유지하고 충돌로 거절한다.
        if (!record.matches(paymentId, type, amount, currency)) {
            throw new IdempotencyKeyConflictException(idempotencyKey, record.getPaymentId());
        }
        return PaymentTransactionView.from(transactions.findById(record.getTransactionId())
                .orElseThrow(() -> new PaymentTransactionNotFoundException(record.getTransactionId())));
    }
}
