package load;

import java.nio.file.Files;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import javax.sql.DataSource;

import com.warehouse.WarehouseApplication;
import com.warehouse.common.ApiException;
import com.warehouse.idempotency.IdempotencyService.StoredResponse;
import com.warehouse.inventory.ReceiptService;
import com.warehouse.inventory.StockSource;
import com.warehouse.order.CancellationRequest;
import com.warehouse.order.CancellationService;
import com.warehouse.order.CreateOrderRequest;
import com.warehouse.order.OrderService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.testcontainers.postgresql.PostgreSQLContainer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

@SpringBootTest(classes={WarehouseApplication.class, LockTrial.class, LockTrialTests.Database.class},
        webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties={"server.address=127.0.0.1","warehouse.expiration.enabled=false",
                "warehouse.reallocation.enabled=false","spring.flyway.target=4"})
class LockTrialTests {
    @TestConfiguration(proxyBeanMethods=false)
    static class Database {
        @Bean @ServiceConnection
        PostgreSQLContainer postgres() {
            return new PostgreSQLContainer("postgres:18.7").withDatabaseName("order_load_isolated");
        }
    }

    @Autowired DataSource db;
    @Autowired JdbcClient jdbc;
    @Autowired LockTrial trial;
    @Autowired OrderService orders;
    @Autowired CancellationService cancellations;
    @Autowired ReceiptService receipts;
    private Instant deadline;

    @BeforeEach void seed() throws Exception {
        var day = LocalDate.now(OrderLoad.SEOUL).plusDays(1);
        deadline = day.atTime(20,0).atZone(OrderLoad.SEOUL).toInstant();
        try (var connection = db.getConnection(); var statement = connection.createStatement()) {
            statement.execute(Files.readString(OrderLoad.SOURCE.resolve("fixture.sql"))
                    .replace("@day", day.toString()).replace("@units", "1"));
        }
        trial.reset(LockTrial.Policy.B);
        trial.beforeLock = ignored -> {};
        trial.onLock = null;
    }

    private long number(String sql) { return jdbc.sql(sql).query(Long.class).single(); }

    private StoredResponse create(String key, int quantity) {
        return orders.create(1, key, new CreateOrderRequest(1L,
                List.of(new CreateOrderRequest.Item(1L, quantity)), deadline));
    }

    private void independent(Runnable action) {
        CompletableFuture.runAsync(action).orTimeout(10, TimeUnit.SECONDS).join();
    }

    private LockTrial.Trace retried() {
        return trial.results.stream().filter(t -> t.rollbacks > 0).findFirst().orElseThrow();
    }

    @AfterEach void checkCounters() {
        assertThat(number("""
                SELECT count(*) FROM inventory i WHERE i.reserved_quantity < 0 OR
                    i.physical_quantity < i.reserved_quantity + protected_quantity(i.warehouse_id,i.product_id,NULL)
                    OR i.reserved_quantity <> (SELECT coalesce(sum(quantity),0) FROM reservations
                        WHERE inventory_id=i.id AND status IN ('HELD','CONFIRMED'))
                """)).isZero();
        assertThat(number("""
                SELECT count(*) FROM incoming_stocks s WHERE s.reserved_quantity <>
                    (SELECT coalesce(sum(quantity),0) FROM reservations
                     WHERE incoming_stock_id=s.id AND status IN ('HELD','CONFIRMED'))
                """)).isZero();
        assertThat(number("SELECT count(*) FROM idempotency_keys WHERE response_status IS NULL")).isZero();
        assertThat(number("""
                SELECT count(*) FROM orders o JOIN order_items oi ON oi.order_id=o.id
                    LEFT JOIN reservations r ON r.order_item_id=oi.id
                    WHERE o.id>100 AND (o.expires_at<>o.created_at+interval '10 minutes'
                      OR (r.status='HELD' AND (r.priority_at<>r.created_at OR r.priority_at<o.created_at)))
                """)).isZero();
    }

    @Test void competingOrderTakesLastUnitAndBUsesFullLocksOnRetry() {
        var first = new AtomicInteger();
        trial.beforeLock = plan -> {
            if (first.getAndIncrement()==0) independent(() -> create("winner", 1));
        };
        var response = create("race", 1);
        assertThat(retried().attempts).isEqualTo(2);
        assertThat(retried().full).isOne();
        assertThat(retried().plan.deadline()).isEqualTo(deadline);
        assertThat(number("SELECT count(*) FROM reservations WHERE status='HELD'")).isEqualTo(2);
        assertThat(create("race", 1)).isEqualTo(response);
        assertThat(number("SELECT count(*) FROM orders WHERE id>100")).isEqualTo(2);
        assertThat(number("SELECT count(*) FROM idempotency_keys")).isEqualTo(2);
    }

