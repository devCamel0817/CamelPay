package com.camelpay.payment.application;

import com.camelpay.ledger.application.LedgerPostingService;
import com.camelpay.ledger.application.PaymentApprovalPosting;
import com.camelpay.payment.application.ProviderExecutionResult.Declined;
import com.camelpay.payment.application.ProviderExecutionResult.Succeeded;
import com.camelpay.payment.application.ProviderExecutionResult.Unknown;
import com.camelpay.payment.application.ProviderLookupResult.NotFound;
import com.camelpay.payment.domain.Payment;
import com.camelpay.payment.domain.PaymentOperationOutbox;
import com.camelpay.payment.domain.PaymentTransaction;
import com.camelpay.payment.domain.TransactionStatus;
import com.camelpay.payment.infrastructure.PaymentOperationOutboxRepository;
import com.camelpay.payment.infrastructure.PaymentRepository;
import com.camelpay.payment.infrastructure.PaymentTransactionRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;

/**
 * 외부 결과를 확정하는 T2다. 실행 응답과 조회 응답이 같은 경로를 쓴다.
 *
 * <p>작업 결과, Payment 금액·상태, 원장 분개, 실행 큐 종료를 하나의 로컬 트랜잭션으로 커밋한다.
 * 원장 게시가 실패하면 승인 확정도 함께 롤백되고, 남은 작업은 조회로 다시 확정한다.
 */
@Service
public class PaymentOperationConfirmationService {
    private static final Logger log = LoggerFactory.getLogger(PaymentOperationConfirmationService.class);
    private static final Duration FIRST_LOOKUP_DELAY = Duration.ofSeconds(5);
    private static final Duration MAX_LOOKUP_DELAY = Duration.ofMinutes(5);

    private final PaymentRepository payments;
    private final PaymentTransactionRepository transactions;
    private final PaymentOperationOutboxRepository outboxes;
    private final LedgerPostingService ledger;
    private final Clock clock;

    PaymentOperationConfirmationService(PaymentRepository payments, PaymentTransactionRepository transactions,
                                        PaymentOperationOutboxRepository outboxes, LedgerPostingService ledger,
                                        Clock clock) {
        this.payments = payments;
        this.transactions = transactions;
        this.outboxes = outboxes;
        this.ledger = ledger;
        this.clock = clock;
    }

    @Transactional
    public OperationConfirmation confirm(ClaimedOperation claimed, ProviderLookupResult result) {
        var now = clock.instant();
        // 잠금 순서는 Payment → PaymentTransaction → outbox다.
        var payment = payments.findByIdForUpdate(claimed.paymentId())
                .orElseThrow(() -> new PaymentNotFoundException(claimed.paymentId()));
        var transaction = transactions.findByIdForUpdate(claimed.transactionId())
                .orElseThrow(() -> new PaymentTransactionNotFoundException(claimed.transactionId()));
        var outbox = outboxes.findByIdForUpdate(claimed.transactionId())
                .orElseThrow(() -> new PaymentTransactionNotFoundException(claimed.transactionId()));

        // 만료된 lease로 돌아온 응답은 반영하지 않는다. 다른 작업자가 같은 작업을 다시 다루는 중일 수 있다.
        if (!outbox.holdsLease(claimed.leaseToken(), now)) {
            log.warn("만료된 lease의 응답을 무시합니다. transaction={}, payment={}",
                    transaction.getId(), payment.getId());
            return OperationConfirmation.STALE_LEASE;
        }

        return switch (result) {
            case Succeeded succeeded -> applySuccess(payment, transaction, outbox, succeeded, now);
            case Declined declined -> applyDecline(transaction, outbox, declined, now);
            case Unknown unknown -> keepUnresolved(transaction, outbox, "UNKNOWN_RESPONSE", now);
            case NotFound ignored -> keepUnresolved(transaction, outbox, "NOT_FOUND", now);
        };
    }

