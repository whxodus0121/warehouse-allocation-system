package com.warehouse;

import java.util.List;
import java.time.OffsetDateTime;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import javax.sql.DataSource;

import com.warehouse.common.ApiException;
import com.warehouse.idempotency.IdempotencyService.StoredResponse;
import com.warehouse.inventory.ReallocationScheduler;
import com.warehouse.inventory.ReceiptService;
import com.warehouse.order.CancellationRequest;
import com.warehouse.order.CancellationService;
import com.warehouse.order.OrderExpirationTransaction;
import com.warehouse.order.PaymentService;
import com.warehouse.shipment.ShipmentService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertThrows;

@Import(ExpirationTestConfiguration.class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"server.address=127.0.0.1", "warehouse.expiration.enabled=false",
                "spring.datasource.hikari.connection-init-sql=SET lock_timeout TO '20s'"})
class FulfillmentConcurrencyTests {

    @Autowired JdbcClient jdbc;
    @Autowired DataSource dataSource;
    @Autowired CancellationService cancellations;
    @Autowired ShipmentService shipments;
    @Autowired ReceiptService receipts;
    @Autowired OrderExpirationTransaction expiration;
    @Autowired PaymentService payments;
    @Autowired ReallocationScheduler recovery;

    private ExpirationTestData data;
    private long order;
    private long item;

    @BeforeEach
    void setup() {
        data = new ExpirationTestData(jdbc);
        route(data.warehouse);
        order = data.order("PENDING", 500);
        item = data.item(order, data.product, 4);
        jdbc.sql("""
                UPDATE orders SET total_amount=4, delivery_deadline=(
                    SELECT (capacity_date + time '20:00') AT TIME ZONE 'Asia/Seoul' FROM warehouse_capacities)
                """).update();
    }

    private void route(long warehouse) {
        jdbc.sql("""
                INSERT INTO warehouse_delivery_regions(warehouse_id,region_code,distance_km,estimated_minutes,region_type)
                VALUES (?, 'TEST', 5, 30, 'PRIMARY')
                """).param(warehouse).update();
        jdbc.sql("""
                UPDATE warehouse_capacities SET allocated_capacity=0,
                    capacity_date=(statement_timestamp() AT TIME ZONE 'Asia/Seoul')::date + 1 WHERE warehouse_id=?
                """).param(warehouse).update();
    }

    private long hold(long center, int quantity) {
        long stock = data.stock(center, data.product, 10, quantity);
        data.held(item, stock, quantity);
        return stock;
    }

    private void pay() {
        assertThat(payments.pay(data.customer, order, "pay").status()).isEqualTo(200);
    }

    private StoredResponse cancel() {
        return cancellations.cancel(data.customer, order, "cancel",
                new CancellationRequest(List.of(new CancellationRequest.Item(item, 4))));
    }

    private long scalar(String sql) {
        return jdbc.sql(sql).query(Long.class).single();
    }

    private void conflict(Supplier<StoredResponse> operation) {
        assertThat(assertThrows(ApiException.class, operation::get).status().value()).isEqualTo(409);
    }

    @Test
    void cancellationCannotRestoreDispatchedStock() throws Exception {
        long stock = hold(data.warehouse, 4);
        pay();
        DispatchTestData.schedule(jdbc, data.warehouse, 0);
        long shipment = scalar("SELECT id FROM shipments");
        race("inventory", stock, () -> assertThat(shipments.dispatch("operator", shipment, "send").status()).isEqualTo(200),
                "orders", () -> conflict(this::cancel));
        assertThat(data.status(order)).isEqualTo("SHIPPING");
        assertThat(data.physical(stock)).isEqualTo(6);
        assertThat(data.reserved(stock)).isZero();
        assertThat(data.allocated(data.warehouse)).isEqualTo(4);
        assertThat(scalar("SELECT cancelled_quantity FROM order_items")).isZero();
    }

