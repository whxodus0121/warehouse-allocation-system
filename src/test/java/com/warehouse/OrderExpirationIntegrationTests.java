package com.warehouse;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;

import com.warehouse.order.OrderExpirationRepository;
import com.warehouse.order.OrderExpirationScheduler;
import com.warehouse.order.OrderExpirationTransaction;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertThrows;

@Import(ExpirationTestConfiguration.class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"server.address=127.0.0.1", "warehouse.expiration.enabled=false"})
class OrderExpirationIntegrationTests {

    @Autowired JdbcClient jdbc;
    @Autowired DataSource dataSource;
    @Autowired OrderExpirationRepository repository;
    @Autowired OrderExpirationTransaction expiration;
    private ExpirationTestData data;

    @BeforeEach
    void setup() {
        data = new ExpirationTestData(jdbc);
    }

    @Test
    void onlyDuePendingOrdersAreCandidatesAndOtherStatesStayUnchanged() {
        long future = data.order("PENDING", 3600);
        long due = data.order("PENDING", -10);
        long confirmed = data.order("CONFIRMED", -10);
        long cancelled = data.order("CANCELLED", -10);
        long expired = data.order("EXPIRED", -10);
        assertThat(repository.findDue(null, 100)).extracting(OrderExpirationRepository.DueOrder::id)
                .containsExactly(due);
        for (long id : List.of(future, confirmed, cancelled, expired)) {
            assertThat(expiration.expire(id)).isFalse();
        }
        assertThat(expiration.expire(due)).isTrue();
        assertThat(data.status(future)).isEqualTo("PENDING");
        assertThat(data.status(confirmed)).isEqualTo("CONFIRMED");
        assertThat(data.status(cancelled)).isEqualTo("CANCELLED");
        assertThat(data.status(expired)).isEqualTo("EXPIRED");
        assertThat(data.status(due)).isEqualTo("EXPIRED");
    }

    @Test
    void releasesOnlyThisOrdersAggregatedHeldQuantityAndNeverAgain() {
        long inventory = data.stock(data.warehouse, data.product, 30, 15);
        long a = data.order("PENDING", -60);
        long aItem = data.item(a, data.product, 5);
        long aFirst = data.held(aItem, inventory, 2);
        long aSecond = data.held(aItem, inventory, 3);
        long b = data.order("PENDING", 3600);
        long bReservation = data.held(data.item(b, data.product, 10), inventory, 10);
        assertThat(expiration.expire(a)).isTrue();
        assertThat(data.status(a)).isEqualTo("EXPIRED");
        assertThat(data.reservationStatus(aFirst)).isEqualTo("EXPIRED");
        assertThat(data.reservationStatus(aSecond)).isEqualTo("EXPIRED");
        assertThat(data.status(b)).isEqualTo("PENDING");
        assertThat(data.reservationStatus(bReservation)).isEqualTo("HELD");
        assertThat(data.reserved(inventory)).isEqualTo(10);
        assertThat(data.physical(inventory)).isEqualTo(30);
        assertThat(data.allocated(data.warehouse)).isEqualTo(4);
        assertThat(expiration.expire(a)).isFalse();
        assertThat(data.reserved(inventory)).isEqualTo(10);
    }

    @Test
    void fullPartialAndEmptyOrdersExpireAcrossProductsAndCenters() {
        long center2 = data.warehouse();
        long product2 = data.product();
        long stock1 = data.stock(data.warehouse, data.product, 20, 3);
        long stock2 = data.stock(center2, data.product, 20, 2);
        long stock3 = data.stock(center2, product2, 20, 3);
        long full = data.order("PENDING", -50);
        long first = data.item(full, data.product, 4);
        var held = List.of(data.held(first, stock1, 2), data.held(first, stock2, 2),
                data.held(data.item(full, product2, 3), stock3, 3));
        long partial = data.order("PENDING", -40);
        long partialHeld = data.held(data.item(partial, data.product, 8), stock1, 1);
        long empty = data.order("PENDING", -30);
        data.item(empty, product2, 8);
        assertThat(expiration.expire(full)).isTrue();
        assertThat(data.reserved(stock1)).isOne();
        for (long row : held) assertThat(data.reservationStatus(row)).isEqualTo("EXPIRED");
        assertThat(expiration.expire(partial)).isTrue();
        assertThat(expiration.expire(empty)).isTrue();
        assertThat(data.reservationStatus(partialHeld)).isEqualTo("EXPIRED");
        for (long order : List.of(full, partial, empty)) assertThat(data.status(order)).isEqualTo("EXPIRED");
        for (long stock : List.of(stock1, stock2, stock3)) {
            assertThat(data.reserved(stock)).isZero();
            assertThat(data.physical(stock)).isEqualTo(20);
        }
        assertThat(data.allocated(data.warehouse)).isEqualTo(4);
        assertThat(data.allocated(center2)).isEqualTo(4);
    }

