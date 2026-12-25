package com.warehouse;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;

import com.warehouse.common.ApiException;
import com.warehouse.idempotency.IdempotencyService.StoredResponse;
import com.warehouse.inventory.ReceiptService;
import com.warehouse.order.CreateOrderRequest;
import com.warehouse.order.CreateOrderResponse;
import com.warehouse.order.OrderExpirationTransaction;
import com.warehouse.order.OrderService;
import com.warehouse.order.PaymentService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertThrows;

@Import(ExpirationTestConfiguration.class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"server.address=127.0.0.1", "warehouse.expiration.enabled=false",
                "spring.datasource.hikari.connection-init-sql=SET lock_timeout TO '20s'"})
class IncomingConcurrencyTests {

    @Autowired JdbcClient jdbc;
    @Autowired DataSource dataSource;
    @Autowired OrderService orders;
    @Autowired ReceiptService receipts;
    @Autowired PaymentService payments;
    @Autowired OrderExpirationTransaction expiration;
    @Autowired ObjectMapper json;

    private ExpirationTestData data;
    private long address;
    private long stock;
    private long incoming;

    @BeforeEach
    void setup() {
        data = new ExpirationTestData(jdbc);
        address = jdbc.sql("""
                INSERT INTO customer_addresses(customer_id,recipient_name,phone_number,address,postal_code,region_code)
                VALUES (?, 'Test', 'TEST', 'Test', '00000', 'TEST') RETURNING id
                """).param(data.customer).query(Long.class).single();
        jdbc.sql("""
                INSERT INTO warehouse_delivery_regions(warehouse_id,region_code,distance_km,estimated_minutes,region_type)
                VALUES (?, 'TEST', 5, 30, 'PRIMARY')
                """).param(data.warehouse).update();
        jdbc.sql("""
                UPDATE warehouse_capacities
                SET capacity_date=(clock_timestamp() AT TIME ZONE 'Asia/Seoul')::date + 1, allocated_capacity=0
                WHERE warehouse_id=?
                """).param(data.warehouse).update();
        stock = data.stock(data.warehouse, data.product, 0, 0);
        incoming = schedule(10);
    }

    @Test
    void competingOrdersCannotReserveMoreThanOneIncomingLot() throws Exception {
        int requests = 30;
        int full = 0;
        var start = new CountDownLatch(requests);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var results = new ArrayList<Future<CreateOrderResponse>>();
            for (int i = 0; i < requests; i++) {
                String key = "order-" + i;
                results.add(executor.submit(() -> {
                    start.countDown();
                    assertThat(start.await(10, TimeUnit.SECONDS)).isTrue();
                    return create(key, 1);
                }));
            }
            for (var result : results) {
                var order = result.get(30, TimeUnit.SECONDS);
                var item = order.items().getFirst();
                assertThat(item.reservedQuantity() + item.shortageQuantity()).isOne();
                assertThat(order.paymentAvailable()).isEqualTo(item.reservedQuantity() == 1);
                full += item.reservedQuantity();
            }
        }
        assertThat(full).isEqualTo(10);
        assertThat(data.orderCount("PENDING")).isEqualTo(requests);
        assertThat(count("SELECT reserved_quantity FROM incoming_stocks")).isEqualTo(10);
        assertThat(count("SELECT sum(quantity) FROM reservations WHERE status='HELD' AND incoming_stock_id IS NOT NULL"))
                .isEqualTo(10);
        assertThat(data.physical(stock)).isZero();
        assertThat(data.reserved(stock)).isZero();
        assertThat(data.allocated(data.warehouse)).isZero();
        System.out.printf("Incoming contention: orders=%d full=%d shortage=%d reserved=10 held=10%n",
                requests, full, requests - full);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void repeatedOperatorRequestsCompleteOneLotOnlyOnce(boolean sameKey) throws Exception {
        var responses = duringReceipt(sameKey ? "insert into idempotency_keys" : "from incoming_stocks", () -> {
            if (sameKey) return receive(incoming, "receive", 10);
            var failure = assertThrows(ApiException.class, () -> receive(incoming, "other", 10));
            assertThat(failure.status().value()).isEqualTo(409);
            assertThat(failure.code()).isEqualTo("INVALID_STATE");
            return null;
        });
        if (sameKey) assertThat(responses.waiting()).isEqualTo(responses.first());
        assertThat(count("SELECT count(*) FROM idempotency_keys")).isOne();
        assertReceived(10, 0);
        System.out.printf("Receipt duplicate: sameKey=%b statuses=200/%d physical=10%n", sameKey, sameKey ? 200 : 409);
    }

