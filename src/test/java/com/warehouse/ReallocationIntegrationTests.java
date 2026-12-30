package com.warehouse;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;

import javax.sql.DataSource;

import com.warehouse.common.ApiException;
import com.warehouse.inventory.ReallocationScheduler;
import com.warehouse.inventory.ReallocationTransaction;
import com.warehouse.inventory.ReceiptService;
import com.warehouse.order.CreateOrderRequest;
import com.warehouse.order.CreateOrderResponse;
import com.warehouse.order.OrderExpirationTransaction;
import com.warehouse.order.OrderService;
import com.warehouse.order.PaymentService;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

@Import(ExpirationTestConfiguration.class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"server.address=127.0.0.1", "warehouse.expiration.enabled=false"})
class ReallocationIntegrationTests {

    @Autowired io.micrometer.core.instrument.MeterRegistry meters;
    @Autowired JdbcClient jdbc;
    @Autowired ObjectMapper json;
    @Autowired OrderService orders;
    @Autowired PaymentService payments;
    @Autowired ReceiptService receipts;
    @Autowired OrderExpirationTransaction expiration;
    @Autowired ReallocationScheduler scheduler;
    @Autowired ReallocationTransaction transaction;

    private ExpirationTestData data;
    private LocalDate tomorrow;
    private long address;
    private long stock;

    @BeforeEach
    void setup() {
        data = new ExpirationTestData(jdbc);
        tomorrow = jdbc.sql("SELECT (clock_timestamp() AT TIME ZONE 'Asia/Seoul')::date + 1")
                .query(LocalDate.class).single();
        address = jdbc.sql("""
                INSERT INTO customer_addresses(customer_id,recipient_name,phone_number,address,postal_code,region_code)
                VALUES (?, 'Test', 'TEST', 'Test', '00000', 'TEST') RETURNING id
                """).param(data.customer).query(Long.class).single();
        route(data.warehouse, "PRIMARY");
        stock = data.stock(data.warehouse, data.product, 0, 0);
    }

    @Test
    void freshSchedulerRediscoversCommittedJobAndRecoversOnlyMissingUnitsBeforePayment() {
        var shortage = shortage(6, 2, false);
        var order = snapshot("orders");
        var kept = jdbc.sql("SELECT * FROM reservations WHERE status='HELD'").query().singleRow();
        assertThat(data.reserved(stock)).isEqualTo(2);
        assertThat(assertThrows(ApiException.class, () -> payments.pay(data.customer, shortage.order(), "pay"))
                .status().value()).isEqualTo(409);

        replenish(4);
        new ReallocationScheduler(transaction).runOnce();

        assertThat(job(shortage).status()).isEqualTo("COMPLETED");
        assertThat(job(shortage).completedAt()).isNotNull();
        assertThat(data.reservationStatus(shortage.reservation())).isEqualTo("REALLOCATED");
        assertThat(snapshot("orders")).isEqualTo(order);
        assertThat(jdbc.sql("SELECT * FROM reservations WHERE status='HELD'").query().listOfRows()).contains(kept);
        assertThat(number("SELECT count(DISTINCT priority_at) FROM reservations")).isOne();
        assertThat(number("SELECT sum(quantity) FROM reservations WHERE status='HELD'")).isEqualTo(6);
        assertThat(data.reserved(stock)).isEqualTo(6);
        assertThat(data.allocated(data.warehouse)).isZero();
        assertThat(number("SELECT count(*) FROM shipments")).isZero();
        assertThat(payments.pay(data.customer, shortage.order(), "pay").status()).isEqualTo(200);
        assertThat(data.allocated(data.warehouse)).isEqualTo(6);
    }

    @Test
    void paidRecoveryPrefersReusingReadyDepartureOverAddingANearerOne() {
        var shortage = shortage(5, 2, true);
        replenish(3);
        long other = data.warehouse();
        route(other, "PRIMARY");
        jdbc.sql("UPDATE warehouse_delivery_regions SET distance_km=1 WHERE warehouse_id=?").param(other).update();
        long alternative = data.stock(other, data.product, 3, 0);
        scheduler.runOnce();
        assertThat(job(shortage).status()).isEqualTo("COMPLETED");
        assertThat(data.reserved(stock)).isEqualTo(5);
        assertThat(data.reserved(alternative)).isZero();
        assertThat(data.allocated(data.warehouse)).isEqualTo(5);
        assertThat(number("SELECT count(*) FROM shipments")).isOne();
    }

