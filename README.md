# CamelPay

PG 응답이 유실되거나 같은 요청이 동시에 들어와도 **돈이 두 번 움직이거나 원장이 어긋나지 않는** 결제 코어를 목표로 하는 학습 프로젝트입니다. 결제·원장·대사·정산을 설계하고 단계별로 구현하며, 각 단계의 정확성은 실제 PostgreSQL에서 경쟁·장애 상황을 재현한 테스트로 확인합니다.

`Java 21` `Spring Boot 4.1` `Spring MVC` `JPA` `PostgreSQL 18` `Flyway` `Testcontainers`

> **현재 상태 (2026-12-02):** 주문·결제 생성부터 **멱등 승인·취소 접수 → 실행 큐 → 결과·원장 원자적 확정 → 결과 불명(UNKNOWN) 조회 복구와 같은 키 재전송**까지 구현했습니다. 웹훅, 대사, 정산은 설계를 마쳤고 다음 구현 대상입니다. 아래 문서는 구현한 내용과 설계를 구분해 표시합니다.

## 풀려는 문제

| 문제 | 단순하게 만들면 생기는 사고 | CamelPay의 접근 |
|---|---|---|
| 중복 요청 | 네트워크 재전송이나 동시 요청마다 승인·취소가 한 번 더 실행됨 | 논리적 작업 하나를 한 행으로 저장하고 멱등키와 DB 유일 제약으로 재실행을 막음 |
| 결과 불명 | PG는 승인했는데 응답이 유실되어 실패로 처리하고 다시 승인함 | 타임아웃을 실패로 보지 않고 UNKNOWN으로 남긴 뒤 같은 작업을 조회로 확정 |
| 금액 근거 부족 | 결제 테이블의 숫자만 바꿔서 취소·정산 금액의 근거가 사라짐 | 결제 확정과 같은 로컬 트랜잭션에서 수정할 수 없는 복식 원장을 게시 |
| 정산 후 취소 | 과거 정산 명세를 고치거나 음수 지급이 생김 | 확정 명세는 그대로 두고 다음 정산에서 차감·이월 |

## 구현 현황

[도메인 설계](docs/domain-design.md)의 구현 순서를 따릅니다. 외부 호출이 있는 결제 흐름은 멱등성과 복구까지 갖춰야 완료로 봅니다.

| 범위 | 상태 |
|---|---|
| 주문·결제 생성, 불변식, DB 제약 | **완료** |
| 결제 작업(PaymentTransaction) 모델과 가짜 PG 계약 | **완료** |
| 승인: 멱등 접수 → 실행 큐 → 결과·원장 확정 → UNKNOWN 조회 복구 | **완료** |
| 취소·부분취소: 같은 흐름 + 취소 분개, 결과 불명 작업의 같은 키 재전송 | **완료** |
| 웹훅·inbox, 주문 결제 요약 projection | 설계 완료 |
| 거래·내부 원장 대사, 운영 재처리 | 설계 완료 |
| 지급 가능 전환, 정산 명세·예약, 모의 지급 | 설계 완료 |

---

## 승인 한 건이 지나는 길

PG 호출과 DB 커밋은 하나의 원자적 트랜잭션으로 묶을 수 없습니다. 그래서 **요청 접수(T1) · 외부 호출 · 결과 확정(T2)** 을 분리하고, 그 사이를 내구성 있는 실행 큐로 잇습니다. ([ADR-0009](docs/adr/0009-approval-execution-and-minimal-ledger.md))

```mermaid
sequenceDiagram
    participant C as 클라이언트
    participant API as CamelPay API
    participant DB as PostgreSQL
    participant W as 실행 작업자
    participant PG as 가짜 PG

    C->>API: 승인 요청 + Idempotency-Key
    API->>DB: T1 Payment 잠금 → 멱등키 선점 → 활성 작업·상태 검사 → 작업 PENDING·실행 큐 저장
    API-->>C: 202 Accepted + 작업 조회 위치
    W->>DB: 실행 큐 선점 (FOR UPDATE SKIP LOCKED + lease)
    W->>DB: 작업 PENDING → PROCESSING (짧은 트랜잭션)
    W->>PG: 저장된 작업 키와 금액으로 호출 (DB 트랜잭션 밖)
    alt 성공
        W->>DB: T2 작업 SUCCEEDED, Payment 승인액·APPROVED, 원장 분개, 큐 종료를 한 트랜잭션으로 커밋
    else 확정 거절
        W->>DB: T2 작업 FAILED, 큐 종료. Payment는 READY, 원장 변경 없음
    else 타임아웃 또는 응답 유실
        W->>DB: 작업 UNKNOWN, 조회 일정만 저장 (활성 작업 유지)
        W->>PG: 같은 작업 키로 조회 (승인 재호출 없음)
        PG-->>W: 성공 / 확정 거절 / NOT_FOUND
        W->>DB: 같은 T2 경로로 확정하거나 UNKNOWN 유지
    end
```

### 어디서 죽어도 돈은 한 번만 움직인다

네 구간 중 어디서 프로세스가 멈춰도 다음 폴링이 이어받습니다. **핵심은 이미 외부로 나갔을 수 있는 작업에 승인을 다시 보내지 않는 것**입니다.

| 멈춘 지점 | 남는 상태 | 복구 방법 |
|---|---|---|
| T1 커밋 전 | 아무것도 없음 | 같은 키로 재요청하면 정상 접수 |
| T1 후, 외부 호출 전 | PENDING + 큐 EXECUTE | 아직 외부에 나가지 않았으므로 **다시 실행** |
| 외부 호출 중 | PROCESSING + lease | lease 만료 후 UNKNOWN으로 바꾸고 **조회** (재승인 안 함) |
| 외부 성공, T2 실패 | PROCESSING (내부는 전부 롤백) | 위와 같음. 조회 결과로 한 번만 확정 |
| T2 후 API 응답 유실 | 전부 확정됨 | 같은 키 재요청이 저장된 결과를 200으로 반환 |

