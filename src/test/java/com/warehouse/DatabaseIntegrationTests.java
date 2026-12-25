package com.warehouse;

import java.math.BigDecimal;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.LocalDate;
import java.util.List;

import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;

import com.warehouse.customer.Customer;
import com.warehouse.customer.CustomerRepository;
import com.warehouse.inventory.IncomingStock;
import com.warehouse.inventory.IncomingStockRepository;
import com.warehouse.inventory.InventoryRepository;
import com.warehouse.order.Order;
import com.warehouse.order.OrderItem;
import com.warehouse.order.OrderRepository;
import com.warehouse.order.ShippingAddress;
import com.warehouse.product.Product;
import com.warehouse.product.ProductRepository;
import com.warehouse.warehouse.Warehouse;
import com.warehouse.warehouse.WarehouseCapacityRepository;
import com.warehouse.warehouse.WarehouseRepository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

@Import(PostgresTestConfiguration.class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "server.address=127.0.0.1")
@Transactional
class DatabaseIntegrationTests {

    private static final Instant CREATED = Instant.parse("2026-12-18T00:00:00Z");

    @Autowired JdbcClient jdbc;
    @Autowired EntityManager entityManager;
    @Autowired CustomerRepository customers;
    @Autowired ProductRepository products;
    @Autowired OrderRepository orders;
    @Autowired WarehouseRepository warehouses;
    @Autowired InventoryRepository inventory;
    @Autowired IncomingStockRepository incomingStocks;
    @Autowired WarehouseCapacityRepository capacities;

    private OffsetDateTime arrival;
    private long warehouseId;
    private long productId;

    @BeforeEach
    void createMasterData() {
        warehouseId = warehouses.save(new Warehouse("Test warehouse", "Test region", 20)).getId();
        productId = products.save(new Product("Test product", BigDecimal.TEN, Product.Status.ACTIVE)).getId();
    }

    @Test
    void orderAndItemsRoundTripWithAddressSnapshot() {
        Order saved = saveOrder();
        entityManager.clear();

        Order loaded = orders.findById(saved.getId()).orElseThrow();
        assertThat(loaded.getStatus()).isEqualTo(Order.Status.PENDING);
        assertThat(loaded.getShippingAddress()).isEqualTo(saved.getShippingAddress());
        assertThat(loaded.getExpiresAt()).isEqualTo(CREATED.plusSeconds(600));
        assertThat(loaded.getItems()).singleElement().satisfies(item -> {
            assertThat(item.getProductId()).isEqualTo(productId);
            assertThat(item.getUnitPrice()).isEqualByComparingTo("10.00");
            assertThat(item.getQuantity()).isEqualTo(2);
        });
    }

    @Test
    void jdbcReadsQuantitiesAndUpdatesOnlyWithinAvailableAmounts() {
        long inventoryId = insertInventory(5);
        long incomingId = insertIncoming();
        LocalDate date = LocalDate.of(2026, 12, 19);
        long capacityId = jdbc.sql("""
                INSERT INTO warehouse_capacities (warehouse_id, capacity_date, capacity)
                VALUES (?, ?, 10) RETURNING id
                """).params(warehouseId, date).query(Long.class).single();

        assertThat(inventory.increaseReservedQuantity(inventoryId, 5)).isOne();
        assertThat(inventory.increaseReservedQuantity(inventoryId, 1)).isZero();
        assertThat(inventory.increaseReservedQuantity(inventoryId, -1)).isZero();
        var stock = inventory.findByProductIdAndWarehouseId(productId, warehouseId).orElseThrow();
        assertThat(stock.physicalQuantity()).isEqualTo(5);
        assertThat(stock.reservedQuantity()).isEqualTo(5);

        assertThat(incomingStocks.increaseReservedQuantity(incomingId, 3)).isOne();
        assertThat(incomingStocks.increaseReservedQuantity(incomingId, 3)).isZero();
        var incoming = incomingStocks.findById(incomingId).orElseThrow();
        assertThat(incoming.expectedArrivalAt()).isEqualTo(arrival.toInstant());
        assertThat(incoming.status()).isEqualTo(IncomingStock.Status.SCHEDULED);
        assertThat(incoming.reservedQuantity()).isEqualTo(3);
        assertThat(incoming.receivedAt()).isNull();

        assertThat(capacities.increaseAllocatedCapacity(capacityId, 8)).isOne();
        assertThat(capacities.increaseAllocatedCapacity(capacityId, 3)).isZero();
        var capacity = capacities.findByWarehouseIdAndCapacityDate(warehouseId, date).orElseThrow();
        assertThat(capacity.allocatedCapacity()).isEqualTo(8);
    }

    @Test
    void rejectsDuplicateWarehouseProduct() {
        insertInventory(1);
        assertSqlState("23505", () -> insertInventory(1));
    }

    @Test
    void rejectsNegativePhysicalQuantity() {
        assertSqlState("23514", () -> insertInventory(-1));
    }

