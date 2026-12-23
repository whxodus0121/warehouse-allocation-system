package com.warehouse;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;

import com.warehouse.common.ApiException;
import com.warehouse.order.OrderExpirationScheduler;
import com.warehouse.order.PaymentService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.annotation.DirtiesContext;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertThrows;

@Import(ExpirationTestConfiguration.class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"server.address=127.0.0.1", "warehouse.expiration.enabled=false"})
class PaymentTimingTests extends PaymentTimingFixture {

    @Autowired OrderExpirationScheduler scheduler;

    @Test
    void expiredOrderIsRejectedEvenWhenSchedulerHasNotRun() {
        setExpiry(-1);
        assertThat(rejectedPayment().code()).isEqualTo("ORDER_EXPIRED");
        assertUnpaid("PENDING", "HELD", 2);
    }

    @Test
    void paymentWaitingForOrderLockMustUseDatabaseTimeAfterItAcquiresLock() throws Exception {
        try (var executor = Executors.newVirtualThreadPerTaskExecutor();
             var blocker = dataSource.getConnection()) {
            setExpiry(3);
            int pid = lock(blocker, "SELECT pg_backend_pid() FROM orders WHERE id=? FOR UPDATE", order);
            var payment = executor.submit(this::rejectedPayment);
            try {
                awaitWaiter(pid);
                assertThat(due()).isFalse();
                await().atMost(10, TimeUnit.SECONDS).until(this::due);
            } finally {
                blocker.rollback();
            }
            assertThat(payment.get(10, TimeUnit.SECONDS).code()).isEqualTo("ORDER_EXPIRED");
        }
        assertUnpaid("PENDING", "HELD", 2);
    }

    @Test
    void paymentDecidedBeforeExpiryCanCommitLaterAndSchedulerCannotReleaseStock() throws Exception {
        try (var executor = Executors.newVirtualThreadPerTaskExecutor();
             var blocker = dataSource.getConnection()) {
            int pid = lock(blocker, "SELECT pg_backend_pid() FROM inventory WHERE id=? FOR UPDATE", stock);
            setExpiry(3);
            var payment = executor.submit(() -> payments.pay(data.customer, order, "pay-before-expiry"));
            try {
                // Waiting on inventory proves payment already passed its order-lock time check.
                awaitWaiter(pid);
                assertThat(due()).isFalse();
                await().atMost(10, TimeUnit.SECONDS).until(this::due);
                var sweep = executor.submit(scheduler::runOnce).get(5, TimeUnit.SECONDS);
                assertThat(sweep).isEqualTo(new OrderExpirationScheduler.RunSummary(1, 1, 0, 1, 0));
            } finally {
                blocker.rollback();
            }
            assertThat(payment.get(10, TimeUnit.SECONDS).status()).isEqualTo(200);
        }
        assertThat(due()).isTrue();
        assertThat(scheduler.runOnce().read()).isZero();
        assertThat(data.status(order)).isEqualTo("CONFIRMED");
        assertThat(data.reservationStatus(held)).isEqualTo("CONFIRMED");
        assertThat(data.reserved(stock)).isEqualTo(2);
        assertThat(data.allocated(data.warehouse)).isEqualTo(6);
        assertThat(countShipments()).isOne();
    }
}

@Import(ExpirationTestConfiguration.class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"server.address=127.0.0.1", "warehouse.expiration.enabled=true",
                "warehouse.expiration.fixed-delay-ms=200", "warehouse.expiration.batch-size=2"})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class AutomaticPaymentRaceTests extends PaymentTimingFixture {

    @Test
    void scheduledExpirationLocksOrderFirstAndWaitingPaymentCannotConfirmIt() throws Exception {
        try (var executor = Executors.newVirtualThreadPerTaskExecutor();
             var blocker = dataSource.getConnection()) {
            int pid = lock(blocker, "SELECT pg_backend_pid() FROM inventory WHERE id=? FOR UPDATE", stock);
            setExpiry(-1);
            // Actual scheduled transaction holds the order and waits for the inventory lock.
            int schedulerPid = awaitWaiter(pid);
            var payment = executor.submit(this::rejectedPayment);
            try {
                awaitWaiter(schedulerPid);
            } finally {
                blocker.rollback();
            }
            assertThat(payment.get(10, TimeUnit.SECONDS).status().value()).isEqualTo(409);
        }
        assertUnpaid("EXPIRED", "EXPIRED", 0);
    }
}