### 중복을 막는 네 지점

서로 다른 종류의 중복을 각각 막습니다. 하나만으로는 부족합니다.

1. **클라이언트 재전송** — `(merchantId, operationType, idempotencyKey)` 유일 제약. 충돌하면 롤백한 뒤 **별도 트랜잭션**에서 기존 요청을 읽어 비교합니다(제약 위반 트랜잭션 안에서 계속 조회하지 않습니다).
2. **같은 결제 동시 접수** — Payment 행 잠금으로 직렬화하고, `payment_id`별 비종단 작업 부분 유일 인덱스가 DB에서 한 번 더 막습니다.
3. **작업자 중복 실행** — `FOR UPDATE SKIP LOCKED` **＋ 유효한 lease가 없는 행** 조건. SKIP LOCKED만으로는 이미 선점된(커밋된) 행을 거르지 못합니다. 확정 직전에 lease 토큰을 다시 확인해 늦게 돌아온 응답을 버립니다.
4. **외부 재전송** — 작업 ID에서 파생한 `camelpay:{작업 UUID}` 키. 같은 키면 제공자가 저장된 결과를 돌려줍니다.

무엇을 호출할지는 큐 단계가 아니라 **작업 상태**로 정합니다. `PROCESSING`은 이미 외부로 나갔을 수 있으므로 승인을 다시 보내지 않고 조회만 합니다.

### 금액과 원장

100,000원 승인 → 30,000원 부분취소 → 잔액 70,000원 취소:

| 단계 | Payment | 작업 | 원장 분개 | 상태 |
|---|---|---|---|---|
| 승인 성공 | APPROVED, 승인 100,000 / 취소 0 | APPROVAL 100,000 SUCCEEDED | 차변 PG_CLEARING 100,000 / 대변 MERCHANT_PENDING 100,000 | **구현** |
| 같은 멱등키로 재요청 | 변경 없음 | 기존 결과 반환 | 추가 없음 | **구현** |
| 부분취소 성공 | PARTIALLY_CANCELED, 취소 30,000 / 잔액 70,000 | CANCEL 30,000 SUCCEEDED | 차변 MERCHANT_PENDING 30,000 / 대변 PG_CLEARING 30,000 | **구현** |
| 잔액 취소 성공 | CANCELED, 취소 100,000 / 잔액 0 | CANCEL 70,000 SUCCEEDED | 차변 MERCHANT_PENDING 70,000 / 대변 PG_CLEARING 70,000 | **구현** |

원장 게시는 `MANDATORY`로 호출자의 확정 트랜잭션에 참여합니다. 분리하면 원장만 남거나 금액만 남는 불일치가 생깁니다. 주문 원금은 취소 후에도 100,000원이며, 분개는 게시 후 수정·삭제하지 않고 정정이 필요하면 역분개를 추가합니다. 계정 체계와 대사·정산 규칙은 [도메인 설계](docs/domain-design.md)에 있습니다.

---

## 검증

통합 테스트는 Testcontainers로 띄운 PostgreSQL 18.6에서 실행합니다. 검증 방식에 대한 규칙은 다음과 같습니다.

- **DB 제약과 잠금을 H2나 Repository mock으로 대신 검증하지 않습니다.**
- 제약 테스트는 예외 종류가 아니라 **실제로 위반한 제약 이름**까지 확인합니다. 다른 제약이 대신 막아 준 경우를 통과로 착각하지 않습니다.
- 동시성 테스트는 우연히 겹치기를 기대하지 않습니다. `pg_blocking_pids`로 **실제 대기 상태**를 확인하거나 barrier로 경쟁을 만듭니다.
- 시간은 주입한 `Clock`으로 움직입니다. 작업자는 스케줄러를 끄고 **한 회씩 직접 실행**하므로 lease 만료와 재조회 간격에 `sleep`이 없습니다.
- 커밋 시점 제약은 실제로 커밋해 확인합니다. 테스트의 자동 롤백으로 실패를 가리지 않습니다.

`.\gradlew.bat test` 기준 **12개 클래스 92개 테스트**가 실행됩니다. 푸시와 PR마다 GitHub Actions에서도 같은 테스트를 실행합니다.

### 승인과 장애 복구

| 상황 | 막지 않으면 | 막는 장치 | 테스트 |
|---|---|---|---|
| 정상 승인 | 금액과 원장이 따로 확정되어 어긋남 | 작업·Payment·원장을 한 트랜잭션으로 커밋 | `approvesPaymentAndPostsBalancedJournalInOneTransaction` |
| PG가 승인했는데 응답이 유실됨 | 실패로 처리하고 다시 승인 | UNKNOWN 유지 후 **조회로만** 확정. 승인 재호출 0회 | `recoversLostSuccessResponseThroughLookupWithoutResendingApproval` |
| 외부 성공 후 원장 게시가 실패 | 금액만 반영되고 원장이 비거나 그 반대 | 같은 로컬 트랜잭션 전체 롤백 → lease 만료 후 조회로 한 번만 확정 | `rollsBackWholeConfirmationWhenLedgerPostingFailsAndRecoversByLookup` |
| 확정 거절 | 실패한 승인이 금액·원장에 반영됨 | 작업만 FAILED, Payment READY, 분개 없음. 새 키로 재시도 가능 | `keepsPaymentReadyWhenProviderDeclines` |
| 제공자에 기록이 없음(NOT_FOUND) | 미실행을 실패로 확정 | UNKNOWN 유지, 후속 승인 차단, 지수 backoff 재조회 | `keepsUnknownWhenProviderHasNoRecordAndBlocksFurtherApprovals` |
| NOT_FOUND가 계속됨 | 결제가 영구히 막히거나, 새 키로 재승인해 이중 승인 | 연속 3회 NOT_FOUND + 제공자 키 보장 기간 안이면 **같은 작업 키로** 재전송 | `resendsApprovalWithSameKeyAfterRepeatedNotFound` |
| 만료된 lease의 늦은 응답, 종결된 작업에 중복 확정 | 분개·금액 이중 반영 | lease 토큰 확인과 종단 상태 검사 | `ignoresResponsesFromExpiredOrCompletedLease` |

