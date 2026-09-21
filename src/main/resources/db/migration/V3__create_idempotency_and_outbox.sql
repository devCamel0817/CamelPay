-- 클라이언트 멱등키 범위와 작업 실행 큐. 같은 키의 재요청이 새 금융 작업을 만들지 않게 한다.

CREATE TABLE idempotency_records (
    id UUID PRIMARY KEY,
    merchant_id UUID NOT NULL,
    operation_type VARCHAR(20) NOT NULL,
    idempotency_key VARCHAR(100) NOT NULL,
    payment_id UUID NOT NULL,
    amount BIGINT NOT NULL,
    currency VARCHAR(3) NOT NULL,
    transaction_id UUID NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
    version BIGINT NOT NULL DEFAULT 0,
    -- 멱등 범위. 같은 판매자가 같은 종류의 작업에 같은 키를 재사용하면 여기서 막힌다.
    CONSTRAINT uq_idempotency_records_scope UNIQUE (merchant_id, operation_type, idempotency_key),
    -- 하나의 작업은 하나의 멱등 레코드에서만 만들어진다.
    CONSTRAINT uq_idempotency_records_transaction UNIQUE (transaction_id),
    -- 접수 트랜잭션은 키를 먼저 선점하고 작업을 나중에 저장하므로 커밋 시점에 검증한다.
    CONSTRAINT fk_idempotency_records_transaction
        FOREIGN KEY (transaction_id) REFERENCES payment_transactions (id)
        ON UPDATE RESTRICT ON DELETE RESTRICT
        DEFERRABLE INITIALLY DEFERRED,
    CONSTRAINT ck_idempotency_records_key CHECK (idempotency_key ~ '^[A-Za-z0-9_-]{1,100}$'),
    CONSTRAINT ck_idempotency_records_operation_type CHECK (operation_type IN ('APPROVAL', 'CANCEL')),
    CONSTRAINT ck_idempotency_records_amount CHECK (amount > 0),
    CONSTRAINT ck_idempotency_records_currency CHECK (currency = 'KRW')
);

-- 작업 하나에 실행 큐 한 행. 실행과 조회 복구가 같은 행의 단계로 이어진다.
CREATE TABLE payment_operation_outbox (
    transaction_id UUID PRIMARY KEY,
    payment_id UUID NOT NULL,
    stage VARCHAR(20) NOT NULL,
    next_attempt_at TIMESTAMP WITH TIME ZONE NOT NULL,
    lease_token UUID,
    lease_expires_at TIMESTAMP WITH TIME ZONE,
    attempt_count INTEGER NOT NULL DEFAULT 0,
    last_error_kind VARCHAR(40),
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL,
    version BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT fk_payment_operation_outbox_transaction
        FOREIGN KEY (transaction_id) REFERENCES payment_transactions (id)
        ON UPDATE RESTRICT ON DELETE RESTRICT
        DEFERRABLE INITIALLY DEFERRED,
    CONSTRAINT ck_payment_operation_outbox_stage CHECK (stage IN ('EXECUTE', 'LOOKUP', 'DONE')),
    CONSTRAINT ck_payment_operation_outbox_lease
        CHECK ((lease_token IS NOT NULL) = (lease_expires_at IS NOT NULL)),
    CONSTRAINT ck_payment_operation_outbox_attempts CHECK (attempt_count >= 0)
);

-- 작업자는 종료되지 않은 행 중 실행 시각이 된 것만 찾는다.
CREATE INDEX ix_payment_operation_outbox_due
    ON payment_operation_outbox (next_attempt_at)
    WHERE stage <> 'DONE';
