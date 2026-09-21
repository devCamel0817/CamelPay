# CamelPay

PG 응답이 유실되거나 같은 요청이 동시에 들어와도 **돈이 두 번 움직이거나 원장이 어긋나지 않는** 결제 코어를 목표로 하는 학습 프로젝트입니다. 결제·원장·대사·정산을 설계하고 단계별로 구현하며, 각 단계의 정확성은 실제 PostgreSQL에서 경쟁·장애 상황을 재현한 테스트로 확인합니다.

`Java 21` `Spring Boot 4.1` `Spring MVC` `JPA` `PostgreSQL 18` `Flyway` `Testcontainers`

> **현재 상태 (2026-09-22):** 주문·결제 생성부터 **멱등 승인 접수 → 실행 큐 → 결과·원장 원자적 확정 → UNKNOWN 조회 복구**까지 구현했습니다. 취소, 웹훅, 대사, 정산은 설계를 마쳤고 다음 구현 대상입니다. 아래 문서는 구현한 내용과 설계를 구분해 표시합니다.

## 풀려는 문제

| 문제 | 단순하게 만들면 생기는 사고 | CamelPay의 접근 |
|---|---|---|
| 중복 요청 | 네트워크 재전송이나 동시 요청마다 승인·취소가 한 번 더 실행됨 | 논리적 작업 하나를 한 행으로 저장하고 멱등키와 DB 유일 제약으로 재실행을 막음 |
| 결과 불명 | PG는 승인했는데 응답이 유실되어 실패로 처리하고 다시 승인함 | 타임아웃을 실패로 보지 않고 UNKNOWN으로 남긴 뒤 같은 작업을 조회·웹훅·대사로 확정 |
| 금액 근거 부족 | 결제 테이블의 숫자만 바꿔서 취소·정산 금액의 근거가 사라짐 | 결제 확정과 같은 로컬 트랜잭션에서 수정할 수 없는 복식 원장을 게시 |
| 정산 후 취소 | 과거 정산 명세를 고치거나 음수 지급이 생김 | 확정 명세는 그대로 두고 다음 정산에서 차감·이월 |

## 구현 현황

[도메인 설계](docs/domain-design.md)의 구현 순서를 따릅니다. 외부 호출이 있는 결제 흐름은 3단계의 멱등성과 복구까지 갖춰야 완료로 봅니다.

| 단계 | 범위 | 상태 |
|---|---|---|
| 1 | Order·Payment 생성, 불변식, DB 제약 | **완료** |
| 1 | PaymentTransaction, 가짜 PG 계약 | **완료** |
| 2 | **승인**과 같은 트랜잭션의 원장 게시 | **완료** |
| 2 | 취소·부분취소 | 다음 작업 |
| 3 | 멱등키, 실행 큐, UNKNOWN 복구, 동시성 검증 (승인 범위) | **완료** |
| 3 | 웹훅·inbox, 주문 결제 요약 projection | 설계 완료 |
| 4 | 거래·내부 원장 대사, 운영 재처리 | 설계 완료 |
| 5 | 지급 가능 전환, 정산 명세·예약, 모의 지급 | 설계 완료 |

## 현재 구현에서 검증한 것

통합 테스트는 Testcontainers로 띄운 PostgreSQL 18.6에서 실행합니다. DB 제약과 잠금을 H2나 Repository mock으로 대신 검증하지 않습니다. 제약 테스트는 예외 종류가 아니라 실제로 위반한 제약 이름까지 확인하므로, 다른 제약이 대신 막아 준 경우를 통과로 착각하지 않습니다.