> 원장 실패 주입은 `ALTER TABLE ... CHECK (false) NOT VALID`로 게시만 실패시켜 확인합니다. 외부는 이미 성공한 상태에서 내부만 롤백되고, 조회 복구까지 마친 뒤 **승인 호출 1회·분개 1건**으로 끝나는 것을 단언합니다.

### 취소와 같은 키 재전송

([ADR-0010](docs/adr/0010-cancel-execution-and-same-key-resend.md))

| 상황 | 막지 않으면 | 막는 장치 | 테스트 |
|---|---|---|---|
| 부분취소 후 잔액 전체취소 | 승인액 전체를 다시 취소하거나 분개가 어긋남 | 금액을 항상 명시. 작업·누계·취소 분개를 한 트랜잭션으로 확정 | `partiallyCancelsThenCancelsRemainingWithBalancedJournals` |
| 전액 취소 성공 후 응답을 잃고 같은 키로 재요청 | 잔액 0이라 '잔액 부족'으로 거절됨 | 키 충돌 판정이 잔액 검사보다 먼저 | `returnsStoredResultForSameKeyAndRejectsSameKeyWithDifferentAmount` |
| 서로 다른 키의 동시 취소 합계가 잔액 초과 | 승인액보다 많이 환불 | Payment 행 잠금 + 결제당 활성 작업 하나 | `acceptsOnlyOneOfConcurrentCancelsWithDifferentKeys` |
| 승인 전 취소, 잔액·승인액 초과 | 없는 돈을 환불 | 422 `PAYMENT_NOT_APPROVED`·`CANCEL_AMOUNT_EXCEEDS_REMAINING`, 흔적 없이 롤백 | `rejectsCancelBeforeApprovalBeyondRemainingAndMalformedRequests` |
| 취소 확정 거절 | 거절된 취소가 금액·원장에 반영됨 | 작업만 FAILED. 내부 검사를 통과한 취소의 거절은 불일치 신호로 로그 | `keepsPaymentUnchangedWhenProviderDeclinesCancel` |
| PG는 취소했는데 응답 유실 | 실패로 처리하고 다시 취소 | UNKNOWN 유지 후 조회로만 확정 | `recoversLostCancelResponseThroughLookupWithoutResending` |
| 적용 전 타임아웃으로 NOT_FOUND가 계속됨 | 환불이 무기한 멈춤 | 연속 3회 NOT_FOUND면 같은 키로 재전송. 금액 효과는 한 번 | `resendsCancelWithSameKeyAfterRepeatedNotFoundAndAppliesOnce` |
| 제공자의 키 보장 기간이 지남 | 재전송이 새 거래로 처리되어 이중 취소 | 재전송하지 않고 UNKNOWN 유지 | `doesNotResendAfterProviderIdempotencyWindowExpires` |
| 외부 취소 성공이 내부 잔액과 어긋남 | 예외 → 롤백 → 조회 → 예외가 끝없이 반복 | 확정하지 않고 `INVARIANT_VIOLATION`으로 격리, 재전송 대상에서 제외 | `isolatesProviderSuccessThatBreaksInternalBalance` |

### 멱등 접수

| 상황 | 막지 않으면 | 막는 장치 | 테스트 |
|---|---|---|---|
| 같은 멱등키 동시 접수 | 작업·외부 호출 중복 | Payment 행 잠금 + 멱등 범위 유일 제약 | `acceptsSameKeyConcurrentlyAsOneOperation` |
| API 응답을 잃고 같은 키로 재요청 | 새 작업이 하나 더 생김 | 기존 작업을 그대로 반환 | `returnsExistingTransactionForSameKeyAndRequest` |
| 같은 키를 다른 결제에 사용 | 다른 결제가 기존 작업 결과를 받음 | fingerprint 비교 후 409, 흔적 없이 롤백 | `rejectsSameKeyUsedForAnotherPayment` |
| 진행 중인데 다른 키로 승인 요청 | 이중 승인 | 활성 작업 검사 + 부분 유일 인덱스 | `rejectsNewKeyWhileAnotherOperationIsActive` |
| 멱등키 누락·형식 위반, 없는 결제·작업 조회 | 계약이 모호해짐 | 400 `INVALID_REQUEST`, 404 | `rejectsInvalidKeyAndMissingPayment` |

### 결제 작업 모델과 가짜 PG 계약

