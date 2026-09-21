package com.camelpay.payment.api;

import com.camelpay.payment.application.PaymentApprovalService;
import com.camelpay.payment.application.PaymentTransactionView;
import jakarta.validation.constraints.Pattern;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

import java.net.URI;
import java.util.UUID;

@RestController
class PaymentApprovalController {
    private final PaymentApprovalService approvals;

    PaymentApprovalController(PaymentApprovalService approvals) {
        this.approvals = approvals;
    }

    /**
     * 승인을 접수한다. 본문은 비어 있고 금액·판매자는 저장된 결제에서 읽는다.
     *
     * <p>진행 중이면 202, 종단 상태면 저장된 결과를 200으로 반환한다. 확정 거절도 정상 처리된
     * 작업이므로 200 + status=FAILED다.
     */
    @PostMapping("/api/payments/{paymentId}/approvals")
    ResponseEntity<PaymentTransactionView> approve(
            @PathVariable UUID paymentId,
            @RequestHeader("Idempotency-Key") @Pattern(regexp = "[A-Za-z0-9_-]{1,100}") String idempotencyKey) {
        var transaction = approvals.approve(paymentId, idempotencyKey);
        var status = transaction.status().isTerminal() ? HttpStatus.OK : HttpStatus.ACCEPTED;
        return ResponseEntity.status(status)
                .location(URI.create("/api/payment-transactions/" + transaction.id()))
                .body(transaction);
    }

    @GetMapping("/api/payment-transactions/{transactionId}")
    PaymentTransactionView find(@PathVariable UUID transactionId) {
        return approvals.find(transactionId);
    }
}