| 상황 | 막지 않으면 | 막는 장치 | 테스트 |
|---|---|---|---|
| 같은 주문의 결제 생성 요청이 동시에 들어옴 | 주문 하나에 결제 두 건 | 주문 행 `FOR NO KEY UPDATE` 잠금, `payments.order_id` 유일 제약 | `concurrentCreationWaitsForOrderLockAndCommitsExactlyOnePayment` |
| 같은 주문으로 결제를 다시 생성 (최초 응답 유실 후 재요청 포함) | 중복 결제, 클라이언트가 기존 결제를 찾지 못함 | 기존 결제 확인 후 409와 기존 `paymentId` 반환 | `createsPaymentFromStoredOrderAndRejectsDuplicate` |
| 클라이언트가 결제 금액을 함께 보냄 | 결제 금액 변조 | 요청은 `orderId`만 허용하고 정의되지 않은 필드는 400, 금액은 서버의 주문에서 복사 | `doesNotAcceptClientSuppliedPaymentAmount` |
| 소수 금액이나 long 범위를 넘는 금액 | 반올림·오버플로 | 실수를 정수로 변환하지 않고 역직렬화 단계에서 400 | `rejectsFractionalAndOverflowingAmounts` |
| 앱을 거치지 않은 SQL로 결제 중복 삽입, 결제의 주문·판매자·금액 변경, 결제가 있는 주문의 금액 변경·삭제 | 주문과 결제의 계약 불일치 | `payments.order_id` 유일 제약, 복합 FK의 `ON UPDATE/DELETE RESTRICT` | `databaseRejectsDuplicateAndMismatchedOrderSnapshots` |
| 앱을 거치지 않은 SQL로 0원 주문, 승인액을 넘는 취소액, 금액과 맞지 않는 결제 상태 저장 | 불가능한 금액·상태가 저장됨 | 금액 CHECK, 상태·금액 조합 CHECK(`ck_payments_state`) | `databaseRejectsImpossibleAmountsAndPaymentStates` |
| 검증을 통과한 뒤 도메인 인자 오류나 예상하지 못한 제약 위반이 발생 | 버그가 400·409로 보이거나 내부 메시지가 노출됨 | 500 `INTERNAL_ERROR`로 응답하고 원인은 서버 로그에만 기록 | `ApiExceptionHandlerTests` |

- 통합 테스트: [OrderPaymentIntegrationTests](src/test/java/com/camelpay/OrderPaymentIntegrationTests.java)
- 오류 응답 테스트: [ApiExceptionHandlerTests](src/test/java/com/camelpay/infrastructure/web/ApiExceptionHandlerTests.java)
- 도메인 단위 테스트: [OrderTest](src/test/java/com/camelpay/order/domain/OrderTest.java), [PaymentTest](src/test/java/com/camelpay/payment/domain/PaymentTest.java)

### 결제 생성의 동시성 제어

결제 생성 시점에는 잠글 Payment 행이 아직 없으므로 생성하는 동안에만 Order 행을 잠급니다.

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

JPA의 `PESSIMISTIC_WRITE`는 Hibernate 7에서 PostgreSQL의 `FOR NO KEY UPDATE`로 실행됩니다. 테스트는 두 요청이 우연히 겹치기를 기대하지 않습니다. A가 잠금을 쥔 채 멈춘 동안 B의 DB 세션이 `pg_blocking_pids`로 확인되는 대기 상태인지 검사하므로, 잠금을 제거하면 타이밍과 관계없이 실패합니다.

잠금과 별도로 `payments.order_id` 유일 제약이 DB에서 중복 저장을 막습니다. 이후 승인·취소는 Payment 행을 잠그며, Payment 잠금 뒤에 Order를 잠그는 역순 경로는 만들지 않습니다. ([ADR-0006](docs/adr/0006-order-payment-creation-and-database.md))

### 주문 계약을 DB에서 고정

결제는 주문의 판매자·금액·통화를 복사합니다. 복사본이 원본과 같다는 것을 애플리케이션 코드에만 맡기지 않고 복합 FK로 강제합니다.

```sql
-- orders
CONSTRAINT uq_orders_payment_snapshot UNIQUE (id, merchant_id, order_amount, currency)

-- payments
CONSTRAINT fk_payments_order_snapshot
    FOREIGN KEY (order_id, merchant_id, requested_amount, currency)
    REFERENCES orders (id, merchant_id, order_amount, currency)
    ON UPDATE RESTRICT ON DELETE RESTRICT
```

