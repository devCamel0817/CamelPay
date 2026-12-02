# CamelPay 도메인 모델과 시스템 경계

- 작성일: 2026-09-15
- 상태: 전체 목표 설계. 2026-09-16에 Order·READY Payment 생성·조회와 Flyway V1을, 2026-09-22에 PaymentTransaction 저장 모델(V2), 가짜 PG 계약, 그리고 **승인 유스케이스 전체**(멱등 접수·실행 큐·결과와 원장의 원자적 확정·UNKNOWN 조회 복구, V3·V4)를 구현했다. 2026-12-02에 **취소·부분취소**와 결과 불명 작업의 같은 키 재전송(V5)을 구현했다([ADR-0010](adr/0010-cancel-execution-and-same-key-resend.md)). 웹훅, 대사, 정산은 아직 미구현이다.
- 목적: 서비스 운영자 관점에서 결제·원장·대사·정산의 일관성과 장애복구를 학습한다.
- KREAM Pay의 공개되지 않은 내부 구조를 가정하지 않는다. 아래는 CamelPay 자체 설계다.

## 1. 범위와 용어

### 초기 범위

- Java 21, Spring Boot, JPA, PostgreSQL, Flyway, Testcontainers 기반 modular monolith.
- 하나의 배포 단위와 하나의 PostgreSQL. 결제 제공자는 장애를 주입할 수 있는 가짜 PG부터 시작한다.
- KRW 정수 금액, 주문당 판매자 하나, 주문당 결제 하나, 결제당 성공 승인 최대 하나.
- 승인 거절 후 같은 Payment에서 새로운 승인 작업을 시도할 수 있다. 성공 승인 이후 재승인은 금지한다.
- 부분취소를 여러 번 할 수 있다. 전액 취소 후 재구매는 새 Order와 Payment다.
- 초기의 ‘승인’은 **PG가 결제 확정을 성공으로 통지해 PG 정산채권이 발생한 시점**이다. 카드 한도 예약만 하는 authorization과 후속 capture를 따로 구현하지 않는다.
- ‘취소 성공’은 PG가 취소 거래를 확정했다는 의미다. 구매자 계좌에 실제 환불금이 도착했다는 의미와 구분한다.
- ‘정산’은 판매자에게 지급할 금액을 확정하는 일이고, ‘지급’은 실제 송금을 실행하는 별도 작업이다. 초기 지급 역시 모의 지급 제공자를 사용한다.
- 플랫폼 수수료와 PG 수수료는 0으로 고정한다. 따라서 아래 금액 예제는 총액 기준이다. 실제 PG 정산자료에 적용하기 전에 수수료·세금 계정을 추가해야 한다.

### 후속 범위

복수 판매자 주문, 여러 결제수단의 합산, 포인트·쿠폰, 승인/매입 분리, 가상계좌, 차지백, 다중 통화, 실제 은행 지급, 수수료·세금, 금융 규제 회계는 초기 범위 밖이다. 이를 위한 범용 플러그인 체계나 초기 MSA는 만들지 않는다.

## 2. 시스템 경계

```mermaid
flowchart LR
    U[클라이언트 / 운영자] --> A[애플리케이션 유스케이스]
    subgraph CamelPay[Modular Monolith / 단일 PostgreSQL]
        A --> O[order]
        A --> P[payment]
        P --> L[ledger]
        R[reconciliation] --> P
        R --> S[settlement]
        S --> L
        O --> E[지급 가능 조건 제공]
        E --> S
        W[복구 작업 / outbox·inbox] --> P
        W --> R
        W --> S
    end
    P --> G[가짜 PG / 향후 PG Adapter]
    R --> G
    S --> B[모의 지급 제공자]
```

| 모듈 | 소유 데이터와 책임 | 경계 규칙 |
|---|---|---|
| order | Order, 구매·이행 상태, 판매자, 주문 금액 | 결제 가능 여부와 구매확정 조건을 제공한다. PG를 호출하지 않는다. |
| payment | Payment, PaymentTransaction, IdempotencyRecord, PG 호출 이력 | 승인·취소 한도와 처리 상태를 통제한다. 원장 모듈의 게시 기능을 호출한다. |
| ledger | LedgerJournal, LedgerEntry, 계정 | 확정된 경제적 사실을 복식 분개로 기록한다. PG나 주문 상태를 직접 변경하지 않는다. |
| reconciliation | 대사 실행, 외부 자료, 차이와 해결 이력 | 외부·내부 거래를 비교한다. 복구는 Payment의 공개 유스케이스를 통한다. |
| settlement | 지급 가능 전환, SettlementBatch/Item, Payout | 원장과 지급 가능 조건으로 금액을 확정하고 지급한다. Payment의 취소 합계를 수정하지 않는다. |
| infrastructure | PG/지급 Adapter, outbox/inbox 전달, 스케줄러 | 기술적 전달·재시도 수단이다. 결제 성공 여부를 독자적으로 결정하지 않는다. |

- 패키지를 기능별로 나누고 각 모듈 내부에 필요한 application/domain/infrastructure만 둔다.
- 다른 모듈의 Repository와 JPA Entity를 직접 사용하지 않는다. 공개 유스케이스에 ID와 값 객체를 넘긴다.
- 모듈 사이 참조는 ID로 표현한다. 같은 DB의 FK는 사용할 수 있지만 양방향 JPA 객체 그래프나 cascade는 만들지 않는다.
- 결제 확정과 원장 게시에는 동일 DB 트랜잭션을 사용한다. 모듈 경계가 DB 트랜잭션 경계를 강제하지 않는다.
- 주문 표시 갱신, 대사, 정산 후속 작업은 outbox를 사용한다. 단순 메모리 이벤트만으로 필수 처리를 보장하지 않는다.
- 외부 I/O가 있는 PG·지급 경계에만 필요한 인터페이스를 둔다. 모든 클래스의 인터페이스, 범용 결제 엔진, Kafka, 분산 Saga는 초기 도입하지 않는다.