    @Test
    void twoIndependentTransactionsExpireSameOrderOnlyOnce() throws Exception {
        long stock = data.stock(data.warehouse, data.product, 20, 5);
        long order = data.order("PENDING", -30);
        long held = data.held(data.item(order, data.product, 5), stock, 5);
        var gate = new CountDownLatch(1);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var first = executor.submit(() -> { gate.await(); return expiration.expire(order); });
            var second = executor.submit(() -> { gate.await(); return expiration.expire(order); });
            gate.countDown();
            assertThat(List.of(first.get(15, TimeUnit.SECONDS), second.get(15, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(true, false);
        }
        assertThat(data.reservationStatus(held)).isEqualTo("EXPIRED");
        assertThat(data.reserved(stock)).isZero();
        assertThat(data.physical(stock)).isEqualTo(20);
        assertThat(data.status(order)).isEqualTo("EXPIRED");
    }

    @Test
    void confirmationAfterCandidateReadIsNotExpired() throws Exception {
        long order = data.order("PENDING", -30);
        long stock = data.stock(data.warehouse, data.product, 20, 3);
        long held = data.held(data.item(order, data.product, 3), stock, 3);
        assertThat(repository.findDue(null, 100)).extracting(OrderExpirationRepository.DueOrder::id)
                .contains(order);
        // Simulate a competing order state transition using an independent connection.
        try (var connection = dataSource.getConnection()) {
            connection.setAutoCommit(false);
            try (var update = connection.prepareStatement("UPDATE orders SET status='CONFIRMED' WHERE id=?")) {
                update.setLong(1, order);
                assertThat(update.executeUpdate()).isOne();
            }
            connection.commit();
        }
        assertThat(expiration.expire(order)).isFalse();
        assertThat(data.status(order)).isEqualTo("CONFIRMED");
        assertThat(data.reservationStatus(held)).isEqualTo("HELD");
        assertThat(data.reserved(stock)).isEqualTo(3);
    }

    @Test
    void laterInventoryReturnFailureRollsBackEarlierReturnsAndStateTransitions() {
        long stock1 = data.stock(data.warehouse, data.product, 20, 2);
        long stock2 = data.stock(data.warehouse(), data.product, 20, 1);
        long order = data.order("PENDING", -30);
        long item = data.item(order, data.product, 4);
        long r1 = data.held(item, stock1, 2);
        long r2 = data.held(item, stock2, 2);
        var failure = assertThrows(IllegalStateException.class, () -> expiration.expire(order));
        assertThat(failure.getMessage()).isEqualTo("Reserved inventory quantity insufficient for expiration");
        assertThat(data.status(order)).isEqualTo("PENDING");
        assertThat(data.reservationStatus(r1)).isEqualTo("HELD");
        assertThat(data.reservationStatus(r2)).isEqualTo("HELD");
        assertThat(data.reserved(stock1)).isEqualTo(2);
        assertThat(data.reserved(stock2)).isOne();
        jdbc.sql("UPDATE inventory SET reserved_quantity=2 WHERE id=?").param(stock2).update();
        assertThat(expiration.expire(order)).isTrue();
        assertThat(data.reserved(stock1)).isZero();
        assertThat(data.reserved(stock2)).isZero();
    }

    @Test
    void mismatchedIncomingProductFailsWithoutPartialRelease() {
        long stock = data.stock(data.warehouse, data.product, 20, 2);
        long order = data.order("PENDING", -30);
        long item = data.item(order, data.product, 4);
        long physical = data.held(item, stock, 2);
        long incoming = data.incomingHeld(item, 2);
        jdbc.sql("UPDATE incoming_stocks SET product_id=?").param(data.product()).update();
        assertThrows(IllegalStateException.class, () -> expiration.expire(order));
        assertThat(data.status(order)).isEqualTo("PENDING");
        assertThat(data.reservationStatus(physical)).isEqualTo("HELD");
        assertThat(data.reservationStatus(incoming)).isEqualTo("HELD");
        assertThat(data.reserved(stock)).isEqualTo(2);
        assertThat(jdbc.sql("SELECT reserved_quantity FROM incoming_stocks").query(Integer.class).single()).isEqualTo(2);
    }

    @Test
    void unexpectedActiveReservationStateFailsWithoutClosingOrder() {
        long stock = data.stock(data.warehouse, data.product, 20, 2);
        long order = data.order("PENDING", -30);
        long row = data.held(data.item(order, data.product, 2), stock, 2);
        jdbc.sql("UPDATE reservations SET status='CONFIRMED' WHERE id=?").param(row).update();
        assertThrows(IllegalStateException.class, () -> expiration.expire(order));
        assertThat(data.status(order)).isEqualTo("PENDING");
        assertThat(data.reservationStatus(row)).isEqualTo("CONFIRMED");
        assertThat(data.reserved(stock)).isEqualTo(2);
    }

    @Test
    void conditionalReservationTransitionMustActuallyChangeState() {
        long stock = data.stock(data.warehouse, data.product, 20, 2);
        long order = data.order("PENDING", -30);
        long row = data.held(data.item(order, data.product, 2), stock, 2);
        jdbc.sql("""
                CREATE FUNCTION test_hold_status() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    IF NEW.id = %d THEN RETURN OLD; END IF;
                    RETURN NEW;
                END $$
                """.formatted(row)).update();
        jdbc.sql("CREATE TRIGGER test_hold_status BEFORE UPDATE ON reservations FOR EACH ROW EXECUTE FUNCTION test_hold_status()").update();
        try {
            assertThatThrownBy(() -> expiration.expire(order))
                    .hasRootCauseInstanceOf(IllegalStateException.class)
                    .hasRootCauseMessage("Reservation expiration state or quantity changed");
            assertThat(data.status(order)).isEqualTo("PENDING");
            assertThat(data.reservationStatus(row)).isEqualTo("HELD");
            assertThat(data.reserved(stock)).isEqualTo(2);
        } finally {
            jdbc.sql("DROP TRIGGER test_hold_status ON reservations").update();
            jdbc.sql("DROP FUNCTION test_hold_status()").update();
        }
    }

    @Test
    void pageLimitOfOneHundredContinuesWithoutDelayToNextPage() {
        data.bulkDueOrders(105);
        var scheduler = new OrderExpirationScheduler(repository, expiration, 100);
        assertThat(scheduler.runOnce()).isEqualTo(new OrderExpirationScheduler.RunSummary(2, 105, 105, 0, 0));
        assertThat(data.orderCount("EXPIRED")).isEqualTo(105);
        assertThat(scheduler.runOnce().read()).isZero();
    }

    @Test
    void cursorPassesLockedAndFailedOrdersAndRecoversThemOnNextSweep() throws Exception {
        long lockedOrder = data.order("PENDING", -120);
        long failing = data.order("PENDING", -120);
        long stock = data.stock(data.warehouse, data.product, 20, 0);
        long held = data.held(data.item(failing, data.product, 2), stock, 2);
        data.bulkDueOrders(10);
        var scheduler = new OrderExpirationScheduler(repository, expiration, 2);
        try (var connection = dataSource.getConnection();
             var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            connection.setAutoCommit(false);
            try (var lock = connection.prepareStatement("SELECT id FROM orders WHERE id=? FOR UPDATE")) {
                lock.setLong(1, lockedOrder);
                lock.executeQuery().close();
            }
            try {
                var first = executor.submit(scheduler::runOnce).get(20, TimeUnit.SECONDS);
                assertThat(first).isEqualTo(new OrderExpirationScheduler.RunSummary(5, 10, 8, 1, 1));
                assertThat(data.status(lockedOrder)).isEqualTo("PENDING");
                assertThat(data.status(failing)).isEqualTo("PENDING");
                var second = executor.submit(scheduler::runOnce).get(20, TimeUnit.SECONDS);
                assertThat(second).isEqualTo(new OrderExpirationScheduler.RunSummary(2, 2, 2, 0, 0));
                assertThat(data.orderCount("EXPIRED")).isEqualTo(10);
                // A new sweep may try the failures again, but each is attempted only once in this sweep.
                var repeated = executor.submit(scheduler::runOnce).get(20, TimeUnit.SECONDS);
                assertThat(repeated).isEqualTo(new OrderExpirationScheduler.RunSummary(2, 2, 0, 1, 1));
            } finally {
                connection.rollback();
            }
        }
        jdbc.sql("UPDATE inventory SET reserved_quantity=2 WHERE id=?").param(stock).update();
        var recovered = scheduler.runOnce();
        assertThat(recovered).isEqualTo(new OrderExpirationScheduler.RunSummary(2, 2, 2, 0, 0));
        assertThat(data.status(lockedOrder)).isEqualTo("EXPIRED");
        assertThat(data.status(failing)).isEqualTo("EXPIRED");
        assertThat(data.reservationStatus(held)).isEqualTo("EXPIRED");
        assertThat(data.reserved(stock)).isZero();
    }

    @Test
    void newSchedulerInstanceRestartsCursorAndRecoversSkippedOrder() throws Exception {
        long lockedOrder = data.order("PENDING", -120);
        data.bulkDueOrders(10);
        var beforeRestart = new OrderExpirationScheduler(repository, expiration, 2);
        try (var connection = dataSource.getConnection();
             var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            connection.setAutoCommit(false);
            try (var lock = connection.prepareStatement("SELECT id FROM orders WHERE id=? FOR UPDATE")) {
                lock.setLong(1, lockedOrder);
                lock.executeQuery().close();
            }
            try {
                assertThat(executor.submit(beforeRestart::runOnce).get(20, TimeUnit.SECONDS))
                        .isEqualTo(new OrderExpirationScheduler.RunSummary(5, 10, 9, 1, 0));
            } finally {
                connection.rollback();
            }
        }
        // Reconstructing the scheduler simulates loss of its in-memory cursor on restart.
        var restarted = new OrderExpirationScheduler(repository, expiration, 2);
        assertThat(restarted.runOnce()).isEqualTo(new OrderExpirationScheduler.RunSummary(2, 2, 2, 0, 0));
        assertThat(data.status(lockedOrder)).isEqualTo("EXPIRED");
        assertThat(data.orderCount("EXPIRED")).isEqualTo(11);
    }
}
