package com.camelpay.error;

import java.util.Map;
import java.util.Objects;

// 사용자가 일으킬 수 있는 업무 실패의 분류. HTTP 상태는 진입 계층이 분류에 따라 정한다.
public abstract sealed class CamelPayException extends RuntimeException
        permits NotFoundException, ConflictException, BusinessRuleException {
    private final String code;

    protected CamelPayException(String code, String message) {
        super(message);
        this.code = Objects.requireNonNull(code, "code");
    }

    // 클라이언트가 분기에 사용하는 안정적인 식별자다.
    public String code() {
        return code;
    }

    // 클라이언트가 복구에 사용할 식별자를 응답에 함께 담는다.
    public Map<String, Object> details() {
        return Map.of();
    }
}
