package com.camelpay.payment.domain;

// 작업 실행 큐의 단계다. EXECUTE는 아직 외부에 보내지 않았거나 재실행이 안전한 상태,
// LOOKUP은 외부 결과를 조회해 확정해야 하는 상태다.
public enum OutboxStage {
    EXECUTE, LOOKUP, DONE
}