    @Test
    void rejectsUnknownProduct() {
        assertSqlState("23503", () -> jdbc.sql("""
                INSERT INTO inventory (warehouse_id, product_id, physical_quantity) VALUES (?, -1, 1)
                """).param(warehouseId).update());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void requiresExactlyOneReservationSource(boolean both) {
        long itemId = saveOrder().getItems().getFirst().getId();
        Long inventoryId = both ? insertInventory(5) : null;
        Long incomingId = both ? insertIncoming() : null;
        assertSqlState("23514", () -> jdbc.sql("""
                INSERT INTO reservations (order_item_id, inventory_id, incoming_stock_id,
                                          quantity, status, created_at, priority_at)
                VALUES (?, ?, ?, 1, 'HELD', now(), now())
                """).params(itemId, inventoryId, incomingId).update());
    }

    @Test
    void rejectsClosedIncomingStockWithReservedQuantity() {
        long incomingId = insertIncoming();
        assertSqlState("23514", () -> jdbc.sql("""
                UPDATE incoming_stocks SET status = 'CANCELLED', reserved_quantity = 1 WHERE id = ?
                """).param(incomingId).update());
    }

    @Test
    void rejectsCapacityOverflow() {
        assertSqlState("23514", () -> jdbc.sql("""
                INSERT INTO warehouse_capacities (warehouse_id, capacity_date, capacity, allocated_capacity)
                VALUES (?, CURRENT_DATE, 1, 2)
                """).param(warehouseId).update());
    }

    @Test
    void delayedIncomingStockWithoutNewArrivalTimeCannotBeReserved() {
        long id = insertIncoming();
        jdbc.sql("UPDATE incoming_stocks SET status = 'DELAYED', expected_arrival_at = NULL WHERE id = ?")
                .param(id).update();
        assertThat(incomingStocks.findById(id).orElseThrow().expectedArrivalAt()).isNull();
        assertThat(incomingStocks.increaseReservedQuantity(id, 1)).isZero();
    }

    @Test
    void rejectsDuplicateRegionEvenWhenRegionTypeChanges() {
        String sql = """
                INSERT INTO warehouse_delivery_regions
                    (warehouse_id, region_code, distance_km, estimated_minutes, region_type)
                VALUES (?, '001', 1.25, 5, ?)
                """;
        jdbc.sql(sql).params(warehouseId, "PRIMARY").update();
        assertSqlState("23505", () -> jdbc.sql(sql).params(warehouseId, "ALTERNATIVE").update());
    }

    @Test
    void idempotencyKeyIsUniqueWithinRequesterAndOperation() {
        String sql = """
                INSERT INTO idempotency_keys
                    (requester_id, operation, request_key, request_hash, created_at, expires_at)
                VALUES (?, ?, 'key', repeat('a', 64), now(), now() + interval '1 day')
                """;
        jdbc.sql(sql).params("customer-1", "create").update();
        jdbc.sql(sql).params("customer-2", "create").update();
        jdbc.sql(sql).params("customer-1", "cancel").update();
        assertSqlState("23505", () -> jdbc.sql(sql).params("customer-1", "create").update());
    }

    @Test
    void rejectsShippedReservationWithoutShipment() {
        long itemId = saveOrder().getItems().getFirst().getId();
        long inventoryId = insertInventory(1);
        assertSqlState("23514", () -> jdbc.sql("""
                INSERT INTO reservations (order_item_id, inventory_id, quantity, status, created_at, priority_at)
                VALUES (?, ?, 1, 'SHIPPED', now(), now())
                """).params(itemId, inventoryId).update());
    }

    @Test
    void rejectsDeliveryBeforeShipping() {
        long orderId = saveOrder().getId();
        assertSqlState("23514", () -> jdbc.sql("""
                INSERT INTO shipments (order_id, warehouse_id, scheduled_shipping_date,
                                       shipped_at, delivered_at, status)
                VALUES (?, ?, CURRENT_DATE, now(), now() - interval '1 hour', 'DELIVERED')
                """).params(orderId, warehouseId).update());
    }

    private Order saveOrder() {
        var customer = customers.save(new Customer("Test customer", "test-phone"));
        var address = new ShippingAddress("Recipient", "test-phone", "Test address", null, "12345", "001");
        var item = new OrderItem(productId, "Test product", BigDecimal.TEN, 2, 0);
        return orders.saveAndFlush(new Order(customer.getId(), Order.Status.PENDING, CREATED,
                CREATED.plusSeconds(600), CREATED.plusSeconds(3600), new BigDecimal("20.00"), address, List.of(item)));
    }

    private long insertInventory(int quantity) {
        return jdbc.sql("""
                INSERT INTO inventory (warehouse_id, product_id, physical_quantity)
                VALUES (?, ?, ?) RETURNING id
                """).params(warehouseId, productId, quantity).query(Long.class).single();
    }

    private long insertIncoming() {
        arrival = jdbc.sql("SELECT clock_timestamp() + interval '1 day'").query(OffsetDateTime.class).single();
        return jdbc.sql("""
                INSERT INTO incoming_stocks (warehouse_id, product_id, expected_quantity, expected_arrival_at, status)
                VALUES (?, ?, 5, ?, 'SCHEDULED') RETURNING id
                """).params(warehouseId, productId, arrival).query(Long.class).single();
    }

    private static void assertSqlState(String expected, Runnable operation) {
        var failure = assertThrows(DataIntegrityViolationException.class, operation::run);
        assertThat(failure.getMostSpecificCause()).isInstanceOfSatisfying(SQLException.class,
                sql -> assertThat(sql.getSQLState()).isEqualTo(expected));
    }
}
