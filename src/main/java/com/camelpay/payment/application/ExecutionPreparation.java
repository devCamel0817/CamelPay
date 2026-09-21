package com.camelpay.payment.application;

import com.camelpay.payment.domain.TransactionType;
import com.camelpay.payment.infrastructure.PaymentOperationOutboxRepository;
import com.camelpay.payment.infrastructure.PaymentRepository;
import com.camelpay.payment.infrastructure.PaymentTransactionRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;

/**
 * 외부 호출 직전에 작업 상태를 정리하는 짧은 트랜잭션이다.
 *
 * <p>무엇을 호출할지는 실행 큐 단계가 아니라 <b>작업 상태</b>로 정한다. 이미 외부로 나갔을 수 있는
 * PROCESSING 작업에 승인을 다시 보내지 않고 조회로 복구한다.
 */
@Service
class ExecutionPreparation {
    private static final Logger log = LoggerFactory.getLogger(ExecutionPreparation.class);

    private final PaymentRepository payments;
    private final PaymentTransactionRepository transactions;
    private final PaymentOperationOutboxRepository outboxes;
    private final Clock clock;

    ExecutionPreparation(PaymentRepository payments, PaymentTransactionRepository transactions,
                         PaymentOperationOutboxRepository outboxes, Clock clock) {
        this.payments = payments;
        this.transactions = transactions;
        this.outboxes = outboxes;
        this.clock = clock;
    }

    @Transactional
    PreparedOperation prepare(ClaimedOperation claimed) {
        var now = clock.instant();
        // 잠금 순서는 Payment → PaymentTransaction → outbox다.
        payments.findByIdForUpdate(claimed.paymentId())
                .orElseThrow(() -> new PaymentNotFoundException(claimed.paymentId()));
        var transaction = transactions.findByIdForUpdate(claimed.transactionId())
                .orElseThrow(() -> new PaymentTransactionNotFoundException(claimed.transactionId()));
        var outbox = outboxes.findByIdForUpdate(claimed.transactionId())
                .orElseThrow(() -> new PaymentTransactionNotFoundException(claimed.transactionId()));

        if (!outbox.holdsLease(claimed.leaseToken(), now)) return PreparedOperation.skip();
        if (transaction.getType() != TransactionType.APPROVAL) {
            log.error("아직 실행을 지원하지 않는 작업 종류입니다. transaction={}, type={}",
                    transaction.getId(), transaction.getType());
            return PreparedOperation.skip();
        }

        return switch (transaction.getStatus()) {
            case PENDING -> {
                transaction.startProcessing();
                yield PreparedOperation.execute(ProviderOperation.from(transaction));
            }
            // 이전 작업자가 중단됐다. 외부에 이미 나갔을 수 있으므로 조회로만 확인한다.
            case PROCESSING -> {
                transaction.markResultUnknown();
                log.warn("중단된 실행을 조회로 복구합니다. transaction={}", transaction.getId());
                yield PreparedOperation.lookup(ProviderOperation.from(transaction));
            }
            case UNKNOWN -> PreparedOperation.lookup(ProviderOperation.from(transaction));
            case SUCCEEDED, FAILED -> {
                // 이미 확정된 작업이 큐에 남아 있으면 큐만 닫는다.
                outbox.complete(now);
                yield PreparedOperation.skip();
            }
        };
    }
}
