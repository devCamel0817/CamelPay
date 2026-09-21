package com.camelpay.payment.application;

// 외부 조회 결과. 실행 결과 세 가지에 NOT_FOUND를 더한 것이다.
public sealed interface ProviderLookupResult permits ProviderExecutionResult, ProviderLookupResult.NotFound {
    String providerOperationKey();

    // 제공자가 아직 이 작업을 모른다는 응답이다. 확정 실패의 증거로 취급하지 않는다.
    record NotFound(String providerOperationKey) implements ProviderLookupResult {
        public NotFound {
            if (providerOperationKey == null || providerOperationKey.isBlank()) {
                throw new IllegalArgumentException("외부 작업 키가 필요합니다.");
            }
        }
    }
}
