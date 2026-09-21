-- 확정된 경제적 사실만 남기는 불변 복식 보조원장. 재무 집계의 기준은 Payment가 아니라 이 원장이다.

CREATE TABLE ledger_journals (
    id UUID PRIMARY KEY,
    source_type VARCHAR(20) NOT NULL,
    source_id UUID NOT NULL,
    posting_role VARCHAR(20) NOT NULL,
    merchant_id UUID NOT NULL,
    payment_id UUID NOT NULL,
    currency VARCHAR(3) NOT NULL,
    -- 외부에서 사실이 발생한 시각과 내부에 기록한 시각을 구분해 보존한다.
    occurred_at TIMESTAMP WITH TIME ZONE NOT NULL,
    recorded_at TIMESTAMP WITH TIME ZONE NOT NULL,
    -- Entry가 같은 트랜잭션에서 생성됐는지 검사하는 데 사용한다.
    created_txid XID8 NOT NULL DEFAULT pg_current_xact_id(),
    -- 같은 업무 소스의 같은 역할은 한 번만 게시한다. 웹훅과 조회가 동시에 확정해도 분개는 하나다.
    CONSTRAINT uq_ledger_journals_source UNIQUE (source_type, source_id, posting_role),
    -- 이번 범위의 소스는 결제 작업뿐이다. 소스 종류가 늘어나면 이 CHECK와 FK를 함께 바꾼다.
    CONSTRAINT ck_ledger_journals_source_type CHECK (source_type = 'PAYMENT'),
    CONSTRAINT ck_ledger_journals_posting_role CHECK (posting_role = 'APPROVAL'),
    CONSTRAINT ck_ledger_journals_currency CHECK (currency = 'KRW'),
    CONSTRAINT fk_ledger_journals_transaction
        FOREIGN KEY (source_id) REFERENCES payment_transactions (id)
        ON UPDATE RESTRICT ON DELETE RESTRICT
);

CREATE TABLE ledger_entries (
    id UUID PRIMARY KEY,
    journal_id UUID NOT NULL,
    account VARCHAR(30) NOT NULL,
    side VARCHAR(6) NOT NULL,
    amount BIGINT NOT NULL,
    CONSTRAINT fk_ledger_entries_journal
        FOREIGN KEY (journal_id) REFERENCES ledger_journals (id)
        ON UPDATE RESTRICT ON DELETE RESTRICT,
    -- Entry는 양수 금액과 방향으로 표현한다. 음수 Entry를 섞지 않는다.
    CONSTRAINT ck_ledger_entries_amount CHECK (amount > 0),
    CONSTRAINT ck_ledger_entries_account CHECK (account IN
        ('PG_CLEARING', 'CASH', 'MERCHANT_PENDING', 'MERCHANT_AVAILABLE', 'PAYOUT_RESERVED')),
    CONSTRAINT ck_ledger_entries_side CHECK (side IN ('DEBIT', 'CREDIT'))
);

CREATE INDEX ix_ledger_entries_journal ON ledger_entries (journal_id);

-- 여러 행의 균형은 일반 CHECK로 검사할 수 없다. 커밋 시점에 지연 검증한다.
-- bigint 합산 오버플로를 피하려고 numeric으로 더한다.
CREATE FUNCTION enforce_ledger_journal_balance() RETURNS trigger
LANGUAGE plpgsql AS $$
DECLARE
    target_journal UUID;
    entry_count INTEGER;
    debit_total NUMERIC;
    credit_total NUMERIC;
BEGIN
    IF TG_TABLE_NAME = 'ledger_journals' THEN
        target_journal := NEW.id;
    ELSE
        target_journal := NEW.journal_id;
    END IF;

    SELECT count(*),
           coalesce(sum(amount::numeric) FILTER (WHERE side = 'DEBIT'), 0),
           coalesce(sum(amount::numeric) FILTER (WHERE side = 'CREDIT'), 0)
      INTO entry_count, debit_total, credit_total
      FROM ledger_entries
     WHERE journal_id = target_journal;

    IF entry_count < 2 THEN
        RAISE EXCEPTION '분개에는 Entry가 최소 두 개 필요합니다: journal=%, 개수=%, 제약 "tg_ledger_balanced"',
            target_journal, entry_count USING ERRCODE = 'check_violation';
    END IF;
    IF debit_total <> credit_total THEN
        RAISE EXCEPTION '분개의 차변과 대변 합계가 다릅니다: journal=%, 차변=%, 대변=%, 제약 "tg_ledger_balanced"',
            target_journal, debit_total, credit_total USING ERRCODE = 'check_violation';
    END IF;
    RETURN NULL;
END;
$$;

CREATE CONSTRAINT TRIGGER tg_ledger_balanced
    AFTER INSERT ON ledger_journals
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION enforce_ledger_journal_balance();

CREATE CONSTRAINT TRIGGER tg_ledger_balanced
    AFTER INSERT ON ledger_entries
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION enforce_ledger_journal_balance();

-- 게시한 원장은 수정·삭제하지 않는다. 정정이 필요하면 역분개와 정정 분개를 추가한다.
CREATE FUNCTION reject_ledger_change() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION '게시한 원장은 수정하거나 삭제할 수 없습니다: 테이블=%, 제약 "%"', TG_TABLE_NAME, TG_NAME
        USING ERRCODE = 'restrict_violation';
END;
$$;

CREATE TRIGGER tg_ledger_journals_immutable
    BEFORE UPDATE OR DELETE ON ledger_journals
    FOR EACH ROW EXECUTE FUNCTION reject_ledger_change();

CREATE TRIGGER tg_ledger_entries_immutable
    BEFORE UPDATE OR DELETE ON ledger_entries
    FOR EACH ROW EXECUTE FUNCTION reject_ledger_change();

-- 분개와 Entry는 반드시 같은 트랜잭션에서 생성한다. 커밋된 분개에 Entry를 덧붙이지 못한다.
CREATE FUNCTION reject_entry_for_committed_journal() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    IF (SELECT created_txid FROM ledger_journals WHERE id = NEW.journal_id) <> pg_current_xact_id() THEN
        RAISE EXCEPTION '이미 커밋된 분개에는 Entry를 추가할 수 없습니다: journal=%, 제약 "tg_ledger_entries_same_transaction"',
            NEW.journal_id USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER tg_ledger_entries_same_transaction
    BEFORE INSERT ON ledger_entries
    FOR EACH ROW EXECUTE FUNCTION reject_entry_for_committed_journal();