    @Test
    void cancellationWaitsForPaymentAndReleasesNewlyBookedCapacity() throws Exception {
        long stock = hold(data.warehouse, 4);
        race("inventory", stock, this::pay, "orders", () -> assertThat(cancel().status()).isEqualTo(200));
        assertThat(data.status(order)).isEqualTo("CANCELLED");
        assertThat(data.allocated(data.warehouse)).isZero();
        assertThat(data.reserved(stock)).isZero();
        assertThat(data.physical(stock)).isEqualTo(10);
        assertThat(scalar("SELECT count(*) FROM shipments WHERE status='CANCELLED'")).isOne();
    }

    @Test
    void expirationWinsAndCancellationCannotReleaseStockAgain() throws Exception {
        long stock = hold(data.warehouse, 4);
        jdbc.sql("""
                UPDATE orders SET created_at=statement_timestamp()-interval '11 minutes',
                    expires_at=statement_timestamp()-interval '1 minute'
                """).update();
        race("inventory", stock, () -> assertThat(expiration.expire(order)).isTrue(),
                "orders", () -> conflict(this::cancel));
        assertThat(data.status(order)).isEqualTo("EXPIRED");
        assertThat(scalar("SELECT cancelled_quantity FROM order_items")).isZero();
        assertThat(data.reserved(stock)).isZero();
    }

    @Test
    void cancellationReleasesReplacementWhenWorkerWins() throws Exception {
        long stock = data.stock(data.warehouse, data.product, 4, 0);
        data.incomingHeld(item, 4);
        receipts.receive("operator", scalar("SELECT id FROM incoming_stocks"), "short", 0);
        race("inventory", stock, recovery::runOnce, "orders", () -> assertThat(cancel().status()).isEqualTo(200));
        assertThat(scalar("SELECT count(*) FROM reallocation_jobs WHERE status='COMPLETED'")).isOne();
        assertThat(data.status(order)).isEqualTo("CANCELLED");
        assertThat(data.reserved(stock)).isZero();
        assertThat(scalar("SELECT count(*) FROM reservations WHERE status IN ('HELD','SHORTFALL')")).isZero();
    }

    @Test
    void normalReceiptCanChangeSourceWhileCancellationIsWaiting() throws Exception {
        long stock = data.stock(data.warehouse, data.product, 0, 0);
        data.incomingHeld(item, 4);
        long lot = scalar("SELECT id FROM incoming_stocks");
        race("inventory", stock, () -> receipts.receive("operator", lot, "receive", 8),
                "incoming_stocks", () -> assertThat(cancel().status()).isEqualTo(200));
        assertThat(data.status(order)).isEqualTo("CANCELLED");
        assertThat(data.reserved(stock)).isZero();
        assertThat(data.physical(stock)).isEqualTo(8);
        assertThat(scalar("SELECT reserved_quantity FROM incoming_stocks")).isZero();
    }