## 3. 핵심 도메인 네 가지

| 도메인 | 답하는 질문 | 주요 필드 | 변경 방식 |
|---|---|---|---|
| Order | 무엇을 누구에게 얼마에 구매했는가? | id, merchantId, buyerRef, orderAmount, currency, fulfillmentStatus, paymentSummary | 주문 이행과 표시 상태를 변경한다. 결제 시작 후 계약 금액은 고정한다. |
| Payment | 이 주문의 결제가 현재 얼마 승인·취소되었는가? | id, orderId, merchantId, requestedAmount, approvedAmount, canceledAmount, status, activeTransactionId, providerPaymentId, version | 확정 성공 시 금액·상태를 갱신하는 결제 aggregate root다. |
| PaymentTransaction | 한 번의 논리적 승인 또는 취소 작업이 어떻게 끝났는가? | id, paymentId, type, amount, status, originalApprovalId, providerOperationKey, providerTransactionId, requestedAt, confirmedAt | 실행 중 상태는 변경 가능하다. 성공/확정 실패 이후 금액·종류·결과를 덮어쓰지 않는다. |
| LedgerEntry | 어느 계정에 어떤 확정 금액이 기록되었는가? | id, journalId, accountId, side, amount, currency, merchantId, paymentId | 게시 후 추가만 허용한다. 오류 정정은 연결된 새 역분개와 정정 분개다. |

### Order

- 상품, 배송, 구매확정, 주문 취소 요청의 비즈니스 소유자다. 초기에는 이행 상태와 총액만 최소 모델링한다.
- 결제 금액을 클라이언트 입력으로 신뢰하지 않는다. Payment 생성 때 Order의 확정 금액·통화·판매자를 복사하고 이후 불변으로 둔다.
- `paymentSummary`는 화면용 projection이다. 결제 상태의 기준은 Payment다.
- 주문 취소 요청은 결제 취소 요청을 일으킬 수 있지만, PG 취소 성공과 주문 이행 취소 성공은 서로 다른 사실이다.
- 임의 금액 부분취소만으로 어떤 상품이 반품되었는지 판단하지 않는다. 주문 총액 100,000원은 30,000원 부분취소 후에도 100,000원이다.
- 결제 진행 중 주문 종료 요청은 우선 요청 상태로 남긴다. 늦게 승인이 확인되면 승인 사실을 기록한 뒤 별도 취소 작업을 만든다. 주문을 닫았다는 이유로 외부 성공을 버리지 않는다.

### Payment

- 현재 금액을 빠르게 조회하고 불변식을 검사하기 위한 운영상 기준이다.
- 실패·미확정 금액을 approvedAmount/canceledAmount에 포함하지 않는다.
- 성공 승인 여부와 누적 취소액으로 현재 상태가 결정된다. 처리 중 여부는 activeTransactionId로 별도로 표현한다.
- `remainingAmount = approvedAmount - canceledAmount`는 저장하지 않고 계산한다.
- `cancelableAmount`는 처리 중 작업이 없을 때 remainingAmount다. 활성 작업이 있으면 새 승인·취소 요청 자체를 거절한다.
- 과거 상태와 승인·취소 작업의 원문 이력을 대신하지 않는다.

### PaymentTransaction

- `type = APPROVAL | CANCEL`. 부분취소와 전액취소는 별도 엔티티가 아니라 CANCEL 금액의 차이다.
- 한 행은 **논리적 작업 하나**다. 네트워크 재전송마다 새 PaymentTransaction을 만들지 않는다.
- 같은 작업의 전송·조회 시도는 작은 append-only 호출 이력에 기록한다. 시도 번호, 시각, 결과 분류, 외부 상관 ID를 남긴다.
- 확정 거절 후 사용자가 다시 승인하면 새 작업/새 멱등키다. 같은 키의 재호출은 기존 작업 결과다.
- 취소는 성공 APPROVAL의 ID를 originalApprovalId로 참조한다. 모든 부분취소는 같은 원승인을 참조한다.
- PG 제공자·상점 계정과 외부 거래 ID 조합으로 외부 거래를 구별한다.

### LedgerEntry와 LedgerJournal

- PaymentTransaction은 외부 결제 작업을 기록한다. LedgerEntry는 자산·의무의 변화를 기록한다.
- 한 성공 PaymentTransaction은 하나의 PAYMENT journal과 그 안의 최소 두 Entry를 만든다.
- 거절·타임아웃·진행 중 작업에는 결제 성공 분개를 만들지 않는다.
- LedgerJournal은 균형 검증과 원자적 게시의 최소 단위다. Entry 하나를 독립적으로 게시하지 않는다.
- 정산 가능 전환, PG 입금, 판매자 지급도 원장을 만들지만 PaymentTransaction을 만들지는 않는다. 각자 자신의 업무 소스 ID를 갖는다.
- 재무 집계의 기준은 원장이다. 운영 상태는 Payment, 개별 결제 작업의 증거는 PaymentTransaction, 외부 사실은 PG 조회/자료로 각각 검증한다.

### 관계

