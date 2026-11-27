CREATE TABLE IF NOT EXISTS payments (
    order_id UUID PRIMARY KEY,
    sku VARCHAR(32) NOT NULL,
    amount_paise BIGINT NOT NULL CHECK (amount_paise > 0),
    outcome VARCHAR(10) NOT NULL CHECK (outcome IN ('APPROVED', 'DECLINED'))
);