    private OperationConfirmation applySuccess(Payment payment, PaymentTransaction transaction,
                                               PaymentOperationOutbox outbox, Succeeded succeeded, Instant now) {
        if (!matchesRequest(transaction, succeeded.operation())) {
            return recordMismatch(transaction, outbox, succeeded.operation(), now);
        }
        if (transaction.getStatus().isTerminal()) {
            return reapplyToTerminal(transaction, outbox, now,
                    () -> transaction.succeed(succeeded.providerTransactionId(), now));
        }

        transaction.succeed(succeeded.providerTransactionId(), now);
        payment.approve(transaction.getAmount());
        // 게시가 실패하면 작업 성공과 Payment 갱신도 함께 롤백된다.
        ledger.postPaymentApproval(new PaymentApprovalPosting(transaction.getId(), transaction.getMerchantId(),
                transaction.getPaymentId(), transaction.getAmount(), transaction.getCurrency(),
                succeeded.occurredAt()));
        outbox.complete(now);
        return OperationConfirmation.APPROVED;
    }

    private OperationConfirmation applyDecline(PaymentTransaction transaction, PaymentOperationOutbox outbox,
                                               Declined declined, Instant now) {
        if (!matchesRequest(transaction, declined.operation())) {
            return recordMismatch(transaction, outbox, declined.operation(), now);
        }
        if (transaction.getStatus().isTerminal()) {
            return reapplyToTerminal(transaction, outbox, now,
                    () -> transaction.fail(declined.declineCode(), now));
        }

        // 확정 거절은 정상적으로 끝난 작업이다. Payment는 READY로 두고 원장도 만들지 않는다.
        transaction.fail(declined.declineCode(), now);
        outbox.complete(now);
        return OperationConfirmation.DECLINED;
    }

    // 결과를 모르는 동안에는 활성 작업으로 남겨 후속 승인을 막고 조회 일정만 잡는다.
    private OperationConfirmation keepUnresolved(PaymentTransaction transaction, PaymentOperationOutbox outbox,
                                                 String errorKind, Instant now) {
        if (transaction.getStatus() == TransactionStatus.PROCESSING) {
            transaction.markResultUnknown();
        }
        outbox.scheduleLookup(nextLookupAt(outbox, now), errorKind, now);
        return OperationConfirmation.UNRESOLVED;
    }

    // 외부 결과가 저장된 요청과 다르면 확정하지 않는다. 금액·계정을 외부 값으로 덮어쓰지 않는다.
    private OperationConfirmation recordMismatch(PaymentTransaction transaction, PaymentOperationOutbox outbox,
                                                 ProviderOperation received, Instant now) {
        log.error("외부 결과가 저장된 요청과 다릅니다. transaction={}, 저장={}, 수신={}",
                transaction.getId(), ProviderOperation.from(transaction), received);
        keepUnresolved(transaction, outbox, "RESULT_MISMATCH", now);
        return OperationConfirmation.MISMATCHED;
    }

    // 웹훅·조회·실행 응답이 겹쳐 같은 결과가 다시 와도 아무것도 바꾸지 않는다.
    private OperationConfirmation reapplyToTerminal(PaymentTransaction transaction, PaymentOperationOutbox outbox,
                                                    Instant now, Runnable reapply) {
        try {
            reapply.run();
        } catch (IllegalStateException conflict) {
            // 종단 결과를 조용히 바꾸지 않는다. 상충 증거는 운영이 확인하도록 남긴다.
            log.error("이미 확정된 작업과 상충하는 외부 결과입니다. transaction={}", transaction.getId(), conflict);
            outbox.complete(now);
            return OperationConfirmation.MISMATCHED;
        }
        outbox.complete(now);
        return OperationConfirmation.ALREADY_CONFIRMED;
    }

    private static boolean matchesRequest(PaymentTransaction transaction, ProviderOperation received) {
        return ProviderOperation.from(transaction).equals(received);
    }

    // 5초에서 시작해 두 배씩 늘리고 5분에서 멈춘다. 재시도 횟수 초과만으로 실패로 결론내지 않는다.
    private static Instant nextLookupAt(PaymentOperationOutbox outbox, Instant now) {
        var doublings = Math.min(Math.max(outbox.getAttemptCount() - 1, 0), 20);
        var delay = FIRST_LOOKUP_DELAY.multipliedBy(1L << doublings);
        return now.plus(delay.compareTo(MAX_LOOKUP_DELAY) > 0 ? MAX_LOOKUP_DELAY : delay);
    }
}
