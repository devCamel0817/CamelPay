package com.camelpay.payment.application;

import java.time.Duration;

// 외부 결제 제공자 경계다. 구현은 저장된 providerOperationKey로 같은 작업의 재전송을 구분해야 한다.
public interface PaymentGateway {
    // 같은 키·같은 내용의 재호출은 저장된 결과를 반환하고, 같은 키·다른 내용은 ProviderContractConflictException이다.
    ProviderExecutionResult approve(ProviderOperation operation);

    ProviderExecutionResult cancel(ProviderOperation operation, String originalProviderTransactionId);

    // 결과 불명인 작업을 확정하기 위한 조회다. NOT_FOUND는 실패가 아니라 아직 모른다는 뜻이다.
    ProviderLookupResult lookup(String providerOperationKey);

    /**
     * 같은 작업 키로 다시 보내도 금액 효과가 한 번만 생기고 기존 결과를 돌려준다고 제공자가 보장하는 기간이다.
     * 작업 접수 시각부터 센다. 이 기간이 지난 결과 불명 작업은 재전송하지 않고 운영 확인으로 남긴다. (ADR-0010)
     * 보장하지 않는 제공자는 {@link Duration#ZERO}를 반환한다.
     */
    Duration idempotentRetransmissionWindow();
}