| 상황 | 막지 않으면 | 막는 장치 | 테스트 |
|---|---|---|---|
| 같은 결제에 두 작업이 동시에 접수됨 | 이중 승인, 잔액을 넘는 동시 취소 | `payment_id`별 비종단 작업 부분 유일 인덱스 | `concurrentActiveTransactionsCommitExactlyOne` |
| UNKNOWN인 작업이 있는데 새 작업을 접수 | 외부에서 이미 성공한 결제를 한 번 더 실행 | UNKNOWN을 활성 작업으로 유지, 확정 거절 후에만 새 작업 허용 | `allowsNewTransactionAfterFailureButNotWhileResultIsUnknown` |
| 지연 로딩한 원승인 프록시로 취소 생성 | 성공한 승인인데도 취소가 거절됨 | 도메인이 필드 직접 접근 대신 접근자를 사용 | `createsCancelFromLazyProxyOfSucceededApproval` |
| 같은 외부 키로 재전송, 동시 재전송 | 외부 금액 효과가 두 번 발생 | 제공자가 키별 결과를 저장하고 금액은 한 번만 적용 | `returnsStoredResultForRetransmissionOfSameKey`, `appliesSameKeyOnlyOnceUnderConcurrentRetransmission` |
| 서로 다른 취소 키가 동시에 잔액을 초과 요청 | 승인액보다 많이 환불 | 잔액 확인·금액 변경·결과 저장을 하나의 임계 구역에서 처리 | `doesNotExceedApprovedAmountUnderConcurrentCancelsWithDifferentKeys` |
| 같은 외부 키를 다른 금액·판매자·종류로 재사용 | 기존 거래가 다른 요청으로 덮어써짐 | 최초 요청 내용과 키를 묶고 충돌은 예외로 거절 | `rejectsSameKeyWithDifferentRequestAndKeepsStoredResult` |
| 적용 전 타임아웃과 조회 지연 | 실행되지 않은 작업을 실패로 확정 | 결과 불명과 NOT_FOUND를 실패와 구분 | `appliesOnceAfterTimeoutBeforeApply`, `returnsNotFoundUntilLookupDelayPasses` |

가짜 PG는 성공·확정 거절·적용 전 타임아웃·적용 후 응답 유실·조회 지연을 **호출 횟수로** 재현합니다. 실제 대기나 무작위 실패를 쓰지 않아 테스트가 타이밍에 의존하지 않습니다. 장애 주입은 별도 시뮬레이터 인터페이스로만 제공하고 HTTP 엔드포인트는 만들지 않습니다.

### 주문·결제 생성과 오류 응답

| 상황 | 막지 않으면 | 막는 장치 | 테스트 |
|---|---|---|---|
| 같은 주문의 결제 생성 요청이 동시에 들어옴 | 주문 하나에 결제 두 건 | 주문 행 `FOR NO KEY UPDATE` 잠금, `payments.order_id` 유일 제약 | `concurrentCreationWaitsForOrderLockAndCommitsExactlyOnePayment` |
| 같은 주문으로 결제를 다시 생성 | 중복 결제, 클라이언트가 기존 결제를 찾지 못함 | 409와 기존 `paymentId` 반환 | `createsPaymentFromStoredOrderAndRejectsDuplicate` |
| 클라이언트가 결제 금액을 함께 보냄 | 결제 금액 변조 | `orderId`만 허용하고 정의되지 않은 필드는 400, 금액은 서버의 주문에서 복사 | `doesNotAcceptClientSuppliedPaymentAmount` |
| 소수 금액이나 long 범위를 넘는 금액 | 반올림·오버플로 | 실수를 정수로 변환하지 않고 역직렬화 단계에서 400 | `rejectsFractionalAndOverflowingAmounts` |
| 검증을 통과한 뒤 도메인 인자 오류나 예상하지 못한 제약 위반 | 버그가 400·409로 보이거나 내부 메시지가 노출됨 | 500 `INTERNAL_ERROR`로 응답하고 원인은 서버 로그에만 기록 | `ApiExceptionHandlerTests` |

### 테스트 위치

| 파일 | 다루는 범위 |
|---|---|
| [PaymentApprovalFlowIntegrationTests](src/test/java/com/camelpay/PaymentApprovalFlowIntegrationTests.java) | 승인 실행·확정·장애 복구 |
| [PaymentCancelFlowIntegrationTests](src/test/java/com/camelpay/PaymentCancelFlowIntegrationTests.java) | 취소 접수·실행·확정, 같은 키 재전송 |
| [PaymentApprovalIntegrationTests](src/test/java/com/camelpay/PaymentApprovalIntegrationTests.java) | 멱등 접수 API와 충돌 계약 |
| [LedgerIntegrationTests](src/test/java/com/camelpay/LedgerIntegrationTests.java) | 원장 게시·균형·불변성 |
| [PaymentTransactionIntegrationTests](src/test/java/com/camelpay/PaymentTransactionIntegrationTests.java) | 작업 저장·DB 제약·마이그레이션 |
| [InMemoryPaymentGatewayTest](src/test/java/com/camelpay/infrastructure/pg/InMemoryPaymentGatewayTest.java) | 가짜 PG 멱등·장애 주입 계약 |
| [OrderPaymentIntegrationTests](src/test/java/com/camelpay/OrderPaymentIntegrationTests.java) | 주문·결제 생성 API와 동시성 |
| [ApiExceptionHandlerTests](src/test/java/com/camelpay/infrastructure/web/ApiExceptionHandlerTests.java) | 오류 응답 형식과 `code` |
| [PaymentTransactionTest](src/test/java/com/camelpay/payment/domain/PaymentTransactionTest.java), [PaymentTest](src/test/java/com/camelpay/payment/domain/PaymentTest.java), [OrderTest](src/test/java/com/camelpay/order/domain/OrderTest.java) | 도메인 상태 전이와 금액 불변식 |

---

## DB에서 지키는 불변식

애플리케이션 검증과 별개로, 앱을 거치지 않은 SQL도 막히도록 스키마에 불변식을 심었습니다. 스키마 변경은 모두 Flyway 후속 마이그레이션으로 관리하고 Hibernate는 `validate`만 수행합니다.

| 마이그레이션 | DB가 직접 막는 것 |
|---|---|
| [V1](src/main/resources/db/migration/V1__create_orders_and_payments.sql) | 주문 계약 스냅샷 불일치(복합 FK), 주문당 결제 중복, 상태와 금액의 불가능한 조합 |
| [V2](src/main/resources/db/migration/V2__create_payment_transactions.sql) | 결제별 비종단 작업 1건·성공 승인 1건(부분 유일 인덱스), 결과 필드 조합, 외부 키 파생 규칙, 확정된 작업의 수정·삭제 |
| [V3](src/main/resources/db/migration/V3__create_idempotency_and_outbox.sql) | 멱등 범위 중복, 작업당 실행 큐 1행 |
| [V4](src/main/resources/db/migration/V4__create_ledger.sql) | 분개 중복 게시, **커밋 시점** 불균형, 원장 수정·삭제, 이미 커밋된 분개에 Entry 추가 |

