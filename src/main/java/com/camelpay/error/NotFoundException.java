package com.camelpay.error;

public abstract non-sealed class NotFoundException extends CamelPayException {
    protected NotFoundException(String code, String message) {
        super(code, message);
    }
}
