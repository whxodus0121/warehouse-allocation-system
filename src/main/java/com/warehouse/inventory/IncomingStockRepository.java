package com.warehouse.inventory;

import java.util.Optional;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class IncomingStockRepository {

    private final JdbcClient jdbc;

    public IncomingStockRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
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

    public int increaseReservedQuantity(long id, int quantity) {
        return jdbc.sql("""
                UPDATE incoming_stocks
                SET reserved_quantity = reserved_quantity + :quantity
                WHERE id = :id AND :quantity > 0
                  AND status IN ('SCHEDULED', 'DELAYED') AND expected_arrival_at IS NOT NULL
                  AND expected_quantity - reserved_quantity >= :quantity
                """)
                .param("id", id)
                .param("quantity", quantity)
                .update();
    }
}
