package com.camelpay.payment.api;

import com.camelpay.payment.application.PaymentCancelService;
import com.camelpay.payment.application.PaymentTransactionView;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

import java.net.URI;
import java.util.UUID;

@RestController
class PaymentCancelController {
    private final PaymentCancelService cancels;

    PaymentCancelController(PaymentCancelService cancels) {
        this.cancels = cancels;
    }

    /**
     * 취소를 접수한다. 금액은 항상 명시한다. 전체취소는 남은 잔액 전부를 금액으로 보낸다.
     *
     * <p>응답 규칙은 승인과 같다. 진행 중이면 202, 종단 상태면 저장된 결과를 200으로 반환한다.
     */
    @PostMapping("/api/payments/{paymentId}/cancels")
    ResponseEntity<PaymentTransactionView> cancel(
            @PathVariable UUID paymentId,
            @RequestHeader("Idempotency-Key") @Pattern(regexp = "[A-Za-z0-9_-]{1,100}") String idempotencyKey,
            @Valid @RequestBody CancelRequest request) {
        var transaction = cancels.cancel(paymentId, request.amount(), idempotencyKey);
        var status = transaction.status().isTerminal() ? HttpStatus.OK : HttpStatus.ACCEPTED;
        return ResponseEntity.status(status)
                .location(URI.create("/api/payment-transactions/" + transaction.id()))
                .body(transaction);
    }

    record CancelRequest(@Positive long amount) {}
}