상태와 금액의 조합도 `ck_payments_state` CHECK로 제한합니다. 예를 들어 READY는 승인·취소액이 0이어야 하고, CANCELED는 취소액이 승인액과 같아야 합니다. 전체 스키마는 [V1 마이그레이션](src/main/resources/db/migration/V1__create_orders_and_payments.sql)에 있습니다.

### 결제 작업과 가짜 PG에서 검증한 것

한 번의 논리적 승인·취소를 저장하는 `PaymentTransaction`과, 장애를 주입할 수 있는 가짜 PG입니다. 아래는 저장 모델과 제공자 계약에서 재현한 상황이며, 이를 사용하는 승인 흐름은 다음 절에 있습니다. ([ADR-0008](docs/adr/0008-payment-transaction-and-fake-gateway.md))

| 상황 | 막지 않으면 | 막는 장치 | 테스트 |
|---|---|---|---|
| 같은 결제에 두 작업이 동시에 접수됨 | 이중 승인, 잔액을 넘는 동시 취소 | `payment_id`별 비종단 작업 부분 유일 인덱스 | `concurrentActiveTransactionsCommitExactlyOne` |
| 결과 불명(UNKNOWN)인 작업이 있는데 새 작업을 접수 | 외부에서 이미 성공한 결제를 한 번 더 실행 | UNKNOWN을 활성 작업으로 유지, 확정 거절 후에만 새 작업 허용 | `allowsNewTransactionAfterFailureButNotWhileResultIsUnknown` |
| 앱을 거치지 않은 SQL로 확정된 작업의 금액·결과를 바꾸거나 삭제 | 금융 사실의 증거가 사라짐 | 삭제·계약 필드·종단 결과 변경 차단 트리거 | `databaseKeepsConfirmedTransactionsImmutable` |
| 잘못된 금액·종류·상태·결과 조합, 다른 Payment의 원승인 참조, 판매자 불일치 | 불가능한 작업이 저장됨 | 규칙별 CHECK, 복합 FK, 성공 승인·외부 거래 ID 유일 제약 | `databaseRejectsImpossibleTransactionRows`, `databaseRejectsForeignKeyAndDuplicateViolations` |
| PG가 승인한 뒤 응답이 유실됨 | 실패로 처리하고 다시 승인 | UNKNOWN으로 보존하고 같은 작업을 조회 결과로 확정 | `confirmsUnknownTransactionFromProviderLookup` |
| 같은 외부 키로 재전송, 동시 재전송 | 외부 금액 효과가 두 번 발생 | 제공자가 키별 결과를 저장하고 금액은 한 번만 적용 | `returnsStoredResultForRetransmissionOfSameKey`, `appliesSameKeyOnlyOnceUnderConcurrentRetransmission` |
| 서로 다른 취소 키가 동시에 잔액을 초과 요청 | 승인액보다 많이 환불 | 잔액 확인·금액 변경·결과 저장을 하나의 임계 구역에서 처리 | `doesNotExceedApprovedAmountUnderConcurrentCancelsWithDifferentKeys` |
| 같은 외부 키를 다른 금액·판매자·종류로 재사용 | 기존 거래가 다른 요청으로 덮어써짐 | 최초 요청 내용과 키를 묶고 충돌은 예외로 거절 | `rejectsSameKeyWithDifferentRequestAndKeepsStoredResult` |
| 적용 전 타임아웃과 조회 지연 | 실행되지 않은 작업을 실패로 확정 | 결과 불명과 NOT_FOUND를 실패와 구분 | `appliesOnceAfterTimeoutBeforeApply`, `returnsNotFoundUntilLookupDelayPasses` |
| 기존 V1 데이터가 있는 DB에 V2 적용 | 마이그레이션이 운영 DB에서만 실패 | 후속 마이그레이션 추가와 V1 데이터 보존 검증 | `appliesVersionTwoToDatabaseThatAlreadyHasVersionOneData` |

- 작업 통합 테스트: [PaymentTransactionIntegrationTests](src/test/java/com/camelpay/PaymentTransactionIntegrationTests.java)
- 가짜 PG 계약 테스트: [InMemoryPaymentGatewayTest](src/test/java/com/camelpay/infrastructure/pg/InMemoryPaymentGatewayTest.java)
- 작업 도메인 테스트: [PaymentTransactionTest](src/test/java/com/camelpay/payment/domain/PaymentTransactionTest.java)

