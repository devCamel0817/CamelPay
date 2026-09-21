package com.camelpay.payment.application;

// 외부 결제 제공자 경계다. 구현은 저장된 providerOperationKey로 같은 작업의 재전송을 구분해야 한다.
public interface PaymentGateway {
    // 같은 키·같은 내용의 재호출은 저장된 결과를 반환하고, 같은 키·다른 내용은 ProviderContractConflictException이다.
    ProviderExecutionResult approve(ProviderOperation operation);

    ProviderExecutionResult cancel(ProviderOperation operation, String originalProviderTransactionId);

    // 결과 불명인 작업을 확정하기 위한 조회다. NOT_FOUND는 실패가 아니라 아직 모른다는 뜻이다.
    ProviderLookupResult lookup(String providerOperationKey);
}
