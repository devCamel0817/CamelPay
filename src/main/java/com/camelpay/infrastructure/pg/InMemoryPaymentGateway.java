package com.camelpay.infrastructure.pg;

import com.camelpay.payment.application.PaymentGateway;
import com.camelpay.payment.application.ProviderContractConflictException;
import com.camelpay.payment.application.ProviderExecutionResult;
import com.camelpay.payment.application.ProviderExecutionResult.Declined;
import com.camelpay.payment.application.ProviderExecutionResult.Succeeded;
import com.camelpay.payment.application.ProviderExecutionResult.Unknown;
import com.camelpay.payment.application.ProviderLookupResult;
import com.camelpay.payment.application.ProviderLookupResult.NotFound;
import com.camelpay.payment.application.ProviderOperation;
import com.camelpay.payment.domain.TransactionType;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * 메모리에 기록을 보관하는 가짜 PG다.
 *
 * <p>한계: 기록이 인스턴스 수명 동안만 유지되므로 재시작하면 같은 키의 멱등 보장이 사라진다.
 * 여러 프로세스가 같은 기록을 공유하지도 않는다. 실제 PG 연동에서는 제공자의 멱등 계약과 유효기간을
 * Adapter 계약으로 다시 확인해야 한다.
 *
 * <p>현재 유일한 제공자 구현이므로 모든 프로필에 등록한다. 실제 Adapter가 생기면 그쪽으로 교체한다.
 */
@Component
public class InMemoryPaymentGateway implements PaymentGateway, PaymentGatewaySimulator {
    private static final String DECLINE_ORIGINAL_NOT_FOUND = "ORIGINAL_TRANSACTION_NOT_FOUND";
    private static final String DECLINE_ORIGINAL_MISMATCH = "ORIGINAL_TRANSACTION_MISMATCH";
    private static final String DECLINE_EXCEEDS_BALANCE = "CANCEL_AMOUNT_EXCEEDS_BALANCE";

    // 키 확인, 금액 변경, 결과 저장을 하나의 임계 구역에서 처리한다. 최초 구현은 단일 잠금으로 정확성을 우선한다.
    private final Object lock = new Object();
    private final Map<String, Operation> operations = new HashMap<>();
    private final Map<String, Injection> injections = new HashMap<>();
    private final Map<String, Approval> approvals = new HashMap<>();
    private final Clock clock;
    private long executionCalls;
    private long lookupCalls;
    private long appliedOperations;