작업 상태는 `PENDING → PROCESSING → SUCCEEDED | FAILED | UNKNOWN`이며, UNKNOWN은 실패가 아니라 **아직 모르는 상태**입니다. 확정된 결과는 같은 결과의 재적용만 허용하고 다른 결과로 덮어쓰면 거절합니다. 외부 키는 작업 ID에서 만든 `camelpay:{작업 UUID}`이며 형식과 유일성을 DB에서 함께 검증합니다. 전체 스키마는 [V2 마이그레이션](src/main/resources/db/migration/V2__create_payment_transactions.sql)에 있습니다.

가짜 PG는 성공·확정 거절·적용 전 타임아웃·적용 후 응답 유실·조회 지연을 **호출 횟수로** 재현합니다. 실제 대기나 무작위 실패를 쓰지 않으므로 테스트가 타이밍에 의존하지 않습니다. 기록은 메모리에 있어 인스턴스 수명 동안만 유지되며, 장애 주입은 별도 시뮬레이터 인터페이스로만 제공하고 HTTP 엔드포인트는 만들지 않습니다.

## 승인의 3단계 처리 (구현 완료)

PG 호출과 DB 커밋은 하나의 원자적 트랜잭션으로 묶을 수 없습니다. 그래서 요청 접수(T1), 외부 호출, 결과 확정(T2)을 분리합니다. **아래 흐름은 승인에 대해 구현했고 테스트로 검증했습니다.** 취소는 같은 구조를 재사용할 예정이며 아직 없습니다. ([ADR-0009](docs/adr/0009-approval-execution-and-minimal-ledger.md))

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

- 타임아웃과 응답 유실은 실패의 증거가 아닙니다. UNKNOWN인 동안 같은 결제의 후속 승인을 막고 **조회로만** 복구합니다.
- 무엇을 호출할지는 큐 단계가 아니라 **작업 상태**로 정합니다. `PROCESSING`은 이미 외부로 나갔을 수 있으므로 승인을 다시 보내지 않고 조회합니다.
- 결제 확정과 원장 게시는 같은 로컬 트랜잭션입니다. 원장 게시가 실패하면 승인 확정도 함께 롤백되고, 남은 작업은 lease 만료 후 조회로 복구합니다.
- 만료된 lease로 돌아온 응답은 반영하지 않습니다. 이미 끝난 작업에 같은 결과가 다시 오면 아무것도 바꾸지 않습니다.
- 같은 멱등키의 같은 요청은 기존 작업을 돌려주고(진행 중 202, 종단 200), 같은 키의 다른 요청은 409입니다.

### 금액과 원장 예시 (승인만 구현)

100,000원 승인 → 30,000원 부분취소 → 잔액 70,000원 취소:

| 단계 | Payment | 작업 | 원장 분개 | 상태 |
|---|---|---|---|---|
| 승인 성공 | APPROVED, 승인 100,000 / 취소 0 | APPROVAL 100,000 SUCCEEDED | 차변 PG_CLEARING 100,000 / 대변 MERCHANT_PENDING 100,000 | **구현** |
| 같은 멱등키로 재요청 | 변경 없음 | 기존 결과 반환 | 추가 없음 | **구현** |
| 부분취소 성공 | PARTIALLY_CANCELED, 취소 30,000 / 잔액 70,000 | CANCEL 30,000 SUCCEEDED | 차변 MERCHANT_PENDING 30,000 / 대변 PG_CLEARING 30,000 | 설계 |
| 잔액 취소 성공 | CANCELED, 취소 100,000 / 잔액 0 | CANCEL 70,000 SUCCEEDED | 차변 MERCHANT_PENDING 70,000 / 대변 PG_CLEARING 70,000 | 설계 |

