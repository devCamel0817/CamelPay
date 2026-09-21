package com.camelpay.payment.domain;

import java.util.Set;

public enum TransactionStatus {
    PENDING, PROCESSING, SUCCEEDED, FAILED, UNKNOWN;

    private static final Set<TransactionStatus> NON_TERMINAL = Set.of(PENDING, PROCESSING, UNKNOWN);

    // 종단 상태의 결과는 다시 바꾸지 않는다. UNKNOWN은 결과를 모를 뿐이므로 종단이 아니다.
    public boolean isTerminal() {
        return this == SUCCEEDED || this == FAILED;
    }

    // Payment마다 최대 하나만 허용하는 활성 작업의 상태다.
    public static Set<TransactionStatus> nonTerminal() {
        return NON_TERMINAL;
    }
}
