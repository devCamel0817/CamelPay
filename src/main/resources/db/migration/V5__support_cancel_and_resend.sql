-- 취소 실행과 같은 키 재전송을 지원한다. (ADR-0010)

-- 취소 성공도 결제 작업 하나에 분개 하나다. 원승인 분개는 payment_transactions.original_approval_id로 찾아간다.
ALTER TABLE ledger_journals DROP CONSTRAINT ck_ledger_journals_posting_role;
ALTER TABLE ledger_journals
    ADD CONSTRAINT ck_ledger_journals_posting_role CHECK (posting_role IN ('APPROVAL', 'CANCEL'));

-- 연속 NOT_FOUND 조회 횟수. 기준을 넘으면 같은 작업 키로 재전송한다. 다른 결과가 오면 0으로 돌아간다.
ALTER TABLE payment_operation_outbox
    ADD COLUMN consecutive_not_found_lookups INTEGER NOT NULL DEFAULT 0;
ALTER TABLE payment_operation_outbox
    ADD CONSTRAINT ck_payment_operation_outbox_not_found_lookups CHECK (consecutive_not_found_lookups >= 0);
