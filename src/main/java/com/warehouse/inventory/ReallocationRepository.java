package com.warehouse.inventory;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;

import com.warehouse.common.ApiException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
class ReallocationRepository {

    private final JdbcClient jdbc;

    ReallocationRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    record Job(long id, int retryCount, long reservationId, long orderId) {}
    record Order(String status, String regionCode, OffsetDateTime expiresAt, OffsetDateTime deliveryDeadline) {}
    record Claim(long orderItemId, long productId, int quantity, OffsetDateTime priorityAt, Long incomingStockId,
            Long originId, String status, boolean valid) {}
    record Ready(long id, long capacityId) {}

    List<Job> due(Long id, int limit) {
        return jdbc.sql("""
                SELECT j.id, j.retry_count, j.reservation_id, oi.order_id
                FROM reallocation_jobs j JOIN reservations r ON r.id=j.reservation_id
                JOIN order_items oi ON oi.id=r.order_item_id
                WHERE j.status='PENDING' AND j.next_retry_at<=statement_timestamp()
                  AND (CAST(:id AS bigint) IS NULL OR j.id=:id)
                ORDER BY j.next_retry_at,j.id LIMIT :limit
                """).param("id", id, java.sql.Types.BIGINT).param("limit", limit).query(Job.class).list();
    }

    Optional<Order> lockOrder(long orderId) {
        return jdbc.sql("""
                SELECT status, region_code, expires_at, delivery_deadline
                FROM orders WHERE id=? FOR UPDATE SKIP LOCKED
                """).param(orderId).query(Order.class).optional();
    }

    void lockItems(long orderId) {
        jdbc.sql("SELECT id FROM order_items WHERE order_id=? ORDER BY id FOR UPDATE")
                .param(orderId).query(Long.class).list();
    }

    Claim claim(Job job, boolean lock) {
        return jdbc.sql("""
                SELECT r.order_item_id, oi.product_id, r.quantity, r.priority_at, r.incoming_stock_id,
                       i.id AS origin_id, r.status,
                       (i.id IS NOT NULL AND s.status='RECEIVED' AND oi.product_id=s.product_id
                        AND r.shipment_id IS NULL AND oi.quantity-oi.cancelled_quantity >= (
                            SELECT COALESCE(sum(a.quantity),0) FROM reservations a WHERE a.order_item_id=oi.id
                              AND a.status IN ('SHORTFALL','HELD','CONFIRMED','SHIPPED')
                        )) AS valid
                FROM reservations r JOIN order_items oi ON oi.id=r.order_item_id
                LEFT JOIN incoming_stocks s ON s.id=r.incoming_stock_id
                LEFT JOIN inventory i ON i.product_id=s.product_id AND i.warehouse_id=s.warehouse_id
                WHERE oi.order_id=? AND r.id=?
                """ + (lock ? " FOR UPDATE OF r" : ""))
                .params(job.orderId(), job.reservationId()).query(Claim.class).single();
    }

    List<Ready> ready(long orderId) {
        return jdbc.sql("""
                SELECT s.id,c.id AS capacity_id FROM shipments s
                JOIN warehouse_capacities c ON c.warehouse_id=s.warehouse_id
                    AND c.capacity_date=s.scheduled_shipping_date
                WHERE s.order_id=? AND s.status='READY' ORDER BY s.id FOR UPDATE OF s
                """).param(orderId).query(Ready.class).list();
    }

    boolean lockJob(Job job) {
        return jdbc.sql("""
                SELECT id FROM reallocation_jobs
                WHERE id=? AND reservation_id=? AND status='PENDING' AND retry_count=?
                    AND next_retry_at<=statement_timestamp() FOR UPDATE SKIP LOCKED
                """).params(job.id(), job.reservationId(), job.retryCount()).query(Long.class).optional().isPresent();
    }

    OffsetDateTime now() {
        return jdbc.sql("SELECT clock_timestamp()").query(OffsetDateTime.class).single();
    }

    void transition(long reservationId, String status) {
        int count = jdbc.sql("UPDATE reservations SET status=? WHERE id=? AND status='SHORTFALL'")
                .params(status, reservationId).update();
        if (count != 1) throw ApiException.temporary();
    }

    void finish(long id, String status, String error) {
        int count = jdbc.sql("""
                UPDATE reallocation_jobs SET status=?, last_error=?, completed_at=clock_timestamp()
                WHERE id=? AND status='PENDING'
                """).params(status, error, id).update();
        if (count != 1) throw ApiException.temporary();
    }

    void defer(long id, OffsetDateTime next) {
        int count = jdbc.sql("""
                UPDATE reallocation_jobs SET next_retry_at=?, last_error='RESOURCE_UNAVAILABLE'
                WHERE id=? AND status='PENDING'
                """).params(next, id).update();
        if (count != 1) throw ApiException.temporary();
    }

    // No business locks here. A late error report must not overwrite a concurrent result.
    void failure(long id, int attempt, String code, boolean stop, long delayMillis) {
        jdbc.sql("""
                UPDATE reallocation_jobs j
                SET retry_count=retry_count+1, last_error=?, status=?,
                    completed_at=CASE WHEN ? THEN clock_timestamp() END,
                    next_retry_at=LEAST(clock_timestamp() + ? * interval '1 millisecond',
                        o.delivery_deadline, CASE WHEN o.status='PENDING' THEN o.expires_at END)
                FROM reservations r JOIN order_items oi ON oi.id=r.order_item_id JOIN orders o ON o.id=oi.order_id
                WHERE j.reservation_id=r.id AND j.id=? AND j.status='PENDING'
                  AND j.retry_count=? AND j.next_retry_at<=statement_timestamp()
                """).params(code, stop ? "FAILED" : "PENDING", stop, delayMillis, id, attempt).update();
    }
}