```mermaid
erDiagram
    ORDER ||--o| PAYMENT : has
    PAYMENT ||--o{ PAYMENT_TRANSACTION : records
    PAYMENT_TRANSACTION ||--o| LEDGER_JOURNAL : posts_payment_journal
    LEDGER_JOURNAL ||--|{ LEDGER_ENTRY : contains
    LEDGER_ACCOUNT ||--o{ LEDGER_ENTRY : receives
```

LedgerJournal에는 PaymentTransaction 외의 sourceType/sourceId도 있다. 위 관계는 PAYMENT journal에 한정한다. 성공 작업은 journal 하나, 미확정·실패 작업은 0개다. 실제 분개 Entry는 항상 두 개 이상이다.

## 4. 상태와 불변식

### Payment 상태

| 상태 | 의미 |
|---|---|
| READY | 아직 성공 승인이 없다. 승인 거절 이후에도 이 상태를 유지한다. |
| APPROVED | 승인 성공, 누적 취소액 0 |
| PARTIALLY_CANCELED | 0 < 누적 취소액 < 승인액 |
| CANCELED | 누적 취소액 = 승인액, 추가 승인·취소 불가 |

`READY + APPROVAL/UNKNOWN`, `APPROVED + CANCEL/PROCESSING`처럼 확정 상태와 진행 작업을 함께 반환한다. 취소 타임아웃을 Payment.FAILED로 표현하지 않는다.

### PaymentTransaction 상태

- `PENDING → PROCESSING → SUCCEEDED | FAILED | UNKNOWN`
- `UNKNOWN → SUCCEEDED | FAILED`: 신뢰할 수 있는 외부 증거로 확정한다.
- `UNKNOWN → PROCESSING`: 제공자가 같은 작업 키의 멱등 재전송을 보장할 때만 허용한다.
- PROCESSING 상태에서 프로세스가 죽으면 복구 작업이 UNKNOWN으로 다룬다. PENDING도 이미 외부 호출되었을 가능성이 생긴 상태라면 무조건 새 거래로 보내지 않는다.
- FAILED는 PG가 실행하지 않았음/거절했음이 확정된 경우다. 타임아웃, 일반적인 5xx, 일시적 조회 누락만으로 FAILED를 만들지 않는다.
- SUCCEEDED와 FAILED는 정상 자동 처리에서 종단 상태다. 상충하는 외부 증거는 운영 차이로 격리하고 별도 감사 가능한 정정 절차를 거친다.

### 불변식

1. 모든 금액은 KRW 최소 단위의 양의 정수이며, 합계는 오버플로를 검사한다. Java long과 PostgreSQL bigint를 사용한다.
2. 성공 승인 전 approvedAmount = 0. 승인 후 approvedAmount = requestedAmount = 고정된 주문 금액.
3. `0 ≤ canceledAmount ≤ approvedAmount`.
4. approvedAmount는 성공 APPROVAL 합계, canceledAmount는 성공 CANCEL 합계와 같다.
5. 한 Payment의 성공 APPROVAL은 최대 하나다.
6. 한 Payment의 비종단 PaymentTransaction(PENDING/PROCESSING/UNKNOWN)은 최대 하나다.
7. CANCEL의 금액은 접수 시점 잔액 이하이고 통화는 원승인과 같다.
8. 분개마다 통화별 차변 합계 = 대변 합계. 한 분개에서는 KRW만 사용한다.
9. 동일 업무 소스의 동일 posting 역할은 한 번만 게시한다.
10. 성공 결제 작업·Payment 금액·결제 분개·outbox 기록은 하나의 로컬 트랜잭션으로 함께 커밋한다.

## 5. 승인·취소 처리 절차와 트랜잭션 경계

### 공통 3단계

**T1 — 요청을 내구성 있게 접수하는 짧은 DB 트랜잭션**

1. 인증된 판매자 범위와 요청 형식을 검사한다. 멱등키를 조회/선점한다.
2. Payment 행 잠금을 획득한다. 최초 생성에는 orderId 유일 제약도 적용한다.
3. 확정 상태, 활성 작업 부재, 금액을 검사한다.
4. PaymentTransaction(PENDING), 멱등 레코드, PG 실행 작업 outbox를 함께 기록하고 activeTransactionId를 설정한다.
5. 커밋한다. 잔액은 아직 바꾸지 않는다.

**외부 호출 — DB 트랜잭션 밖**

- 작업자가 저장된 transaction ID 기반의 고정 providerOperationKey로 PG를 호출한다.
- lease는 작업 분배용이다. 만료 후 두 작업자가 실행해도 외부 중복 방지는 PG 멱등성에 의존한다.
- 네트워크를 기다리는 동안 Payment 행 잠금이나 DB 커넥션 트랜잭션을 유지하지 않는다.
- 최초 API는 접수한 작업 ID/조회 위치를 202로 돌려주는 비동기 계약을 기본으로 한다.

**T2 — 외부 결과를 확정하는 짧은 DB 트랜잭션**

- Payment와 해당 작업을 잠그고 이미 종결되었는지 검사한다.
- 외부 상점, 결제 ID, 작업 ID, 종류, 금액, 통화를 검증한다.
- 성공: 작업 SUCCEEDED, Payment 합계/상태 갱신, 원장 게시, activeTransactionId 해제, 멱등 결과 확정, outbox 기록을 한 번에 커밋한다.
- 확정 거절: 작업 FAILED, 활성 작업 해제, 멱등 결과 확정. Payment 금액과 원장은 그대로다.
- 결과 불명: 작업 UNKNOWN, 활성 작업 유지, 조회 재시도 일정 기록. 금액과 원장은 그대로다.
- Payment별 event sequence를 증가시킨다. 주문 projection은 더 큰 sequence의 스냅샷만 적용해 역순 이벤트로 상태가 되돌아가지 않게 한다.

