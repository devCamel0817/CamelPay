package com.camelpay.payment.application;

// 확정 시도의 결과다. 작업 상태와 달리 이번 시도에서 무엇을 했는지를 나타내며 지표와 로그에 사용한다.
public enum OperationConfirmation {
    // 승인 성공을 확정하고 Payment와 원장을 갱신했다.
    APPROVED,
    // 취소 성공을 확정하고 Payment 취소 누계와 원장을 갱신했다.
    CANCELED,
    // 제공자가 실행하지 않았음이 확정되어 작업만 종결했다.
    DECLINED,
    // 결과를 모른다. 활성 작업으로 남기고 조회 일정만 잡았다.
    UNRESOLVED,
    // 이미 종결된 작업에 같은 결과가 다시 도착했다. 아무것도 바꾸지 않았다.
    ALREADY_CONFIRMED,
    // 만료된 lease로 돌아온 응답이다. 다른 작업자가 진행 중일 수 있어 반영하지 않았다.
    STALE_LEASE,
    // 외부 결과가 저장된 요청과 맞지 않는다. 확정하지 않고 결과 불명으로 유지한다.
    MISMATCHED,
    // 외부는 성공했는데 내부 불변식(취소 잔액)과 맞지 않는다. 확정하지 않고 운영 확인으로 격리했다.
    INVARIANT_VIOLATION
}
