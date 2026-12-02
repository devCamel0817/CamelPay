package com.camelpay.payment.application;

import com.camelpay.payment.application.ProviderExecutionResult.Unknown;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * 실행 큐를 한 회 처리한다. 스케줄러가 주기적으로 부르고, 테스트는 직접 호출해 진행을 제어한다.
 *
 * <p>선점·상태 정리·결과 확정은 각각 짧은 트랜잭션이며, 그 사이의 외부 호출은 DB 트랜잭션 밖에서 실행한다.
 */
@Service
public class PaymentOperationWorker {
    private static final Logger log = LoggerFactory.getLogger(PaymentOperationWorker.class);

    private final OperationClaimer claimer;
    private final ExecutionPreparation preparation;
    private final PaymentOperationConfirmationService confirmation;
    private final PaymentGateway gateway;
    private final MeterRegistry meters;

    PaymentOperationWorker(OperationClaimer claimer, ExecutionPreparation preparation,
                           PaymentOperationConfirmationService confirmation, PaymentGateway gateway,
                           MeterRegistry meters) {
        this.claimer = claimer;
        this.preparation = preparation;
        this.confirmation = confirmation;
        this.gateway = gateway;
        this.meters = meters;
    }

    public int runOnce() {
        var claimed = claimer.claimDue();
        for (var operation : claimed) {
            try {
                process(operation);
            } catch (RuntimeException failure) {
                // 확정 트랜잭션이 통째로 롤백된 경우다. lease가 만료되면 조회로 복구한다.
                meters.counter("camelpay.operation.confirmation.failed").increment();
                log.error("작업 확정에 실패했습니다. transaction={}", operation.transactionId(), failure);
            }
        }
        return claimed.size();
    }

    private void process(ClaimedOperation claimed) {
        var prepared = preparation.prepare(claimed);
        if (prepared.action() == PreparedOperation.Action.SKIP) return;

        var result = call(prepared);
        var confirmed = confirmation.confirm(claimed, result);
        // 작업 종류·행동·결과를 나눠 관측한다. UNRESOLVED가 쌓이면 복구가 막힌 것이고,
        // type=CANCEL·outcome=DECLINED는 내부 잔액 검사를 통과한 취소가 거절된 불일치 신호다.
        meters.counter("camelpay.operation.confirmation", "type", prepared.operation().type().name(),
                "action", prepared.action().name(), "outcome", confirmed.name()).increment();
        log.info("작업 확정 결과. transaction={}, action={}, result={}",
                claimed.transactionId(), prepared.action(), confirmed);
    }

    // 호출 실패는 실패의 증거가 아니다. 결과 불명으로 남겨 조회로 확인한다.
    private ProviderLookupResult call(PreparedOperation prepared) {
        var operation = prepared.operation();
        try {
            if (prepared.action() == PreparedOperation.Action.LOOKUP) {
                return gateway.lookup(operation.providerOperationKey());
            }
            return switch (operation.type()) {
                case APPROVAL -> gateway.approve(operation);
                case CANCEL -> gateway.cancel(operation, prepared.originalProviderTransactionId());
            };
        } catch (RuntimeException failure) {
            log.error("제공자 호출에 실패했습니다. key={}", operation.providerOperationKey(), failure);
            return new Unknown(operation.providerOperationKey(), "호출 예외: " + failure.getClass().getSimpleName());
        }
    }
}
