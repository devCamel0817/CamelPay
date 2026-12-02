package com.camelpay.payment.application;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;

import java.util.UUID;

@Service
public class PaymentCancelService {
    private final CancelAcceptance acceptance;
    private final IdempotentRequestReader existingRequests;

    PaymentCancelService(CancelAcceptance acceptance, IdempotentRequestReader existingRequests) {
        this.acceptance = acceptance;
        this.existingRequests = existingRequests;
    }

    /**
     * 명시한 금액의 취소를 접수한다. 전체취소는 클라이언트가 잔액 전부를 금액으로 보내는 요청이다. (ADR-0010)
     *
     * <p>트랜잭션 경계는 {@link CancelAcceptance}에 있다. 키 선점 충돌은 롤백 후 별도 트랜잭션에서 기존 요청을 읽는다.
     */
    public PaymentTransactionView cancel(UUID paymentId, long amount, String idempotencyKey) {
        try {
            return acceptance.accept(paymentId, amount, idempotencyKey);
        } catch (DataIntegrityViolationException violation) {
            if (!IdempotentRequestReader.violatesIdempotencyScope(violation)) throw violation;
            return existingRequests.resolveCancel(paymentId, amount, idempotencyKey);
        }
    }
}
