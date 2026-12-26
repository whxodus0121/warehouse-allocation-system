package com.warehouse.order;

import java.time.OffsetDateTime;
import java.util.Collection;
import java.util.List;

import com.warehouse.common.ApiException;
import com.warehouse.inventory.StockSource;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
class CancellationRepository {

    private final JdbcClient jdbc;

    CancellationRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    record Row(long id, long orderItemId, int quantity, String status, Long inventoryId, Long incomingStockId,
            Long shipmentId, Long capacityId, Long originId, OffsetDateTime priorityAt, boolean valid) {
        boolean shortfall() { return "SHORTFALL".equals(status); }
        StockSource source() { return new StockSource(inventoryId, incomingStockId); }
    }

    List<Row> find(Collection<Long> ids, boolean lockTargets) {
        return jdbc.sql("""
                SELECT r.id, r.order_item_id, r.quantity, r.status, r.inventory_id, r.incoming_stock_id,
                       r.shipment_id, c.id AS capacity_id, origin.id AS origin_id, r.priority_at,
                       (oi.product_id=coalesce(i.product_id,s.product_id)
                        AND (r.status <> 'SHORTFALL' OR origin.id IS NOT NULL)
                        AND (r.status <> 'CONFIRMED' OR (c.id IS NOT NULL AND h.status='READY'
                             AND h.order_id=oi.order_id AND h.warehouse_id=coalesce(i.warehouse_id,s.warehouse_id)))
                       ) AS valid
                FROM reservations r JOIN order_items oi ON oi.id=r.order_item_id
                LEFT JOIN inventory i ON i.id=r.inventory_id
                LEFT JOIN incoming_stocks s ON s.id=r.incoming_stock_id
                LEFT JOIN inventory origin ON r.status='SHORTFALL' AND s.status='RECEIVED'
                    AND origin.warehouse_id=s.warehouse_id AND origin.product_id=s.product_id
                LEFT JOIN shipments h ON h.id=r.shipment_id
                LEFT JOIN warehouse_capacities c ON c.warehouse_id=h.warehouse_id
                    AND c.capacity_date=h.scheduled_shipping_date
                WHERE %s IN (:ids) AND r.status IN ('HELD','CONFIRMED','SHORTFALL','SHIPPED')
                ORDER BY r.id
                """.formatted(lockTargets ? "r.id" : "r.order_item_id") + (lockTargets ? " FOR UPDATE OF r" : ""))
                .param("ids", ids).query(Row.class).list();
    }

    void lockShipments(List<Long> ids, long orderId) {
        if (ids.isEmpty()) return;
        var locked = jdbc.sql("""
                SELECT id FROM shipments WHERE id IN (:ids) AND order_id=:order AND status='READY'
                ORDER BY id FOR UPDATE
                """).param("ids", ids).param("order", orderId).query(Long.class).list();
        if (!locked.equals(ids)) throw ApiException.temporary();
    }

    void lockJobs(List<Long> reservationIds) {
        if (reservationIds.isEmpty()) return;
        var jobs = jdbc.sql("""
                SELECT id FROM reallocation_jobs WHERE reservation_id IN (:ids)
                  AND status IN ('PENDING','FAILED') ORDER BY id FOR UPDATE
                """).param("ids", reservationIds).query(Long.class).list();
        if (jobs.size() != reservationIds.size()) throw invalid();
    }

    void cancelItem(long item, int quantity) {
        int count = jdbc.sql("""
                UPDATE order_items SET cancelled_quantity=cancelled_quantity+?
                WHERE id=? AND quantity-cancelled_quantity>=?
                """).params(quantity, item, quantity).update();
        if (count != 1) throw invalid();
    }

    void cancel(Row row, int quantity) {
        boolean split = quantity < row.quantity();
        int count = jdbc.sql("""
                UPDATE reservations SET status=? WHERE id=? AND status=? AND quantity=?
                """).params(split ? "SUPERSEDED" : "CANCELLED", row.id(), row.status(), row.quantity()).update();
        if (count != 1) throw ApiException.temporary();

        if (split) {
            child(row, quantity, "CANCELLED");
            long remaining = child(row, row.quantity() - quantity, row.status());
            if (row.shortfall()) {
                // Retain any backoff or manual-review state instead of resetting the retry budget.
                count = jdbc.sql("""
                        INSERT INTO reallocation_jobs(reservation_id,status,retry_count,next_retry_at,last_error,completed_at)
                        SELECT ?,status,retry_count,next_retry_at,last_error,completed_at FROM reallocation_jobs
                        WHERE reservation_id=? AND status IN ('PENDING','FAILED')
                        """).params(remaining, row.id()).update();
                if (count != 1) throw invalid();
            }
        }
        if (row.shortfall()) {
            count = jdbc.sql("""
                    UPDATE reallocation_jobs SET status='CANCELLED',completed_at=clock_timestamp()
                    WHERE reservation_id=? AND status IN ('PENDING','FAILED')
                    """).param(row.id()).update();
            if (count != 1) throw invalid();
        }
    }

    private long child(Row row, int quantity, String status) {
        return jdbc.sql("""
                INSERT INTO reservations(order_item_id,inventory_id,incoming_stock_id,shipment_id,quantity,
                    status,created_at,priority_at)
                VALUES (?,?,?,?,?,?,clock_timestamp(),?) RETURNING id
                """).params(row.orderItemId(), row.inventoryId(), row.incomingStockId(), row.shipmentId(),
                        quantity, status, row.priorityAt()).query(Long.class).single();
    }

    void releaseCapacity(long id, int quantity) {
        int count = jdbc.sql("""
                UPDATE warehouse_capacities c SET allocated_capacity=allocated_capacity-?
                WHERE c.id=? AND c.allocated_capacity-? >= (
                    SELECT coalesce(sum(r.quantity),0) FROM reservations r JOIN shipments s ON s.id=r.shipment_id
                    WHERE s.warehouse_id=c.warehouse_id AND s.scheduled_shipping_date=c.capacity_date
                      AND r.status IN ('CONFIRMED','SHIPPED')
                )
                """).params(quantity, id, quantity).update();
        if (count != 1) throw invalid();
    }

    void cancelEmptyShipments(List<Long> ids) {
        if (ids.isEmpty()) return;
        jdbc.sql("""
                UPDATE shipments s SET status='CANCELLED' WHERE id IN (:ids) AND status='READY'
                  AND NOT EXISTS (SELECT 1 FROM reservations r WHERE r.shipment_id=s.id AND r.status='CONFIRMED')
                """).param("ids", ids).update();
    }

    static ApiException invalid() {
        return new ApiException(HttpStatus.CONFLICT, "INVALID_STATE", "주문과 예약 상태 또는 취소 가능 수량을 확인해 주세요.");
    }
}
