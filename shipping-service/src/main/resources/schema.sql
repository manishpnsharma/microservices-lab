CREATE TABLE IF NOT EXISTS shipments (
    order_id UUID PRIMARY KEY,
    tracking_reference VARCHAR(48) NOT NULL
);