주문 원금은 취소 후에도 100,000원입니다. 분개는 게시 후 수정·삭제하지 않으며, 정정이 필요하면 원분개를 참조하는 역분개를 추가합니다. 계정, 대사, 정산, 장애복구 규칙은 [도메인 설계](docs/domain-design.md)에 있습니다.

### 승인 흐름에서 검증한 것

작업자는 테스트에서 스케줄러를 끄고 **한 회씩 직접 실행**하며, 시간은 주입한 `Clock`으로 움직입니다. lease 만료와 재조회 간격을 `sleep` 없이 재현하므로 타이밍에 의존하지 않습니다.

| 상황 | 막지 않으면 | 막는 장치 | 테스트 |
|---|---|---|---|
| 정상 승인 | — | 작업·Payment·원장을 한 트랜잭션으로 확정 | `approvesPaymentAndPostsBalancedJournalInOneTransaction` |
| PG가 승인했는데 응답이 유실됨 | 실패로 처리하고 다시 승인 | UNKNOWN 유지 후 **조회로만** 확정. 승인 재호출 0회 | `recoversLostSuccessResponseThroughLookupWithoutResendingApproval` |
| 외부 성공 후 원장 게시가 실패 | 금액만 반영되고 원장이 비거나 그 반대 | 같은 로컬 트랜잭션 전체 롤백 → lease 만료 후 조회로 한 번만 확정 | `rollsBackWholeConfirmationWhenLedgerPostingFailsAndRecoversByLookup` |
| 확정 거절 | 실패한 승인이 금액·원장에 반영됨 | 작업만 FAILED, Payment READY, 분개 없음. 새 키로 재시도 가능 | `keepsPaymentReadyWhenProviderDeclines` |
| 제공자에 기록이 없음(NOT_FOUND) | 미실행을 실패로 확정 | UNKNOWN 유지, 후속 승인 차단, 지수 backoff 재조회 | `keepsUnknownWhenProviderHasNoRecordAndBlocksFurtherApprovals` |
| 만료된 lease의 늦은 응답, 종결된 작업에 중복 확정 | 분개·금액 이중 반영 | lease 토큰 확인과 종단 상태 검사 | `ignoresResponsesFromExpiredOrCompletedLease` |
| 같은 멱등키 동시 접수 | 작업·외부 호출 중복 | Payment 행 잠금 + 멱등 범위 유일 제약 | `acceptsSameKeyConcurrentlyAsOneOperation` |
| 같은 키를 다른 결제에 사용 | 다른 결제가 기존 작업 결과를 받음 | fingerprint 비교 후 409, 흔적 없이 롤백 | `rejectsSameKeyUsedForAnotherPayment` |
| 진행 중인데 다른 키로 승인 요청 | 이중 승인 | 활성 작업 검사 + 부분 유일 인덱스 | `rejectsNewKeyWhileAnotherOperationIsActive` |
| 불균형 분개, 중복 게시, 게시 후 수정·삭제, 커밋된 분개에 Entry 추가 | 원장이 재무 기준 역할을 못 함 | 커밋 시점 지연 검증 트리거, 소스 유일 제약, 불변성 트리거, `created_txid` 비교 | `LedgerIntegrationTests` |

- 승인 접수 테스트: [PaymentApprovalIntegrationTests](src/test/java/com/camelpay/PaymentApprovalIntegrationTests.java)
- 승인 흐름·복구 테스트: [PaymentApprovalFlowIntegrationTests](src/test/java/com/camelpay/PaymentApprovalFlowIntegrationTests.java)
- 원장 테스트: [LedgerIntegrationTests](src/test/java/com/camelpay/LedgerIntegrationTests.java)

### 운영 확인용 SQL

