package com.camelpay.payment.domain;

// 논리적 결제 작업의 종류다. 부분취소와 전체취소는 CANCEL 금액의 차이일 뿐 별도 종류가 아니다.
public enum TransactionType {
    APPROVAL, CANCEL
}
