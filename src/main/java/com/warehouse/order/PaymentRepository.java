package com.warehouse.order;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;

import com.warehouse.common.ApiException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
class PaymentRepository {

    private final JdbcClient jdbc;

    PaymentRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    record Snapshot(String status, OffsetDateTime expiresAt, OffsetDateTime deliveryDeadline, String regionCode) {}
    record Item(long id, long productId, int quantity, BigDecimal unitPrice) {}

    Snapshot lockOwnedOrder(long customerId, long orderId) {
        return jdbc.sql("""
                SELECT status, expires_at, delivery_deadline, region_code FROM orders
                WHERE id = ? AND customer_id = ? FOR UPDATE
                """).params(orderId, customerId).query(Snapshot.class).optional().orElseThrow(ApiException::notFound);
    }

    Instant databaseTime() {
        return jdbc.sql("SELECT clock_timestamp()").query(OffsetDateTime.class).single().toInstant();
    }

    List<Item> lockItems(long orderId) {
        return jdbc.sql("""
                SELECT id, product_id, quantity - cancelled_quantity AS quantity, unit_price
                FROM order_items WHERE order_id = ? ORDER BY id FOR UPDATE
                """).param(orderId).query(Item.class).list();
    }

    void confirm(long orderId) {
        if (jdbc.sql("UPDATE orders SET status='CONFIRMED' WHERE id=? AND status='PENDING'")
                .param(orderId).update() != 1) throw ApiException.temporary();
    }
}
