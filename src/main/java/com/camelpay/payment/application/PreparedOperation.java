package com.camelpay.payment.application;

// 외부 호출 직전에 정한 행동이다. 저장된 작업으로 만든 ProviderOperation만 사용한다.
// 취소 실행에는 원승인의 외부 거래 ID가 함께 필요하다. 승인·조회에서는 null이다.
record PreparedOperation(Action action, ProviderOperation operation, String originalProviderTransactionId) {
    enum Action { EXECUTE, LOOKUP, SKIP }

    static PreparedOperation execute(ProviderOperation operation, String originalProviderTransactionId) {
        return new PreparedOperation(Action.EXECUTE, operation, originalProviderTransactionId);
    }

    static PreparedOperation lookup(ProviderOperation operation) {
        return new PreparedOperation(Action.LOOKUP, operation, null);
    }

    static PreparedOperation skip() {
        return new PreparedOperation(Action.SKIP, null, null);
    }
}