    @Test void twoConsecutiveLossesConsumeOnlyThreeTransactions() {
        trial.reset(LockTrial.Policy.C);
        var caller = Thread.currentThread();
        var rivals = new AtomicInteger();
        trial.beforeLock = plan -> {
            if (Thread.currentThread()==caller) independent(() -> create("winner"+rivals.incrementAndGet(),1));
        };
        create("bounded", 1);
        var t = retried();
        assertThat(t.attempts).isEqualTo(3);
        assertThat(t.selective).isEqualTo(2);
        assertThat(t.full).isOne();
        assertThat(t.plan.allocations().getFirst().inventoryId()).isEqualTo(3);
        assertThat(number("SELECT count(*) FROM idempotency_keys")).isEqualTo(3);
    }

    @Test void cancellationFreesBetterCenterWithoutChangingValidPlan() {
        var order = OrderLoad.JSON.readTree(create("old",1).body());
        trial.beforeLock = plan -> independent(() -> cancellations.cancel(1,order.path("orderId").asLong(),
                "cancel",new CancellationRequest(List.of(new CancellationRequest.Item(
                        order.path("items").get(0).path("orderItemId").asLong(),1)))));
        create("keep",1);
        assertThat(number("SELECT inventory_id FROM reservations WHERE status='HELD'")).isEqualTo(2);
        assertThat(number("SELECT reserved_quantity FROM inventory WHERE id=1")).isZero();
    }

    @Test void receiptConvertsProposedIncomingBeforeLock() throws Exception {
        try (var c = db.getConnection(); var s = c.createStatement()) { TrialData.prepare(s,"inbound"); }
        trial.reset(LockTrial.Policy.C);
        var count = new AtomicInteger();
        trial.beforeLock = plan -> {
            if (count.getAndIncrement()==0) {
                assertThat(plan.allocations().getFirst().source().incoming()).isTrue();
                independent(() -> receipts.receive("operator",101,"receipt",1));
            }
        };
        orders.create(1,"receipt-race",new CreateOrderRequest(1L,
                List.of(new CreateOrderRequest.Item(2L,1)),deadline));
        assertThat(retried().selective).isEqualTo(2);
        assertThat(retried().full).isZero();
        assertThat(number("SELECT inventory_id FROM reservations WHERE status='HELD'")).isEqualTo(7);
    }

    @Test void increasedProtectionInvalidatesChoice() {
        trial.beforeLock = plan -> independent(() -> jdbc.sql("""
                DO $$ BEGIN
                    PERFORM id FROM orders WHERE id=1 FOR UPDATE;
                    UPDATE order_items SET quantity=2 WHERE id=1;
                    PERFORM id FROM incoming_stocks WHERE id=1 FOR UPDATE;
                    PERFORM id FROM inventory WHERE id=1 FOR UPDATE;
                    UPDATE reservations SET quantity=2 WHERE id=1;
                    UPDATE orders SET total_amount=200 WHERE id=1;
                END $$
                """).update());
        create("protect",1);
        assertThat(retried().full).isOne();
        assertThat(number("SELECT protected_quantity(1,1,NULL)")).isEqualTo(2);
        assertThat(number("SELECT inventory_id FROM reservations WHERE status='HELD'")).isEqualTo(2);
    }

    @Test void incomingBeforePhysicalAndSourcesSortedEvenWithSameNumericId() throws Exception {
        try (var c = db.getConnection(); var s = c.createStatement()) { TrialData.prepare(s,"inbound"); }
        var locks = new ArrayList<StockSource>();
        trial.onLock = locks::addAll;
        orders.create(1,"mixed",new CreateOrderRequest(1L,List.of(new CreateOrderRequest.Item(21L,1),
                new CreateOrderRequest.Item(4L,1),new CreateOrderRequest.Item(1L,1),
                new CreateOrderRequest.Item(2L,1)),deadline));
        assertThat(locks).containsExactly(new StockSource(null,101L),new StockSource(null,102L),
                new StockSource(1L,null),new StockSource(101L,null));
        assertThat(number("SELECT count(*) FROM reservations WHERE status='HELD'")).isEqualTo(4);
    }

