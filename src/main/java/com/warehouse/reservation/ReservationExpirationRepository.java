package com.warehouse.reservation;

import java.util.List;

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
            Long inventoryProductId) {}

    List<Row> find(long orderId, boolean lock) {
        return jdbc.sql("""
                SELECT r.id, r.order_item_id, oi.product_id, oi.quantity AS item_quantity, oi.cancelled_quantity,
                       r.inventory_id, r.incoming_stock_id, r.shipment_id, r.quantity, r.status,
                       i.product_id AS inventory_product_id
                FROM reservations r JOIN order_items oi ON oi.id = r.order_item_id
                LEFT JOIN inventory i ON i.id = r.inventory_id
                WHERE oi.order_id = :orderId
                ORDER BY r.id
                """ + (lock ? " FOR UPDATE OF r" : "")).param("orderId", orderId).query(Row.class).list();
    }

    private record Transition(long inventoryId, int quantity, String status) {}

    int expire(Row row) {
        var result = jdbc.sql("""
                UPDATE reservations SET status = 'EXPIRED'
                WHERE id = :id AND status = 'HELD' AND inventory_id = :inventoryId
                  AND incoming_stock_id IS NULL AND shipment_id IS NULL AND quantity = :quantity
                RETURNING inventory_id, quantity, status
                """).param("id", row.id()).param("inventoryId", row.inventoryId())
                .param("quantity", row.quantity()).query(Transition.class).optional();
        if (result.isEmpty() || result.get().inventoryId() != row.inventoryId()
                || result.get().quantity() != row.quantity() || !"EXPIRED".equals(result.get().status())) {
            throw new IllegalStateException("Reservation expiration state or quantity changed");
        }
        return result.get().quantity();
    }
}
