package com.warehouse;

import org.springframework.jdbc.core.simple.JdbcClient;

import static org.assertj.core.api.Assertions.assertThat;

// Fixtures use PostgreSQL statement time, independently of the order-creation test Clock.
final class ExpirationTestData {

    private final JdbcClient jdbc;
    final long customer;
    final long product;
    final long warehouse;

    ExpirationTestData(JdbcClient jdbc) {
        this.jdbc = jdbc;
        assertThat(jdbc.sql("SELECT current_database()").query(String.class).single())
                .isEqualTo("warehouse_expiration_test");
        jdbc.sql("""
                TRUNCATE reallocation_jobs, reservations, shipments, order_items, orders, inventory, incoming_stocks,
                    warehouse_capacities, warehouse_delivery_regions, warehouses, products,
                    customer_addresses, customers, idempotency_keys RESTART IDENTITY
                """).update();
        customer = jdbc.sql("INSERT INTO customers(name, phone_number) VALUES ('Test customer', 'TEST') RETURNING id")
                .query(Long.class).single();
        product = product();
        warehouse = warehouse();
    }

    long product() {
        return jdbc.sql("INSERT INTO products(name,unit_price,status) VALUES ('Test product',1,'ACTIVE') RETURNING id")
                .query(Long.class).single();
    }

    long warehouse() {
        long id = jdbc.sql("INSERT INTO warehouses(name,region,daily_capacity) VALUES ('Test center','TEST',100) RETURNING id")
                .query(Long.class).single();
        jdbc.sql("""
                INSERT INTO warehouse_capacities(warehouse_id,capacity_date,capacity,allocated_capacity)
                VALUES (?, CURRENT_DATE,100,4)
                """).param(id).update();
        return id;
    }

    long stock(long center, long productId, int physical, int reserved) {
        return jdbc.sql("""
                INSERT INTO inventory(warehouse_id,product_id,physical_quantity,reserved_quantity)
                VALUES (?,?,?,?) RETURNING id
                """).params(center,productId,physical,reserved).query(Long.class).single();
    }

    long order(String status, int expiresInSeconds) {
        return jdbc.sql("""
                WITH timing AS (SELECT statement_timestamp() + (? * interval '1 second') AS expiry)
                INSERT INTO orders(customer_id,status,created_at,expires_at,delivery_deadline,total_amount,
                    recipient_name,phone_number,address,postal_code,region_code)
                SELECT ?,?,expiry - interval '10 minutes',expiry,expiry + interval '1 day',0,
                    'Test','TEST','Test','00000','TEST' FROM timing RETURNING id
                """).params(expiresInSeconds,customer,status).query(Long.class).single();
    }

    void bulkDueOrders(int count) {
        jdbc.sql("""
                INSERT INTO orders(customer_id,status,created_at,expires_at,delivery_deadline,total_amount,
                    recipient_name,phone_number,address,postal_code,region_code)
                SELECT ?, 'PENDING', statement_timestamp() - interval '11 minutes',
                    statement_timestamp() - interval '1 minute', statement_timestamp() + interval '1 day',
                    0,'Test','TEST','Test','00000','TEST' FROM generate_series(1,?)
                """).params(customer,count).update();
    }

    long item(long orderId, long productId, int quantity) {
        return jdbc.sql("""
                INSERT INTO order_items(order_id,product_id,product_name,unit_price,quantity)
                VALUES (?,?,'Test',1,?) RETURNING id
                """).params(orderId,productId,quantity).query(Long.class).single();
    }

    long held(long itemId, long inventoryId, int quantity) {
        return jdbc.sql("""
                INSERT INTO reservations(order_item_id, inventory_id, quantity,status,created_at,priority_at)
                VALUES (?,?,?,'HELD',now(),now()) RETURNING id
                """).params(itemId,inventoryId,quantity).query(Long.class).single();
    }

    long incomingHeld(long itemId, int quantity) {
        long incoming = jdbc.sql("""
                INSERT INTO incoming_stocks(warehouse_id,product_id,expected_quantity,reserved_quantity,
                    expected_arrival_at,status) VALUES (?,?,10,?,now() + interval '1 day','SCHEDULED') RETURNING id
                """).params(warehouse,product,quantity).query(Long.class).single();
        return jdbc.sql("""
                INSERT INTO reservations(order_item_id,incoming_stock_id,quantity,status,created_at,priority_at)
                VALUES (?,?,?,'HELD',now(),now()) RETURNING id
                """).params(itemId,incoming,quantity).query(Long.class).single();
    }

    String status(long orderId) {
        return jdbc.sql("SELECT status FROM orders WHERE id=?").param(orderId).query(String.class).single();
    }

    String reservationStatus(long id) {
        return jdbc.sql("SELECT status FROM reservations WHERE id=?").param(id).query(String.class).single();
    }

    int reserved(long inventoryId) {
        return jdbc.sql("SELECT reserved_quantity FROM inventory WHERE id=?").param(inventoryId).query(Integer.class).single();
    }

    int physical(long inventoryId) {
        return jdbc.sql("SELECT physical_quantity FROM inventory WHERE id=?").param(inventoryId).query(Integer.class).single();
    }

    int allocated(long center) {
        return jdbc.sql("SELECT allocated_capacity FROM warehouse_capacities WHERE warehouse_id=?")
                .param(center).query(Integer.class).single();
    }

    long orderCount(String status) {
        return jdbc.sql("SELECT count(*) FROM orders WHERE status=?").param(status).query(Long.class).single();
    }
}
