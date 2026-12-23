package com.warehouse.reservation;

import java.time.OffsetDateTime;
import java.util.List;

import com.warehouse.common.ApiException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class PaymentReservationRepository {

    private final JdbcClient jdbc;

    public PaymentReservationRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public record Hold(long id, long orderItemId, long productId, Long inventoryId, int quantity,
            OffsetDateTime priorityAt, boolean valid, Integer reservedQuantity) {}

    // Include original inventory even when its warehouse no longer serves the address.
    public List<Long> inventoryIds(long orderId) {
        return jdbc.sql("""
                SELECT DISTINCT r.inventory_id FROM reservations r
                JOIN order_items oi ON oi.id = r.order_item_id
                WHERE oi.order_id = ? AND r.status = 'HELD' AND r.inventory_id IS NOT NULL
                """).param(orderId).query(Long.class).list();
    }

    public List<Hold> lockActive(long orderId) {
        return jdbc.sql("""
                SELECT r.id, r.order_item_id, oi.product_id, r.inventory_id, r.quantity, r.priority_at,
                    (r.status = 'HELD' AND r.shipment_id IS NULL AND r.incoming_stock_id IS NULL
                     AND r.inventory_id IS NOT NULL AND i.product_id = oi.product_id AND r.quantity > 0) AS valid,
                    i.reserved_quantity
                FROM reservations r JOIN order_items oi ON oi.id = r.order_item_id
                LEFT JOIN inventory i ON i.id = r.inventory_id
                WHERE oi.order_id = ? AND r.status NOT IN ('REALLOCATED','SUPERSEDED','EXPIRED','CANCELLED')
                ORDER BY r.id FOR UPDATE OF r
                """).param(orderId).query(Hold.class).list();
    }

    public void transition(Hold hold, Reservation.Status status, Long shipmentId) {
        int count = jdbc.sql("""
                UPDATE reservations SET status = ?, shipment_id = ?
                WHERE id = ? AND status = 'HELD' AND inventory_id = ? AND quantity = ?
                """).params(status.name(), shipmentId, hold.id(), hold.inventoryId(), hold.quantity()).update();
        if (count != 1) throw ApiException.temporary();
    }
}