UNKNOWN이 오래 남으면 해당 결제의 후속 작업이 계속 막힙니다. 이번 범위에는 운영자가 수동으로 종결하는 기능이 없으므로 아래 조회로 상태를 드러냅니다.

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
left join ledger_journals j on j.source_id = t.id and j.posting_role = 'APPROVAL'
where t.status = 'SUCCEEDED' and t.type = 'APPROVAL' and j.id is null;
```

지표는 `/actuator/metrics`에서 `camelpay.operation.confirmation`(action·outcome 태그)과 `camelpay.operation.confirmation.failed`로 확인합니다.

## 설계 결정 (ADR)

ADR마다 검토한 대안과 trade-off를 함께 기록했습니다. 0001~0005는 전체 설계안이고, 0006~0009는 현재 구현에 적용한 결정입니다.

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

초기 MSA, Kafka, 분산 Saga, 전체 Event Sourcing은 의도적으로 도입하지 않았습니다. 결제 확정과 원장 게시에는 강한 일관성이 필요하므로 단일 PostgreSQL의 로컬 트랜잭션을 사용합니다. ([ADR-0001](docs/adr/0001-modular-monolith.md))

새 결정이 이전 결정을 바꾸면 기존 문서를 삭제하지 않고 Superseded와 후속 ADR 링크를 기록합니다.

## 실행 방법

Java 21과 실행 중인 Docker Desktop(Linux engine)이 필요합니다. 터미널의 JAVA_HOME과 IntelliJ의 Gradle JVM도 Java 21로 맞춥니다. macOS/Linux에서는 `.\gradlew.bat` 대신 `./gradlew`를 사용합니다.

### 로컬 실행

```powershell
docker compose up -d --wait postgres
.\gradlew.bat bootRun --args="--spring.profiles.active=local"
```

별도 DB 생성은 필요하지 않습니다. 컨테이너가 DB를 만들고, 애플리케이션 시작 때 Flyway가 테이블을 생성합니다. API는 `http://127.0.0.1:8080`에서 응답합니다.

### 테스트

```powershell
.\gradlew.bat test
```

Testcontainers가 PostgreSQL 18.6을 임의 포트의 별도 컨테이너로 실행합니다. 개발 DB를 켤 필요가 없고 개발 데이터를 사용하거나 지우지 않습니다. 최초 실행에는 Gradle 의존성과 Docker 이미지 다운로드가 필요할 수 있습니다.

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
- 스키마 변경은 `src/main/resources/db/migration`에 후속 마이그레이션을 추가합니다. JPA는 `ddl-auto=validate`로 매핑만 검사합니다.

</details>

### 브라우저 화면

서버 실행 후 **http://localhost:8080/** 에 접속합니다. Spring Boot가 정적 HTML/CSS/JavaScript로 제공하므로 Node.js나 별도 프론트 서버는 필요하지 않습니다.

1. 판매자·구매자·금액을 확인하고 **주문 생성**을 누릅니다.
2. 주문 ID가 자동으로 입력되면 **결제 생성**을 누르고 READY 상태와 금액을 확인합니다.
3. **결제 조회**로 DB에 저장된 상태를 다시 읽습니다. 주문·결제 ID를 직접 입력해 조회할 수도 있습니다.
4. **승인 요청**을 누르면 202로 접수되고, 화면이 2초 간격으로 작업을 조회해 `승인 완료`까지 따라갑니다. 확정되면 승인 금액이 갱신됩니다.
5. 같은 주문으로 결제를 다시 생성하면 409 오류가 표시됩니다.
6. **요청 · 응답 기록**을 펼치면 실제 HTTP 상태와 원문 JSON을 볼 수 있습니다. 기록은 최근 12건만 보관하며 새로고침하면 사라집니다.

멱등키는 결제별로 `sessionStorage`에 보관하므로, 응답이 유실되거나 새로고침한 뒤 다시 눌러도 **같은 작업**을 가리킵니다. 확정 거절(`FAILED`) 이후에만 버튼이 `새 승인 시도`로 바뀌며 이때 새 키를 발급합니다. 결과 불명(`UNKNOWN`) 상태에서는 승인 버튼이 잠기고, 오래 지속되면 운영 확인이 필요하다고 안내합니다. 자동 조회는 60초 후 멈추고 **작업 조회** 버튼으로 직접 확인할 수 있습니다.

금액은 JavaScript의 Number로 변환하지 않고 BigInt로 다뤄 long 정밀도를 유지합니다. POST 요청이 타임아웃되면 결과 미확인으로 안내하고 자동으로 재요청하지 않습니다.

