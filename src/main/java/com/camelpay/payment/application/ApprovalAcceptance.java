package com.camelpay.payment.application;

import com.camelpay.payment.domain.IdempotencyRecord;
import com.camelpay.payment.domain.Payment;
import com.camelpay.payment.domain.PaymentOperationOutbox;
import com.camelpay.payment.domain.PaymentStatus;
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
 * 승인 요청을 내구성 있게 접수하는 T1이다. 금액은 아직 바뀌지 않고 외부 호출도 하지 않는다.
 *
 * <p>Payment 행을 잠가 같은 결제의 접수를 직렬화한 뒤 멱등키를 선점한다. 선점이 충돌하면
 * 이 트랜잭션은 롤백되고 호출자가 별도 트랜잭션에서 기존 요청을 읽는다.
 */
@Service
class ApprovalAcceptance {
    private final PaymentRepository payments;
    private final PaymentTransactionRepository transactions;
    private final IdempotencyRecordRepository idempotencyRecords;
    private final PaymentOperationOutboxRepository outbox;
    private final Clock clock;

    ApprovalAcceptance(PaymentRepository payments, PaymentTransactionRepository transactions,
                       IdempotencyRecordRepository idempotencyRecords,
                       PaymentOperationOutboxRepository outbox, Clock clock) {
        this.payments = payments;
        this.transactions = transactions;
        this.idempotencyRecords = idempotencyRecords;
        this.outbox = outbox;
        this.clock = clock;
    }

    @Transactional
    PaymentTransactionView accept(UUID paymentId, String idempotencyKey) {
        var now = clock.instant();
        var payment = payments.findByIdForUpdate(paymentId)
                .orElseThrow(() -> new PaymentNotFoundException(paymentId));
        // 금액·판매자는 저장된 Payment에서 읽는다. 클라이언트가 보낸 값을 신뢰하지 않는다.
        var approval = PaymentTransaction.approval(payment.getId(), payment.getMerchantId(),
                payment.getRequestedAmount(), payment.getCurrency(), now);

        // 같은 키의 재요청인지를 Payment 상태보다 먼저 판정한다.
        // 응답을 잃은 클라이언트가 재요청했을 때 '이미 승인됨' 거절이 아니라 기존 작업을 받아야 한다.
        idempotencyRecords.saveAndFlush(IdempotencyRecord.of(idempotencyKey, approval, now));

        requireApprovable(payment);
        transactions.saveAndFlush(approval);
        outbox.save(PaymentOperationOutbox.forExecution(approval, now));
        return PaymentTransactionView.from(approval);
    }

    // 접수 실패는 예외로 알린다. 멱등 레코드·작업·outbox가 함께 롤백되어 흔적이 남지 않는다.
    private void requireApprovable(Payment payment) {
        transactions.findActiveByPaymentId(payment.getId()).ifPresent(active -> {
            throw new PaymentOperationInProgressException(payment.getId(), active.getId());
        });
        if (payment.getStatus() != PaymentStatus.READY) {
            throw new PaymentAlreadyApprovedException(payment.getId());
        }
    }
}
