package com.warehouse.order;

import com.warehouse.common.ApiException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class OrderProgress {

    private final JdbcClient jdbc;

    public OrderProgress(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    // Caller owns the order lock. Keep items without shipments in the denominator.
    @Transactional(propagation = Propagation.MANDATORY)
    public String refresh(long orderId) {
        return jdbc.sql("""
                WITH items AS (
                    SELECT oi.id, oi.quantity-oi.cancelled_quantity AS required,
                           coalesce(sum(r.quantity),0) AS accounted,
                           count(*) FILTER (WHERE r.status='SHIPPED') AS dispatched,
                           coalesce(sum(r.quantity) FILTER (
                               WHERE r.status='SHIPPED' AND s.status='DELIVERED'),0) AS delivered
                    FROM order_items oi
                    LEFT JOIN reservations r ON r.order_item_id=oi.id
                        AND r.status IN ('HELD','CONFIRMED','SHIPPED','SHORTFALL')
                    LEFT JOIN shipments s ON s.id=r.shipment_id AND s.order_id=oi.order_id
                    WHERE oi.order_id=:id GROUP BY oi.id
                ), totals AS (
                    SELECT sum(required)=0 AS cancelled, bool_and(required=delivered) AS complete,
                           bool_or(dispatched>0) AS shipping, bool_and(accounted<=required) AS valid
                    FROM items
                )
                UPDATE orders o SET status=CASE WHEN t.cancelled THEN 'CANCELLED'
                    WHEN t.complete THEN 'DELIVERED' WHEN t.shipping THEN 'SHIPPING' ELSE o.status END
                FROM totals t WHERE o.id=:id AND t.valid AND o.status IN ('PENDING','CONFIRMED','SHIPPING')
                RETURNING o.status
                """).param("id", orderId).query(String.class).optional().orElseThrow(() ->
                new ApiException(HttpStatus.CONFLICT, "INVALID_STATE", "주문 상품별 유효 수량과 예약 상태를 확인해 주세요."));
    }
}
