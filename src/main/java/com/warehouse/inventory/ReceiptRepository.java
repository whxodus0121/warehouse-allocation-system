package com.warehouse.inventory;

import java.time.OffsetDateTime;
import java.util.List;

import com.warehouse.common.ApiException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
class ReceiptRepository {

    private final JdbcClient jdbc;

    ReceiptRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    record Incoming(long id, long warehouseId, long productId, int expectedQuantity, int reservedQuantity, String status) {}
    record ActiveReservation(long id, long orderItemId, Long shipmentId, String status,
            OffsetDateTime priorityAt, int quantity, boolean valid) {}

    boolean expectsShortage(long incomingId, int received) {
        return jdbc.sql("SELECT reserved_quantity > ? FROM incoming_stocks WHERE id = ?")
                .params(received, incomingId).query(Boolean.class).optional().orElseThrow(ApiException::notFound);
    }

    Incoming lockIncoming(long id) {
        return jdbc.sql("""
                SELECT id, warehouse_id, product_id, expected_quantity, reserved_quantity, status
                FROM incoming_stocks WHERE id = ? FOR UPDATE
                """).param(id).query(Incoming.class).optional().orElseThrow(ApiException::notFound);
    }

    long lockOrCreateInventory(Incoming incoming) {
        // Concurrent receipts for the same warehouse/product may both observe an absent row.
        jdbc.sql("""
                INSERT INTO inventory(warehouse_id, product_id, physical_quantity, reserved_quantity)
                VALUES (?, ?, 0, 0) ON CONFLICT (product_id, warehouse_id) DO NOTHING
                """).params(incoming.warehouseId(), incoming.productId()).update();
        return jdbc.sql("""
                SELECT id FROM inventory WHERE warehouse_id = ? AND product_id = ? FOR UPDATE
                """).params(incoming.warehouseId(), incoming.productId()).query(Long.class).optional()
                .orElseThrow(ApiException::temporary);
    }

    List<ActiveReservation> lockReservations(Incoming incoming) {
        // Only the shortage path separately locks the related orders, items and shipments.
        return jdbc.sql("""
                SELECT r.id, r.order_item_id, r.shipment_id, r.status, r.priority_at,
                    r.quantity, (r.status IN ('HELD', 'CONFIRMED') AND r.inventory_id IS NULL
                    AND oi.product_id = ? AND r.quantity <= oi.quantity - oi.cancelled_quantity
                    AND (r.shipment_id IS NULL OR (s.order_id = oi.order_id AND s.warehouse_id = ?
                        AND s.status = 'READY'))) AS valid
                FROM reservations r
                JOIN order_items oi ON oi.id = r.order_item_id
                LEFT JOIN shipments s ON s.id = r.shipment_id
                WHERE r.incoming_stock_id = ?
                  AND r.status NOT IN ('CANCELLED', 'EXPIRED', 'REALLOCATED', 'SUPERSEDED')
                ORDER BY r.id FOR UPDATE OF r
                """).params(incoming.productId(), incoming.warehouseId(), incoming.id())
                .query(ActiveReservation.class).list();
    }

    void addInventory(long inventoryId, int received, int reserved) {
        int count = jdbc.sql("""
                UPDATE inventory i SET physical_quantity = physical_quantity + ?, reserved_quantity = reserved_quantity + ?
                WHERE i.id = ? AND i.physical_quantity <= 2147483647 - ?
                  AND i.reserved_quantity = (
                      SELECT COALESCE(sum(r.quantity), 0) FROM reservations r
                      WHERE r.inventory_id = i.id AND r.status IN ('HELD', 'CONFIRMED')
                  )
                """).params(received, reserved, inventoryId, received).update();
        if (count != 1) {
            throw new ApiException(HttpStatus.CONFLICT, "INVALID_STATE", "실물 예약 합계와 입고 후 재고 수량 범위를 확인해 주세요.");
        }
    }

    void transfer(long incomingId, long inventoryId, int expectedRows) {
        int count = jdbc.sql("""
                UPDATE reservations SET inventory_id = ?, incoming_stock_id = NULL
                WHERE incoming_stock_id = ? AND inventory_id IS NULL AND status IN ('HELD', 'CONFIRMED')
                """).params(inventoryId, incomingId).update();
        if (count != expectedRows) throw ApiException.temporary();
    }

    void complete(long incomingId, int received, int reserved) {
        int count = jdbc.sql("""
                UPDATE incoming_stocks SET reserved_quantity = 0, received_quantity = ?,
                    received_at = clock_timestamp(), status = 'RECEIVED'
                WHERE id = ? AND status IN ('SCHEDULED', 'DELAYED') AND reserved_quantity = ?
                """).params(received, incomingId, reserved).update();
        if (count != 1) throw ApiException.temporary();
    }
}