    @Test
    void paidShortageCanCombineCentersAndReuseAnExistingReadyShipment() {
        var shortage = shortage(8, 2, true);
        var order = snapshot("orders");
        long shipment = number("SELECT id FROM shipments WHERE status='READY'");
        replenish(2);
        long other = data.warehouse();
        route(other, "ALTERNATIVE");
        long alternative = data.stock(other, data.product, 4, 0);

        scheduler.runOnce();

        assertThat(job(shortage).status()).isEqualTo("COMPLETED");
        assertThat(snapshot("orders")).isEqualTo(order);
        assertThat(data.reservationStatus(shortage.reservation())).isEqualTo("SUPERSEDED");
        assertThat(data.allocated(data.warehouse)).isEqualTo(4);
        assertThat(data.allocated(other)).isEqualTo(4);
        assertThat(data.reserved(stock)).isEqualTo(4);
        assertThat(data.reserved(alternative)).isEqualTo(4);
        assertThat(number("SELECT count(*) FROM shipments WHERE status='READY'")).isEqualTo(2);
        assertThat(number("SELECT sum(quantity) FROM reservations WHERE status='CONFIRMED' AND shipment_id=?",
                shipment)).isEqualTo(4);
        assertThat(number("""
                SELECT sum(r.quantity) FROM reservations r JOIN shipments s ON s.id=r.shipment_id
                JOIN inventory i ON i.id=r.inventory_id
                WHERE r.status='CONFIRMED' AND s.status='READY' AND s.warehouse_id=i.warehouse_id
                  AND s.order_id=? AND s.scheduled_shipping_date=?
                """, shortage.order(), tomorrow)).isEqualTo(8);
        assertThat(number("SELECT count(DISTINCT priority_at) FROM reservations")).isOne();
    }

    @Test
    void replacementLotKeepsPriorityThroughItsOwnReceiptAndUsesCapacityOnce() {
        var shortage = shortage(5, 0, true);
        long replacement = incoming(5);
        scheduler.runOnce();
        assertThat(job(shortage).status()).isEqualTo("COMPLETED");
        assertThat(number("SELECT reserved_quantity FROM incoming_stocks WHERE id=?", replacement)).isEqualTo(5);
        assertThat(number("SELECT quantity FROM reservations WHERE status='CONFIRMED' AND incoming_stock_id=?",
                replacement)).isEqualTo(5);
        assertThat(data.reserved(stock)).isZero();
        assertThat(data.allocated(data.warehouse)).isEqualTo(5);
        assertThat(receipts.receive("operator", replacement, "replacement", 5).status()).isEqualTo(200);
        assertThat(data.reserved(stock)).isEqualTo(5);
        assertThat(data.allocated(data.warehouse)).isEqualTo(5);
        assertThat(number("SELECT count(*) FROM shipments WHERE status='READY'")).isOne();
        assertThat(number("SELECT count(DISTINCT priority_at) FROM reservations")).isOne();
    }

    @Test
    void newOrdersOnlyLoseProtectedUnitsForTheSameOriginAndProduct() {
        shortage(5, 0, false);
        replenish(7);
        long other = data.warehouse();
        route(other, "ALTERNATIVE");
        long alternative = data.stock(other, data.product, 1, 0);
        long otherProduct = data.product();
        data.stock(data.warehouse, otherProduct, 4, 0);

        var item = order("same-product", data.product, 5).items().getFirst();
        assertThat(item.reservedQuantity()).isEqualTo(3);
        assertThat(item.shortageQuantity()).isEqualTo(2);
        assertThat(data.reserved(stock)).isEqualTo(2);
        assertThat(data.reserved(alternative)).isOne();
        assertThat(order("different-product", otherProduct, 4).paymentAvailable()).isTrue();
    }

