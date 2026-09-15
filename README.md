# CamelPay ADR

모든 결정은 2026-09-15 기준 **Proposed**다. 구현 전 설계 검토 대상으로 기록한다.

| ADR | 결정 |
|---|---|
| [0001](docs/adr/0001-modular-monolith.md) | 단일 DB의 modular monolith와 선택적 비동기 처리 |
| [0002](docs/adr/0002-payment-and-transaction.md) | 주문당 Payment 하나, 작업마다 PaymentTransaction |
| [0003](docs/adr/0003-ledger.md) | 현재 상태 + 불변 복식 보조원장 |
| [0004](docs/adr/0004-idempotency-and-recovery.md) | 내구성 있는 접수, UNKNOWN 복구, 결제별 직렬화 |
| [0005](docs/adr/0005-reconciliation-and-settlement.md) | 대사 기반 지급 가능 전환과 원장 기반 정산 |

새 결정이 이전 결정을 바꾸면 기존 문서를 삭제하지 않고 Superseded와 후속 ADR 링크를 기록한다.
