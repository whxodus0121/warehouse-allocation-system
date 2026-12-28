package com.warehouse;

import java.util.List;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

import com.warehouse.warehouse.Warehouse;
import com.warehouse.warehouse.WarehouseRepository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

@Import(PostgresTestConfiguration.class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "server.address=127.0.0.1")
class SchemaIntegrationTests {

    @Autowired JdbcClient jdbc;

    @Test
    void migratesEmptyPostgresOnceAndPreservesAllCoreTables(@Autowired Flyway flyway) {
        assertThat(jdbc.sql("SHOW server_version_num").query(Integer.class).single()).isEqualTo(180007);
        assertThat(jdbc.sql("SELECT current_database()").query(String.class).single()).isEqualTo("warehouse_test");
        assertThat(flyway.info().applied()).extracting(m -> m.getVersion().toString()).containsExactly("1", "2", "3", "4");
        var tables = coreTables();
        assertThat(tables).containsExactlyInAnyOrder(
                "customers", "customer_addresses", "products", "warehouses", "warehouse_capacities",
                "inventory", "incoming_stocks", "orders", "order_items", "reservations", "shipments",
                "idempotency_keys", "warehouse_delivery_regions", "reallocation_jobs");

        assertThat(flyway.migrate().migrationsExecuted).isZero();
        assertThat(flyway.info().applied()).hasSize(4);
        assertThat(coreTables()).isEqualTo(tables);
    }

    @Test
    void jpaAndJdbcParticipateInTheSameRollback(@Autowired TransactionTemplate transactions,
                                                @Autowired WarehouseRepository warehouses) {
        long before = warehouses.count();
        String countCapacities = "SELECT count(*) FROM warehouse_capacities";
        long capacitiesBefore = jdbc.sql(countCapacities).query(Long.class).single();
        var warehouse = new Warehouse("Rollback", "Test region", 5);
        assertThrows(IllegalStateException.class, () -> transactions.executeWithoutResult(transaction -> {
            warehouses.saveAndFlush(warehouse);
            int inserted = jdbc.sql("""
                    INSERT INTO warehouse_capacities (warehouse_id, capacity_date, capacity)
                    VALUES (?, CURRENT_DATE, 5)
                    """).param(warehouse.getId()).update();
            assertThat(inserted).isOne();
            throw new IllegalStateException("Rollback probe");
        }));
        assertThat(warehouses.count()).isEqualTo(before);
        assertThat(jdbc.sql(countCapacities).query(Long.class).single()).isEqualTo(capacitiesBefore);
    }

    private List<String> coreTables() {
        return jdbc.sql("""
                SELECT table_name FROM information_schema.tables
                WHERE table_schema = 'public' AND table_type = 'BASE TABLE'
                  AND table_name <> 'flyway_schema_history'
                ORDER BY table_name
                """).query(String.class).list();
    }
}