    @Test
    void paymentCannotMoveAnotherHoldIntoProtectedStock() {
        shortage(5, 0, true);
        replenish(5);
        long other = data.warehouse();
        route(other, "ALTERNATIVE");
        long alternative = data.stock(other, data.product, 1, 0);
        var next = order("next", data.product, 1);
        assertThat(data.reserved(alternative)).isOne();
        jdbc.sql("UPDATE warehouse_capacities SET capacity=0 WHERE warehouse_id=?").param(other).update();

        assertThat(assertThrows(ApiException.class, () -> payments.pay(data.customer, next.orderId(), "retry"))
                .code()).isEqualTo("CAPACITY_UNAVAILABLE");
        assertThat(data.reserved(stock)).isZero();
        assertThat(data.reserved(alternative)).isOne();
        replenish(1);
        assertThat(payments.pay(data.customer, next.orderId(), "retry").status()).isEqualTo(200);
        assertThat(data.reserved(stock)).isOne();
        assertThat(data.reserved(alternative)).isZero();
    }

    @Test
    void juniorJobsCannotConsumeEarlierRightsEvenWhenRunFirst() {
        var later = shortage(2, 0, false);
        var earlier = shortage(2, 0, false);
        var tied = shortage(2, 0, false);
        var paid = shortage(2, 0, true);
        jdbc.sql("""
                UPDATE reservations SET priority_at=statement_timestamp() -
                    CASE WHEN id IN (?,?) THEN interval '2 minutes' WHEN id=? THEN interval '1 minute'
                         ELSE interval '0 minutes' END
                """).params(earlier.reservation(), tied.reservation(), later.reservation()).update();
        replenish(4);

        scheduler.process(later.job());
        scheduler.process(tied.job());
        assertThat(data.reserved(stock)).isZero();
        scheduler.process(earlier.job());
        scheduler.process(paid.job());

        assertThat(job(later).status()).isEqualTo("PENDING");
        assertThat(job(tied).status()).isEqualTo("PENDING");
        assertThat(job(earlier).status()).isEqualTo("COMPLETED");
        assertThat(job(paid).status()).isEqualTo("COMPLETED");
        assertThat(data.reserved(stock)).isEqualTo(4);
        assertThat(data.allocated(data.warehouse)).isEqualTo(2);
    }

    @Test
    void stockAndCapacityWaitsKeepEarlierAllocationsAndDoNotConsumeFailureBudget() {
        var shortage = shortage(6, 2, true);
        replenish(3);
        var before = businessRows();
        scheduler.runOnce();
        assertWaiting(shortage);
        assertThat(businessRows()).isEqualTo(before);
        var deferred = job(shortage);
        scheduler.runOnce();
        assertThat(job(shortage)).isEqualTo(deferred);

        replenish(1);
        jdbc.sql("UPDATE warehouse_capacities SET capacity=5").update();
        due(shortage);
        before = businessRows();
        scheduler.runOnce();
        assertWaiting(shortage);
        assertThat(businessRows()).isEqualTo(before);

        jdbc.sql("UPDATE warehouse_capacities SET capacity=6").update();
        due(shortage);
        scheduler.runOnce();
        assertThat(job(shortage).status()).isEqualTo("COMPLETED");
        assertThat(data.reserved(stock)).isEqualTo(6);
        assertThat(data.allocated(data.warehouse)).isEqualTo(6);
    }

    @Test
    void recoveryElsewhereReleasesProtectionAtOrigin() {
        var shortage = shortage(4, 0, false);
        replenish(2);
        jdbc.sql("UPDATE warehouse_capacities SET capacity=0").update();
        long other = data.warehouse();
        route(other, "ALTERNATIVE");
        long alternative = data.stock(other, data.product, 4, 0);

        scheduler.runOnce();

        assertThat(job(shortage).status()).isEqualTo("COMPLETED");
        assertThat(data.reserved(alternative)).isEqualTo(4);
        assertThat(data.reserved(stock)).isZero();
        jdbc.sql("UPDATE warehouse_capacities SET capacity=2 WHERE warehouse_id=?").param(data.warehouse).update();
        assertThat(order("after", data.product, 2).paymentAvailable()).isTrue();
        assertThat(data.reserved(stock)).isEqualTo(2);
    }

    @Test
    void overduePaidOrderKeepsRightsForManualReviewWithoutBlockingNewOrdersForever() {
        var shortage = shortage(4, 0, true);
        jdbc.sql("UPDATE orders SET delivery_deadline=clock_timestamp()-interval '1 minute'").update();
        replenish(4);
        scheduler.runOnce();
        assertThat(job(shortage).status()).isEqualTo("FAILED");
        assertThat(job(shortage).lastError()).isNotBlank();
        assertThat(data.status(shortage.order())).isEqualTo("CONFIRMED");
        assertThat(data.reservationStatus(shortage.reservation())).isEqualTo("SHORTFALL");
        assertThat(data.reserved(stock)).isZero();
        assertThat(order("new", data.product, 4).paymentAvailable()).isTrue();
    }

