package com.camelpay.order.application;

import com.camelpay.order.domain.Order;

import java.time.Instant;
import java.util.UUID;

public record OrderView(UUID id, UUID merchantId, String buyerRef,
                        long orderAmount, String currency, Instant createdAt) {
    static OrderView from(Order order) {
        return new OrderView(order.getId(), order.getMerchantId(), order.getBuyerRef(),
                order.getOrderAmount(), order.getCurrency(), order.getCreatedAt());
    }
}