예를 들어 결제가 복사한 주문 계약은 애플리케이션 코드가 아니라 복합 FK가 강제합니다.

```sql
-- orders
CONSTRAINT uq_orders_payment_snapshot UNIQUE (id, merchant_id, order_amount, currency)

-- payments
CONSTRAINT fk_payments_order_snapshot
    FOREIGN KEY (order_id, merchant_id, requested_amount, currency)
    REFERENCES orders (id, merchant_id, order_amount, currency)
    ON UPDATE RESTRICT ON DELETE RESTRICT
```

원장의 균형(Entry 최소 두 개, 차변 합계 = 대변 합계)은 여러 행에 걸쳐 있어 일반 CHECK로 검사할 수 없습니다. 지연 검증 constraint trigger로 **커밋 시점에** 확인하며, bigint 오버플로를 피해 `numeric`으로 합산합니다. 분개와 Entry가 같은 트랜잭션에서 생성됐는지는 `pg_current_xact_id()`를 비교해 강제합니다.

이 제약들은 앱을 우회한 SQL을 직접 실행해 **위반한 제약 이름까지** 확인합니다(`databaseRejectsImpossibleTransactionRows`, `databaseRejectsForeignKeyAndDuplicateViolations`, `databaseKeepsConfirmedTransactionsImmutable`, `rejectsUnbalancedJournalAtCommit`, `rejectsChangesToPostedLedger`, `rejectsDuplicatePostingOfSameOperation`). 마이그레이션은 빈 DB와 **기존 데이터가 있는 DB** 양쪽에 적용해 봅니다(`appliesVersionTwoToDatabaseThatAlreadyHasVersionOneData`, `appliesLedgerAndOutboxMigrations`).

### 결제 생성의 동시성 제어

결제 생성 시점에는 잠글 Payment 행이 아직 없으므로 생성하는 동안에만 Order 행을 잠급니다. 승인·취소부터는 Payment 행을 잠그며, Payment를 잡은 뒤 Order를 잠그는 역순 경로는 만들지 않습니다.

```mermaid
sequenceDiagram
    participant A as 요청 A
    participant B as 요청 B
    participant DB as PostgreSQL
    A->>DB: 주문 행 SELECT ... FOR NO KEY UPDATE
    B->>DB: 주문 행 SELECT ... FOR NO KEY UPDATE (A의 커밋까지 대기)
    A->>DB: 결제 없음 확인, READY 결제 저장, 커밋
    DB-->>B: 잠금 획득
    B->>DB: 결제 존재 확인 (READ COMMITTED이므로 A의 커밋이 보임)
    B-->>B: 409 Conflict + 기존 paymentId
```

잠금 순서는 **Payment → PaymentTransaction → 실행 큐**로 고정했습니다. ([ADR-0006](docs/adr/0006-order-payment-creation-and-database.md))

---

## 설계 결정 (ADR)

ADR마다 검토한 대안과 trade-off를 함께 기록했습니다. 0001~0005는 전체 설계안이고, 0006~0010은 현재 구현에 적용한 결정입니다.

| ADR | 결정 | 상태 |
|---|---|---|
| [0001](docs/adr/0001-modular-monolith.md) | 단일 DB의 modular monolith와 선택적 비동기 처리 | Proposed |
| [0002](docs/adr/0002-payment-and-transaction.md) | 주문당 Payment 하나, 작업마다 PaymentTransaction | Proposed |
| [0003](docs/adr/0003-ledger.md) | 현재 상태 + 불변 복식 보조원장 | Proposed |
| [0004](docs/adr/0004-idempotency-and-recovery.md) | 내구성 있는 접수, UNKNOWN 복구, 결제별 직렬화 | Proposed |
| [0005](docs/adr/0005-reconciliation-and-settlement.md) | 대사 기반 지급 가능 전환과 원장 기반 정산 | Proposed |
| [0006](docs/adr/0006-order-payment-creation-and-database.md) | PostgreSQL 개발·테스트 환경과 Order·Payment 생성 계약 | Accepted |
| [0007](docs/adr/0007-failure-classification-and-error-response.md) | HTTP를 모르는 실패 분류와 `code`를 포함한 오류 응답 계약 | Accepted |
| [0008](docs/adr/0008-payment-transaction-and-fake-gateway.md) | 결제 작업 저장 모델, DB 불변성 방어, 가짜 PG 결과 계약 | Accepted |
| [0009](docs/adr/0009-approval-execution-and-minimal-ledger.md) | 멱등 승인 접수, 실행 큐와 lease, 공통 확정과 최소 원장 | Accepted |
| [0010](docs/adr/0010-cancel-execution-and-same-key-resend.md) | 금액 명시 취소, 취소 분개, 결과 불명 작업의 같은 키 재전송 | Accepted |

초기 MSA, Kafka, 분산 Saga, 전체 Event Sourcing은 의도적으로 도입하지 않았습니다. 결제 확정과 원장 게시에는 강한 일관성이 필요하므로 단일 PostgreSQL의 로컬 트랜잭션을 사용합니다. ([ADR-0001](docs/adr/0001-modular-monolith.md))

새 결정이 이전 결정을 바꾸면 기존 문서를 삭제하지 않고 Superseded와 후속 ADR 링크를 기록합니다.

---

## 실행 방법

