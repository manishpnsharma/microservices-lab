CREATE TABLE IF NOT EXISTS purchase_orders (
    id UUID PRIMARY KEY,
    sku VARCHAR(32) NOT NULL,
    quantity INTEGER NOT NULL CHECK (quantity > 0),
    order_status VARCHAR(20) NOT NULL CHECK (order_status IN ('PENDING', 'CONFIRMED', 'REJECTED'))
);

ALTER TABLE purchase_orders ADD COLUMN IF NOT EXISTS unit_price_paise BIGINT;

CREATE TABLE IF NOT EXISTS order_outbox (
    order_id UUID PRIMARY KEY,
    stage VARCHAR(10) NOT NULL CHECK (stage IN ('SHIP', 'NOTIFY', 'DONE')),
    attempts INTEGER NOT NULL DEFAULT 0,
    next_attempt_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    FOREIGN KEY (order_id) REFERENCES purchase_orders(id)
);

CREATE INDEX IF NOT EXISTS order_outbox_due_idx ON order_outbox(stage, next_attempt_at);