## API

| API | 성공 | 오류 |
|---|---|---|
| `POST /api/orders` | 201 + Order + Location | 400 `INVALID_REQUEST` |
| `GET /api/orders/{id}` | 200 + Order | 400 `INVALID_REQUEST`, 404 `ORDER_NOT_FOUND` |
| `POST /api/payments` | 201 + READY Payment + Location | 400 `INVALID_REQUEST`, 404 `ORDER_NOT_FOUND`, 409 `PAYMENT_ALREADY_EXISTS` |
| `GET /api/payments/{id}` | 200 + Payment | 400 `INVALID_REQUEST`, 404 `PAYMENT_NOT_FOUND` |
| `POST /api/payments/{id}/approvals` | 202 + 작업 + Location (진행 중), 200 + 작업 (종단) | 400 `INVALID_REQUEST`, 404 `PAYMENT_NOT_FOUND`, 409 `IDEMPOTENCY_KEY_CONFLICT`·`PAYMENT_OPERATION_IN_PROGRESS`·`PAYMENT_ALREADY_APPROVED` |
| `GET /api/payment-transactions/{id}` | 200 + 작업 | 400 `INVALID_REQUEST`, 404 `PAYMENT_TRANSACTION_NOT_FOUND` |

- 주문 요청: `merchantId`(UUID), `buyerRef`(공백이 아닌 1~100자), `amount`(양의 정수). 통화는 서버에서 KRW로 고정합니다.
- 결제 요청: `orderId`만 받습니다. 금액·판매자 등 정의되지 않은 필드를 넣으면 400입니다.
- 결제 생성 시 `requestedAmount`는 주문 금액이며 `approvedAmount`, `canceledAmount`, `remainingAmount`는 모두 0입니다. 생성은 승인이 아닙니다.
- 같은 주문의 결제 재생성은 409입니다. 승인 API의 멱등키 계약과는 별개이며, 최초 응답이 유실되어 재요청해도 중복 결제를 만들지 않습니다. 409 응답의 `paymentId`로 기존 결제를 조회합니다.
- 승인 요청은 **본문이 비어 있고** `Idempotency-Key` 헤더가 필수입니다. 키는 `[A-Za-z0-9_-]` 1~100자이며 대소문자를 구분합니다. 금액·판매자는 저장된 결제에서 읽습니다.
- 승인 응답(작업)은 `id`, `paymentId`, `type`, `amount`, `currency`, `status`, `providerTransactionId`, `failureCode`, `requestedAt`, `confirmedAt`입니다. 내부 PG 키·lease·오류 상세는 노출하지 않습니다.
- 작업 상태는 `PENDING`·`PROCESSING`·`UNKNOWN`(진행 중, 202)과 `SUCCEEDED`·`FAILED`(종단, 200)입니다. **확정 거절도 정상 처리된 작업**이므로 200 + `status=FAILED` + `failureCode`로 표현합니다.
- 같은 키의 같은 요청은 새 작업을 만들지 않고 기존 작업을 돌려줍니다. 같은 판매자 범위에서 키를 다른 결제에 쓰면 409 `IDEMPOTENCY_KEY_CONFLICT`, 진행 중인 작업이 있으면 409 `PAYMENT_OPERATION_IN_PROGRESS`(기존 `transactionId` 포함), 이미 승인된 결제면 409 `PAYMENT_ALREADY_APPROVED`입니다.

### 오류 응답

모든 오류는 HTTP Problem Detail(RFC 9457) 형식이며 클라이언트가 분기에 사용하는 `code`를 포함합니다. `detail`은 사람이 읽는 설명이므로 분기에 사용하지 않습니다. ([ADR-0007](docs/adr/0007-failure-classification-and-error-response.md))

```json
{
  "status": 409,
  "title": "Conflict",
  "detail": "이미 결제가 생성된 주문입니다: <orderId>",
  "instance": "/api/payments",
  "code": "PAYMENT_ALREADY_EXISTS",
  "paymentId": "<기존 결제 ID>"
}
```

