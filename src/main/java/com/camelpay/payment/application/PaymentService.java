package com.camelpay.payment.application;

import com.camelpay.order.application.OrderService;
import com.camelpay.payment.domain.Payment;
import com.camelpay.payment.infrastructure.PaymentRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.util.UUID;

@Service
public class PaymentService {
    private final PaymentRepository payments;
    private final OrderService orders;
    private final Clock clock;

    public PaymentService(PaymentRepository payments, OrderService orders, Clock clock) {
        this.payments = payments;
        this.orders = orders;
        this.clock = clock;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public PaymentView create(UUID orderId) {
        if (orderId == null) throw new IllegalArgumentException("주문 ID가 필요합니다.");
        var order = orders.lockForPaymentCreation(orderId);
        var existingPaymentId = payments.findIdByOrderId(orderId);
        if (existingPaymentId.isPresent()) {
            throw new PaymentAlreadyExistsException(orderId, existingPaymentId.get());
        }
        var payment = Payment.create(order.orderId(), order.merchantId(), order.amount(), order.currency(), clock.instant());
        return PaymentView.from(payments.save(payment));
    }

    @Transactional(readOnly = true)
    public PaymentView find(UUID paymentId) {
        return PaymentView.from(payments.findById(paymentId)
                .orElseThrow(() -> new PaymentNotFoundException(paymentId)));
    }
}
