package com.camelpay.payment.application;

// 외부 호출 직전에 정한 행동이다. 저장된 작업으로 만든 ProviderOperation만 사용한다.
record PreparedOperation(Action action, ProviderOperation operation) {
    enum Action { EXECUTE, LOOKUP, SKIP }

    static PreparedOperation execute(ProviderOperation operation) {
        return new PreparedOperation(Action.EXECUTE, operation);
    }

    static PreparedOperation lookup(ProviderOperation operation) {
        return new PreparedOperation(Action.LOOKUP, operation);
    }

    static PreparedOperation skip() {
        return new PreparedOperation(Action.SKIP, null);
    }
}