    @Test
    void differentDeliveriesSerializeAndFinishOneOrder() throws Exception {
        hold(data.warehouse, 2);
        long second = data.warehouse();
        route(second);
        hold(second, 2);
        pay();
        DispatchTestData.schedule(jdbc, data.warehouse, 0);
        DispatchTestData.schedule(jdbc, second, 0);
        var ids = jdbc.sql("SELECT id FROM shipments ORDER BY id").query(Long.class).list();
        assertThat(ids).hasSize(2);
        for (long id : ids) shipments.dispatch("operator", id, "send-" + id);
        race("shipments", ids.getFirst(),
                () -> assertThat(shipments.deliver("operator", ids.getFirst(), "one").status()).isEqualTo(200),
                "orders", () -> assertThat(shipments.deliver("operator", ids.getLast(), "two").status()).isEqualTo(200));
        assertThat(data.status(order)).isEqualTo("DELIVERED");
        assertThat(scalar("SELECT count(*) FROM shipments WHERE status='DELIVERED'")).isEqualTo(2);
        assertThat(scalar("SELECT sum(physical_quantity) FROM inventory")).isEqualTo(16);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void duplicateDispatchAndDeliveryCannotApplyTwice(boolean sameKey) throws Exception {
        long stock = hold(data.warehouse, 4);
        pay();
        DispatchTestData.schedule(jdbc, data.warehouse, 0);
        long shipment = scalar("SELECT id FROM shipments");
        var blockedOn = sameKey ? "idempotency_keys" : "orders";
        race("inventory", stock, () -> assertThat(shipments.dispatch("operator", shipment, "send").status()).isEqualTo(200),
                blockedOn, () -> {
                    if (sameKey) assertThat(shipments.dispatch("operator", shipment, "send").status()).isEqualTo(200);
                    else conflict(() -> shipments.dispatch("operator", shipment, "again"));
                });
        race("shipments", shipment, () -> assertThat(shipments.deliver("operator", shipment, "done").status()).isEqualTo(200),
                blockedOn, () -> {
                    if (sameKey) assertThat(shipments.deliver("operator", shipment, "done").status()).isEqualTo(200);
                    else conflict(() -> shipments.deliver("operator", shipment, "again"));
                });
        assertThat(data.status(order)).isEqualTo("DELIVERED");
        assertThat(data.physical(stock)).isEqualTo(6);
        assertThat(data.reserved(stock)).isZero();
        assertThat(data.allocated(data.warehouse)).isEqualTo(4);
        assertThat(scalar("SELECT count(*) FROM idempotency_keys")).isEqualTo(3);
    }

    @ParameterizedTest
    @ValueSource(ints = {-1, 1})
    void wrongDispatchDayLeavesAllTablesUnchanged(int offset) {
        hold(data.warehouse, 4);
        pay();
        DispatchTestData.schedule(jdbc, data.warehouse, offset);
        long shipment = scalar("SELECT id FROM shipments");
        var before = snapshot();
        var error = assertThrows(ApiException.class, () -> shipments.dispatch("operator", shipment, "send"));
        assertThat(error.code()).isEqualTo("DISPATCH_DATE_MISMATCH");
        assertThat(snapshot()).isEqualTo(before);
        DispatchTestData.schedule(jdbc, data.warehouse, 0);
        assertThat(shipments.dispatch("operator", shipment, "send").status()).isEqualTo(200);
    }

    @Test
    void dispatchUsesDatabaseTimeAfterFinalShipmentLock() throws Exception {
        hold(data.warehouse, 4);
        pay();
        DispatchTestData.schedule(jdbc, data.warehouse, 0);
        long shipment = scalar("SELECT id FROM shipments");
        try (var workers = Executors.newVirtualThreadPerTaskExecutor(); var blocker = dataSource.getConnection()) {
            blocker.setAutoCommit(false);
            try (var statement = blocker.createStatement();
                    var lock = statement.executeQuery("SELECT pg_backend_pid() FROM shipments FOR UPDATE")) {
                assertThat(lock.next()).isTrue();
                var request = workers.submit(() -> shipments.dispatch("operator", shipment, "send"));
                waiter(lock.getInt(1), "shipments");
                var duringWait = jdbc.sql("SELECT clock_timestamp()").query(OffsetDateTime.class).single();
                blocker.commit();
                assertThat(request.get(15, TimeUnit.SECONDS).status()).isEqualTo(200);
                assertThat(jdbc.sql("SELECT shipped_at FROM shipments").query(OffsetDateTime.class).single())
                        .isAfterOrEqualTo(duringWait);
                assertThat(scalar("""
                        SELECT count(*) FROM shipments
                        WHERE scheduled_shipping_date=(shipped_at AT TIME ZONE 'Asia/Seoul')::date
                        """)).isOne();
            } finally {
                blocker.rollback();
            }
        }
    }

    @Test
    void priorDayDispatchCanBeReplayedAndDeliveredToday() {
        hold(data.warehouse, 4);
        pay();
        DispatchTestData.schedule(jdbc, data.warehouse, 0);
        long shipment = scalar("SELECT id FROM shipments");
        var sent = shipments.dispatch("operator", shipment, "send");
        jdbc.sql("""
                UPDATE shipments SET scheduled_shipping_date=scheduled_shipping_date-1,
                    shipped_at=shipped_at-interval '24 hours'
                """).update();
        jdbc.sql("UPDATE warehouse_capacities SET capacity_date=capacity_date-1").update();
        var before = snapshot();
        assertThat(shipments.dispatch("operator", shipment, "send")).isEqualTo(sent);
        assertThat(snapshot()).isEqualTo(before);
        assertThat(shipments.deliver("operator", shipment, "done").status()).isEqualTo(200);
        assertThat(data.status(order)).isEqualTo("DELIVERED");
    }

    @ParameterizedTest
    @ValueSource(strings = {"cancel", "dispatch", "deliver"})
    void failureSavingResponseRollsBackAllWritesAndSameKeyCanRetry(String operation) {
        hold(data.warehouse, 4);
        pay();
        long shipment = scalar("SELECT id FROM shipments");
        DispatchTestData.schedule(jdbc, data.warehouse, 0);
        if ("deliver".equals(operation)) shipments.dispatch("operator", shipment, "send");
        Supplier<StoredResponse> action = switch (operation) {
            case "cancel" -> this::cancel;
            case "dispatch" -> () -> shipments.dispatch("operator", shipment, "send");
            case "deliver" -> () -> shipments.deliver("operator", shipment, "deliver");
            default -> throw new AssertionError();
        };
        var before = snapshot();
        jdbc.sql("""
                CREATE FUNCTION fail_response() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    RAISE EXCEPTION 'injected fulfillment response failure';
                END $$
                """).update();
        try {
            jdbc.sql("""
                    CREATE TRIGGER reject_response AFTER UPDATE OF response_status ON idempotency_keys
                    FOR EACH ROW EXECUTE FUNCTION fail_response()
                    """).update();
            assertThatThrownBy(action::get).rootCause().hasMessageContaining("injected fulfillment response failure");
            assertThat(snapshot()).isEqualTo(before);
        } finally {
            jdbc.sql("DROP FUNCTION fail_response() CASCADE").update();
        }
        var result = action.get();
        assertThat(result.status()).isEqualTo(200);
        var committed = snapshot();
        assertThat(action.get()).isEqualTo(result);
        assertThat(snapshot()).isEqualTo(committed);
    }

    private List<String> snapshot() {
        return List.of("orders", "order_items", "inventory", "incoming_stocks", "reservations",
                "shipments", "warehouse_capacities", "reallocation_jobs", "idempotency_keys").stream()
                .map(table -> jdbc.sql("SELECT coalesce(jsonb_agg(t ORDER BY id)::text,'[]') FROM " + table + " t")
                        .query(String.class).single()).toList();
    }

    // Keep the first transaction blocked on a downstream row until the second waits on the first.
    private void race(String table, long id, Runnable first, String waitingTable, Runnable second) throws Exception {
        try (var workers = Executors.newVirtualThreadPerTaskExecutor(); var blocker = dataSource.getConnection()) {
            blocker.setAutoCommit(false);
            Future<?> leader;
            Future<?> follower;
            try (var lock = blocker.prepareStatement("SELECT pg_backend_pid() FROM " + table + " WHERE id=? FOR UPDATE")) {
                lock.setLong(1, id);
                try (var result = lock.executeQuery()) {
                    assertThat(result.next()).isTrue();
                    leader = workers.submit(first);
                    int leaderPid = waiter(result.getInt(1), table);
                    follower = workers.submit(second);
                    waiter(leaderPid, waitingTable);
                }
            } finally {
                blocker.rollback();
            }
            leader.get(15, TimeUnit.SECONDS);
            follower.get(15, TimeUnit.SECONDS);
        }
    }

    private int waiter(int blocker, String table) {
        return await().atMost(8, TimeUnit.SECONDS).until(() -> jdbc.sql("""
                SELECT pid FROM pg_stat_activity WHERE datname=current_database()
                  AND state='active' AND wait_event_type='Lock'
                  AND ? = ANY(pg_blocking_pids(pid)) AND strpos(lower(query),?) > 0
                """).params(blocker, table).query(Integer.class).optional().orElse(0), pid -> pid > 0);
    }
}
