package com.warehouse.inventory;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

import com.warehouse.common.ApiException;
import com.warehouse.inventory.ReceiptRepository.ActiveReservation;
import com.warehouse.inventory.ReceiptRepository.Incoming;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
class ShortReceiptRepository {

    private final JdbcClient jdbc;

    ShortReceiptRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    record Order(long id, String status, OffsetDateTime expiresAt) {}
    private record Item(long id, long orderId) {}
    record Shipment(long id, long orderId, Long capacityId) {}

    Map<Long, Order> lockOrdersByItem(long incomingId) {
        // The subquery only collects IDs. A new order can still appear before the lot is locked.
        var orders = jdbc.sql("""
                SELECT o.id, o.status, o.expires_at FROM orders o
                WHERE o.id IN (
                    SELECT oi.order_id FROM reservations r JOIN order_items oi ON oi.id=r.order_item_id
                    WHERE r.incoming_stock_id=? AND r.status IN ('HELD','CONFIRMED')
                ) ORDER BY o.id FOR UPDATE OF o
                """).param(incomingId).query(Order.class).list().stream()
                .collect(Collectors.toMap(Order::id, Function.identity()));
        if (orders.isEmpty()) return Map.of();
        return jdbc.sql("SELECT id, order_id FROM order_items WHERE order_id IN (:ids) ORDER BY id FOR UPDATE")
                .param("ids", orders.keySet()).query(Item.class).list().stream()
                .collect(Collectors.toMap(Item::id, item -> orders.get(item.orderId())));
    }

    Set<Long> lockCapacities(Incoming incoming) {
        return Set.copyOf(jdbc.sql("""
                SELECT c.id FROM warehouse_capacities c
                WHERE c.warehouse_id=? AND c.capacity_date IN (
                    SELECT s.scheduled_shipping_date FROM reservations r JOIN shipments s ON s.id=r.shipment_id
                    WHERE r.incoming_stock_id=? AND r.status='CONFIRMED'
                ) ORDER BY c.id FOR UPDATE OF c
                """).params(incoming.warehouseId(), incoming.id()).query(Long.class).list());
    }

    Map<Long, Shipment> lockShipments(List<Long> ids, long warehouseId) {
        if (ids.isEmpty()) return Map.of();
        return jdbc.sql("""
                SELECT s.id, s.order_id, c.id AS capacity_id FROM shipments s
                LEFT JOIN warehouse_capacities c ON c.warehouse_id=s.warehouse_id
                    AND c.capacity_date=s.scheduled_shipping_date
                WHERE s.id IN (:ids) AND s.warehouse_id=:warehouse AND s.status='READY'
                ORDER BY s.id FOR UPDATE OF s
                """).param("ids", ids).param("warehouse", warehouseId).query(Shipment.class).list().stream()
                .collect(Collectors.toMap(Shipment::id, Function.identity()));
    }

    OffsetDateTime databaseTime() {
        return jdbc.sql("SELECT clock_timestamp()").query(OffsetDateTime.class).single();
    }

    void transfer(ActiveReservation row, long inventoryId) {
        int count = jdbc.sql("""
                UPDATE reservations SET inventory_id=?, incoming_stock_id=NULL WHERE id=? AND status=?
                """).params(inventoryId, row.id(), row.status()).update();
        if (count != 1) throw ApiException.temporary();
    }

    void recordShortfall(ActiveReservation row, long incomingId, long inventoryId, int assigned) {
        int count = jdbc.sql("""
                UPDATE reservations SET status=?, shipment_id=? WHERE id=? AND status=?
                """).params(assigned == 0 ? "SHORTFALL" : "SUPERSEDED",
                        assigned == 0 ? null : row.shipmentId(), row.id(), row.status()).update();
        if (count != 1) throw ApiException.temporary();
        if (assigned == 0) return;

        count = jdbc.sql("""
                INSERT INTO reservations(order_item_id,inventory_id,incoming_stock_id,shipment_id,quantity,
                    status,created_at,priority_at)
                VALUES (?, ?, NULL, ?, ?, ?, clock_timestamp(), ?),
                       (?, NULL, ?, NULL, ?, 'SHORTFALL', clock_timestamp(), ?)
                """).params(row.orderItemId(), inventoryId, row.shipmentId(), assigned, row.status(), row.priorityAt(),
                        row.orderItemId(), incomingId, row.quantity() - assigned, row.priorityAt()).update();
        if (count != 2) throw ApiException.temporary();
    }

    void releaseCapacity(long capacityId, int quantity) {
        int count = jdbc.sql("""
                UPDATE warehouse_capacities c SET allocated_capacity=allocated_capacity-?
                WHERE c.id=? AND c.allocated_capacity-? >= (
                    SELECT COALESCE(sum(r.quantity),0)
                    FROM shipments s JOIN reservations r ON r.shipment_id=s.id
                    WHERE s.warehouse_id=c.warehouse_id AND s.scheduled_shipping_date=c.capacity_date
                      AND s.status='READY' AND r.status='CONFIRMED'
                )
                """).params(quantity, capacityId, quantity).update();
        if (count != 1) throw invalid();
    }

    void cancelEmptyShipments(List<Long> ids) {
        if (ids.isEmpty()) return;
        jdbc.sql("""
                UPDATE shipments s SET status='CANCELLED'
                WHERE s.id IN (:ids) AND s.status='READY' AND NOT EXISTS (
                    SELECT 1 FROM reservations r WHERE r.shipment_id=s.id AND r.status='CONFIRMED'
                )
                """).param("ids", ids).update();
    }

    void enqueue(long incomingId, int expectedRows) {
        int count = jdbc.sql("""
                INSERT INTO reallocation_jobs(reservation_id)
                SELECT id FROM reservations WHERE incoming_stock_id=? AND status='SHORTFALL'
                ORDER BY id
                """).param(incomingId).update();
        if (count != expectedRows) throw ApiException.temporary();
    }

    static ApiException invalid() {
        return new ApiException(HttpStatus.CONFLICT, "INVALID_STATE", "부족 입고 대상 주문과 예약, 배송 및 출고 용량을 확인해 주세요.");
    }
}
