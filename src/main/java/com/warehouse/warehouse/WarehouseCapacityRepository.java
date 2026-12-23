package com.warehouse.warehouse;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class WarehouseCapacityRepository {

    private final JdbcClient jdbc;

    public WarehouseCapacityRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<WarehouseCapacity> findByWarehouseIdAndCapacityDate(long warehouseId, LocalDate capacityDate) {
        return jdbc.sql("""
                SELECT id, warehouse_id, capacity_date, capacity, allocated_capacity
                FROM warehouse_capacities
                WHERE warehouse_id = :warehouseId AND capacity_date = :capacityDate
                """)
                .param("warehouseId", warehouseId)
                .param("capacityDate", capacityDate)
                .query(WarehouseCapacity.class)
                .optional();
    }

    public List<Long> lockByIds(List<Long> ids) {
        if (ids.isEmpty()) return List.of();
        return jdbc.sql("SELECT id FROM warehouse_capacities WHERE id IN (:ids) ORDER BY id FOR UPDATE")
                .param("ids", ids).query(Long.class).list();
    }

    public int increaseAllocatedCapacity(long id, int quantity) {
        return jdbc.sql("""
                UPDATE warehouse_capacities
                SET allocated_capacity = allocated_capacity + :quantity
                WHERE id = :id AND :quantity > 0
                  AND capacity - allocated_capacity >= :quantity
                """)
                .param("id", id)
                .param("quantity", quantity)
                .update();
    }
}
