package com.camelpay.payment.application;

import com.camelpay.payment.domain.PaymentOperationOutbox;
import com.camelpay.payment.domain.PaymentTransaction;
import com.camelpay.payment.domain.TransactionType;
import com.camelpay.payment.infrastructure.PaymentOperationOutboxRepository;
import com.camelpay.payment.infrastructure.PaymentRepository;
import com.camelpay.payment.infrastructure.PaymentTransactionRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;

/**
 * 외부 호출 직전에 작업 상태를 정리하는 짧은 트랜잭션이다.
 *
 * <p>무엇을 호출할지는 실행 큐 단계가 아니라 <b>작업 상태</b>로 정한다. 이미 외부로 나갔을 수 있는
 * PROCESSING 작업은 조회로 복구한다. 결과 불명 작업을 다시 실행하는 경로는 하나뿐이다: 제공자의 키 멱등 보장
 * 기간 안에서 조회가 연속으로 NOT_FOUND일 때 <b>같은 작업 키로</b> 재전송한다. (ADR-0010)
 */
@Service
class ExecutionPreparation {
    private static final Logger log = LoggerFactory.getLogger(ExecutionPreparation.class);

    private final PaymentRepository payments;
    private final PaymentTransactionRepository transactions;
    private final PaymentOperationOutboxRepository outboxes;
    private final PaymentGateway gateway;
    private final OperationExecutionProperties properties;
    private final Clock clock;

    ExecutionPreparation(PaymentRepository payments, PaymentTransactionRepository transactions,
                         PaymentOperationOutboxRepository outboxes, PaymentGateway gateway,
                         OperationExecutionProperties properties, Clock clock) {
        this.payments = payments;
        this.transactions = transactions;
        this.outboxes = outboxes;
        this.gateway = gateway;
        this.properties = properties;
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

        return switch (transaction.getStatus()) {
            case PENDING -> {
                transaction.startProcessing();
                yield execute(transaction);
            }
            // 이전 작업자가 중단됐다. 외부에 이미 나갔을 수 있으므로 조회로만 확인한다.
            case PROCESSING -> {
                transaction.markResultUnknown();
                log.warn("중단된 실행을 조회로 복구합니다. transaction={}", transaction.getId());
                yield PreparedOperation.lookup(ProviderOperation.from(transaction));
            }
            case UNKNOWN -> {
                if (shouldResendWithSameKey(transaction, outbox, now)) {
                    transaction.resumeWithProviderIdempotencyGuarantee();
                    outbox.resumeExecutionWithSameKey(now);
                    log.warn("조회로 확인할 기록이 없어 같은 작업 키로 재전송합니다. transaction={}, key={}",
                            transaction.getId(), transaction.getProviderOperationKey());
                    yield execute(transaction);
                }
                yield PreparedOperation.lookup(ProviderOperation.from(transaction));
            }
            case SUCCEEDED, FAILED -> {
                // 이미 확정된 작업이 큐에 남아 있으면 큐만 닫는다.
                outbox.complete(now);
                yield PreparedOperation.skip();
            }
        };
    }

    // 같은 키 재전송은 제공자가 '같은 키는 한 번만 적용하고 기존 결과를 돌려준다'고 보장하는 기간에만 허용한다.
    // NOT_FOUND가 아닌 결과(호출 실패, 결과 불일치)는 연속 횟수를 끊으므로 여기에 도달하지 않는다.
    private boolean shouldResendWithSameKey(PaymentTransaction transaction, PaymentOperationOutbox outbox,
                                            Instant now) {
        if (outbox.getConsecutiveNotFoundLookups() < properties.resendAfterNotFoundLookups()) return false;
        var guaranteedUntil = transaction.getRequestedAt().plus(gateway.idempotentRetransmissionWindow());
        if (!now.isBefore(guaranteedUntil)) {
            log.error("제공자의 키 멱등 보장 기간이 지나 재전송하지 않습니다. 운영 확인이 필요합니다. transaction={}",
                    transaction.getId());
            return false;
        }
        return true;
    }

    // 취소는 원승인의 외부 거래 ID와 함께 보낸다. 원승인은 성공 종단 상태라 더 이상 바뀌지 않으므로 잠그지 않는다.
    private PreparedOperation execute(PaymentTransaction transaction) {
        var operation = ProviderOperation.from(transaction);
        if (transaction.getType() == TransactionType.APPROVAL) {
            return PreparedOperation.execute(operation, null);
        }
        var original = transactions.findById(transaction.getOriginalApprovalId())
                .orElseThrow(() -> new PaymentTransactionNotFoundException(transaction.getOriginalApprovalId()));
        return PreparedOperation.execute(operation, original.getProviderTransactionId());
    }
}
