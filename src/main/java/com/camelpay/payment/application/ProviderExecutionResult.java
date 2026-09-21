package com.camelpay.payment.application;

import java.time.Instant;
import java.util.Objects;

// 승인·취소 실행 결과. 성공과 확정 거절만 확정된 사실이고 Unknown은 확정되지 않은 상태다.
public sealed interface ProviderExecutionResult extends ProviderLookupResult
        permits ProviderExecutionResult.Succeeded, ProviderExecutionResult.Declined,
                ProviderExecutionResult.Unknown {

    // 외부 거래 ID는 취소 참조와 대사에 사용한다. occurredAt은 제공자가 사실을 확정한 시각이며
    // 내부 기록 시각과 구분해 원장에 남긴다.
    record Succeeded(ProviderOperation operation, String providerTransactionId, Instant occurredAt)
            implements ProviderExecutionResult {
        public Succeeded {
            Objects.requireNonNull(operation, "operation");
            Objects.requireNonNull(occurredAt, "occurredAt");
            if (providerTransactionId == null || providerTransactionId.isBlank()) {
                throw new IllegalArgumentException("성공 결과에는 외부 거래 ID가 필요합니다.");
            }
        }

        @Override
        public String providerOperationKey() {
            return operation.providerOperationKey();
        }
    }

    // 제공자가 실행하지 않았음이 확정된 거절이다.
    record Declined(ProviderOperation operation, String declineCode) implements ProviderExecutionResult {
        public Declined {
            Objects.requireNonNull(operation, "operation");
            if (declineCode == null || declineCode.isBlank()) {
                throw new IllegalArgumentException("거절 결과에는 거절 코드가 필요합니다.");
            }
        }

        @Override
        public String providerOperationKey() {
            return operation.providerOperationKey();
        }
    }

    // 타임아웃이나 응답 유실이다. 적용 여부를 모르므로 실패로 간주하지 않고 조회·재전송으로 확정한다.
    record Unknown(String providerOperationKey, String reason) implements ProviderExecutionResult {
        public Unknown {
            if (providerOperationKey == null || providerOperationKey.isBlank()) {
                throw new IllegalArgumentException("외부 작업 키가 필요합니다.");
            }
            Objects.requireNonNull(reason, "reason");
        }
    }
}