### 승인

- 요청 금액은 서버 Order 스냅샷과 같아야 한다.
- 성공한 APPROVAL이 없고 활성 작업이 없을 때만 승인 작업을 만든다.
- PG 성공 후 approvedAmount를 요청 금액으로 설정하고 APPROVED로 만든다.
- Order의 결제 요약은 outbox 소비 후 PAID로 바뀐다. 배송·구매확정은 자동 처리하지 않는다.

### 부분취소

- CANCEL에 명시적 amount를 저장한다. 30,000원 요청이라면 성공 전까지 누적 취소액에 더하지 않는다.
- 성공 후 canceledAmount += 30,000. 잔액이 양수이면 PARTIALLY_CANCELED다.
- Order 원금은 바꾸지 않는다. 결제 요약의 환불 누계만 반영한다.

### 전체취소와 잔액 전체취소

- 내부 명령은 항상 ‘명시적 금액을 가진 CANCEL’이다.
- 취소 이력이 없다면 전체취소 금액은 승인액 전체다.
- 부분취소 후 ‘전체취소’는 남은 잔액 전부를 의미한다. 승인액 전체를 다시 취소하지 않는다.
- ~~API의 ALL_REMAINING 모드는 T1의 Payment 잠금 안에서 금액을 계산하고 그 값을 작업에 고정한다.~~ 구현에서는 만들지 않았다. 전체취소는 클라이언트가 잔액 전부를 금액으로 보내는 요청이다. 같은 키의 재요청이 항상 같은 금액을 보내므로 멱등 비교가 단순해진다. ([ADR-0010](adr/0010-cancel-execution-and-same-key-resend.md))
- 누적 취소액이 승인액과 같아지면 CANCELED다. 잔액이 0인 상태에서 새 키로 취소하면 취소 가능 금액 없음으로 거절한다.

### 데이터 변경 예제: 100,000원 승인 → 30,000원 부분취소 → 잔액 70,000원 취소

아래는 아직 정산 가능 전환 전의 예다. 금액은 성공이 확정된 뒤의 값이다.

| 단계 | Order | Payment | PaymentTransaction | 새 원장 분개 |
|---|---|---|---|---|
| 생성 | orderAmount=100,000, 결제 요약 UNPAID | READY, 승인 0, 취소 0 | 없음 | 없음 |
| 승인 접수 | 변경 없음 | READY, active=T1 | T1 APPROVAL 100,000 PENDING | 없음 |
| 승인 성공 | 원금 유지, 요약 PAID로 비동기 반영 | APPROVED, 승인 100,000, 취소 0, 잔액 100,000 | T1 SUCCEEDED | 차변 PG_CLEARING 100,000 / 대변 MERCHANT_PENDING 100,000 |
| 부분취소 성공 | 원금 유지, 환불 누계 30,000 반영 | PARTIALLY_CANCELED, 승인 100,000, 취소 30,000, 잔액 70,000 | T2 CANCEL 30,000 SUCCEEDED 추가 | 차변 MERCHANT_PENDING 30,000 / 대변 PG_CLEARING 30,000 |
| 잔액 전체취소 성공 | 원금 유지, 환불 누계 100,000 반영 | CANCELED, 승인 100,000, 취소 100,000, 잔액 0 | T3 CANCEL 70,000 SUCCEEDED 추가 | 차변 MERCHANT_PENDING 70,000 / 대변 PG_CLEARING 70,000 |
| 같은 T3 멱등키 재요청 | 변경 없음 | 변경 없음 | T3 결과 반환, 새 작업 없음 | 추가 없음 |

부분취소 없이 처음부터 전체취소하면 CANCEL 100,000 한 개와 그 취소 분개 한 개가 생긴다. 취소 접수·확정 실패·UNKNOWN에서는 기존 승인·취소 금액을 변경하지 않는다.

## 6. 멱등성과 동시성

### API 멱등성

- 유일 범위: `(merchantId, operationType, idempotencyKey)`.
- 요청 fingerprint에는 paymentId, 작업 종류, 요청 금액, 통화 등 작업 의미를 결정하는 값을 포함한다. 취소는 금액을 항상 명시하므로(ADR-0010) 모드를 구분하지 않는다.
- 동일 키 + 동일 요청: 기존 작업을 반환한다. 비종단이면 202, 종단이면 저장된 최종 응답을 반환한다.
- 동일 키 + 다른 요청: 409 충돌. 다른 Payment로 키를 재사용해도 충돌한다.
- PENDING/UNKNOWN은 최종 실패 응답으로 고정하지 않는다. 작업이 종결된 후 최종 응답을 고정하고 재전달한다.
- 두 동시 요청은 DB 유일 제약으로 선점자를 정한다. 충돌한 JPA 트랜잭션은 롤백한 뒤 별도 읽기로 기존 작업을 조회한다.
- 최초 범위에서는 작업·멱등 매핑을 삭제하지 않는다. 향후 보존 기간을 줄이더라도 키 재사용으로 금융 작업이 재실행되지 않도록 tombstone 또는 별도 업무 중복 차단이 필요하다.

### 외부 호출 멱등성

- providerOperationKey는 내부 PaymentTransaction ID에서 만들어 영속 보관한다. 클라이언트 키를 그대로 전달하지 않는다.
- HTTP 재전송은 같은 PaymentTransaction, 같은 외부 키, 같은 금액이다.
- 외부 키의 유효기간, 조회 일관성, 취소 거래 식별 지원은 Adapter 계약에 명시한다.
- 키 만료 또는 제공자가 중복 방지를 보장하지 않는 UNKNOWN 요청은 자동 재승인/재취소하지 않는다. 조회·대사·운영 해결로 전환한다.
- 전체 상태가 ‘부분취소’라는 것만으로 특정 취소 작업의 성공을 추론하지 않는다. 해당 취소 ID와 금액이 필요하다.

