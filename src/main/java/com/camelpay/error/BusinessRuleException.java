package com.camelpay.error;

// 충돌 대상 없이 요청 값이 금액 한도·상태 전이 규칙을 만족하지 않는 요청이다. (ADR-0007)
public abstract non-sealed class BusinessRuleException extends CamelPayException {
    protected BusinessRuleException(String code, String message) {
        super(code, message);
    }
}