Java 21과 실행 중인 Docker Desktop(Linux engine)이 필요합니다. 터미널의 JAVA_HOME과 IntelliJ의 Gradle JVM도 Java 21로 맞춥니다. macOS/Linux에서는 `.\gradlew.bat` 대신 `./gradlew`를 사용합니다.

### 로컬 실행

```powershell
docker compose up -d --wait postgres
.\gradlew.bat bootRun --args="--spring.profiles.active=local"
```

DB 접속 정보는 `local` 프로필에만 있으므로 **프로필 지정이 필수**입니다. 빠뜨리면 `Failed to configure a DataSource` 로 기동이 실패합니다. 별도 DB 생성은 필요하지 않습니다. 컨테이너가 DB를 만들고 애플리케이션 시작 때 Flyway가 테이블을 생성하며, API는 `http://127.0.0.1:8080`에서 응답합니다.

Docker만 켜 두고 DB 설정 없이 띄우려면 테스트 소스의 `TestCamelpayApplication`을 실행합니다. Testcontainers가 PostgreSQL을 함께 띄우지만 종료하면 데이터가 사라집니다.

### 테스트

```powershell
.\gradlew.bat test
```

Testcontainers가 PostgreSQL 18.6을 임의 포트의 별도 컨테이너로 실행합니다. 개발 DB를 켤 필요가 없고 개발 데이터를 사용하거나 지우지 않습니다.

<details>
<summary>개발 DB 접속 정보와 설정</summary>

| 항목 | 로컬 기본값 |
|---|---|
| PostgreSQL 이미지 | `postgres:18.6` |
| 호스트 / 포트 | `localhost:15432` |
| DB / 사용자 | `camelpay` / `camelpay` |
| 개발용 비밀번호 | `camelpay_local` |

- DBeaver나 IntelliJ의 PostgreSQL 연결에도 위 값을 사용합니다.
- 개발 데이터는 Compose의 `postgres_data` named volume에 보존합니다. `docker compose stop`으로 종료해도 데이터가 남습니다.
- PostgreSQL 18의 데이터 볼륨은 `/var/lib/postgresql`에 마운트합니다.
- 비밀번호는 `CAMELPAY_DB_PASSWORD` 환경변수로 바꿀 수 있습니다. 이미 초기화한 볼륨의 DB 비밀번호는 환경변수만 바꿔서는 변경되지 않습니다.
- 다른 DB를 사용하려면 `CAMELPAY_DB_URL`, `CAMELPAY_DB_USER`, `CAMELPAY_DB_PASSWORD`를 설정하고 local 프로필로 실행합니다.
- 실행 큐 작업자는 `camelpay.operation-execution.*`로 폴링 주기·lease 시간·배치 크기를 조정하고, `enabled=false`로 끌 수 있습니다.

</details>

### 브라우저 화면

서버 실행 후 **http://localhost:8080/** 에 접속합니다. 정적 HTML/CSS/JavaScript로 제공하므로 Node.js나 별도 프론트 서버는 필요하지 않습니다.

1. 판매자·구매자·금액을 확인하고 **주문 생성**을 누릅니다.
2. 주문 ID가 자동으로 입력되면 **결제 생성**을 누르고 READY 상태와 금액을 확인합니다.
3. **승인 요청**을 누르면 202로 접수되고, 화면이 2초 간격으로 작업을 조회해 `승인 완료`까지 따라갑니다. 확정되면 승인 금액이 갱신됩니다.
4. 같은 주문으로 결제를 다시 생성하면 409 오류가 표시됩니다.
5. **요청 · 응답 기록**을 펼치면 실제 HTTP 상태와 원문 JSON을 볼 수 있습니다. 최근 12건만 보관하며 새로고침하면 사라집니다.

멱등키는 결제별로 `sessionStorage`에 보관하므로 응답이 유실되거나 새로고침한 뒤 다시 눌러도 **같은 작업**을 가리킵니다. 확정 거절(`FAILED`) 이후에만 버튼이 `새 승인 시도`로 바뀌며 이때 새 키를 발급합니다. 결과 불명(`UNKNOWN`)에서는 승인 버튼이 잠기고, 오래 지속되면 운영 확인이 필요하다고 안내합니다. 자동 조회는 60초 후 멈추고 **작업 조회** 버튼으로 직접 확인할 수 있습니다.

금액은 JavaScript의 Number로 변환하지 않고 BigInt로 다뤄 long 정밀도를 유지합니다. POST 요청이 타임아웃되면 결과 미확인으로 안내하고 자동으로 재요청하지 않습니다.

---

## API

| API | 성공 | 오류 |
|---|---|---|
| `POST /api/orders` | 201 + Order + Location | 400 `INVALID_REQUEST` |
| `GET /api/orders/{id}` | 200 + Order | 400 `INVALID_REQUEST`, 404 `ORDER_NOT_FOUND` |
| `POST /api/payments` | 201 + READY Payment + Location | 400 `INVALID_REQUEST`, 404 `ORDER_NOT_FOUND`, 409 `PAYMENT_ALREADY_EXISTS` |
| `GET /api/payments/{id}` | 200 + Payment | 400 `INVALID_REQUEST`, 404 `PAYMENT_NOT_FOUND` |
| `POST /api/payments/{id}/approvals` | 202 + 작업 + Location (진행 중), 200 + 작업 (종단) | 400 `INVALID_REQUEST`, 404 `PAYMENT_NOT_FOUND`, 409 `IDEMPOTENCY_KEY_CONFLICT`·`PAYMENT_OPERATION_IN_PROGRESS`·`PAYMENT_ALREADY_APPROVED` |
| `POST /api/payments/{id}/cancels` | 202 + 작업 + Location (진행 중), 200 + 작업 (종단) | 400 `INVALID_REQUEST`, 404 `PAYMENT_NOT_FOUND`, 409 `IDEMPOTENCY_KEY_CONFLICT`·`PAYMENT_OPERATION_IN_PROGRESS`, 422 `PAYMENT_NOT_APPROVED`·`CANCEL_AMOUNT_EXCEEDS_REMAINING` |
| `GET /api/payment-transactions/{id}` | 200 + 작업 | 400 `INVALID_REQUEST`, 404 `PAYMENT_TRANSACTION_NOT_FOUND` |

