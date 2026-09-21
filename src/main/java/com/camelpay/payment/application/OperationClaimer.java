package com.camelpay.payment.application;

import com.camelpay.payment.infrastructure.PaymentOperationOutboxRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

// 실행할 작업을 선점하는 짧은 트랜잭션이다. 외부 호출은 이 트랜잭션이 끝난 뒤에 한다.
@Service
class OperationClaimer {
    private final PaymentOperationOutboxRepository outboxes;
    private final OperationExecutionProperties properties;
    private final Clock clock;

    OperationClaimer(PaymentOperationOutboxRepository outboxes, OperationExecutionProperties properties, Clock clock) {
        this.outboxes = outboxes;
        this.properties = properties;
        this.clock = clock;
    }

    @Transactional
    List<ClaimedOperation> claimDue() {
        var now = clock.instant();
        var dueIds = outboxes.findDueForUpdateSkipLocked(now, properties.batchSize());
        var claims = new ArrayList<ClaimedOperation>(dueIds.size());
        for (var transactionId : dueIds) {
            // 위 조회가 이미 이 트랜잭션에서 행을 잠갔다.
            var outbox = outboxes.findById(transactionId).orElseThrow();
            var token = UUID.randomUUID();
            outbox.lease(token, now.plus(properties.leaseDuration()), now);
            claims.add(new ClaimedOperation(transactionId, outbox.getPaymentId(), token));
        }
        return List.copyOf(claims);
    }
}
