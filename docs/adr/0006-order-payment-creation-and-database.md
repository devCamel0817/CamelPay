# ADR-0006: 개발·테스트 DB와 Order·Payment 생성 계약

- 날짜: 2026-09-16
- 상태: Accepted — Order·Payment 생성 구현 범위에 적용
- 관련: ADR-0001, ADR-0002. 기존 전체 설계의 후속 기능까지 구현 완료됐다는 의미는 아니다.

## 맥락

첫 구현은 주문 계약을 저장하고 그 계약에 연결된 READY Payment를 만드는 것이다. 반복 실행 가능한 개발 DB와 실제 PostgreSQL 제약을 검증할 테스트 DB가 필요하다.

## 결정

1. 개발은 Docker Compose + named volume, 테스트는 Testcontainers의 임시 DB를 사용한다. 양쪽 이미지는 postgres:18.6으로 고정한다. 기존 다른 프로젝트 컨테이너와 DB는 재사용하지 않는다.
2. Flyway가 스키마를 소유하고 Hibernate는 validate만 수행한다. V1은 orders/payments만 만든다.
3. Order는 UUID 판매자, 구매자 참조, KRW 양의 정수 금액을 저장한다. 초기에는 상품·배송·구매확정·결제 요약 projection을 구현하지 않는다.
4. Payment 생성 API는 orderId만 받으며 주문의 판매자·금액·통화를 서버에서 복사한다. 다른 모듈의 Entity 대신 OrderService가 반환하는 불변 스냅샷을 사용한다.
5. 최초 생성은 201, 이미 생성된 주문은 409다. 이 계약은 외부 금융 작업을 실행할 승인 API의 멱등키 계약과 별개다.
6. Payment 행이 아직 없는 최초 생성 구간에서 Order 행을 잠그고, READ COMMITTED에서 기존 Payment를 검사한 뒤 저장한다. 이후 승인·취소는 기존 설계대로 Payment를 잠근다. Payment 잠금 후 Order 생성 잠금을 역순으로 얻는 경로는 만들지 않는다.
7. orders의 (id, merchant_id, order_amount, currency) 복합 유일 키와 payments의 복합 FK로 계약 스냅샷 일치를 검증한다. payments.order_id에도 유일 제약을 둔다.
8. 인증 없는 로컬 학습 API로 시작하고 루프백 주소에 바인딩한다. 판매자 UUID 입력을 인증으로 취급하지 않는다.

## 대안과 trade-off

| 대안 | 이점 | 비용 / 선택하지 않은 이유 |
|---|---|---|
| PC에 PostgreSQL 직접 설치 | Docker 없이 사용 | 버전·환경 재현과 정리가 어렵다 |
| 개발 DB를 테스트에도 사용 | 설정이 적다 | 테스트 데이터 충돌과 로컬 데이터 손상 위험 |
| H2 테스트 | 빠르고 간편 | PostgreSQL FK·잠금·동시성을 검증하지 못한다 |
| Hibernate update | 초기 엔티티 변경이 빠르다 | 스키마 변경 이력과 배포 재현성을 잃는다 |
| order_id FK만 사용 | 인덱스가 작고 단순 | 판매자·금액 스냅샷 일치를 DB에서 검증하지 못한다 |
| 유일 제약 충돌만으로 중복 요청 처리 | 명시적 잠금 불필요 | 정상 중복도 DB 예외로 처리하고 정확한 제약 이름 구분이 필요하다 |
| 선택안: 생성 시 주문 잠금 + 유일 제약 | 순차·동시 요청에 같은 409 계약 | 같은 주문의 생성 요청이 짧게 대기한다 |

## 결과

개발 DB는 localhost:15432, 테스트 DB는 임의 포트로 분리한다. 복합 키는 인덱스 비용이 추가되지만 주문 계약과 결제 스냅샷 불일치를 DB에서도 방어한다. 요청 금액 변경·주문 수정·재구매는 이번 범위에 추가하지 않는다.

금액을 저장했을 뿐 아직 승인이나 취소를 실행하지 않으므로 PaymentTransaction, 원장, outbox는 만들지 않는다. 다음 승인 구현에서는 이들을 함께 도입한다.

## 검증

양수/정수 금액, READY 초기값, API 생성·조회·거절, 실제 DB의 중복·스냅샷·취소 한도·FK 제약, 독립 트랜잭션 동시 생성, 빈 PostgreSQL에 V1 적용을 테스트한다. 최초 V1이므로 직전 애플리케이션 스키마는 없다.

## 참고

- [Spring Boot DB 초기화](https://docs.spring.io/spring-boot/how-to/data-initialization.html)
- [PostgreSQL 공식 Docker 이미지](https://hub.docker.com/_/postgres)
