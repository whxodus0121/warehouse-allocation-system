package com.warehouse.allocation;

import java.time.LocalDate;
import java.util.List;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class AllocationCandidateRepository {

    private final JdbcClient jdbc;

    public AllocationCandidateRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public List<Long> findInventoryIds(String region, List<Long> productIds) {
        return jdbc.sql("""
                SELECT i.id FROM inventory i
                JOIN warehouse_delivery_regions r ON r.warehouse_id = i.warehouse_id
                WHERE r.region_code = :region AND i.product_id IN (:products)
                ORDER BY i.id
                """).param("region", region).param("products", productIds).query(Long.class).list();
    }

    public List<AllocationService.Candidate> find(String region, List<Long> productIds, LocalDate start, LocalDate end) {
        return jdbc.sql("""
                SELECT i.id AS inventory_id, i.product_id, i.warehouse_id,
                       i.physical_quantity - i.reserved_quantity AS available_quantity,
                       c.id AS capacity_id, c.capacity_date, c.capacity - c.allocated_capacity AS available_capacity,
                       r.region_type = 'PRIMARY' AS primary_region, r.distance_km, r.estimated_minutes
                FROM inventory i
                JOIN warehouse_delivery_regions r ON r.warehouse_id = i.warehouse_id
                JOIN warehouse_capacities c ON c.warehouse_id = i.warehouse_id
                WHERE r.region_code = :region AND i.product_id IN (:products)
                  AND c.capacity_date BETWEEN :start AND :end
                """).param("region", region).param("products", productIds)
                .param("start", start).param("end", end)
                .query(AllocationService.Candidate.class).list();
    }
}