    @Test
    void paymentRechecksSourceAfterBlockedReceipt() throws Exception {
        long order = heldOrder();
        var result = duringReceipt("from incoming_stocks", () -> payments.pay(data.customer, order, "payment"));
        assertThat(result.waiting().status()).isEqualTo(200);
        assertReceived(10, 4);
        assertThat(data.status(order)).isEqualTo("CONFIRMED");
        assertThat(count("""
                SELECT sum(r.quantity) FROM reservations r JOIN shipments s ON s.id=r.shipment_id
                WHERE r.status='CONFIRMED' AND s.status='READY'
                """)).isEqualTo(4);
        assertThat(data.allocated(data.warehouse)).isEqualTo(4);
    }

    @Test
    void expirationReleasesTransferredStockExactlyOnceAfterBlockedReceipt() throws Exception {
        long order = heldOrder();
        jdbc.sql("""
                UPDATE orders SET created_at=statement_timestamp()-interval '11 minutes',
                    expires_at=statement_timestamp()-interval '1 minute' WHERE id=?
                """).param(order).update();
        var result = duringReceipt("from incoming_stocks", () -> expiration.expire(order));
        assertThat(result.waiting()).isTrue();
        assertThat(expiration.expire(order)).isFalse();
        assertReceived(10, 0);
        assertThat(data.status(order)).isEqualTo("EXPIRED");
        assertThat(count("SELECT sum(quantity) FROM reservations WHERE status='EXPIRED' AND inventory_id IS NOT NULL"))
                .isEqualTo(4);
        assertThat(data.allocated(data.warehouse)).isZero();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void creationUsesPhysicalStockWhenPreviouslyVisibleLotFinishesDuringLockWait(boolean existing) throws Exception {
        if (!existing) jdbc.sql("DELETE FROM inventory WHERE id=?").param(stock).update();
        // Without a physical row, hold the lot's first reservation to pause receipt after INSERT.
        if (!existing) heldOrder();
        var result = existing
                ? duringReceipt("from incoming_stocks", () -> create("new", 12))
                : behindReservation(() -> receive(incoming, "receive", 10), "from incoming_stocks",
                        () -> create("new", 12));
        assertThat(result.first().status()).isEqualTo(200);
        if (!existing) stock = count("SELECT id FROM inventory");
        var item = result.waiting().items().getFirst();
        assertThat(item.reservedQuantity()).isEqualTo(existing ? 10 : 6);
        assertThat(item.shortageQuantity()).isEqualTo(existing ? 2 : 6);
        assertThat(data.orderCount("PENDING")).isEqualTo(existing ? 1 : 2);
        assertThat(data.allocated(data.warehouse)).isZero();
        assertReceived(10, 10);
    }

    @Test
    void receiptWaitsForPaymentAndTransfersConfirmedReservation() throws Exception {
        long order = heldOrder();
        var result = behindReservation(() -> payments.pay(data.customer, order, "payment"),
                "from incoming_stocks", () -> receive(incoming, "receive", 10));
        assertThat(result.first().status()).isEqualTo(200);
        assertThat(result.waiting().status()).isEqualTo(200);
        assertThat(data.status(order)).isEqualTo("CONFIRMED");
        assertThat(count("""
                SELECT sum(r.quantity) FROM reservations r JOIN shipments s ON s.id=r.shipment_id
                WHERE r.status='CONFIRMED' AND s.status='READY' AND r.inventory_id IS NOT NULL
                """)).isEqualTo(4);
        assertThat(data.allocated(data.warehouse)).isEqualTo(4);
        assertReceived(10, 4);
    }

    @Test
    void receiptWaitsForExpirationAndLeavesExpiredReservationOnOriginalLot() throws Exception {
        long order = heldOrder();
        jdbc.sql("""
                UPDATE orders SET created_at=statement_timestamp()-interval '11 minutes',
                    expires_at=statement_timestamp()-interval '1 minute' WHERE id=?
                """).param(order).update();
        var result = behindReservation(() -> expiration.expire(order),
                "from incoming_stocks", () -> receive(incoming, "receive", 10));
        assertThat(result.first()).isTrue();
        assertThat(result.waiting().status()).isEqualTo(200);
        assertThat(expiration.expire(order)).isFalse();
        assertThat(data.status(order)).isEqualTo("EXPIRED");
        assertThat(jdbc.sql("""
                SELECT quantity FROM reservations WHERE status='EXPIRED' AND inventory_id IS NULL
                    AND incoming_stock_id=?
                """).param(incoming).query(Integer.class).single()).isEqualTo(4);
        assertThat(data.allocated(data.warehouse)).isZero();
        assertReceived(10, 0, 1);
    }

    @Test
    void competingFirstInsertWaitsForUncommittedInventoryAndReusesIt() throws Exception {
        jdbc.sql("DELETE FROM inventory WHERE id=?").param(stock).update();
        heldOrder();
        long second = schedule(7);
        var result = behindReservation(() -> receive(incoming, "first", 10),
                "insert into inventory", () -> receive(second, "second", 7));
        assertThat(result.first().status()).isEqualTo(200);
        assertThat(result.waiting().status()).isEqualTo(200);
        stock = count("SELECT id FROM inventory");
        assertReceived(17, 4);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void twoDifferentLotsIncreaseTheSameInventoryWithoutLostUpdates(boolean existingInventory) throws Exception {
        if (!existingInventory) jdbc.sql("DELETE FROM inventory WHERE id=?").param(stock).update();
        long second = schedule(7);
        var start = new CountDownLatch(2);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var results = new ArrayList<Future<StoredResponse>>();
            for (long id : List.of(incoming, second)) {
                results.add(executor.submit(() -> {
                    start.countDown();
                    assertThat(start.await(10, TimeUnit.SECONDS)).isTrue();
                    return receive(id, "receive-" + id, id == incoming ? 10 : 7);
                }));
            }
            for (var result : results) assertThat(result.get(15, TimeUnit.SECONDS).status()).isEqualTo(200);
        }
        long resultingStock = jdbc.sql("SELECT id FROM inventory WHERE warehouse_id=? AND product_id=?")
                .params(data.warehouse, data.product).query(Long.class).single();
        if (existingInventory) assertThat(resultingStock).isEqualTo(stock);
        stock = resultingStock;
        assertThat(count("SELECT count(*) FROM incoming_stocks WHERE status='RECEIVED'")).isEqualTo(2);
        assertThat(count("SELECT count(*) FROM idempotency_keys")).isEqualTo(2);
        assertReceived(17, 0);
    }

    private long schedule(int quantity) {
        return jdbc.sql("""
                INSERT INTO incoming_stocks(warehouse_id, product_id, expected_quantity, expected_arrival_at, status)
                SELECT warehouse_id, ?, ?, (capacity_date + time '09:00') AT TIME ZONE 'Asia/Seoul', 'SCHEDULED'
                FROM warehouse_capacities WHERE warehouse_id=? RETURNING id
                """).params(data.product, quantity, data.warehouse).query(Long.class).single();
    }

    private CreateOrderResponse create(String key, int quantity) {
        var request = new CreateOrderRequest(address, List.of(new CreateOrderRequest.Item(data.product, quantity)), null);
        var response = orders.create(data.customer, key, request);
        assertThat(response.status()).isEqualTo(201);
        return json.readValue(response.body(), CreateOrderResponse.class);
    }

    private long heldOrder() {
        var order = create("held", 4);
        assertThat(order.paymentAvailable()).isTrue();
        assertThat(count("SELECT reserved_quantity FROM incoming_stocks")).isEqualTo(4);
        return order.orderId();
    }

    private StoredResponse receive(long id, String key, int quantity) {
        return receipts.receive("operator", id, key, quantity);
    }

    private record Race<F, T>(F first, T waiting) {}

    private <T> Race<StoredResponse, T> duringReceipt(String waitingSql, Callable<T> competitor) throws Exception {
        var result = race("SELECT pg_backend_pid() FROM inventory WHERE id=? FOR UPDATE", stock,
                "from inventory", () -> receive(incoming, "receive", 10), waitingSql, competitor);
        assertThat(result.first().status()).isEqualTo(200);
        return result;
    }

    private <F, T> Race<F, T> behindReservation(Callable<F> first, String waitingSql, Callable<T> competitor)
            throws Exception {
        return race("SELECT pg_backend_pid() FROM reservations WHERE incoming_stock_id=? FOR UPDATE", incoming,
                "for update of r", first, waitingSql, competitor);
    }

    // Release the test lock only after observing blocker <- first transaction <- competing transaction.
    private <F, T> Race<F, T> race(String lockSql, long id, String firstSql, Callable<F> first,
            String waitingSql, Callable<T> competitor) throws Exception {
        try (var executor = Executors.newVirtualThreadPerTaskExecutor();
             var blocker = dataSource.getConnection()) {
            int pid = lock(blocker, lockSql, id);
            var leading = executor.submit(first);
            Future<T> waiting;
            try {
                int firstPid = awaitWaiter(pid, firstSql);
                waiting = executor.submit(competitor);
                awaitWaiter(firstPid, waitingSql);
            } finally {
                blocker.rollback();
            }
            return new Race<>(leading.get(15, TimeUnit.SECONDS), waiting.get(15, TimeUnit.SECONDS));
        }
    }

    private int lock(Connection connection, String sql, long id) throws SQLException {
        connection.setAutoCommit(false);
        try (var statement = connection.prepareStatement(sql)) {
            statement.setLong(1, id);
            try (var result = statement.executeQuery()) {
                assertThat(result.next()).isTrue();
                return result.getInt(1);
            }
        }
    }

    private int awaitWaiter(int blocker, String expectedSql) {
        return await().atMost(10, TimeUnit.SECONDS).until(() -> jdbc.sql("""
                SELECT pid FROM pg_stat_activity
                WHERE datname=current_database() AND wait_event_type='Lock' AND state='active'
                  AND ? = ANY(pg_blocking_pids(pid)) AND strpos(lower(query), ?) > 0
                """).params(blocker, expectedSql).query(Integer.class).optional().orElse(0), pid -> pid > 0);
    }

    private int count(String sql) {
        return jdbc.sql(sql).query(Integer.class).single();
    }

    private void assertReceived(int physical, int reserved) {
        assertReceived(physical, reserved, 0);
    }

    private void assertReceived(int physical, int reserved, int historicalRows) {
        assertThat(count("SELECT count(*) FROM incoming_stocks WHERE status <> 'RECEIVED' OR reserved_quantity <> 0"))
                .isZero();
        assertThat(count("SELECT sum(received_quantity) FROM incoming_stocks")).isEqualTo(physical);
        assertThat(data.physical(stock)).isEqualTo(physical);
        assertThat(data.reserved(stock)).isEqualTo(reserved);
        assertThat(count("SELECT count(*) FROM reservations WHERE incoming_stock_id IS NOT NULL"))
                .isEqualTo(historicalRows);
        assertThat(count("SELECT coalesce(sum(quantity),0) FROM reservations WHERE status IN ('HELD','CONFIRMED')"))
                .isEqualTo(reserved);
        System.out.printf("Receipt conserved: physical=%d reserved=%d incomingReserved=0%n", physical, reserved);
    }
}
