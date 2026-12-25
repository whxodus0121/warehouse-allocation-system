package com.warehouse.inventory;

import java.util.List;
import java.util.Optional;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class IncomingStockRepository {

    private final JdbcClient jdbc;

    public IncomingStockRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public boolean matchesActiveReservations(List<Long> ids) {
        return jdbc.sql("""
                SELECT NOT EXISTS (
                    SELECT 1 FROM incoming_stocks s
                    WHERE s.id IN (:ids) AND s.reserved_quantity <> (
                        SELECT COALESCE(sum(r.quantity), 0) FROM reservations r
                        WHERE r.incoming_stock_id = s.id AND r.status IN ('HELD', 'CONFIRMED')
                    )
                )
                """).param("ids", ids).query(Boolean.class).single();
    }

    public Optional<IncomingStock> findById(long id) {
        return jdbc.sql("""
                SELECT id, warehouse_id, product_id, expected_quantity, reserved_quantity,
                       received_quantity, expected_arrival_at, received_at, status
                FROM incoming_stocks
                WHERE id = :id
                """)
                .param("id", id)
                .query(IncomingStock.class)
                .optional();
    }

    public List<Long> lockByIds(List<Long> ids) {
        return jdbc.sql("SELECT id FROM incoming_stocks WHERE id IN (:ids) ORDER BY id FOR UPDATE")
                .param("ids", ids).query(Long.class).list();
    }

    public int decreaseReservedQuantity(long id, int quantity) {
        return jdbc.sql("""
                UPDATE incoming_stocks SET reserved_quantity = reserved_quantity - :quantity
                WHERE id = :id AND :quantity > 0 AND reserved_quantity >= :quantity
                  AND status IN ('SCHEDULED', 'DELAYED')
                """).param("id", id).param("quantity", quantity).update();
    }

    public int increaseReservedQuantity(long id, int quantity) {
        return jdbc.sql("""
                UPDATE incoming_stocks
                SET reserved_quantity = reserved_quantity + :quantity
                WHERE id = :id AND :quantity > 0
                  AND status IN ('SCHEDULED', 'DELAYED') AND expected_arrival_at > clock_timestamp()
                  AND expected_quantity - reserved_quantity >= :quantity
                """)
                .param("id", id)
                .param("quantity", quantity)
                .update();
    }
}
