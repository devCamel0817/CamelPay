package com.camelpay.error;

// 이미 존재하는 리소스, 진행 중인 작업, 멱등 기록과 충돌한 요청이다.
public abstract non-sealed class ConflictException extends CamelPayException {
    protected ConflictException(String code, String message) {
        super(code, message);
    }
}
