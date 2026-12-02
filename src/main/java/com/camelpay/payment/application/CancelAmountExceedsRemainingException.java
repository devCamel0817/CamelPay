package com.camelpay.payment.application;

import com.camelpay.error.BusinessRuleException;

import java.util.Map;
import java.util.UUID;

// 취소 금액이 접수 시점 잔액을 넘는다. 잔액이 0인 결제의 취소 요청도 여기에 속한다.
public class CancelAmountExceedsRemainingException extends BusinessRuleException {
    private final long remainingAmount;

    public CancelAmountExceedsRemainingException(UUID paymentId, long requestedAmount, long remainingAmount) {
        super("CANCEL_AMOUNT_EXCEEDS_REMAINING", "취소 금액이 취소 가능 잔액을 넘습니다: payment=" + paymentId
                + ", 요청=" + requestedAmount + ", 잔액=" + remainingAmount);
        this.remainingAmount = remainingAmount;
    }

    // 전체취소는 클라이언트가 이 잔액을 금액으로 보내는 방식이다. 다시 조회하지 않아도 재시도할 수 있게 한다.
    @Override
    public Map<String, Object> details() {
        return Map.of("remainingAmount", remainingAmount);
    }
}