abstract class PaymentTimingFixture {

    @Autowired JdbcClient jdbc;
    @Autowired DataSource dataSource;
    @Autowired PaymentService payments;

    ExpirationTestData data;
    long order;
    long stock;
    long held;

    @BeforeEach
    void prepare() {
        data = new ExpirationTestData(jdbc);
        order = data.order("PENDING", 600);
        stock = data.stock(data.warehouse, data.product, 2, 2);
        held = data.held(data.item(order, data.product, 2), stock, 2);
        jdbc.sql("""
                INSERT INTO warehouse_delivery_regions(warehouse_id,region_code,distance_km,estimated_minutes,region_type)
                VALUES (?,'TEST',1,10,'PRIMARY')
                """).param(data.warehouse).update();
        jdbc.sql("""
                UPDATE warehouse_capacities
                SET capacity_date=(clock_timestamp() AT TIME ZONE 'Asia/Seoul')::date + 1
                WHERE warehouse_id=?
                """).param(data.warehouse).update();
        jdbc.sql("""
                UPDATE orders SET total_amount=2, delivery_deadline=(
                    SELECT (capacity_date + time '20:00') AT TIME ZONE 'Asia/Seoul' FROM warehouse_capacities
                ) WHERE id=?
                """).param(order).update();
    }

    void setExpiry(int seconds) {
        jdbc.sql("""
                UPDATE orders SET expires_at=t.expiry, created_at=t.expiry - interval '10 minutes'
                FROM (SELECT statement_timestamp() + ? * interval '1 second' AS expiry) t
                WHERE id=?
                """).params(seconds, order).update();
    }

    boolean due() {
        return jdbc.sql("SELECT clock_timestamp() >= expires_at FROM orders WHERE id=?")
                .param(order).query(Boolean.class).single();
    }

    int lock(Connection connection, String query, long id) throws SQLException {
        connection.setAutoCommit(false);
        try (var statement = connection.prepareStatement(query)) {
            statement.setLong(1, id);
            try (var result = statement.executeQuery()) {
                assertThat(result.next()).isTrue();
                return result.getInt(1);
            }
        }
    }

    int awaitWaiter(int blocker) {
        return await().atMost(10, TimeUnit.SECONDS).until(() ->
                jdbc.sql("SELECT coalesce(min(pid),0) FROM pg_stat_activity WHERE ? = ANY(pg_blocking_pids(pid))")
                        .param(blocker).query(Integer.class).single(), pid -> pid > 0);
    }

    ApiException rejectedPayment() {
        var failure = assertThrows(ApiException.class, () -> payments.pay(data.customer, order, "pay-expired"));
        assertThat(failure.status().value()).isEqualTo(409);
        return failure;
    }

    int countShipments() {
        return jdbc.sql("SELECT count(*) FROM shipments").query(Integer.class).single();
    }

    void assertUnpaid(String orderStatus, String reservationStatus, int reserved) {
        assertThat(data.status(order)).isEqualTo(orderStatus);
        assertThat(data.reservationStatus(held)).isEqualTo(reservationStatus);
        assertThat(data.reserved(stock)).isEqualTo(reserved);
        assertThat(data.physical(stock)).isEqualTo(2);
        assertThat(data.allocated(data.warehouse)).isEqualTo(4);
        assertThat(countShipments()).isZero();
        assertThat(jdbc.sql("SELECT count(*) FROM idempotency_keys").query(Integer.class).single()).isZero();
    }
}
