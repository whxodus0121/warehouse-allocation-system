package com.warehouse.inventory;

import java.util.List;
import java.util.Optional;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class InventoryRepository {

    private final JdbcClient jdbc;

    public InventoryRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<Inventory> findByProductIdAndWarehouseId(long productId, long warehouseId) {
        return jdbc.sql("""
                SELECT id, warehouse_id, product_id, physical_quantity, reserved_quantity
                FROM inventory
                WHERE product_id = :productId AND warehouse_id = :warehouseId
                """)
                .param("productId", productId)
                .param("warehouseId", warehouseId)
                .query(Inventory.class)
                .optional();
    }

    public List<Long> lockByIds(List<Long> ids) {
        return jdbc.sql("SELECT id FROM inventory WHERE id IN (:ids) ORDER BY id FOR UPDATE")
                .param("ids", ids).query(Long.class).list();
    }

    public int increaseReservedQuantity(long id, int quantity) {
        return increaseReservedQuantity(id, quantity, null);
    }

    public int increaseReservedQuantity(long id, int quantity, Long recoveringReservation) {
        return jdbc.sql("""
                UPDATE inventory
                SET reserved_quantity = reserved_quantity + :quantity
                WHERE id = :id AND :quantity > 0
                  AND physical_quantity - reserved_quantity
                      - protected_quantity(warehouse_id, product_id, :recovering) >= :quantity
                """)
                .param("recovering", recoveringReservation, java.sql.Types.BIGINT)
                .param("id", id)
                .param("quantity", quantity)
                .update();
    }

    public int decreaseReservedQuantity(long id, int quantity) {
        return jdbc.sql("""
                UPDATE inventory
                SET reserved_quantity = reserved_quantity - :quantity
                WHERE id = :id AND :quantity > 0 AND reserved_quantity >= :quantity
                """).param("id", id).param("quantity", quantity).update();
    }
}