CamelPay의 응답 계약은 자체 선택이다. Stripe의 ‘최초 응답 재사용’ 정책을 그대로 복제한 것은 아니다. Stripe는 파라미터 비교와 최초 응답 재사용을 문서화한다. [Stripe 멱등 요청](https://docs.stripe.com/api/idempotent_requests)

### 동시 취소 예제

잔액 100,000원에 70,000원 취소 A와 50,000원 취소 B가 동시에 들어오면:

1. A가 Payment 잠금 안에서 활성 작업을 만들고 커밋한다.
2. B는 잠금을 얻은 뒤 활성 작업을 확인하고 접수하지 않는다. 409 및 활성 작업 ID를 반환한다.
3. A 성공 후 B를 다시 요청하면 잔액 30,000원이므로 50,000원 요청을 거절한다.
4. A가 UNKNOWN이면 B는 계속 차단한다. 시간 경과만으로 슬롯을 비우지 않는다.

이를 통해 복잡한 예약 금액 모델 없이 결제 한 건의 작업을 직렬화한다. 서로 다른 Payment는 병렬 처리할 수 있다. PostgreSQL 행 잠금의 동작은 [공식 문서](https://www.postgresql.org/docs/current/explicit-locking.html)를 기준으로 검증한다.

## 7. 원장 모델

### 계정과 관점

원장은 CamelPay 운영자 관점의 **학습용 보조원장**이다. 법정 재무제표의 계정 체계를 그대로 주장하지 않는다.

| 계정 | 정상 방향 / 의미 |
|---|---|
| PG_CLEARING | 차변 잔액: PG로부터 받을 순금액. 대변 잔액: PG에 반환·상계할 순금액 |
| CASH | 차변 잔액: PG 입금 및 판매자 지급에 쓰는 모의 현금 |
| MERCHANT_PENDING | 판매자·Payment별 대변 잔액: 아직 지급 가능 조건을 충족하지 않은 금액 |
| MERCHANT_AVAILABLE | 판매자별 대변 잔액: 지급 가능한 순금액. 차변 잔액은 이미 지급한 거래 취소 등으로 회수할 금액 |
| PAYOUT_RESERVED | 판매자별 대변 잔액: 정산 배치에서 확정하여 지급을 위해 분리한 금액 |

MERCHANT_AVAILABLE의 음수 순잔액은 다음 판매대금과 상계한다. 이를 음수 지급으로 은행에 보내지 않는다. 실제 회계 도입 시 판매자 채권과 채무의 재분류 및 상계 정책을 별도 설계한다.

### 게시 규칙

- 승인: 차변 PG_CLEARING / 대변 MERCHANT_PENDING.
- 정산 가능 전 취소: 차변 MERCHANT_PENDING / 대변 PG_CLEARING.
- 지급 가능 전환: 차변 MERCHANT_PENDING / 대변 MERCHANT_AVAILABLE.
- 지급 가능 전환 후 취소: 차변 MERCHANT_AVAILABLE / 대변 PG_CLEARING. 이미 정산에 포함되어도 과거 배치를 고치지 않는다.
- PG 실제 입금 확인: 차변 CASH / 대변 PG_CLEARING. 승인 성공을 현금 입금으로 기록하지 않는다.
- PG에 순반환금을 이체한 경우: 차변 PG_CLEARING / 대변 CASH.
- 정산 확정: 차변 MERCHANT_AVAILABLE / 대변 PAYOUT_RESERVED.
- 판매자 지급 성공: 차변 PAYOUT_RESERVED / 대변 CASH.
- 확정 배치의 지급을 포기하고 예약 해제: 차변 PAYOUT_RESERVED / 대변 MERCHANT_AVAILABLE. 지급 UNKNOWN에는 해제하지 않는다.

각 journal은 sourceType/sourceId/postingRole, occurredAt(외부 발생 시각), recordedAt(내부 게시 시각), 통화를 가진다. 취소 분개는 원승인을 추적할 수 있어야 한다. 별도 컬럼 대신 결제 작업의 `original_approval_id`를 따라 원승인 작업과 그 분개를 찾는다(ADR-0010). 부분취소는 그 금액만 반대로 게시하므로 원승인 전체의 역분개가 아니다.

- 엔트리는 양의 금액과 DEBIT/CREDIT 방향으로 표현한다. 음수 Entry를 섞지 않는다.
- `sourceType + sourceId + postingRole` 유일 제약으로 재게시를 막는다.
- 게시 요청 전체에 대해 계정·통화·균형을 검증하고 한 DB 트랜잭션으로 저장한다.
- DB 수준의 합계 검증은 일반 CHECK만으로 여러 행을 검사할 수 없으므로, Flyway로 정의할 지연 검증 constraint trigger를 사용한다. 단순 행 CHECK와 구분한다.
- 게시 후 Entry/Journal 수정·삭제는 금지한다. 읽기용 잔액 집계는 재생성 가능하며 원장 자체를 대체하지 않는다.

## 8. 대사

대사는 차이를 찾고 설명하는 절차다. 차이가 있다고 내부 상태를 PG 값으로 무조건 덮어쓰지 않는다.

### 비교 수준

1. **거래 대사:** 내부 승인·개별 취소와 PG 거래 목록을 PG 거래 ID/원결제 ID/작업 키로 매칭하고 종류·금액·통화를 확인한다.
2. **내부 일관성:** Payment 합계 ↔ 성공 PaymentTransaction 합계 ↔ 결제 원장 분개를 비교한다.
3. **자금 대사:** PG 입금 자료 및 모의 현금 거래 ↔ PG_CLEARING/CASH, 지급 제공자 결과 ↔ PAYOUT_RESERVED/CASH를 비교한다.

### 최소 데이터

- ReconciliationRun: 제공자, 대상 구간, 자료 버전·해시, 상태, 건수·합계, 시작/종료 시각.
- ReconciliationRecord: 외부 거래의 원본 참조, 내부 매칭 ID, 차이 유형, 확인 상태, 적용한 복구 작업 ID.
- 차이 유형: 외부에만 존재, 내부에만 존재, 금액/통화/상태 불일치, 중복 거래, 원장 누락, 늦은 반영.
- 원본은 수정하지 않는다. 새 자료와 실행 이력을 추가하고 동일 외부 거래는 중복 수입하지 않는다.

### 복구 정책

- UNKNOWN 작업과 정확히 일치하는 외부 성공: 기존 PaymentTransaction의 정상 T2 확정 경로를 재실행한다. 새 승인·취소 요청을 만들지 않는다.
- 외부에만 있고 내부 주문/작업을 확실하게 매칭할 수 없음: 자동 Payment 생성 금지, 정산 보류와 운영 확인.
- 내부 성공이나 외부 조회에 없음: 일시 누락·대사 구간을 먼저 확인한다. 즉시 역분개하지 않는다.
- 이미 종결된 작업과 모순되는 외부 증거: 종단 상태를 조용히 변경하지 않는다. 외부 거래 식별과 처리 근거를 남겨 별도 정정한다.
- 원장 불일치: 원인과 기존 source key를 검사한 뒤 멱등 게시 또는 정정 분개한다. Payment 숫자만 임의 변경하지 않는다.

UTC 시각을 저장하고 업무 일자는 Asia/Seoul로 해석한다. 외부 occurredAt과 내부 recordedAt을 모두 보존한다. 겹치는 구간을 반복 조회하고 중복을 제거해 늦은 자료를 수용한다. 마감 이후 도착한 거래는 다음 조정에 반영한다.

## 9. 정산과 지급

### 지급 가능 조건

초기 정책은 구매확정 + 해당 결제 거래 대사 일치 + 결제 활성 작업 없음이다. 달력 기반 D+n은 후속 정책으로 미룬다. 대사 미해결 금액은 정산하지 않는다.

- Settlement 모듈이 Payment와 판매자 잔액 보호 행을 짧게 잠그고 조건을 다시 검사한다.
- Payment별 EligibilityRecord를 한 번 만들고 그때 남아 있는 MERCHANT_PENDING 순금액을 AVAILABLE로 이동한다.
- 이후 해당 Payment 취소는 AVAILABLE을 차감한다. eligibility 상태와 취소 게시가 같은 Payment 잠금으로 직렬화되어 잘못된 계정에서 차감되지 않는다.
- 대사 시점 뒤에 새 UNKNOWN이나 불일치가 생긴 판매자는 배치 확정/지급 직전에 보류 여부를 다시 검사한다.

### 배치 확정

- SettlementBatch: 판매자, KRW, cutoff, 상태, grossCredits, refundDebits, carryDebt, payableAmount, policyVersion.
- SettlementItem: 집계 대상 원장 Entry ID와 금액. 해당 배치에 포함한 근거를 고정한다.
- 기간은 내부 게시 순서/시각과 명시적 cutoff로 정한다. PG 과거 일자 거래가 늦게 들어와도 기존 배치를 재작성하지 않는다.
- `(merchantId, currency)` 잔액 보호 행을 잠근다. 이 계정에 게시하는 승인 후속·취소·정산도 같은 보호 규칙을 사용한다.
- AVAILABLE의 확정된 순잔액과 포함 Entry로 명세를 만들고 양수 금액만 RESERVED로 옮긴다. 명세와 예약 분개는 같은 DB 트랜잭션이다.
- 순잔액이 0 이하이면 지급을 생성하지 않는다. 차변 잔액은 다음 배치의 이월 회수금으로 유지하고 명세에 표시한다.
- 원장 Entry의 배치 귀속은 중복 방지한다. 이전 미지급 음수는 이전 명세의 closing balance를 opening carry로 승계하며 같은 원금 Entry를 새로 귀속하지 않는다. 예약/해제 분개는 매출·환불로 다시 합산하지 않는다.

### 확정 이후 취소 정책

확정 cutoff 이후의 취소는 다음 정산에서 차감한다. 이미 확정한 RESERVED 금액은 자동 축소하지 않는다. 확정 직후 취소되어도 현 배치 금액은 고정되므로, 일시적인 판매자 회수금과 자금 부담이 생길 수 있다는 의도적 trade-off다. 최초 설계에서는 배치 수정 경쟁보다 재현 가능한 명세를 우선한다.

지급 보류는 배치를 삭제하거나 재계산하지 않는다. 운영상 지급을 포기할 때만 확정 거절/미실행이 확인된 지급에 대해 예약 해제 journal을 한 번 게시한다. 재정산에서는 해제된 원장 잔액을 이어받는다.

### Payout

- Payout은 정산 송금 작업이며 PaymentTransaction과 분리한다.
- 배치에 대해 활성/성공 지급은 최대 하나다. 확정 실패 후 새 지급 시도는 별도 ID를 사용하며, UNKNOWN은 같은 ID/외부 키로 복구한다.
- `PENDING → PROCESSING → SUCCEEDED | FAILED | UNKNOWN`의 상태 의미는 결제 작업과 같다.
- 성공 확인 때만 RESERVED를 차감하고 CASH를 줄인다. 출금 요청 접수만으로 PAID 처리하지 않는다.
- 실제 가용 현금에서 진행/UNKNOWN 지급 예약액을 뺀 금액을 잠금 안에서 검사하고 Payout 접수와 함께 자금 예약한다. 동시 지급의 현금 초과 예약을 막는다.
- 지급 성공은 현금 예약 해제와 현금 분개를 함께 처리한다. 확정 실패는 현금 예약을 해제하고, UNKNOWN은 유지한다. 판매자 RESERVED는 지급 재시도를 위해 남긴다.

### 예제

100,000원 승인 → 30,000원 취소 → PG 순입금 70,000원 → 구매확정·대사 일치 → 70,000원 정산 확정 → 70,000원 지급:

- APPROVED 원금은 계속 100,000원, canceledAmount는 30,000원이다. 지급은 Payment 금액을 바꾸지 않는다.
- PG_CLEARING과 해당 판매자 PENDING/AVAILABLE/RESERVED 잔액은 최종 0이다. CASH는 70,000원 입금 후 70,000원 지급으로 순변화 0이다.
- 이후 잔액 70,000원 취소가 성공하면 AVAILABLE에 차변 70,000원, PG_CLEARING에 대변 70,000원이 생긴다.
- 다음 판매대금의 지급 가능액 100,000원이 들어오면 70,000원을 상계하고 30,000원만 지급 가능하다. 앞선 SettlementBatch와 Payout은 그대로 남는다.

## 10. 장애복구와 운영

| 장애 지점 | 남아 있는 상태 | 복구 |
|---|---|---|
| T1 커밋 전 종료 | 요청 없음 | 동일 키 재요청으로 정상 접수 |
| T1 커밋 후 PG 호출 전 종료 | PENDING + 실행 outbox | 작업자가 기존 작업을 실행 |
| PG는 성공했지만 응답 유실 | PROCESSING/UNKNOWN, 기존 금액 유지 | 동일 거래 조회 또는 보장된 동일 키 재전송 후 T2 |
| PG 성공 후 T2 커밋 전 종료 | 내부 미확정 | 조회·웹훅·대사로 기존 작업 확정 |
| T2 커밋 후 API 응답 유실 | 성공 작업 + Payment + 원장 보존 | 같은 키로 저장된 결과 반환 |
| 웹훅과 조회 응답이 동시 도착 | 같은 작업 종결 경쟁 | Payment 잠금, 종단 상태 검사, source 유일 제약 |
| outbox 전송 후 완료 표시 전 종료 | 이벤트 중복 전달 가능 | inbox/event ID 중복 제거, 소비자 변경과 inbox 완료를 원자 커밋 |
| 취소 UNKNOWN 중 다른 취소 요청 | 활성 작업 유지 | 후속 취소 차단, 원작업부터 조회·대사 |
| 지급 성공 후 내부 반영 실패 | Payout UNKNOWN 또는 PROCESSING | 외부 지급 ID 조회, 기존 지급 확정과 원장 게시 |
| 대사 자료 지연 | 미일치/미확정 | 해당 정산 보류, 겹치는 구간 재조회 |

- 스케줄러는 lease, nextAttemptAt, attemptCount, 오류 분류로 작업을 관리한다. 지수 backoff와 jitter를 적용한다.
- 재시도 횟수 초과는 운영 확인 필요로 표시한다. 결제나 지급이 실패했다고 결론 내리지 않는다.
- 웹훅은 서명과 판매자 범위를 검증하고 inbox에 내구성 있게 저장한 뒤 응답한다. 알 수 없는 거래는 격리한다.
- 웹훅 누락·중복·역순을 전제로 한다. 필요하면 웹훅을 조회 트리거로 사용하고 거래 조회 결과로 확정한다.
- 공통 잠금 순서는 Payment → PaymentTransaction/Eligibility → 판매자 잔액 보호 행 → 현금 보호 행이다. 여러 행은 ID 순으로 잠근다. 배치 처리처럼 일부만 필요한 경로도 이 순서를 역행하지 않는다.
- 오래된 UNKNOWN 수/최대 나이, outbox 지연, 대사 차이 금액, 원장 불균형, 미지급/음수 이월액을 관측한다.
- 운영 재처리는 기존 작업 ID를 사용한다. 임의 DB UPDATE 대신 정상 복구 유스케이스 또는 근거가 남는 정정 분개를 사용한다.
- 카드 원문·인증 비밀값을 저장하지 않는다. 제공자 토큰/거래 ID와 마스킹된 운영 증거만 보존한다.

## 11. 저장소와 검증 계획

### DB 제약 설계 — DDL 작성 전 목록

- payments.order_id 유일, Order/Payment 금액·통화·판매자 일치 정책.
- Payment의 취소 합계 범위 CHECK, transaction/entry 양수 금액 CHECK.
- payment_id별 성공 APPROVAL 부분 유일 인덱스.
- payment_id별 비종단 작업 부분 유일 인덱스.
- `(provider, providerMerchantAccount, providerTransactionId)` 유일. 값이 없는 미확정 행은 허용.
- 멱등 범위 유일, journal 업무 소스·역할 유일, inbox 이벤트 유일.
- 지급 가능 전환 payment_id 유일, 정산 원장 Entry 귀속 유일, 배치별 활성/성공 Payout 중복 차단.
- FK와 삭제 제한으로 결제·원장 기록의 연결을 보존한다.
- 분개 균형은 애플리케이션 검증과 DB 지연 검증을 함께 사용한다. 서로 다른 테이블의 Payment 합계 일치는 동일 트랜잭션과 주기 내부 대사로 보장·검출한다.

JPA의 낙관적 version은 오래된 수정 검출을 보조한다. 금융 작업 접수는 짧은 비관적 행 잠금이 주 수단이다. 스키마·인덱스·트리거 변경은 Flyway로 관리하고 Hibernate 자동 스키마 갱신을 운영 경로로 쓰지 않는다.

### 구현 시 Testcontainers로 검증할 핵심 시나리오

1. 100,000 승인 → 30,000 취소 → 70,000 취소의 상태, 작업 수, 분개 합계.
2. 승인/취소 동일 키 동시 요청이 한 작업·한 외부 효과·한 분개로 끝남.
3. 같은 키 다른 금액/Payment는 충돌하고 PG 호출이 없음.
4. 다른 키의 동시 승인도 성공 하나만 허용.
5. 잔액을 초과하는 병렬 취소 및 UNKNOWN 중 취소가 차단됨.
6. 외부 성공 직후 예외를 주입해도 조회 복구로 중복 없는 내부 확정.
7. 웹훅·조회·대사 동시 확정과 이벤트 중복·역순에 대한 안전성.
8. 성공 확정 중 원장 오류가 나면 Payment와 작업 성공도 함께 롤백.
9. 불균형 분개·중복 소스·게시 후 수정/삭제 차단.
10. 취소와 지급 가능 전환 경쟁에서 PENDING/AVAILABLE의 올바른 계정 차감.
11. 배치 확정 중 취소, 정산 후 취소의 이월, 배치 재실행 시 중복 지급 방지.
12. 지급 UNKNOWN의 현금 예약 유지, 외부 성공 후 복구, 동시 지급의 현금 초과 방지.
13. 누락/불일치/늦은 PG 자료를 주입한 대사와 정산 보류·해제.
14. 새 PostgreSQL과 직전 스키마 모두에 Flyway 마이그레이션 적용 확인.

지금은 검증 계획만 작성한다. PG/지급 시뮬레이터는 성공·확정 거절·적용 전 타임아웃·적용 후 타임아웃·조회 지연을 구분할 수 있어야 한다.

## 12. 구현 순서

현재 구현: 최소 주문 저장, 주문 계약 스냅샷을 사용한 READY Payment 생성, 조회 API, 생성 시 중복 방지와 DB 제약. 여기에 논리적 승인·취소 작업을 저장하는 PaymentTransaction과 상태 전이, DB 불변성 방어, 장애를 주입할 수 있는 가짜 PG 계약을 더했다. 주문의 배송·구매확정 상태와 결제 요약 projection은 아직 구현하지 않았다. 생성 API·최초 생성 잠금·개발 DB 계약은 [ADR-0006](adr/0006-order-payment-creation-and-database.md)을, 작업 저장 모델과 PG 계약은 [ADR-0008](adr/0008-payment-transaction-and-fake-gateway.md)을 따른다.

승인은 T1·외부 호출·T2의 트랜잭션 경계, 클라이언트 멱등키, 실행 큐와 lease, 자동 복구, 승인 분개까지 구현했다. 구체적인 결정은 [ADR-0009](adr/0009-approval-execution-and-minimal-ledger.md)를 따른다.

이번 범위에서 의도적으로 조정한 부분은 다음과 같다.

- **결과 통지용 outbox와 주문 결제 요약 projection을 만들지 않았다.** 소비자가 아직 없어 전달 보장을 검증할 대상이 없기 때문이다. 실행 큐(`payment_operation_outbox`)는 작업 실행과 조회 복구에만 쓴다. 주문 projection과 inbox는 소비자를 만들 때 함께 도입한다.
- 멱등 레코드에 최종 응답을 복제하지 않고 작업 행을 가리킨다. 응답은 작업에서 만든다.
- `Payment.activeTransactionId`를 추가하지 않았다. 활성 작업은 부분 유일 인덱스와 상태 조건으로 판단한다.
- 웹훅과 운영 종결 기능은 다음 단계의 책임이다. 취소 실행과 적용 전 타임아웃의 같은 키 재전송은 [ADR-0010](adr/0010-cancel-execution-and-same-key-resend.md)에서 구현했다.

1. Order/Payment/PaymentTransaction, 불변식, DB 제약, 가짜 PG 계약.
2. 승인·취소·부분취소 + 같은 로컬 트랜잭션의 Ledger 게시.
3. 멱등키, outbox/inbox, UNKNOWN, 복구 및 동시성 검증.
4. 거래/내부 원장 대사와 운영 재처리.
5. 지급 가능 전환, 정산 명세·예약, 모의 지급과 지급 후 취소 이월.

단계별 학습 순서일 뿐, 외부 호출을 포함한 결제 흐름을 완료했다고 판단하려면 3단계의 복구까지 충족해야 한다.

## 13. ADR과 참고 근거

- [ADR 목록](../README.md)
- 토스페이먼츠는 부분취소를 금액으로 요청하며 각 취소 거래에 개별 transactionKey를 제공한다. 이는 CamelPay에서 취소마다 작업을 분리하는 참고 근거다. [결제 취소 문서](https://docs.tosspayments.com/guides/v2/cancel-payment)
- 외부 PG 문서는 연동 특성의 참고 근거다. 이 문서의 계정 체계, 모듈 구조, 정산 정책은 CamelPay의 설계 선택이다.
