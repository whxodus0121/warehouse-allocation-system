-- Dispatching one shipment does not remove paid priority from the remaining items.
CREATE OR REPLACE FUNCTION protected_quantity(center BIGINT, product BIGINT, recovering BIGINT)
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
          AND (o.status IN ('CONFIRMED','SHIPPING') OR (o.status = 'PENDING' AND o.expires_at > statement_timestamp()))
    )
    SELECT COALESCE(sum(c.quantity), 0)
    FROM claims c LEFT JOIN claims own ON own.id = recovering
    WHERE own.id IS NULL OR (c.unpaid, c.priority_at, c.id) < (own.unpaid, own.priority_at, own.id)
$$;
