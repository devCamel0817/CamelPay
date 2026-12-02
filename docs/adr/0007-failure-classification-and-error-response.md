# ADR-0007: 실패 분류와 오류 응답 계약

- 날짜: 2026-09-16
- 상태: Accepted — 현재 Order·Payment API에 적용
- 관련: ADR-0004, ADR-0006
- 변경: 업무 규칙 거절(422)은 [ADR-0010](0010-cancel-execution-and-same-key-resend.md)의 취소 금액·상태 검사에서 `BusinessRuleException`으로 도입했다.

## 맥락

첫 구현의 오류 처리는 다음 문제가 있었다.

- `IllegalArgumentException` 전체를 400으로 변환했다. API 입력 형식은 Bean Validation이 먼저 거절하므로 이 경로에 도달하는 것은 사실상 내부 불일치였고, 버그가 클라이언트 오류와 내부 메시지로 노출되었다.
- 공통 web 핸들러가 모듈별 예외 클래스를 모두 import했다. 모듈이 늘 때마다 핸들러를 수정해야 한다.
- 응답에 기계가 읽을 식별자가 없어 클라이언트가 사람용 `detail` 문장으로 분기해야 했다.
- 결제 재생성 409에 기존 결제 ID가 없어, 최초 응답을 잃은 클라이언트가 이미 만들어진 결제를 찾을 수 없었다.
- 405·415와 처리되지 않은 예외는 Spring Boot 기본 오류 형식으로 응답해 형식이 섞였다.

다음 승인·취소 구현에서는 진행 중 작업 충돌, 멱등키 재사용, 취소 한도 초과, PG 거절과 결과 불명이 추가된다. 실패 종류가 늘기 전에 분류와 응답 계약을 정한다.

## 결정

1. 사용자가 일으킬 수 있는 업무 실패는 `CamelPayException`의 분류 예외로 표현한다. 분류 예외는 HTTP를 모른다. 각 모듈은 분류를 상속해 자기 예외와 `code`를 정한다.
2. 분류와 HTTP 상태는 다음과 같다.

   | 분류 | 의미 | HTTP | 도입 시점 |
   |---|---|---|---|
   | 요청 형식 오류 | 본문·경로 변수가 API 계약에 맞지 않음 | 400 | 현재. Spring MVC 예외로 표현 |
   | `NotFoundException` | 요청한 대상이 없음 | 404 | 현재 |
   | `ConflictException` | 이미 존재하는 리소스, 진행 중인 작업, 멱등 기록과 충돌함 | 409 | 현재 |
   | 업무 규칙 거절 | 충돌 대상 없이 요청 값이 금액 한도·상태 전이 규칙을 만족하지 않음 | 422 | 첫 규칙 거절을 구현할 때 추가 |

3. 모든 오류 응답은 RFC 9457 Problem Detail 형식이며 안정적인 `code`를 포함한다. 클라이언트는 `detail` 문장이 아니라 `code`로 분기한다.
   - 요청 형식 오류: `INVALID_REQUEST`
   - 업무 실패: 모듈이 정한 코드. 예: `ORDER_NOT_FOUND`, `PAYMENT_NOT_FOUND`, `PAYMENT_ALREADY_EXISTS`
   - 그 밖의 Spring MVC 오류: HTTP 상태 이름. 예: `METHOD_NOT_ALLOWED`, `UNSUPPORTED_MEDIA_TYPE`, `NOT_FOUND`
   - 처리되지 않은 예외: `INTERNAL_ERROR`
4. 충돌 응답에는 클라이언트가 복구에 쓸 식별자를 포함한다. `PAYMENT_ALREADY_EXISTS`는 기존 `paymentId`를 반환한다. 판매자 인증을 도입하면 같은 판매자 범위에서만 식별자를 반환한다.
5. 도메인 팩터리의 `IllegalArgumentException`·`NullPointerException`은 불변식 방어다. 진입 계층 검증을 통과한 요청이 여기에 도달하면 내부 오류로 보고 500을 반환한다.
6. 처리되지 않은 예외는 500으로 응답하고 내부 메시지를 숨긴다. 원인은 서버 로그에 스택과 함께 남긴다.
7. `DataIntegrityViolationException`을 전역에서 409로 변환하지 않는다. 예상한 경합은 유스케이스가 제약 이름으로 판별하고, 롤백 후 별도 트랜잭션에서 기존 결과를 읽어 분류 예외나 정상 결과로 바꾼다.
8. PG의 확정 거절과 결과 불명은 예외로 API에 내보내지 않는다. 결제 작업의 FAILED·UNKNOWN 상태로 저장하고 작업 조회 응답으로 전달한다.
9. HTTP 변환은 `ApiExceptionHandler`에서만 한다. 핸들러는 모듈별 예외가 아니라 분류만 안다.

## 대안과 trade-off

| 대안 | 이점 | 비용 / 선택하지 않은 이유 |
|---|---|---|
| 기존: `IllegalArgumentException` 전체를 400 | 코드가 적음 | 버그와 라이브러리 오류가 400과 내부 메시지로 노출됨 |
| 기존: 핸들러가 모듈 예외를 하나씩 매핑 | 처음에는 단순함 | 공통 web 계층이 모든 모듈에 의존하고 모듈 추가마다 수정 |
| 예외 클래스마다 `@ResponseStatus` | 선언이 간단함 | 업무 예외가 HTTP에 의존하고 `code`·식별자를 담기 어려움 |
| 전역 `ErrorCode` enum 하나 | 코드 목록을 한곳에서 봄 | 모든 모듈이 한 파일을 수정해 모듈 소유권이 약해짐 |
| 제약 위반을 전역 409로 변환 | 경합 응답 구현이 쉬움 | 버그로 생긴 제약 위반도 409로 숨고 원인 구분이 사라짐 |
| 선택안: HTTP를 모르는 sealed 분류 + 모듈별 code + 단일 핸들러 | 모듈 독립, 분류 추가 시 핸들러 누락을 컴파일로 검출, 안정적인 code | 409와 422의 기준을 문서로 관리해야 함 |

## 결과

- 오류 본문에 `code`가 추가되고 405·415·알 수 없는 경로도 Problem Detail로 응답한다. 기존 `detail` 필드는 유지하므로 화면은 그대로 동작한다.
- 이전에 400으로 응답하던 도메인 인자 오류는 500으로 바뀐다. 현재 API 입력으로는 도달하지 않는다.
- 결제 재생성 409가 `paymentId`를 반환하므로 응답을 잃은 클라이언트가 기존 결제를 조회할 수 있다.

## 검증

- 실제 PostgreSQL 통합 테스트: 400·404·409의 `code`, 409의 `paymentId`, 잘못된 UUID 경로 변수.
- MVC 슬라이스 테스트: 405·415·알 수 없는 경로의 Problem Detail과 `code`, 처리되지 않은 예외와 제약 위반의 500·메시지 숨김.

## 참고

- [RFC 9457 Problem Details for HTTP APIs](https://www.rfc-editor.org/rfc/rfc9457)
- [Spring Framework Error Responses](https://docs.spring.io/spring-framework/reference/web/webmvc/mvc-ann-rest-exceptions.html)
