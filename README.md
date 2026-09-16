# CamelPay

Java 21 / Spring Boot 기반 결제·정산 코어 학습 프로젝트입니다.

## 현재 구현 범위

- Order 생성·조회, 주문 스냅샷을 사용한 READY Payment 생성·조회
- 주문당 Payment 하나: 생성 시 주문 행 잠금 + DB 유일 제약
- Flyway V1, 실제 PostgreSQL 기반 API·저장·동시 생성 테스트
- 브라우저에서 주문·결제 생성과 ID 조회, 요청·응답 기록을 확인하는 간단한 화면
- 승인·취소·PaymentTransaction·원장·멱등키·대사·정산은 다음 구현 범위입니다.

현재 HTTP API는 인증 없는 로컬 학습용으로 `127.0.0.1`에 바인딩합니다. merchantId는 주문 생성용 입력값이며 인증된 판매자 신원을 뜻하지 않습니다. 실제 서비스에 공개하기 전 인증과 판매자별 접근 제어가 필요합니다.

## 개발 DB 실행

Java 21과 실행 중인 Docker Desktop(Linux engine)이 필요합니다. 터미널의 JAVA_HOME과 IntelliJ Gradle JVM도 Java 21로 맞춥니다.

```powershell
docker compose up -d --wait postgres
.\gradlew.bat bootRun --args="--spring.profiles.active=local"
```

| 항목 | 로컬 기본값 |
|---|---|
| PostgreSQL 이미지 | `postgres:18.6` |
| 호스트 / 포트 | `localhost:15432` |
| DB / 사용자 | `camelpay` / `camelpay` |
| 개발용 비밀번호 | `camelpay_local` |
| API | `http://127.0.0.1:8080` |

DBeaver 또는 IntelliJ의 PostgreSQL 연결에도 위 값을 사용합니다. 별도 DB 생성은 필요하지 않습니다. 컨테이너가 DB를 만들고 애플리케이션 시작 때 Flyway가 테이블을 생성합니다.

- 개발 데이터는 Compose의 `postgres_data` named volume에 보존합니다. `docker compose stop`으로 종료해도 데이터가 남습니다.
- PostgreSQL 18의 데이터 볼륨은 `/var/lib/postgresql`에 마운트합니다.
- 비밀번호는 `CAMELPAY_DB_PASSWORD` 환경변수로 변경할 수 있습니다. 이미 초기화한 볼륨의 DB 비밀번호는 환경변수만 바꿔도 변경되지 않습니다.
- 별도 DB에는 `CAMELPAY_DB_URL`, `CAMELPAY_DB_USER`, `CAMELPAY_DB_PASSWORD`를 설정하고 local 프로필을 사용합니다.
- 스키마 변경은 `src/main/resources/db/migration`에 후속 마이그레이션을 추가합니다. JPA는 `ddl-auto=validate`로 매핑만 검사합니다.

## 브라우저에서 직접 사용하기

서버 실행 후 **http://localhost:8080/** 에 접속합니다. 기존 서버가 실행 중이었다면 한 번 재시작하세요.

1. 예시 판매자·구매자와 금액을 확인하고 **주문 생성**을 누릅니다.
2. 주문 ID가 자동 입력되면 **결제 생성**을 누릅니다. READY 상태, 요청 금액과 승인·취소 금액을 확인합니다.
3. **결제 조회**로 DB의 상태를 다시 읽습니다. 기존 주문·결제 ID를 직접 입력해 조회할 수도 있습니다.
4. 같은 주문으로 결제를 다시 생성하면 409 오류가 표시됩니다.
5. 아래 **요청 · 응답 기록**을 펼치면 실제 HTTP 상태와 원문 JSON을 볼 수 있습니다.

화면은 Spring Boot의 정적 HTML/CSS/JavaScript로 제공하므로 별도 Node.js 설치나 프론트 서버가 필요 없습니다. 입력한 데이터는 실제 로컬 DB에 저장됩니다. 기록은 현재 페이지의 최근 12건만 보관하며 새로고침하면 사라집니다. 주문·결제 ID는 복사해 두면 다시 조회할 수 있습니다.

## 자동 테스트

```powershell
.\gradlew.bat test
```

Testcontainers가 PostgreSQL 18.6을 임의 포트의 별도 컨테이너로 실행합니다. 개발 DB를 켤 필요가 없고, 개발 데이터를 사용하거나 지우지 않습니다. 최초 실행에는 Gradle 의존성과 Docker 이미지 다운로드가 필요할 수 있습니다.

## API 사용 예시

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

| API | 성공 | 오류 |
|---|---|---|
| `POST /api/orders` | 201 + Order + Location | 400 입력 오류 |
| `GET /api/orders/{id}` | 200 + Order | 400 ID 형식 오류, 404 없음 |
| `POST /api/payments` | 201 + READY Payment + Location | 400 입력 오류, 404 주문 없음, 409 이미 생성됨 |
| `GET /api/payments/{id}` | 200 + Payment | 400 ID 형식 오류, 404 없음 |

- 주문 요청: merchantId(UUID), buyerRef(공백이 아닌 1~100자), amount(양의 정수). 통화는 서버에서 KRW로 고정합니다.
- 결제 요청: orderId만 받습니다. 요청에 금액·판매자 등 정의되지 않은 필드를 넣으면 400입니다.
- 결제 생성 시 requestedAmount는 주문 금액이며 approvedAmount/canceledAmount/remainingAmount는 모두 0입니다. 생성은 승인이 아닙니다.
- 동일 주문의 결제 재생성은 409입니다. 승인 API의 멱등키 계약과는 별개이며, 최초 응답 유실 시에도 중복 결제를 생성하지 않습니다.
- 오류는 HTTP Problem Detail 형식으로 반환합니다.

## 설계와 ADR

- [도메인 설계](docs/domain-design.md)
- [개발 가이드](AGENT.md)

ADR 0001~0005는 **Proposed**인 전체 설계안입니다. 0006은 이번 Order·Payment 생성 구현에 적용한 DB와 API 계약입니다.

| ADR | 결정 |
|---|---|
| [0001](docs/adr/0001-modular-monolith.md) | 단일 DB의 modular monolith와 선택적 비동기 처리 |
| [0002](docs/adr/0002-payment-and-transaction.md) | 주문당 Payment 하나, 작업마다 PaymentTransaction |
| [0003](docs/adr/0003-ledger.md) | 현재 상태 + 불변 복식 보조원장 |
| [0004](docs/adr/0004-idempotency-and-recovery.md) | 내구성 있는 접수, UNKNOWN 복구, 결제별 직렬화 |
| [0005](docs/adr/0005-reconciliation-and-settlement.md) | 대사 기반 지급 가능 전환과 원장 기반 정산 |
| [0006](docs/adr/0006-order-payment-creation-and-database.md) | PostgreSQL 개발·테스트 환경과 Order·Payment 생성 계약 |

새 결정이 이전 결정을 바꾸면 기존 문서를 삭제하지 않고 Superseded와 후속 ADR 링크를 기록한다.