    @Test void partialAndEmptyUseAllCandidatesAndKeepRequestedDeadline() {
        var partial = OrderLoad.JSON.readTree(create("partial",7).body());
        var none = OrderLoad.JSON.readTree(create("none",1).body());
        assertThat(partial.path("items").get(0).path("shortageQuantity").asInt()).isEqualTo(2);
        assertThat(none.path("items").get(0).path("reservedQuantity").asInt(-1)).isZero();
        for (var response : List.of(partial,none)) {
            assertThat(response.path("paymentAvailable").asBoolean(true)).isFalse();
            assertThat(Instant.parse(response.path("deliveryDeadline").asString())).isEqualTo(deadline);
        }
        assertThat(trial.results).allMatch(t -> !t.selected && t.acquired==5 && t.full==1 && t.rollbacks==0);
    }

    @Test void implicitDeadlineMatchesFullPlannerAndCapacityIsRechecked() {
        var request = new CreateOrderRequest(1L,List.of(new CreateOrderRequest.Item(1L,1)),null);
        trial.beforeLock = p -> independent(() ->
                jdbc.sql("UPDATE warehouse_capacities SET allocated_capacity=capacity WHERE warehouse_id=1").update());
        var response = OrderLoad.JSON.readTree(orders.create(1,"implicit",request).body());
        assertThat(retried().full).isOne();
        assertThat(Instant.parse(response.path("deliveryDeadline").asString())).isEqualTo(deadline);
        assertThat(number("SELECT inventory_id FROM reservations WHERE status='HELD'")).isEqualTo(2);
    }

    @Test void rejectedSecondHoldRollsBackFirstHoldAndClaimBeforeSameKeyRetry() {
        jdbc.sql("""
                CREATE SEQUENCE failed_once;
                CREATE FUNCTION reject_second() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    IF NEW.id=6 AND nextval('failed_once')=1 THEN RETURN NULL; END IF;
                    RETURN NEW;
                END $$;
                CREATE TRIGGER reject_hold BEFORE UPDATE ON inventory FOR EACH ROW EXECUTE FUNCTION reject_second()
                """).update();
        try {
            var request = new CreateOrderRequest(1L,List.of(new CreateOrderRequest.Item(1L,1),
                    new CreateOrderRequest.Item(2L,1)),deadline);
            var result = orders.create(1,"rollback",request);
            assertThat(retried().rollbacks).isOne();
            assertThat(orders.create(1,"rollback",request)).isEqualTo(result);
            assertThat(number("SELECT count(*) FROM orders WHERE id>100")).isOne();
            assertThat(number("SELECT count(*) FROM order_items WHERE id>100")).isEqualTo(2);
            assertThat(number("SELECT count(*) FROM reservations WHERE status='HELD'")).isEqualTo(2);
            assertThat(number("SELECT count(*) FROM idempotency_keys")).isOne();
            assertThat(number("SELECT sum(reserved_quantity) FROM inventory")).isEqualTo(2);
        } finally {
            jdbc.sql("DROP TRIGGER reject_hold ON inventory; DROP FUNCTION reject_second(); DROP SEQUENCE failed_once").update();
        }
    }

    @Test void duplicateWaitsOnClaimAndReplaysOneCommittedOrder() throws Exception {
        var ready = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        trial.beforeLock = plan -> {
            ready.countDown();
            try {
                if (!release.await(15,TimeUnit.SECONDS)) throw new AssertionError("No release");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError(e);
            }
        };
        var owner = CompletableFuture.supplyAsync(() -> create("shared",1));
        assertThat(ready.await(10,TimeUnit.SECONDS)).isTrue();
        var duplicate = CompletableFuture.supplyAsync(() -> create("shared",1));
        try {
            long until = System.nanoTime()+TimeUnit.SECONDS.toNanos(8);
            while (number("""
                    SELECT count(*) FROM pg_stat_activity
                    WHERE datname=current_database() AND query ILIKE '%insert into idempotency_keys%'
                      AND cardinality(pg_blocking_pids(pid))>0
                    """)==0) {
                if (System.nanoTime()>until) throw new AssertionError("No blocked insert");
                Thread.sleep(10);
            }
        } finally {
            release.countDown();
        }
        assertThat(owner.get(10,TimeUnit.SECONDS)).isEqualTo(duplicate.get(10,TimeUnit.SECONDS));
        assertThat(number("SELECT count(*) FROM reservations WHERE status='HELD'")).isOne();
        assertThat(number("SELECT count(*) FROM idempotency_keys")).isOne();
        assertThat(assertThrows(ApiException.class, () -> create("shared",2)).code())
                .isEqualTo("IDEMPOTENCY_KEY_CONFLICT");
    }
}
