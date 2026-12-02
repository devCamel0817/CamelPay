package com.camelpay.payment.application;

import com.camelpay.payment.infrastructure.PaymentTransactionRepository;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

@Service
public class PaymentApprovalService {
    private final ApprovalAcceptance acceptance;
    private final IdempotentRequestReader existingRequests;
    private final PaymentTransactionRepository transactions;

    PaymentApprovalService(ApprovalAcceptance acceptance, IdempotentRequestReader existingRequests,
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
            if (!IdempotentRequestReader.violatesIdempotencyScope(violation)) throw violation;
            return existingRequests.resolveApproval(paymentId, idempotencyKey);
        }
    }

    @Transactional(readOnly = true)
    public PaymentTransactionView find(UUID transactionId) {
        return PaymentTransactionView.from(transactions.findById(transactionId)
                .orElseThrow(() -> new PaymentTransactionNotFoundException(transactionId)));
    }
}
