package com.camelpay.payment.application;

import com.camelpay.payment.domain.TransactionType;
import com.camelpay.payment.infrastructure.IdempotencyRecordRepository;
import com.camelpay.payment.infrastructure.PaymentRepository;
import com.camelpay.payment.infrastructure.PaymentTransactionRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

// 키 선점이 충돌한 뒤 기존 요청을 읽는다. 유일 제약으로 실패한 트랜잭션에서 계속 조회하지 않기 위해 분리했다.
@Service
class IdempotentApprovalReader {
    private final PaymentRepository payments;
    private final PaymentTransactionRepository transactions;
    private final IdempotencyRecordRepository idempotencyRecords;

    IdempotentApprovalReader(PaymentRepository payments, PaymentTransactionRepository transactions,
                             IdempotencyRecordRepository idempotencyRecords) {
        this.payments = payments;
        this.transactions = transactions;
        this.idempotencyRecords = idempotencyRecords;
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW, readOnly = true)
    PaymentTransactionView resolve(UUID paymentId, String idempotencyKey) {
        var payment = payments.findById(paymentId)
                .orElseThrow(() -> new PaymentNotFoundException(paymentId));
        var record = idempotencyRecords
                .findByMerchantIdAndOperationTypeAndIdempotencyKey(
                        payment.getMerchantId(), TransactionType.APPROVAL, idempotencyKey)
                .orElseThrow(() -> new IllegalStateException(
                        "선점에 실패한 멱등키의 기존 기록을 찾지 못했습니다: " + idempotencyKey));

        // 같은 키가 다른 요청을 가리키면 기존 기록을 유지하고 충돌로 거절한다.
        if (!record.matches(paymentId, TransactionType.APPROVAL,
                payment.getRequestedAmount(), payment.getCurrency())) {
            throw new IdempotencyKeyConflictException(idempotencyKey, record.getPaymentId());
        }
        return PaymentTransactionView.from(transactions.findById(record.getTransactionId())
                .orElseThrow(() -> new PaymentTransactionNotFoundException(record.getTransactionId())));
    }
}
