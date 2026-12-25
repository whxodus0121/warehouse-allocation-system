package com.warehouse.reservation;

import java.util.List;

import com.warehouse.inventory.StockSource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
class ReservationExpirationRepository {

    private final JdbcClient jdbc;

    ReservationExpirationRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    record Row(long id, long orderItemId, long productId, int itemQuantity, int cancelledQuantity,
            Long inventoryId, Long incomingStockId, Long shipmentId, int quantity, String status,
            Long sourceProductId, Long originInventoryId) {
        StockSource source() { return new StockSource(inventoryId, incomingStockId); }
        boolean shortfall() { return "SHORTFALL".equals(status); }
    }

    List<Row> find(long orderId, boolean lock) {
        return jdbc.sql("""
                SELECT r.id, r.order_item_id, oi.product_id, oi.quantity AS item_quantity, oi.cancelled_quantity,
                       r.inventory_id, r.incoming_stock_id, r.shipment_id, r.quantity, r.status,
                       COALESCE(i.product_id, s.product_id) AS source_product_id, origin.id AS origin_inventory_id
                FROM reservations r JOIN order_items oi ON oi.id = r.order_item_id
                LEFT JOIN inventory i ON i.id = r.inventory_id
                LEFT JOIN incoming_stocks s ON s.id = r.incoming_stock_id
                LEFT JOIN inventory origin ON r.status='SHORTFALL' AND s.status='RECEIVED'
                    AND origin.product_id=s.product_id AND origin.warehouse_id=s.warehouse_id
                WHERE oi.order_id = :orderId
                ORDER BY r.id
                """ + (lock ? " FOR UPDATE OF r" : "")).param("orderId", orderId).query(Row.class).list();
    }

    private record Transition(Long inventoryId, Long incomingStockId, int quantity, String status) {}

    int expire(Row row) {
        var result = jdbc.sql("""
                UPDATE reservations SET status = 'EXPIRED'
                WHERE id = :id AND status = :previous AND inventory_id IS NOT DISTINCT FROM :inventoryId
                  AND incoming_stock_id IS NOT DISTINCT FROM :incomingId AND shipment_id IS NULL AND quantity = :quantity
                RETURNING inventory_id, incoming_stock_id, quantity, status
                """).param("id", row.id()).param("previous", row.status()).param("inventoryId", row.inventoryId())
                .param("incomingId", row.incomingStockId()).param("quantity", row.quantity()).query(Transition.class).optional();
        if (result.isEmpty() || !row.source().equals(new StockSource(result.get().inventoryId(), result.get().incomingStockId()))
                || result.get().quantity() != row.quantity() || !"EXPIRED".equals(result.get().status())) {
            throw new IllegalStateException("Reservation expiration state or quantity changed");
        }
        return result.get().quantity();
    }

    void cancelJobs(List<Long> reservationIds) {
        if (reservationIds.isEmpty()) return;
        jdbc.sql("""
                WITH locked AS (
                    SELECT id FROM reallocation_jobs WHERE reservation_id IN (:ids)
                      AND status IN ('PENDING','FAILED') ORDER BY id FOR UPDATE
                )
                UPDATE reallocation_jobs SET status='CANCELLED', completed_at=clock_timestamp()
                WHERE id IN (SELECT id FROM locked)
                """).param("ids", reservationIds).update();
    }
}
