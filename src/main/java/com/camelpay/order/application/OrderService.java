package com.camelpay.order.application;

import com.camelpay.order.domain.Order;
import com.camelpay.order.infrastructure.OrderRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.util.UUID;

@Service
public class OrderService {
    private final OrderRepository orders;
    private final Clock clock;

    public OrderService(OrderRepository orders, Clock clock) {
        this.orders = orders;
        this.clock = clock;
    }

    @Transactional
    public OrderView create(UUID merchantId, String buyerRef, long amount) {
        return OrderView.from(orders.save(Order.create(merchantId, buyerRef, amount, clock.instant())));
    }

    @Transactional(readOnly = true)
    public OrderView find(UUID orderId) {
        return OrderView.from(orders.findById(orderId).orElseThrow(() -> new OrderNotFoundException(orderId)));
    }

    // 아직 Payment 행이 없으므로 생성 동안만 Order를 잠근다.
    // 이후 승인·취소의 잠금 기준은 Payment다.
    @Transactional(propagation = Propagation.MANDATORY)
    public PaymentOrder lockForPaymentCreation(UUID orderId) {
        var order = orders.findByIdForPaymentCreation(orderId)
                .orElseThrow(() -> new OrderNotFoundException(orderId));
        return new PaymentOrder(order.getId(), order.getMerchantId(), order.getOrderAmount(), order.getCurrency());
    }

    public record PaymentOrder(UUID orderId, UUID merchantId, long amount, String currency) {}
}