**주문·결제 생성**

- 주문 요청은 `merchantId`(UUID), `buyerRef`(공백이 아닌 1~100자), `amount`(양의 정수)를 받고 통화는 서버에서 KRW로 고정합니다.
- 결제 요청은 `orderId`만 받습니다. 금액·판매자 등 정의되지 않은 필드를 넣으면 400입니다. 생성 직후 `approvedAmount`·`canceledAmount`·`remainingAmount`는 모두 0이며, **생성은 승인이 아닙니다.**
- 같은 주문의 결제 재생성은 409이고 응답의 `paymentId`로 기존 결제를 조회합니다. 승인 API의 멱등키 계약과는 별개입니다.

**승인**

- 본문은 비어 있고 `Idempotency-Key` 헤더가 필수입니다. 키는 `[A-Za-z0-9_-]` 1~100자이며 대소문자를 구분합니다. 금액·판매자는 저장된 결제에서 읽습니다.
- 작업 응답은 `id`, `paymentId`, `type`, `amount`, `currency`, `status`, `providerTransactionId`, `failureCode`, `requestedAt`, `confirmedAt`입니다. 내부 PG 키·lease·오류 상세는 노출하지 않습니다.
- 상태는 `PENDING`·`PROCESSING`·`UNKNOWN`(진행 중, 202)과 `SUCCEEDED`·`FAILED`(종단, 200)입니다. **확정 거절도 정상 처리된 작업**이므로 200 + `status=FAILED` + `failureCode`로 표현합니다.
- 같은 키의 같은 요청은 새 작업을 만들지 않고 기존 작업을 돌려줍니다. 키를 다른 결제에 쓰면 409 `IDEMPOTENCY_KEY_CONFLICT`, 진행 중이면 409 `PAYMENT_OPERATION_IN_PROGRESS`(기존 `transactionId` 포함), 이미 승인됐으면 409 `PAYMENT_ALREADY_APPROVED`입니다.

**취소**

- 본문은 `{"amount": 30000}`이고 `Idempotency-Key` 헤더가 필수입니다. 금액은 항상 명시합니다. **전체취소는 남은 잔액 전부를 금액으로 보내는 요청**입니다.
- 응답 규칙은 승인과 같습니다. 같은 키로 다른 금액을 보내면 409 `IDEMPOTENCY_KEY_CONFLICT`입니다.
- 잔액을 넘거나 잔액이 0이면 422 `CANCEL_AMOUNT_EXCEEDS_REMAINING`이며 응답의 `remainingAmount`로 바로 재시도할 수 있습니다. 결제당 진행 중 작업은 하나이므로 부분취소는 앞선 취소가 끝난 뒤에 접수됩니다.

### 오류 응답

모든 오류는 HTTP Problem Detail(RFC 9457) 형식이며 클라이언트가 분기에 사용하는 `code`를 포함합니다. `detail`은 사람이 읽는 설명이므로 분기에 사용하지 않습니다. ([ADR-0007](docs/adr/0007-failure-classification-and-error-response.md))

```json
{
  "status": 409,
  "title": "Conflict",
  "detail": "이미 진행 중인 결제 작업이 있습니다: <paymentId>",
  "instance": "/api/payments/<paymentId>/approvals",
  "code": "PAYMENT_OPERATION_IN_PROGRESS",
  "transactionId": "<진행 중인 작업 ID>"
}
```

| code | HTTP | 의미 |
|---|---|---|
| `INVALID_REQUEST` | 400 | 필드 검증 실패, 읽을 수 없는 본문, 정의되지 않은 필드, 잘못된 UUID, 멱등키 형식 위반 |
| `ORDER_NOT_FOUND`, `PAYMENT_NOT_FOUND`, `PAYMENT_TRANSACTION_NOT_FOUND` | 404 | 요청한 주문·결제·작업이 없음 |
| `PAYMENT_ALREADY_EXISTS` | 409 | 주문에 결제가 이미 있음. 기존 `paymentId` 포함 |
| `IDEMPOTENCY_KEY_CONFLICT` | 409 | 같은 멱등키를 다른 요청에 재사용함. 원래 `paymentId` 포함 |
| `PAYMENT_OPERATION_IN_PROGRESS` | 409 | 진행 중인 작업이 있음. 기존 `transactionId` 포함 |
| `PAYMENT_ALREADY_APPROVED` | 409 | 이미 승인된 결제. 재승인하지 않음 |
| `PAYMENT_NOT_APPROVED` | 422 | 성공한 승인이 없는 결제의 취소 |
| `CANCEL_AMOUNT_EXCEEDS_REMAINING` | 422 | 취소 금액이 잔액을 넘음. 현재 `remainingAmount` 포함 |
| `METHOD_NOT_ALLOWED`, `UNSUPPORTED_MEDIA_TYPE`, `NOT_FOUND` 등 | 405·415·404 등 | Spring MVC가 거절한 요청. code는 HTTP 상태 이름 |
| `INTERNAL_ERROR` | 500 | 처리되지 않은 오류. 내부 메시지는 응답하지 않고 서버 로그에 기록 |

<details>
<summary>PowerShell 호출 예시 (주문 → 결제 → 승인)</summary>

서버가 실행 중인 상태에서 다른 PowerShell 터미널을 사용합니다.

