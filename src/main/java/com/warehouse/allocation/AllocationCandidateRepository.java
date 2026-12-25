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

    public List<Long> findIncomingIds(String region, List<Long> productIds, LocalDate end) {
        return jdbc.sql("""
                SELECT s.id FROM incoming_stocks s
                JOIN warehouse_delivery_regions r ON r.warehouse_id = s.warehouse_id
                WHERE r.region_code = :region AND s.product_id IN (:products)
                  AND s.status IN ('SCHEDULED', 'DELAYED')
                  AND s.expected_arrival_at > statement_timestamp()
                  AND s.expected_arrival_at < :until
                ORDER BY s.id
                """).param("region", region).param("products", productIds)
                .param("until", end.plusDays(1).atStartOfDay(AllocationService.BUSINESS_ZONE).toOffsetDateTime())
                .query(Long.class).list();
    }

    public List<AllocationService.Candidate> find(String region, List<Long> productIds, LocalDate start, LocalDate end) {
        return find(region, productIds, start, end, null);
    }

    public List<AllocationService.Candidate> find(String region, List<Long> productIds, LocalDate start, LocalDate end,
            Long recoveringReservation) {
        return jdbc.sql("""
                SELECT i.inventory_id, i.product_id, i.warehouse_id, i.available_quantity,
                       c.id AS capacity_id, c.capacity_date, c.capacity - c.allocated_capacity AS available_capacity,
                       r.region_type = 'PRIMARY' AS primary_region, r.distance_km, r.estimated_minutes,
                       i.incoming_stock_id, i.expected_arrival_at
                FROM (
                    SELECT id AS inventory_id, product_id, warehouse_id,
                           CAST(GREATEST(0, physical_quantity - reserved_quantity
                               - protected_quantity(warehouse_id, product_id, :recovering)) AS integer) AS available_quantity,
                           NULL::bigint AS incoming_stock_id, NULL::timestamptz AS expected_arrival_at
                    FROM inventory
                    UNION ALL
                    SELECT NULL, product_id, warehouse_id, expected_quantity - reserved_quantity, id, expected_arrival_at
                    FROM incoming_stocks
                    WHERE status IN ('SCHEDULED','DELAYED') AND expected_arrival_at > statement_timestamp()
                      AND expected_arrival_at < :until
                ) i
                JOIN warehouse_delivery_regions r ON r.warehouse_id = i.warehouse_id
                JOIN warehouse_capacities c ON c.warehouse_id = i.warehouse_id
                WHERE r.region_code = :region AND i.product_id IN (:products)
                  AND c.capacity_date BETWEEN :start AND :end
                """).param("region", region).param("products", productIds)
                .param("start", start).param("end", end)
                .param("recovering", recoveringReservation, java.sql.Types.BIGINT)
                .param("until", end.plusDays(1).atStartOfDay(AllocationService.BUSINESS_ZONE).toOffsetDateTime())
                .query(AllocationService.Candidate.class).list();
    }
}
