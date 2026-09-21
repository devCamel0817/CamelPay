package com.camelpay.payment.application;

// 같은 외부 작업 키를 다른 내용으로 재사용한 호출이다.
// 사용자 입력이 아니라 내부 결함이므로 업무 실패 분류(CamelPayException)에 넣지 않는다. (ADR-0007)
public class ProviderContractConflictException extends RuntimeException {
    public ProviderContractConflictException(String message) {
        super(message);
    }
}
