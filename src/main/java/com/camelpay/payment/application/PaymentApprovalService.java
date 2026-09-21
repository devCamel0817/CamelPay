package com.camelpay.payment.application;

import com.camelpay.payment.infrastructure.PaymentTransactionRepository;
import org.hibernate.exception.ConstraintViolationException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

@Service
public class PaymentApprovalService {
    // 예상한 경합만 기존 결과 조회로 바꾼다. 다른 제약 위반은 내부 오류로 그대로 올린다. (ADR-0007)
    private static final String IDEMPOTENCY_SCOPE_CONSTRAINT = "uq_idempotency_records_scope";

    private final ApprovalAcceptance acceptance;
    private final IdempotentApprovalReader existingRequests;
    private final PaymentTransactionRepository transactions;

    PaymentApprovalService(ApprovalAcceptance acceptance, IdempotentApprovalReader existingRequests,
                           PaymentTransactionRepository transactions) {
        this.acceptance = acceptance;
        this.existingRequests = existingRequests;
        this.transactions = transactions;
    }

    /**
     * 승인 요청을 접수한다. 같은 키의 같은 요청은 새 작업을 만들지 않고 기존 작업을 돌려준다.
     *
     * <p>트랜잭션 경계는 {@link ApprovalAcceptance}에 있다. 여기에서 트랜잭션을 열면
     * 유일 제약으로 실패한 트랜잭션 안에서 기존 기록을 읽게 되므로 열지 않는다.
     */
    public PaymentTransactionView approve(UUID paymentId, String idempotencyKey) {
        try {
            return acceptance.accept(paymentId, idempotencyKey);
        } catch (DataIntegrityViolationException violation) {
            if (!violatesIdempotencyScope(violation)) throw violation;
            return existingRequests.resolve(paymentId, idempotencyKey);
        }
    }

    @Transactional(readOnly = true)
    public PaymentTransactionView find(UUID transactionId) {
        return PaymentTransactionView.from(transactions.findById(transactionId)
                .orElseThrow(() -> new PaymentTransactionNotFoundException(transactionId)));
    }

    private static boolean violatesIdempotencyScope(DataIntegrityViolationException violation) {
        if (violation.getCause() instanceof ConstraintViolationException constraint
                && IDEMPOTENCY_SCOPE_CONSTRAINT.equals(constraint.getConstraintName())) {
            return true;
        }
        // 제약 이름을 추출하지 못한 드라이버·언어 설정에 대비해 원인 메시지도 확인한다.
        var cause = violation.getMostSpecificCause().getMessage();
        return cause != null && cause.contains(IDEMPOTENCY_SCOPE_CONSTRAINT);
    }
}