    @Test
    void expiredUnpaidOrderCannotRecoverAndExpirationOnlyReleasesRealHolds() {
        var shortage = shortage(6, 2, false);
        replenish(4);
        jdbc.sql("""
                UPDATE orders SET created_at=statement_timestamp()-interval '11 minutes',
                    expires_at=statement_timestamp()-interval '1 minute'
                """).update();
        scheduler.runOnce();
        assertThat(job(shortage).status()).isEqualTo("CANCELLED");
        expiration.expire(shortage.order());
        assertThat(data.status(shortage.order())).isEqualTo("EXPIRED");
        assertThat(data.reserved(stock)).isZero();
        assertThat(data.physical(stock)).isEqualTo(6);
        assertThat(number("SELECT sum(quantity) FROM reservations WHERE status='EXPIRED'")).isEqualTo(6);
        assertThat(order("after-expiry", data.product, 6).paymentAvailable()).isTrue();
    }

    @Test
    void corruptedProductStopsAutomaticRetryWithoutChangingStock() {
        var shortage = shortage(4, 0, false);
        replenish(4);
        jdbc.sql("UPDATE order_items SET product_id=?").param(data.product()).update();
        var before = businessRows();
        scheduler.runOnce();
        Job failed = job(shortage);
        assertThat(failed.status()).isEqualTo("FAILED");
        assertThat(failed.lastError()).isEqualTo("INVALID_STATE");
        scheduler.runOnce();
        assertThat(job(shortage)).isEqualTo(failed);
        assertThat(businessRows()).isEqualTo(before);
    }

    @Test
    void cancelledOrderTerminatesJobWithoutReopeningOnLateFailure() {
        var shortage = shortage(4, 0, false);
        jdbc.sql("UPDATE orders SET status='CANCELLED'").update();
        replenish(4);
        scheduler.runOnce();
        Job stopped = job(shortage);
        assertThat(stopped.status()).isEqualTo("CANCELLED");
        transaction.recordFailure(shortage.job(), stopped.retryCount(), true);
        assertThat(job(shortage)).isEqualTo(stopped);
        assertThat(data.reserved(stock)).isZero();
        assertThat(order("after-cancellation", data.product, 4).paymentAvailable()).isTrue();
    }

    @Test
    void oneFailedJobDoesNotRollBackOrBlockTheNextOrderInTheBatch() {
        var broken = shortage(4, 0, false);
        var valid = shortage(3, 0, false);
        replenish(7);
        jdbc.sql("UPDATE order_items SET product_id=? WHERE order_id=?")
                .params(data.product(), broken.order()).update();
        scheduler.runOnce();
        assertThat(job(broken).status()).isEqualTo("FAILED");
        assertThat(job(valid).status()).isEqualTo("COMPLETED");
        assertThat(data.reservationStatus(broken.reservation())).isEqualTo("SHORTFALL");
        assertThat(data.reserved(stock)).isEqualTo(3);
    }

