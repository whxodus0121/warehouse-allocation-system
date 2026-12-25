CREATE TABLE reallocation_jobs (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    reservation_id BIGINT NOT NULL UNIQUE REFERENCES reservations ON DELETE RESTRICT,
    status VARCHAR(16) NOT NULL DEFAULT 'PENDING'
        CHECK (status IN ('PENDING', 'COMPLETED', 'FAILED', 'CANCELLED')),
    retry_count INTEGER NOT NULL DEFAULT 0 CHECK (retry_count >= 0),
    next_retry_at TIMESTAMPTZ NOT NULL DEFAULT statement_timestamp(),
    last_error VARCHAR(64),
    created_at TIMESTAMPTZ NOT NULL DEFAULT statement_timestamp(),
    completed_at TIMESTAMPTZ,
    CHECK ((status = 'PENDING') = (completed_at IS NULL))
);

CREATE INDEX idx_reallocation_due ON reallocation_jobs (next_retry_at, id) WHERE status = 'PENDING';
CREATE INDEX idx_shortfall_source ON reservations (incoming_stock_id, priority_at, id)
    WHERE status = 'SHORTFALL';
CREATE INDEX idx_incoming_origin ON incoming_stocks (warehouse_id, product_id, id)
    WHERE status = 'RECEIVED';

-- Call in a new statement after locking the inventory row. Only the original warehouse
-- grants priority. A recovering reservation yields to earlier claims, never to itself.
CREATE FUNCTION protected_quantity(center BIGINT, product BIGINT, recovering BIGINT)
RETURNS BIGINT LANGUAGE SQL STABLE AS $$
    WITH claims AS (
        SELECT r.id, r.priority_at, r.quantity, (o.status = 'PENDING') AS unpaid
        FROM incoming_stocks s
        JOIN reservations r ON r.incoming_stock_id = s.id
        JOIN order_items oi ON oi.id = r.order_item_id
        JOIN orders o ON o.id = oi.order_id
        WHERE s.warehouse_id = center AND s.product_id = product AND s.status = 'RECEIVED'
          AND r.status = 'SHORTFALL' AND oi.product_id = product
          AND o.delivery_deadline > statement_timestamp()
          AND (o.status = 'CONFIRMED' OR (o.status = 'PENDING' AND o.expires_at > statement_timestamp()))
    )
    SELECT COALESCE(sum(c.quantity), 0)
    FROM claims c LEFT JOIN claims own ON own.id = recovering
    WHERE own.id IS NULL OR (c.unpaid, c.priority_at, c.id) < (own.unpaid, own.priority_at, own.id)
$$;
