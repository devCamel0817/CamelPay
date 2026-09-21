-- 결제 작업은 논리적 승인·취소 하나를 나타낸다. 같은 작업의 재전송은 새 행을 만들지 않는다.

-- 작업이 Payment의 판매자까지 함께 참조하도록 복합 유일 키를 추가한다.
ALTER TABLE payments
    ADD CONSTRAINT uq_payments_merchant_scope UNIQUE (id, merchant_id);

CREATE TABLE payment_transactions (
    id UUID PRIMARY KEY,
    payment_id UUID NOT NULL,
    merchant_id UUID NOT NULL,
    type VARCHAR(20) NOT NULL,
    amount BIGINT NOT NULL,
    currency VARCHAR(3) NOT NULL,
    original_approval_id UUID,
    provider_operation_key VARCHAR(100) NOT NULL,
    provider_transaction_id VARCHAR(100),
    failure_code VARCHAR(50),
    status VARCHAR(20) NOT NULL,
    requested_at TIMESTAMP WITH TIME ZONE NOT NULL,
    confirmed_at TIMESTAMP WITH TIME ZONE,
    version BIGINT NOT NULL DEFAULT 0,
    -- 원승인 참조가 같은 Payment의 작업만 가리키도록 복합 자기 참조 FK의 대상이 된다.
    CONSTRAINT uq_payment_transactions_payment_scope UNIQUE (id, payment_id),
    CONSTRAINT fk_payment_transactions_payment
        FOREIGN KEY (payment_id, merchant_id)
        REFERENCES payments (id, merchant_id)
        ON UPDATE RESTRICT ON DELETE RESTRICT,
    -- 성공한 승인인지 여부는 도메인에서 검증한다. DB는 같은 Payment의 작업인지만 보장한다.
    CONSTRAINT fk_payment_transactions_original_approval
        FOREIGN KEY (original_approval_id, payment_id)
        REFERENCES payment_transactions (id, payment_id)
        ON UPDATE RESTRICT ON DELETE RESTRICT,
    CONSTRAINT uq_payment_transactions_provider_operation_key UNIQUE (provider_operation_key),
    -- 값이 없는 미확정 행은 여러 개일 수 있고, 발급된 외부 거래 ID는 하나의 작업에만 속한다.
    CONSTRAINT uq_payment_transactions_provider_transaction_id UNIQUE (provider_transaction_id),
    CONSTRAINT ck_payment_transactions_positive_amount CHECK (amount > 0),
    CONSTRAINT ck_payment_transactions_currency CHECK (currency = 'KRW'),
    CONSTRAINT ck_payment_transactions_type CHECK (type IN ('APPROVAL', 'CANCEL')),
    CONSTRAINT ck_payment_transactions_status
        CHECK (status IN ('PENDING', 'PROCESSING', 'SUCCEEDED', 'FAILED', 'UNKNOWN')),
    -- 취소만 원승인을 참조한다. 각 CHECK가 한 가지 규칙만 검사하도록 종류·상태의 유효값과 분리한다.
    CONSTRAINT ck_payment_transactions_original_approval CHECK (
        (original_approval_id IS NOT NULL) = (type = 'CANCEL')
        AND original_approval_id IS DISTINCT FROM id
    ),
    -- 성공에는 외부 거래 ID, 확정 거절에는 거절 코드가 필요하다. 확정 시각은 종단 상태에만 존재한다.
    CONSTRAINT ck_payment_transactions_result CHECK (
        (provider_transaction_id IS NOT NULL) = (status = 'SUCCEEDED')
        AND (failure_code IS NOT NULL) = (status = 'FAILED')
        AND (confirmed_at IS NOT NULL) = (status IN ('SUCCEEDED', 'FAILED'))
    ),
    -- 외부 키는 작업 ID에서 만든다. 클라이언트 키나 임의 값을 외부로 내보내지 않는다.
    CONSTRAINT ck_payment_transactions_provider_operation_key
        CHECK (provider_operation_key = 'camelpay:' || id)
);

-- Payment마다 비종단(PENDING/PROCESSING/UNKNOWN) 작업은 최대 하나다.
CREATE UNIQUE INDEX uq_payment_transactions_active
    ON payment_transactions (payment_id)
    WHERE status IN ('PENDING', 'PROCESSING', 'UNKNOWN');

-- Payment마다 성공한 승인은 최대 하나다. 취소 이후 재승인도 막는다.
CREATE UNIQUE INDEX uq_payment_transactions_succeeded_approval
    ON payment_transactions (payment_id)
    WHERE type = 'APPROVAL' AND status = 'SUCCEEDED';

-- Payment별 작업 이력 조회용. 활성 작업은 상태 조건으로 조회한다.
CREATE INDEX ix_payment_transactions_payment_requested_at
    ON payment_transactions (payment_id, requested_at);

-- 작업 이력은 금융 사실의 증거다. 삭제와 계약·확정 결과 변경을 DB에서 막는다.
CREATE FUNCTION reject_payment_transaction_delete() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION '결제 작업 이력은 삭제할 수 없습니다: id=%, 제약 "tg_payment_transactions_no_delete"', OLD.id
        USING ERRCODE = 'restrict_violation';
END;
$$;

CREATE TRIGGER tg_payment_transactions_no_delete
    BEFORE DELETE ON payment_transactions
    FOR EACH ROW EXECUTE FUNCTION reject_payment_transaction_delete();

CREATE FUNCTION reject_payment_transaction_contract_change() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION '결제 작업의 계약 필드는 변경할 수 없습니다: id=%, 제약 "tg_payment_transactions_immutable_contract"', OLD.id
        USING ERRCODE = 'check_violation';
END;
$$;

CREATE TRIGGER tg_payment_transactions_immutable_contract
    BEFORE UPDATE ON payment_transactions
    FOR EACH ROW
    WHEN (NEW.id IS DISTINCT FROM OLD.id
        OR NEW.payment_id IS DISTINCT FROM OLD.payment_id
        OR NEW.merchant_id IS DISTINCT FROM OLD.merchant_id
        OR NEW.type IS DISTINCT FROM OLD.type
        OR NEW.amount IS DISTINCT FROM OLD.amount
        OR NEW.currency IS DISTINCT FROM OLD.currency
        OR NEW.original_approval_id IS DISTINCT FROM OLD.original_approval_id
        OR NEW.provider_operation_key IS DISTINCT FROM OLD.provider_operation_key
        OR NEW.requested_at IS DISTINCT FROM OLD.requested_at)
    EXECUTE FUNCTION reject_payment_transaction_contract_change();

CREATE FUNCTION reject_payment_transaction_result_change() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION '종단 상태의 결과는 변경할 수 없습니다: id=%, 제약 "tg_payment_transactions_immutable_result"', OLD.id
        USING ERRCODE = 'check_violation';
END;
$$;

-- version은 낙관적 잠금용이므로 결과 불변성 검사에서 제외한다.
CREATE TRIGGER tg_payment_transactions_immutable_result
    BEFORE UPDATE ON payment_transactions
    FOR EACH ROW
    WHEN (OLD.status IN ('SUCCEEDED', 'FAILED')
        AND (NEW.status IS DISTINCT FROM OLD.status
            OR NEW.provider_transaction_id IS DISTINCT FROM OLD.provider_transaction_id
            OR NEW.failure_code IS DISTINCT FROM OLD.failure_code
            OR NEW.confirmed_at IS DISTINCT FROM OLD.confirmed_at))
    EXECUTE FUNCTION reject_payment_transaction_result_change();