    @Test
    void injectedDeadlockAtCompletionRollsBackWorkAndOnlyRetryMetadataCommits() {
        var shortage = shortage(4, 0, true);
        replenish(4);
        var before = businessRows();
        jdbc.sql("""
                CREATE FUNCTION fail_completion() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    RAISE EXCEPTION 'private database detail' USING ERRCODE='40P01';
                END $$
                """).update();
        try {
            jdbc.sql("""
                    CREATE TRIGGER reject_completion AFTER UPDATE ON reallocation_jobs
                    FOR EACH ROW WHEN (NEW.status='COMPLETED') EXECUTE FUNCTION fail_completion()
                    """).update();
            for (int attempt = 1; attempt <= 2; attempt++) {
                due(shortage);
                var start = now();
                scheduler.runOnce();
                var failed = job(shortage);
                assertThat(failed.status()).isEqualTo("PENDING");
                assertThat(failed.retryCount()).isEqualTo(attempt);
                assertThat(failed.lastError()).isEqualTo("DB_ERROR");
                assertThat(failed.nextRetryAt()).isBetween(start.plusSeconds(8L * attempt), now().plusSeconds(12L * attempt));
                assertThat(businessRows()).isEqualTo(before);
                transaction.recordFailure(shortage.job(), attempt - 1, true);
                assertThat(job(shortage)).isEqualTo(failed);
            }
        } finally {
            jdbc.sql("DROP FUNCTION fail_completion() CASCADE").update();
        }

        due(shortage);
        scheduler.runOnce();
        var completed = job(shortage);
        assertThat(completed.status()).isEqualTo("COMPLETED");
        assertThat(data.reserved(stock)).isEqualTo(4);
        assertThat(data.allocated(data.warehouse)).isEqualTo(4);
        var committed = businessRows();
        transaction.recordFailure(shortage.job(), completed.retryCount(), true);
        scheduler.process(shortage.job());
        assertThat(job(shortage)).isEqualTo(completed);
        assertThat(businessRows()).isEqualTo(committed);
    }

    @Test
    void unavailableFailureWriterLeavesCommittedJobDiscoverable() {
        var shortage = shortage(4, 0, true);
        replenish(4);
        var original = job(shortage);
        var before = businessRows();
        jdbc.sql("""
                CREATE FUNCTION reject_job_write() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    RAISE EXCEPTION 'simulated write interruption' USING ERRCODE='40001';
                END $$
                """).update();
        try {
            jdbc.sql("""
                    CREATE TRIGGER reject_job BEFORE UPDATE ON reallocation_jobs
                    FOR EACH ROW EXECUTE FUNCTION reject_job_write()
                    """).update();
            scheduler.runOnce();
            assertThat(job(shortage)).isEqualTo(original);
            assertThat(businessRows()).isEqualTo(before);
        } finally {
            jdbc.sql("DROP FUNCTION reject_job_write() CASCADE").update();
        }
        new ReallocationScheduler(transaction).runOnce();
        assertThat(job(shortage).status()).isEqualTo("COMPLETED");
        assertThat(data.reserved(stock)).isEqualTo(4);
    }

    @Test
    void exhaustedRetriesDoNotReopenTerminatedJobs() {
        var shortage = shortage(2, 0, false);
        jdbc.sql("UPDATE reallocation_jobs SET retry_count=5").update();
        transaction.recordFailure(shortage.job(), 5, true);
        var failed = job(shortage);
        assertThat(failed.retryCount()).isEqualTo(6);
        assertThat(failed.status()).isEqualTo("FAILED");
        transaction.recordFailure(shortage.job(), 6, true);
        assertThat(job(shortage)).isEqualTo(failed);
        assertThat(data.reservationStatus(shortage.reservation())).isEqualTo("SHORTFALL");
    }

    @Test
    void protectionUsesOnlyEarlierEligibleClaimsAndFallsBackToAllForUnknownOwners() {
        seedAndCheckClaims();
    }

    @Test
    void upgradeFromV3PreservesClaimsAndRecoveryResults(@Autowired DataSource source,
                                                        @Autowired TransactionTemplate transactions) {
        String schema = "protection_upgrade";
        Flyway.configure().dataSource(source).schemas(schema).defaultSchema(schema).target("3").load().migrate();
        var before = transactions.execute(status -> {
            jdbc.sql("SET LOCAL search_path TO protection_upgrade").update();
            data = new ExpirationTestData(jdbc);
            seedAndCheckClaims();
            return protectionSnapshot();
        });
        var upgrade = Flyway.configure().dataSource(source).schemas(schema).defaultSchema(schema).target("4").load();
        assertThat(upgrade.migrate().migrationsExecuted).isOne();
        assertThat(upgrade.migrate().migrationsExecuted).isZero();
        var after = transactions.execute(status -> {
            jdbc.sql("SET LOCAL search_path TO protection_upgrade").update();
            return protectionSnapshot();
        });
        assertThat(after).isEqualTo(before);
    }

