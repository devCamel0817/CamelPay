CREATE TABLE orders (
    id UUID PRIMARY KEY,
    merchant_id UUID NOT NULL,
    buyer_ref VARCHAR(100) NOT NULL,
    order_amount BIGINT NOT NULL,
    currency VARCHAR(3) NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT ck_orders_positive_amount CHECK (order_amount > 0),
    CONSTRAINT ck_orders_buyer_ref CHECK (buyer_ref ~ '[^[:space:]]'),
    CONSTRAINT ck_orders_currency CHECK (currency = 'KRW'),
    -- Payment가 복사한 계약 조건도 FK로 검증한다.
    CONSTRAINT uq_orders_payment_snapshot UNIQUE (id, merchant_id, order_amount, currency)
);

CREATE TABLE payments (
    id UUID PRIMARY KEY,
    order_id UUID NOT NULL,
    merchant_id UUID NOT NULL,
    requested_amount BIGINT NOT NULL,
    currency VARCHAR(3) NOT NULL,
    approved_amount BIGINT NOT NULL DEFAULT 0,
    canceled_amount BIGINT NOT NULL DEFAULT 0,
    status VARCHAR(30) NOT NULL,
    version BIGINT NOT NULL DEFAULT 0,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT uq_payments_order_id UNIQUE (order_id),
    CONSTRAINT fk_payments_order_snapshot
        FOREIGN KEY (order_id, merchant_id, requested_amount, currency)
        REFERENCES orders (id, merchant_id, order_amount, currency)
        ON UPDATE RESTRICT ON DELETE RESTRICT,
    CONSTRAINT ck_payments_positive_amount CHECK (requested_amount > 0),
    CONSTRAINT ck_payments_currency CHECK (currency = 'KRW'),
    CONSTRAINT ck_payments_approved_amount CHECK (approved_amount IN (0, requested_amount)),
    CONSTRAINT ck_payments_canceled_amount CHECK (canceled_amount >= 0 AND canceled_amount <= approved_amount),
    CONSTRAINT ck_payments_state CHECK (
        (status = 'READY' AND approved_amount = 0 AND canceled_amount = 0)
        OR (status = 'APPROVED' AND approved_amount = requested_amount AND canceled_amount = 0)
        OR (status = 'PARTIALLY_CANCELED' AND approved_amount = requested_amount
            AND canceled_amount > 0 AND canceled_amount < approved_amount)
        OR (status = 'CANCELED' AND approved_amount = requested_amount AND canceled_amount = approved_amount)
    )
);
