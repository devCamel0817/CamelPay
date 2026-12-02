package com.camelpay.payment.application;

import com.camelpay.payment.domain.IdempotencyRecord;
import com.camelpay.payment.domain.Payment;
import com.camelpay.payment.domain.PaymentOperationOutbox;
import com.camelpay.payment.domain.PaymentTransaction;
import com.camelpay.payment.infrastructure.IdempotencyRecordRepository;
import com.camelpay.payment.infrastructure.PaymentOperationOutboxRepository;
import com.camelpay.payment.infrastructure.PaymentRepository;
import com.camelpay.payment.infrastructure.PaymentTransactionRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.util.UUID;

/**
 * 취소 요청을 내구성 있게 접수하는 T1이다. 금액은 아직 바뀌지 않고 외부 호출도 하지 않는다. (ADR-0010)
 *
 * <p>순서는 승인과 같다: Payment 잠금 → 멱등키 선점 → 활성 작업·잔액 검사 → 작업·실행 큐 저장.
 * 키 충돌을 잔액 검사보다 먼저 판정해야, 성공 응답을 잃은 클라이언트의 재요청이 '잔액 부족'으로 바뀌지 않는다.
 */
@Service
class CancelAcceptance {
    private final PaymentRepository payments;
    private final PaymentTransactionRepository transactions;
    private final IdempotencyRecordRepository idempotencyRecords;
    private final PaymentOperationOutboxRepository outbox;
    private final Clock clock;

    CancelAcceptance(PaymentRepository payments, PaymentTransactionRepository transactions,
                     IdempotencyRecordRepository idempotencyRecords,
                     PaymentOperationOutboxRepository outbox, Clock clock) {
        this.payments = payments;
        this.transactions = transactions;
        this.idempotencyRecords = idempotencyRecords;
        this.outbox = outbox;
        this.clock = clock;
    }

    @Transactional
    PaymentTransactionView accept(UUID paymentId, long amount, String idempotencyKey) {
        var now = clock.instant();
        var payment = payments.findByIdForUpdate(paymentId)
                .orElseThrow(() -> new PaymentNotFoundException(paymentId));

        // 아래 두 거절은 키 선점보다 앞선다. 같은 결제·같은 금액의 정상 재요청은 이 조건에 걸리지 않으므로
        // (승인 성공과 승인액은 한 번 정해지면 바뀌지 않는다) 재요청 결과가 바뀌지 않는다.
        var originalApproval = transactions.findSucceededApprovalByPaymentId(paymentId)
                .orElseThrow(() -> new PaymentNotApprovedException(paymentId));
        if (amount > payment.getApprovedAmount()) {
            throw new CancelAmountExceedsRemainingException(paymentId, amount, payment.getRemainingAmount());
        }
        var cancel = PaymentTransaction.cancel(originalApproval, amount, now);

        idempotencyRecords.saveAndFlush(IdempotencyRecord.of(idempotencyKey, cancel, now));

        requireCancelable(payment, amount);
        transactions.saveAndFlush(cancel);
        outbox.save(PaymentOperationOutbox.forExecution(cancel, now));
        return PaymentTransactionView.from(cancel);
    }

    // 접수 실패는 예외로 알린다. 멱등 레코드·작업·outbox가 함께 롤백되어 흔적이 남지 않는다.
    private void requireCancelable(Payment payment, long amount) {
        // 활성 작업이 있으면 잔액이 곧 바뀔 수 있다. 금액 판정보다 먼저 진행 중임을 알린다.
        transactions.findActiveByPaymentId(payment.getId()).ifPresent(active -> {
            throw new PaymentOperationInProgressException(payment.getId(), active.getId());
        });
        if (!payment.canCancel(amount)) {
            throw new CancelAmountExceedsRemainingException(payment.getId(), amount, payment.getRemainingAmount());
        }
    }
}
