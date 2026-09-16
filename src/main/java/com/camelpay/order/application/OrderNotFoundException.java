package com.camelpay.order.application;

import com.camelpay.error.NotFoundException;

import java.util.UUID;

public class OrderNotFoundException extends NotFoundException {
    public OrderNotFoundException(UUID orderId) {
        super("ORDER_NOT_FOUND", "주문을 찾을 수 없습니다: " + orderId);
    }
}
