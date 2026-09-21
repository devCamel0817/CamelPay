package com.camelpay.infrastructure.pg;

// 가짜 PG의 장애 주입과 관찰 수단이다. 실제 대기나 무작위 실패 대신 호출 횟수로 상황을 재현한다.
// 공개 HTTP 엔드포인트로 노출하지 않는다.
public interface PaymentGatewaySimulator {
    // 해당 작업 키의 실행을 금액 효과 없이 확정 거절한다.
    void decline(String providerOperationKey, String declineCode);

    // 적용 전 타임아웃. 지정한 횟수만큼 금액 효과 없이 결과 불명을 반환하고, 그 다음 재전송에서 한 번 실행한다.
    void loseResponseBeforeApply(String providerOperationKey, int calls);

    // 적용 후 응답 유실. 금액을 적용하고 결과를 저장하지만 최초 응답만 결과 불명으로 돌려준다.
    void loseResponseAfterApply(String providerOperationKey);

    // 조회 지연. 지정한 횟수만큼 NOT_FOUND를 반환한 뒤 저장된 결과를 반환한다.
    void delayLookup(String providerOperationKey, int notFoundLookups);

    // 승인·취소 실행 호출 횟수. 재전송을 포함한다.
    long executionCalls();

    long lookupCalls();

    // 실제로 금액 효과가 발생한 횟수다. 중복 방지 검증에 사용한다.
    long appliedOperations();

    void reset();
}
