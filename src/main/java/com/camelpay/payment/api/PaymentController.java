package com.camelpay.payment.api;

import com.camelpay.payment.application.PaymentService;
import com.camelpay.payment.application.PaymentView;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.net.URI;
import java.util.UUID;

@RestController
@RequestMapping("/api/payments")
class PaymentController {
    private final PaymentService payments;

    PaymentController(PaymentService payments) {
        this.payments = payments;
    }

    @PostMapping
    ResponseEntity<PaymentView> create(@Valid @RequestBody CreatePaymentRequest request) {
        var payment = payments.create(request.orderId());
        return ResponseEntity.created(URI.create("/api/payments/" + payment.id())).body(payment);
    }

    @GetMapping("/{paymentId}")
    PaymentView find(@PathVariable UUID paymentId) {
        return payments.find(paymentId);
    }

    record CreatePaymentRequest(@NotNull UUID orderId) {}
}