    private List<String> protectionSnapshot() {
        var results = jdbc.sql("""
                SELECT protected_quantity(?,?,owner_id)::text
                FROM (SELECT id AS owner_id FROM reservations UNION ALL VALUES (NULL::bigint), (-1)) owners
                ORDER BY owner_id
                """).params(data.warehouse, data.product).query(String.class).list();
        assertThat(results).hasSize(11);
        assertThat(jdbc.sql("""
                SELECT provolatile='s' AND prorettype='bigint'::regtype
                       AND proargnames=ARRAY['center','product','recovering']
                FROM pg_proc WHERE oid='protected_quantity(bigint,bigint,bigint)'::regprocedure
                """).query(Boolean.class).single()).isTrue();
        return List.of(snapshot("orders"), snapshot("order_items"), snapshot("incoming_stocks"),
                snapshot("reservations"), results.toString());
    }

    private void seedAndCheckClaims() {
        long pending = claim(data.warehouse, data.product, "PENDING", "SHORTFALL", 7);
        long paid = claim(data.warehouse, data.product, "CONFIRMED", "SHORTFALL", 2);
        long shipping = claim(data.warehouse, data.product, "SHIPPING", "SHORTFALL", 3);
        long late = claim(data.warehouse, data.product, "CONFIRMED", "SHORTFALL", 11);
        long expired = claim(data.warehouse, data.product, "PENDING", "SHORTFALL", 13);
        long cancelled = claim(data.warehouse, data.product, "CONFIRMED", "CANCELLED", 5);
        claim(data.warehouse, data.product, "PENDING", "EXPIRED", 17);
        long elsewhere = claim(data.warehouse(), data.product, "CONFIRMED", "SHORTFALL", 19);
        long otherProduct = claim(data.warehouse, data.product(), "CONFIRMED", "SHORTFALL", 23);
        jdbc.sql("""
                UPDATE orders SET delivery_deadline=statement_timestamp()-interval '1 minute'
                WHERE id=(SELECT oi.order_id FROM order_items oi JOIN reservations r ON r.order_item_id=oi.id
                          WHERE r.id=?)
                """).param(late).update();
        jdbc.sql("""
                UPDATE orders SET created_at=statement_timestamp()-interval '11 minutes',
                                  expires_at=statement_timestamp()-interval '1 minute'
                WHERE id=(SELECT oi.order_id FROM order_items oi JOIN reservations r ON r.order_item_id=oi.id
                          WHERE r.id=?)
                """).param(expired).update();
        // All priority timestamps tie. The unpaid reservation has the smallest ID.
        assertThat(number("SELECT protected_quantity(?,?,NULL)",data.warehouse,data.product)).isEqualTo(12);
        assertThat(number("SELECT protected_quantity(?,?,?)",data.warehouse,data.product,paid)).isZero();
        assertThat(number("SELECT protected_quantity(?,?,?)",data.warehouse,data.product,shipping)).isEqualTo(2);
        assertThat(number("SELECT protected_quantity(?,?,?)",data.warehouse,data.product,pending)).isEqualTo(5);
        for (long inactive : List.of(late,expired,cancelled,elsewhere,otherProduct,-1L)) {
            assertThat(number("SELECT protected_quantity(?,?,?)",data.warehouse,data.product,inactive)).isEqualTo(12);
        }
        assertThat(number("SELECT protected_quantity(?,?,NULL)",data.warehouse(),data.product)).isZero();
    }

    private long claim(long warehouse, long product, String orderStatus, String status, int quantity) {
        long item = data.item(data.order(orderStatus, 500), product, quantity);
        return number("""
                WITH lot AS (
                    INSERT INTO incoming_stocks(warehouse_id,product_id,expected_quantity,received_quantity,
                                                received_at,status)
                    VALUES (?,?,?,0,statement_timestamp(),'RECEIVED') RETURNING id
                )
                INSERT INTO reservations(order_item_id,incoming_stock_id,quantity,status,created_at,priority_at)
                SELECT ?,id,?,?,statement_timestamp(),timestamptz '2025-01-01 00:00:00+00' FROM lot
                RETURNING id
                """, warehouse,product,quantity,item,quantity,status);
    }