| code | HTTP | 의미 |
|---|---|---|
| `INVALID_REQUEST` | 400 | 필드 검증 실패, 읽을 수 없는 본문, 정의되지 않은 필드, 잘못된 UUID |
| `ORDER_NOT_FOUND`, `PAYMENT_NOT_FOUND`, `PAYMENT_TRANSACTION_NOT_FOUND` | 404 | 요청한 주문·결제·작업이 없음 |
| `PAYMENT_ALREADY_EXISTS` | 409 | 주문에 결제가 이미 있음. 기존 `paymentId` 포함 |
| `IDEMPOTENCY_KEY_CONFLICT` | 409 | 같은 멱등키를 다른 요청에 재사용함. 원래 `paymentId` 포함 |
| `PAYMENT_OPERATION_IN_PROGRESS` | 409 | 진행 중인 작업이 있음. 기존 `transactionId` 포함 |
| `PAYMENT_ALREADY_APPROVED` | 409 | 이미 승인된 결제. 재승인하지 않음 |
| `METHOD_NOT_ALLOWED`, `UNSUPPORTED_MEDIA_TYPE`, `NOT_FOUND` 등 | 405·415·404 등 | Spring MVC가 거절한 요청. code는 HTTP 상태 이름 |
| `INTERNAL_ERROR` | 500 | 처리되지 않은 오류. 내부 메시지는 응답하지 않고 서버 로그에 기록 |

<details>
<summary>PowerShell 호출 예시</summary>

서버가 실행 중인 상태에서 다른 PowerShell 터미널을 사용합니다.

```powershell
$orderBody = @{
    merchantId = '11111111-1111-1111-1111-111111111111'
    buyerRef = 'buyer-1'
    amount = 100000
} | ConvertTo-Json

$createdOrder = Invoke-RestMethod -Method Post -Uri 'http://127.0.0.1:8080/api/orders' -ContentType 'application/json' -Body $orderBody

$paymentBody = @{ orderId = $createdOrder.id } | ConvertTo-Json
$createdPayment = Invoke-RestMethod -Method Post -Uri 'http://127.0.0.1:8080/api/payments' -ContentType 'application/json' -Body $paymentBody

Invoke-RestMethod -Uri "http://127.0.0.1:8080/api/payments/$($createdPayment.id)"
```

</details>

## 알려진 제한

- 인증이 없는 로컬 학습용 API이며 `127.0.0.1`에 바인딩합니다. `merchantId`는 주문 생성용 입력값일 뿐 인증된 판매자 신원이 아닙니다. 외부에 공개하기 전에 인증과 판매자별 접근 제어가 필요합니다.
- 초기 범위는 KRW, 수수료 0, 가짜 PG와 모의 지급입니다. 실제 PG 연동, 다중 통화, 수수료·세금은 범위 밖입니다.
- 승인만 구현했습니다. 취소·부분취소, 웹훅, 주문 결제 요약 projection, 대사, 정산은 아직 없습니다.
- 가짜 PG는 메모리 구현이며 기록이 인스턴스 수명 동안만 유지됩니다. 재시작하면 조회로도 확인할 수 없어 해당 작업은 결과 불명으로 남습니다.
- **적용 전 타임아웃으로 결과 불명이 된 작업은 이번 범위에서 미해결로 남습니다.** 조회로 확인할 사실이 없기 때문이며, 새 작업을 만들거나 자동 재승인으로 우회하지 않습니다. 해당 결제의 후속 승인은 계속 막히고, 운영 SQL과 지표로 드러냅니다.
- 실행 작업자는 단일 인스턴스를 전제로 합니다. lease와 `SKIP LOCKED`로 중복 실행은 막지만 여러 인스턴스의 부하 분산은 검증하지 않았습니다.
- 스케줄러 자체의 주기 실행은 자동 테스트가 아니라 로컬 실행으로 확인했습니다. 테스트는 스케줄러를 끄고 작업자를 직접 호출합니다.

## 문서

- [도메인 설계](docs/domain-design.md): 상태와 불변식, 트랜잭션 경계, 분개 규칙, 대사·정산, 장애복구 표