```powershell
$base = 'http://127.0.0.1:8080'

$order = Invoke-RestMethod -Method Post -Uri "$base/api/orders" -ContentType 'application/json' -Body (@{
    merchantId = '11111111-1111-1111-1111-111111111111'
    buyerRef   = 'buyer-1'
    amount     = 100000
} | ConvertTo-Json)

$payment = Invoke-RestMethod -Method Post -Uri "$base/api/payments" -ContentType 'application/json' -Body (@{ orderId = $order.id } | ConvertTo-Json)

# 같은 키로 다시 보내도 새 작업을 만들지 않는다.
$key = [guid]::NewGuid().ToString()
$accepted = Invoke-WebRequest -Method Post -Uri "$base/api/payments/$($payment.id)/approvals" -Headers @{ 'Idempotency-Key' = $key } -UseBasicParsing
$transaction = $accepted.Content | ConvertFrom-Json

Start-Sleep -Seconds 2
Invoke-RestMethod -Uri "$base/api/payment-transactions/$($transaction.id)"
Invoke-RestMethod -Uri "$base/api/payments/$($payment.id)"
```

</details>

---

## 운영 확인

결과 불명이 오래 남으면 해당 결제의 후속 작업이 계속 막힙니다. 수동으로 종결하는 기능은 아직 없으므로 아래 조회와 지표로 상태를 드러냅니다.

```sql
-- 결과 불명 작업과 경과 시간
select t.id, t.payment_id, t.amount, now() - t.requested_at as age, o.stage, o.attempt_count, o.last_error_kind
from payment_transactions t
join payment_operation_outbox o on o.transaction_id = t.id
where t.status = 'UNKNOWN'
order by t.requested_at;

-- 만료된 lease를 쥔 채 남아 있는 작업
select transaction_id, stage, attempt_count, lease_expires_at
from payment_operation_outbox
where stage <> 'DONE' and lease_expires_at is not null and lease_expires_at <= now();

-- 성공 작업과 분개 수가 맞는지 (결과가 비어 있어야 정상)
select t.id from payment_transactions t
left join ledger_journals j on j.source_id = t.id and j.posting_role = t.type
where t.status = 'SUCCEEDED' and j.id is null;

-- 재전송 보장 기간이 지나도록 결과 불명인 작업 (운영 확인 필요)
select t.id, t.type, t.payment_id, o.consecutive_not_found_lookups, o.last_error_kind
from payment_transactions t
join payment_operation_outbox o on o.transaction_id = t.id
where t.status = 'UNKNOWN' and t.requested_at < now() - interval '24 hours';
```

지표는 `/actuator/metrics`에서 확인합니다.

| 지표 | 의미 |
|---|---|
| `camelpay.operation.confirmation` | 확정 시도 결과. `type`(APPROVAL/CANCEL), `action`(EXECUTE/LOOKUP), `outcome`(APPROVED/CANCELED/DECLINED/UNRESOLVED/STALE_LEASE/MISMATCHED/INVARIANT_VIOLATION) 태그 |
| `camelpay.operation.confirmation.failed` | 확정 트랜잭션이 롤백된 횟수 |

`UNRESOLVED`가 계속 쌓이면 복구가 막힌 것이고, `MISMATCHED`는 외부 결과가 저장된 요청과 다르다는 뜻이므로 즉시 확인이 필요합니다. `INVARIANT_VIOLATION`은 외부 성공이 내부 잔액과 어긋났다는 뜻이고, `type=CANCEL·outcome=DECLINED`는 내부 검사를 통과한 취소가 거절된 것이므로 둘 다 대사 대상입니다.

---

## 알려진 제한

- 인증이 없는 로컬 학습용 API이며 `127.0.0.1`에 바인딩합니다. `merchantId`는 입력값일 뿐 인증된 판매자 신원이 아닙니다. 외부에 공개하기 전에 인증과 판매자별 접근 제어가 필요합니다.
- 초기 범위는 KRW, 수수료 0, 가짜 PG와 모의 지급입니다. 실제 PG 연동, 다중 통화, 수수료·세금은 범위 밖입니다.
- **승인과 취소·부분취소를 구현했습니다.** 웹훅, 주문 결제 요약 projection, 대사, 정산은 아직 없습니다. 지급 가능 전환이 없으므로 취소는 항상 MERCHANT_PENDING에서 차감합니다.
- 잔액 전체취소 모드(`ALL_REMAINING`)는 제공하지 않습니다. 클라이언트가 잔액을 금액으로 보냅니다. ([ADR-0010](docs/adr/0010-cancel-execution-and-same-key-resend.md))
- 가짜 PG는 메모리 구현이라 기록이 인스턴스 수명 동안만 유지됩니다. 재시작하면 조회로도 확인할 수 없어 해당 작업은 결과 불명으로 남습니다.
- **적용 전 타임아웃으로 결과 불명이 된 작업은 제공자의 키 보장 기간(가짜 PG 24시간) 안에서만 같은 키로 재전송해 종결합니다.** 기간이 지났거나 결과 불일치·내부 불변식 위반으로 격리된 작업은 미해결로 남고, 해당 결제의 후속 작업이 계속 막힙니다. 수동 종결 기능은 아직 없으며 위 운영 SQL과 지표로 드러냅니다.
- 실행 작업자는 단일 인스턴스를 전제로 합니다. lease와 `SKIP LOCKED`로 중복 실행은 막지만 여러 인스턴스의 부하 분산은 검증하지 않았습니다.
- 스케줄러의 주기 실행 자체는 자동 테스트가 아니라 로컬 실행으로 확인했습니다. 테스트는 스케줄러를 끄고 작업자를 직접 호출합니다.

## 문서

- [도메인 설계](docs/domain-design.md): 상태와 불변식, 트랜잭션 경계, 분개 규칙, 대사·정산, 장애복구 표
- [ADR 목록](#설계-결정-adr): 결정마다 검토한 대안과 trade-off
