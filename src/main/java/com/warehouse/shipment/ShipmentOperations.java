package com.warehouse.shipment;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;

import com.warehouse.common.ApiException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
class ShipmentOperations {

    private final JdbcClient jdbc;

    ShipmentOperations(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    record Order(long id, String status) {}
    record Snapshot(long orderId, long warehouseId, LocalDate scheduledShippingDate, String status) {}
    record Line(long orderId, Long warehouseId, Long inventoryId, int quantity, String status, boolean valid) {}

    Order lockOrder(long id) {
        return jdbc.sql("""
                SELECT o.id,o.status FROM orders o JOIN shipments s ON s.order_id=o.id
                WHERE s.id=? FOR UPDATE OF o
                """).param(id).query(Order.class).optional().orElseThrow(ApiException::notFound);
    }

    void lockItems(long orderId, long shipmentId) {
        jdbc.sql("""
                SELECT id FROM order_items WHERE order_id=? AND id IN (
                    SELECT order_item_id FROM reservations WHERE shipment_id=?
                ) ORDER BY id FOR UPDATE
                """).params(orderId, shipmentId).query(Long.class).list();
    }

    Snapshot snapshot(long id, boolean lock) {
        return jdbc.sql("SELECT order_id, warehouse_id, scheduled_shipping_date, status FROM shipments WHERE id=?"
                + (lock ? " FOR UPDATE" : "")).param(id).query(Snapshot.class).optional()
                .orElseThrow(ApiException::temporary);
    }

    List<Long> incomingIds(long id) {
        return jdbc.sql("""
                SELECT DISTINCT incoming_stock_id FROM reservations
                WHERE shipment_id=? AND status='CONFIRMED' AND incoming_stock_id IS NOT NULL ORDER BY 1
                """).param(id).query(Long.class).list();
    }

    List<Long> inventoryIds(long id) {
        return jdbc.sql("""
                SELECT DISTINCT inventory_id FROM reservations
                WHERE shipment_id=? AND status='CONFIRMED' AND inventory_id IS NOT NULL ORDER BY 1
                """).param(id).query(Long.class).list();
    }

    void checkCapacity(Snapshot shipment) {
        int allocated = jdbc.sql("""
                SELECT allocated_capacity FROM warehouse_capacities
                WHERE warehouse_id=? AND capacity_date=? FOR UPDATE
                """).params(shipment.warehouseId(), shipment.scheduledShippingDate())
                .query(Integer.class).optional().orElseThrow(ShipmentOperations::invalid);
        // Read again after any wait. Used departures still count against the daily allocation.
        long used = jdbc.sql("""
                SELECT coalesce(sum(r.quantity),0) FROM reservations r JOIN shipments s ON r.shipment_id=s.id
                WHERE s.warehouse_id=? AND s.scheduled_shipping_date=? AND r.status IN ('CONFIRMED','SHIPPED')
                """).params(shipment.warehouseId(), shipment.scheduledShippingDate()).query(Long.class).single();
        if (allocated < used) throw invalid();
    }

    List<Line> lockReservations(long id) {
        return jdbc.sql("""
                SELECT oi.order_id, i.warehouse_id, r.inventory_id, r.quantity, r.status,
                    (i.id IS NOT NULL AND i.product_id=oi.product_id
                        AND r.quantity<=oi.quantity-oi.cancelled_quantity) AS valid
                FROM reservations r JOIN order_items oi ON oi.id=r.order_item_id
                LEFT JOIN inventory i ON i.id=r.inventory_id
                WHERE r.shipment_id=? AND r.status NOT IN ('CANCELLED','SUPERSEDED','REALLOCATED','EXPIRED')
                ORDER BY r.id FOR UPDATE OF r
                """).param(id).query(Line.class).list();
    }

    void deduct(long inventoryId, int quantity) {
        int count = jdbc.sql("""
                UPDATE inventory i SET physical_quantity=physical_quantity-:q, reserved_quantity=reserved_quantity-:q
                WHERE id=:id AND :q>0 AND reserved_quantity>=:q AND physical_quantity>=:q
                  AND reserved_quantity=(SELECT coalesce(sum(quantity),0) FROM reservations
                      WHERE inventory_id=i.id AND status IN ('HELD','CONFIRMED'))
                """).param("id", inventoryId).param("q", quantity).update();
        if (count != 1) throw invalid();
    }

    void shipReservations(long id, int expected) {
        int count = jdbc.sql("""
                UPDATE reservations SET status='SHIPPED'
                WHERE shipment_id=? AND status='CONFIRMED' AND inventory_id IS NOT NULL
                """).param(id).update();
        if (count != expected) throw ApiException.temporary();
    }

    OffsetDateTime databaseTime() {
        return jdbc.sql("SELECT clock_timestamp()").query(OffsetDateTime.class).single();
    }

    void dispatch(long id, OffsetDateTime shippedAt) {
        if (jdbc.sql("UPDATE shipments SET status='SHIPPED', shipped_at=? WHERE id=? AND status='READY'")
                .params(shippedAt, id).update() != 1) throw ApiException.temporary();
    }

    void deliver(long id) {
        if (jdbc.sql("UPDATE shipments SET status='DELIVERED', delivered_at=clock_timestamp() WHERE id=? AND status='SHIPPED'")
                .param(id).update() != 1) throw ApiException.temporary();
    }

    static ApiException invalid() {
        return new ApiException(HttpStatus.CONFLICT, "INVALID_STATE", "배송 상태와 예약 수량 및 출고 용량을 확인해 주세요.");
    }
}