    public InMemoryPaymentGateway(Clock clock) {
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    @Override
    public ProviderExecutionResult approve(ProviderOperation operation) {
        requireType(operation, TransactionType.APPROVAL);
        synchronized (lock) {
            return execute(operation, null);
        }
    }

    @Override
    public ProviderExecutionResult cancel(ProviderOperation operation, String originalProviderTransactionId) {
        requireType(operation, TransactionType.CANCEL);
        if (originalProviderTransactionId == null || originalProviderTransactionId.isBlank()) {
            throw new IllegalArgumentException("취소에는 원승인의 외부 거래 ID가 필요합니다.");
        }
        synchronized (lock) {
            return execute(operation, originalProviderTransactionId);
        }
    }

    // 인스턴스 수명 동안 키별 기록을 보관하므로 그 안에서는 같은 키의 금액 효과가 한 번뿐이다.
    // 실제 제공자의 보장 기간은 Adapter 계약에서 확인해 넣는다.
    @Override
    public Duration idempotentRetransmissionWindow() {
        return Duration.ofHours(24);
    }

    @Override
    public ProviderLookupResult lookup(String providerOperationKey) {
        if (providerOperationKey == null || providerOperationKey.isBlank()) {
            throw new IllegalArgumentException("외부 작업 키가 필요합니다.");
        }
        synchronized (lock) {
            lookupCalls++;
            var injection = injections.get(providerOperationKey);
            if (injection != null && injection.notFoundLookups > 0) {
                injection.notFoundLookups--;
                return new NotFound(providerOperationKey);
            }
            var operation = operations.get(providerOperationKey);
            // 적용 전에 끊긴 호출은 제공자에게 기록이 없다. 이를 실패의 증거로 만들지 않는다.
            if (operation == null || operation.confirmed == null) return new NotFound(providerOperationKey);
            return operation.confirmed;
        }
    }

    private ProviderExecutionResult execute(ProviderOperation request, String originalProviderTransactionId) {
        executionCalls++;
        var key = request.providerOperationKey();
        var operation = operations.get(key);
        if (operation == null) {
            operation = new Operation(request, originalProviderTransactionId);
            operations.put(key, operation);
        } else {
            operation.requireSameRequest(request, originalProviderTransactionId);
        }
        // 성공·확정 거절은 인스턴스 수명 동안 보관하고 재전송에 그대로 돌려준다.
        if (operation.confirmed != null) return operation.confirmed;

        operation.executions++;
        var injection = injections.get(key);
        if (injection != null && operation.executions <= injection.lostCallsBeforeApply) {
            return new Unknown(key, "적용 전 응답 유실");
        }
        if (injection != null && injection.declineCode != null) {
            return operation.confirm(new Declined(request, injection.declineCode));
        }

        var declineCode = amountDeclineCode(request, originalProviderTransactionId);
        if (declineCode != null) return operation.confirm(new Declined(request, declineCode));

        // 재시작해도 겹치지 않도록 순번 대신 UUID를 쓴다. 발생 시각은 최초 성공 때 한 번만 정한다.
        var providerTransactionId = "pg-tx-" + UUID.randomUUID();
        applyAmount(request, originalProviderTransactionId, providerTransactionId);
        appliedOperations++;
        var succeeded = operation.confirm(new Succeeded(request, providerTransactionId, clock.instant()));
        if (injection != null && injection.loseResponseAfterApply) {
            return new Unknown(key, "적용 후 응답 유실");
        }
        return succeeded;
    }

    // 금액을 바꾸기 전에 거절 사유를 먼저 판단한다.
    private String amountDeclineCode(ProviderOperation request, String originalProviderTransactionId) {
        if (request.type() == TransactionType.APPROVAL) return null;
        var approval = approvals.get(originalProviderTransactionId);
        if (approval == null) return DECLINE_ORIGINAL_NOT_FOUND;
        if (!approval.belongsToSamePayment(request)) return DECLINE_ORIGINAL_MISMATCH;
        if (request.amount() > approval.remainingAmount()) return DECLINE_EXCEEDS_BALANCE;
        return null;
    }

    private void applyAmount(ProviderOperation request, String originalProviderTransactionId,
                             String providerTransactionId) {
        if (request.type() == TransactionType.APPROVAL) {
            approvals.put(providerTransactionId, new Approval(request));
            return;
        }
        approvals.get(originalProviderTransactionId).cancel(request.amount());
    }

    private static void requireType(ProviderOperation operation, TransactionType expected) {
        Objects.requireNonNull(operation, "operation");
        if (operation.type() != expected) {
            throw new IllegalArgumentException("작업 종류가 호출과 다릅니다: " + operation.type());
        }
    }

    @Override
    public void decline(String providerOperationKey, String declineCode) {
        if (declineCode == null || declineCode.isBlank()) {
            throw new IllegalArgumentException("거절 코드가 필요합니다.");
        }
        synchronized (lock) {
            injectionFor(providerOperationKey).declineCode = declineCode;
        }
    }

    @Override
    public void loseResponseBeforeApply(String providerOperationKey, int calls) {
        if (calls <= 0) throw new IllegalArgumentException("유실할 호출 횟수는 1 이상이어야 합니다: " + calls);
        synchronized (lock) {
            injectionFor(providerOperationKey).lostCallsBeforeApply = calls;
        }
    }

    @Override
    public void loseResponseAfterApply(String providerOperationKey) {
        synchronized (lock) {
            injectionFor(providerOperationKey).loseResponseAfterApply = true;
        }
    }

    @Override
    public void delayLookup(String providerOperationKey, int notFoundLookups) {
        if (notFoundLookups <= 0) {
            throw new IllegalArgumentException("지연할 조회 횟수는 1 이상이어야 합니다: " + notFoundLookups);
        }
        synchronized (lock) {
            injectionFor(providerOperationKey).notFoundLookups = notFoundLookups;
        }
    }

    @Override
    public long executionCalls() {
        synchronized (lock) {
            return executionCalls;
        }
    }

    @Override
    public long lookupCalls() {
        synchronized (lock) {
            return lookupCalls;
        }
    }

    @Override
    public long appliedOperations() {
        synchronized (lock) {
            return appliedOperations;
        }
    }

    @Override
    public void reset() {
        synchronized (lock) {
            operations.clear();
            injections.clear();
            approvals.clear();
            executionCalls = 0;
            lookupCalls = 0;
            appliedOperations = 0;

        }
    }

    private Injection injectionFor(String providerOperationKey) {
        if (providerOperationKey == null || providerOperationKey.isBlank()) {
            throw new IllegalArgumentException("외부 작업 키가 필요합니다.");
        }
        return injections.computeIfAbsent(providerOperationKey, key -> new Injection());
    }

    // 최초 요청부터 키와 요청 내용을 묶는다. 같은 키의 다른 요청은 기존 기록을 바꾸지 못한다.
    private static final class Operation {
        private final ProviderOperation request;
        private final String originalProviderTransactionId;
        private ProviderExecutionResult confirmed;
        private int executions;

        private Operation(ProviderOperation request, String originalProviderTransactionId) {
            this.request = request;
            this.originalProviderTransactionId = originalProviderTransactionId;
        }

        private void requireSameRequest(ProviderOperation other, String otherOriginalProviderTransactionId) {
            if (!request.equals(other)
                    || !Objects.equals(originalProviderTransactionId, otherOriginalProviderTransactionId)) {
                throw new ProviderContractConflictException(
                        "같은 외부 작업 키를 다른 내용으로 재사용했습니다: " + request.providerOperationKey());
            }
        }

        private ProviderExecutionResult confirm(ProviderExecutionResult result) {
            confirmed = result;
            return result;
        }
    }

    // 성공한 승인 하나마다 승인액과 취소 누계를 관리한다.
    private static final class Approval {
        private final ProviderOperation request;
        private long canceledAmount;

        private Approval(ProviderOperation request) {
            this.request = request;
        }

        private boolean belongsToSamePayment(ProviderOperation cancel) {
            return request.merchantId().equals(cancel.merchantId())
                    && request.paymentId().equals(cancel.paymentId())
                    && request.currency().equals(cancel.currency());
        }

        private long remainingAmount() {
            return Math.subtractExact(request.amount(), canceledAmount);
        }

        private void cancel(long amount) {
            canceledAmount = Math.addExact(canceledAmount, amount);
        }
    }

    private static final class Injection {
        private String declineCode;
        private int lostCallsBeforeApply;
        private boolean loseResponseAfterApply;
        private int notFoundLookups;
    }
}
