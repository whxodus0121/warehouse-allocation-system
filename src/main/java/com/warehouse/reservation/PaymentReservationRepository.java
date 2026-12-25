package com.warehouse.reservation;

import java.time.OffsetDateTime;
import java.util.List;

import com.warehouse.common.ApiException;
import com.warehouse.inventory.StockSource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class PaymentReservationRepository {

    private final JdbcClient jdbc;

    public PaymentReservationRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public record Hold(long id, long orderItemId, long productId, Long inventoryId, int quantity,
            OffsetDateTime priorityAt, boolean valid, Integer reservedQuantity, Long incomingStockId) {
        public Hold(long id, long orderItemId, long productId, Long inventoryId, int quantity,
                OffsetDateTime priorityAt, boolean valid, Integer reservedQuantity) {
            this(id, orderItemId, productId, inventoryId, quantity, priorityAt, valid, reservedQuantity, null);
        }

        public StockSource source() {
            return new StockSource(inventoryId, incomingStockId);
        }
    }

    public List<Long> incomingIds(long orderId) {
        return jdbc.sql("""
                SELECT DISTINCT r.incoming_stock_id FROM reservations r
                JOIN order_items oi ON oi.id = r.order_item_id
                WHERE oi.order_id = ? AND r.status = 'HELD' AND r.incoming_stock_id IS NOT NULL
                """).param(orderId).query(Long.class).list();
    }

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
                    (r.status = 'HELD' AND r.shipment_id IS NULL AND r.quantity > 0
                     AND COALESCE(i.product_id, s.product_id) = oi.product_id
                     AND (s.id IS NULL OR s.status IN ('SCHEDULED','DELAYED'))) AS valid,
                    COALESCE(i.reserved_quantity, s.reserved_quantity) AS reserved_quantity, r.incoming_stock_id
                FROM reservations r JOIN order_items oi ON oi.id = r.order_item_id
                LEFT JOIN inventory i ON i.id = r.inventory_id
                LEFT JOIN incoming_stocks s ON s.id = r.incoming_stock_id
                WHERE oi.order_id = ? AND r.status NOT IN ('REALLOCATED','SUPERSEDED','EXPIRED','CANCELLED')
                ORDER BY r.id FOR UPDATE OF r
                """).param(orderId).query(Hold.class).list();
    }

    public void transition(Hold hold, Reservation.Status status, Long shipmentId) {
        int count = jdbc.sql("""
                UPDATE reservations SET status = ?, shipment_id = ?
                WHERE id = ? AND status = 'HELD' AND inventory_id IS NOT DISTINCT FROM ?
                  AND incoming_stock_id IS NOT DISTINCT FROM ? AND quantity = ?
                """).params(status.name(), shipmentId, hold.id(), hold.inventoryId(), hold.incomingStockId(), hold.quantity()).update();
        if (count != 1) throw ApiException.temporary();
    }
}