    @Test
    void jobGaugesReflectCommittedStates() {
        var job = shortage(3, 1, false);
        var pending = meters.get("warehouse.reallocation.jobs").tag("status", "PENDING").gauge();
        var failed = meters.get("warehouse.reallocation.jobs").tag("status", "FAILED").gauge();
        assertThat(pending.value()).isEqualTo(1);
        assertThat(failed.value()).isZero();
        jdbc.sql("UPDATE reallocation_jobs SET status='FAILED', completed_at=clock_timestamp() WHERE id=?")
                .param(job.job()).update();
        org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(10))
                .until(() -> pending.value() == 0 && failed.value() == 1);
    }

    private record Shortage(long job, long reservation, long order) {}
    private record Job(String status, int retryCount, OffsetDateTime nextRetryAt, String lastError,
                       OffsetDateTime completedAt) {}

    private Shortage shortage(int quantity, int received, boolean paid) {
        long lot = incoming(quantity);
        var order = order("order-" + lot, data.product, quantity);
        assertThat(order.paymentAvailable()).isTrue();
        if (paid) assertThat(payments.pay(data.customer, order.orderId(), "pay-" + lot).status()).isEqualTo(200);
        assertThat(receipts.receive("operator", lot, "receive-" + lot, received).status()).isEqualTo(200);
        return jdbc.sql("""
                SELECT j.id AS job, r.id AS reservation, oi.order_id AS "order"
                FROM reallocation_jobs j JOIN reservations r ON r.id=j.reservation_id
                JOIN order_items oi ON oi.id=r.order_item_id
                WHERE j.status='PENDING' AND r.status='SHORTFALL' AND r.incoming_stock_id=?
                  AND r.quantity=? AND oi.order_id=?
                """).params(lot, quantity - received, order.orderId()).query(Shortage.class).single();
    }

    private Job job(Shortage shortage) {
        return jdbc.sql("""
                SELECT status,retry_count,next_retry_at,last_error,completed_at
                FROM reallocation_jobs WHERE id=?
                """).param(shortage.job()).query(Job.class).single();
    }

    private void due(Shortage shortage) {
        jdbc.sql("UPDATE reallocation_jobs SET next_retry_at=clock_timestamp() WHERE id=?")
                .param(shortage.job()).update();
    }

    private void assertWaiting(Shortage shortage) {
        var waiting = job(shortage);
        assertThat(waiting.status()).isEqualTo("PENDING");
        assertThat(waiting.retryCount()).isZero();
        assertThat(waiting.nextRetryAt()).isAfter(now());
        assertThat(data.reservationStatus(shortage.reservation())).isEqualTo("SHORTFALL");
    }

    private void replenish(int quantity) {
        long lot = incoming(quantity);
        assertThat(receipts.receive("operator", lot, "replenish-" + lot, quantity).status()).isEqualTo(200);
    }

    private long incoming(int quantity) {
        return jdbc.sql("""
                INSERT INTO incoming_stocks(warehouse_id,product_id,expected_quantity,expected_arrival_at,status)
                VALUES (?, ?, ?, ? AT TIME ZONE 'Asia/Seoul', 'SCHEDULED') RETURNING id
                """).params(data.warehouse, data.product, quantity, tomorrow.atTime(10, 0)).query(Long.class).single();
    }

    private CreateOrderResponse order(String key, long product, int quantity) {
        var request = new CreateOrderRequest(address, List.of(new CreateOrderRequest.Item(product, quantity)), null);
        return json.readValue(orders.create(data.customer, key, request).body(), CreateOrderResponse.class);
    }

    private void route(long center, String type) {
        jdbc.sql("""
                INSERT INTO warehouse_delivery_regions(warehouse_id,region_code,distance_km,estimated_minutes,region_type)
                VALUES (?, 'TEST', 5, 30, ?)
                """).params(center, type).update();
        jdbc.sql("UPDATE warehouse_capacities SET capacity_date=?, allocated_capacity=0 WHERE warehouse_id=?")
                .params(tomorrow, center).update();
    }

    private OffsetDateTime now() {
        return jdbc.sql("SELECT clock_timestamp()").query(OffsetDateTime.class).single();
    }

    private long number(String sql, Object... args) {
        return jdbc.sql(sql).params(args).query(Long.class).single();
    }

    private List<String> businessRows() {
        return List.of("orders", "order_items", "inventory", "incoming_stocks", "reservations", "shipments",
                "warehouse_capacities", "idempotency_keys").stream().map(this::snapshot).toList();
    }

    private String snapshot(String table) {
        return jdbc.sql("SELECT coalesce(jsonb_agg(t ORDER BY id)::text,'[]') FROM " + table + " t")
                .query(String.class).single();
    }
}
