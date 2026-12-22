package com.warehouse.order;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class OrderExpirationRepository {

    private final JdbcClient jdbc;

    public OrderExpirationRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public record DueOrder(long id, OffsetDateTime expiresAt) {}

    public record LockedOrder(long id, String status, OffsetDateTime expiresAt) {}

    public List<DueOrder> findDue(DueOrder after, int limit) {
        // A stable statement timestamp and the PENDING literal match the existing partial index.
        var query = jdbc.sql("""
                SELECT id, expires_at FROM orders
                WHERE status = 'PENDING' AND expires_at <= statement_timestamp()
                """ + (after == null ? "" : " AND (expires_at, id) > (:expiresAt, :afterId)") + """
                 ORDER BY expires_at, id LIMIT :limit
                """).param("limit", limit);
        if (after != null) {
            query.param("expiresAt", after.expiresAt()).param("afterId", after.id());
        }
        return query.query(DueOrder.class).list();
    }

    public Optional<LockedOrder> lock(long id) {
        return jdbc.sql("""
                SELECT id, status, expires_at FROM orders
                WHERE id = :id FOR UPDATE SKIP LOCKED
                """).param("id", id).query(LockedOrder.class).optional();
    }

    public OffsetDateTime databaseTime() {
        return jdbc.sql("SELECT clock_timestamp()").query(OffsetDateTime.class).single();
    }

    public void lockItems(long orderId) {
        jdbc.sql("SELECT id FROM order_items WHERE order_id = :id ORDER BY id FOR UPDATE")
                .param("id", orderId).query(Long.class).list();
    }

    public int markExpired(long id) {
        return jdbc.sql("UPDATE orders SET status = 'EXPIRED' WHERE id = :id AND status = 'PENDING' RETURNING status")
                .param("id", id).query(String.class).optional().filter("EXPIRED"::equals).isPresent() ? 1 : 0;
    }
}
