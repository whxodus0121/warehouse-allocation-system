package com.warehouse;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import com.warehouse.allocation.AllocationService;
import com.warehouse.common.ApiException;
import com.warehouse.idempotency.IdempotencyService.StoredResponse;
import com.warehouse.order.MockPaymentProcessor;
import com.warehouse.order.PaymentService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

@Import(ExpirationTestConfiguration.class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"server.address=127.0.0.1", "warehouse.expiration.enabled=false"})
class PaymentIntegrationTests {

    @Autowired JdbcClient jdbc;
    @Autowired PaymentService payments;
    @MockitoSpyBean MockPaymentProcessor processor;

    private ExpirationTestData data;
    private LocalDate tomorrow;

    @BeforeEach
    void setup() {
        data = new ExpirationTestData(jdbc);
        tomorrow = jdbc.sql("SELECT (clock_timestamp() AT TIME ZONE 'Asia/Seoul')::date + 1")
                .query(LocalDate.class).single();
        route(data.warehouse, 10, "PRIMARY");
    }

    @Test
    void heldStockIsNotRequiredAgainAndOriginalResponseIsReplayed() {
        long stock = data.stock(data.warehouse, data.product, 5, 5);
        long order = heldOrder(stock, 5);
        jdbc.sql("UPDATE products SET unit_price=99, status='INACTIVE'").update();
        var response = pay(order, "first");
        assertThat(response.status()).isEqualTo(200);
        assertThat(data.status(order)).isEqualTo("CONFIRMED");
        assertThat(data.physical(stock)).isEqualTo(5);
        assertThat(data.reserved(stock)).isEqualTo(5);
        assertThat(data.allocated(data.warehouse)).isEqualTo(5);
        assertThat(count("SELECT count(*) FROM reservations WHERE status='CONFIRMED' AND shipment_id IS NOT NULL")).isOne();
        var after = snapshot();
        assertThat(pay(order, "first")).isEqualTo(response);
        assertThat(snapshot()).isEqualTo(after);
        verify(processor).approve(order, new BigDecimal("5.00"));
        long other = order(1);
        assertThat(conflict(other, "first")).isEqualTo("IDEMPOTENCY_KEY_CONFLICT");
        assertThat(data.status(other)).isEqualTo("PENDING");
    }

    @Test
    void groupsProductsForSameCenterAndDateAndSeparatesOtherCenters() {
        long other = center(20, "PRIMARY");
        long secondProduct = data.product();
        long order = order(9);
        long item = data.item(order, data.product, 5);
        data.held(item, data.stock(data.warehouse, data.product, 3, 3), 3);
        data.held(item, data.stock(other, data.product, 2, 2), 2);
        data.held(data.item(order, secondProduct, 4), data.stock(data.warehouse, secondProduct, 4, 4), 4);

        assertThat(pay(order, "multi").status()).isEqualTo(200);
        assertThat(data.allocated(data.warehouse)).isEqualTo(7);
        assertThat(data.allocated(other)).isEqualTo(2);
        assertThat(count("SELECT count(*) FROM shipments")).isEqualTo(2);
        assertThat(jdbc.sql("""
                SELECT sum(r.quantity) FROM reservations r
                JOIN shipments s ON s.id=r.shipment_id
                JOIN inventory i ON i.id=r.inventory_id AND i.warehouse_id=s.warehouse_id
                WHERE s.status='READY' AND r.status='CONFIRMED' AND s.scheduled_shipping_date=?
                GROUP BY s.id ORDER BY sum(r.quantity)
                """).param(tomorrow).query(Integer.class).list()).containsExactly(2, 7);
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 2})
    void insufficientQuantityCannotBePurchasedEvenWithAvailableStock(int held) {
        long order = order(3);
        long item = data.item(order, data.product, 3);
        long stock = data.stock(data.warehouse, data.product, 20, held);
        if (held > 0) data.held(item, stock, held);
        var before = snapshot();
        assertThat(conflict(order, "missing")).isEqualTo("INSUFFICIENT_RESERVATION");
        assertThat(snapshot()).isEqualTo(before);
    }

    @Test
    void splitPreservesHistoryPriorityAndStockAcrossTwoDates() {
        long stock = data.stock(data.warehouse, data.product, 5, 5);
        long order = heldOrder(stock, 5);
        secondDay(order, data.warehouse, 3, 2);

        assertThat(pay(order, "split").status()).isEqualTo(200);
        assertThat(data.reserved(stock)).isEqualTo(5);
        assertThat(data.physical(stock)).isEqualTo(5);
        assertThat(count("SELECT count(*) FROM reservations WHERE status='SUPERSEDED' AND quantity=5")).isOne();
        assertThat(count("SELECT count(DISTINCT priority_at) FROM reservations")).isOne();
        assertThat(jdbc.sql("""
                SELECT r.quantity FROM reservations r JOIN shipments s ON s.id=r.shipment_id
                JOIN warehouse_capacities c ON c.warehouse_id=s.warehouse_id AND c.capacity_date=s.scheduled_shipping_date
                WHERE r.status='CONFIRMED' AND r.inventory_id=? AND c.allocated_capacity=r.quantity
                ORDER BY c.capacity_date
                """).param(stock).query(Integer.class).list()).containsExactly(3, 2);
    }

    @Test
    void retainsAvailablePartAndMovesOnlyRemainderToOneSubstitute() {
        long original = data.stock(data.warehouse, data.product, 5, 5);
        long order = heldOrder(original, 5);
        capacity(data.warehouse, 3);
        long target = center(30, "ALTERNATIVE");
        long replacement = data.stock(target, data.product, 2, 0);
        var times = orderTimes(order);

        assertThat(pay(order, "partial-move").status()).isEqualTo(200);
        assertThat(orderTimes(order)).isEqualTo(times);
        assertThat(data.reserved(original)).isEqualTo(3);
        assertThat(data.reserved(replacement)).isEqualTo(2);
        assertThat(data.allocated(data.warehouse)).isEqualTo(3);
        assertThat(data.allocated(target)).isEqualTo(2);
        assertThat(count("SELECT count(*) FROM reservations WHERE status='SUPERSEDED' AND quantity=5")).isOne();
        assertThat(count("SELECT count(DISTINCT priority_at) FROM reservations")).isOne();
        assertThat(count("SELECT sum(quantity) FROM reservations WHERE status='CONFIRMED'")).isEqualTo(5);
        assertThat(count("SELECT count(DISTINCT shipment_id) FROM reservations WHERE status='CONFIRMED'")).isEqualTo(2);
    }

    @ParameterizedTest
    @ValueSource(strings = {"wrongIncomingProduct", "wrongProduct", "shortCounter", "excess", "unexpectedState"})
    void rejectsInconsistentHoldsWithoutSideEffects(String defect) {
        long order = order(2);
        long item = data.item(order, data.product, 2);
        if ("wrongIncomingProduct".equals(defect)) {
            data.incomingHeld(item, 2);
            jdbc.sql("UPDATE incoming_stocks SET product_id=?").param(data.product()).update();
        } else {
            long product = "wrongProduct".equals(defect) ? data.product() : data.product;
            long stock = data.stock(data.warehouse, product, 5, "shortCounter".equals(defect) ? 1 : 3);
            long hold = data.held(item, stock, "excess".equals(defect) ? 3 : 2);
            if ("unexpectedState".equals(defect)) {
                jdbc.sql("UPDATE reservations SET status='SHORTFALL' WHERE id=?").param(hold).update();
            }
        }
        var before = snapshot();
        assertThat(conflict(order, "defect")).isEqualTo("INSUFFICIENT_RESERVATION");
        assertThat(snapshot()).isEqualTo(before);
    }

    @Test
    void keepsGoodAssignmentAndMovesOnlyFailedReservationWithOriginalPriority() {
        long good = center(20, "PRIMARY");
        long substitute = center(30, "ALTERNATIVE");
        long product = data.product();
        long order = order(8);
        long goodReservation = data.held(data.item(order, product, 3), data.stock(good, product, 3, 3), 3);
        long original = data.stock(data.warehouse, data.product, 9, 9);
        long moved = data.held(data.item(order, data.product, 5), original, 5);
        long anotherOrder = heldOrder(original, 4);
        long replacement = data.stock(substitute, data.product, 5, 0);
        capacity(data.warehouse, 0);
        var times = orderTimes(order);

        assertThat(pay(order, "replace").status()).isEqualTo(200);
        assertThat(data.reservationStatus(goodReservation)).isEqualTo("CONFIRMED");
        assertThat(data.reservationStatus(moved)).isEqualTo("REALLOCATED");
        assertThat(data.reserved(original)).isEqualTo(4);
        assertThat(data.reserved(replacement)).isEqualTo(5);
        assertThat(data.physical(original)).isEqualTo(9);
        assertThat(data.physical(replacement)).isEqualTo(5);
        assertThat(data.status(anotherOrder)).isEqualTo("PENDING");
        assertThat(data.allocated(good)).isEqualTo(3);
        assertThat(data.allocated(substitute)).isEqualTo(5);
        assertThat(data.allocated(data.warehouse)).isZero();
        assertThat(orderTimes(order)).isEqualTo(times);
        assertThat(jdbc.sql("""
                SELECT count(*) FROM reservations old JOIN reservations child
                ON old.order_item_id=child.order_item_id AND old.priority_at=child.priority_at
                JOIN shipments s ON s.id=child.shipment_id
                WHERE old.id=? AND child.status='CONFIRMED' AND child.inventory_id=? AND child.quantity=5
                AND s.warehouse_id=? AND s.order_id=?
                """).params(moved, replacement, substitute, order).query(Integer.class).single()).isOne();
    }

    @ParameterizedTest
    @ValueSource(ints = {6, 7})
    void failedAssignmentsShareOneReplacementCapacity(int available) {
        long target = center(30, "ALTERNATIVE");
        long product = data.product();
        long order = order(7);
        data.held(data.item(order, data.product, 4), data.stock(data.warehouse, data.product, 4, 4), 4);
        data.held(data.item(order, product, 3), data.stock(data.warehouse, product, 3, 3), 3);
        long a = data.stock(target, data.product, 4, 0);
        long b = data.stock(target, product, 3, 0);
        capacity(data.warehouse, 0);
        capacity(target, available);
        var before = snapshot();
        if (available < 7) {
            assertThat(conflict(order, "combined")).isEqualTo("CAPACITY_UNAVAILABLE");
            assertThat(snapshot()).isEqualTo(before);
        } else {
            assertThat(pay(order, "combined").status()).isEqualTo(200);
            assertThat(data.reserved(a)).isEqualTo(4);
            assertThat(data.reserved(b)).isEqualTo(3);
            assertThat(data.allocated(target)).isEqualTo(7);
            assertThat(count("SELECT count(*) FROM shipments")).isOne();
            assertThat(count("SELECT count(*) FROM reservations WHERE status='REALLOCATED'")).isEqualTo(2);
        }
    }

    @Test
    void cannotReuseSameReplacementStockAcrossDatesOrUseUnregisteredCenter() {
        long target = center(30, "ALTERNATIVE");
        long order = heldOrder(data.stock(data.warehouse, data.product, 5, 5), 5);
        capacity(data.warehouse, 0);
        data.stock(target, data.product, 3, 0);
        secondDay(order, target, 3, 3);
        long outside = data.warehouse();
        capacity(outside, 20);
        data.stock(outside, data.product, 20, 0);
        var before = snapshot();
        assertThat(conflict(order, "stock")).isEqualTo("CAPACITY_UNAVAILABLE");
        assertThat(snapshot()).isEqualTo(before);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void twoConcurrentPaymentsForOneOrderOnlyApproveAndReallocateOnce(boolean sameKey) throws Exception {
        long original = data.stock(data.warehouse, data.product, 5, 5);
        long order = heldOrder(original, 5);
        capacity(data.warehouse, 0);
        long target = center(15, "ALTERNATIVE");
        long replacement = data.stock(target, data.product, 5, 0);

        var results = race(order, order, sameKey);
        if (sameKey) {
            assertThat(results).containsExactly(200, 200);
        } else {
            assertThat(results).containsExactlyInAnyOrder(200, 409);
        }
        assertThat(data.allocated(target)).isEqualTo(5);
        assertThat(data.reserved(original)).isZero();
        assertThat(data.reserved(replacement)).isEqualTo(5);
        assertThat(count("SELECT count(*) FROM shipments")).isOne();
        assertThat(count("SELECT count(*) FROM reservations WHERE status='CONFIRMED'")).isOne();
        assertThat(count("SELECT count(*) FROM idempotency_keys")).isOne();
        verify(processor, times(1)).approve(anyLong(), any());
    }

    @Test
    void twoOrdersWithDisjointStockCompeteForSameCapacity() throws Exception {
        long first = heldOrder(data.stock(data.warehouse, data.product, 4, 4), 4);
        long second = order(4);
        long product = data.product();
        data.held(data.item(second, product, 4), data.stock(data.warehouse, product, 4, 4), 4);
        capacity(data.warehouse, 5);

        assertThat(race(first, second, false)).containsExactlyInAnyOrder(200, 409);
        assertThat(data.allocated(data.warehouse)).isEqualTo(4);
        assertThat(data.orderCount("CONFIRMED")).isOne();
        assertThat(data.orderCount("PENDING")).isOne();
        assertThat(count("SELECT count(*) FROM shipments")).isOne();
        assertThat(count("SELECT count(*) FROM reservations WHERE status='HELD'")).isOne();
        assertThat(count("SELECT count(*) FROM idempotency_keys")).isOne();
        verify(processor, times(1)).approve(anyLong(), any());
    }

    @Test
    void declinedPaymentRestoresOriginalHoldsAndAllowsRetryWithSameKey() {
        long order = replacementOrder();
        var before = snapshot();
        doReturn(false).doReturn(true).when(processor).approve(anyLong(), any());
        assertThat(conflict(order, "declined")).isEqualTo("PAYMENT_FAILED");
        assertThat(snapshot()).isEqualTo(before);
        assertThat(pay(order, "declined").status()).isEqualTo(200);
        assertThat(data.status(order)).isEqualTo("CONFIRMED");
    }

    @ParameterizedTest
    @ValueSource(strings = {"UPDATE ON warehouse_capacities", "UPDATE ON inventory", "INSERT ON shipments",
            "UPDATE ON orders"})
    void databaseFailureAfterWriteRollsBackEntirePayment(String event) {
        long order = replacementOrder();
        var before = snapshot();
        // A real AFTER trigger guarantees the target write has executed before the failure.
        jdbc.sql("""
                CREATE FUNCTION fail_payment_write() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    RAISE EXCEPTION 'payment test failure on %', TG_TABLE_NAME;
                END $$
                """).update();
        try {
            jdbc.sql("CREATE TRIGGER reject_payment AFTER " + event
                    + " FOR EACH ROW EXECUTE FUNCTION fail_payment_write()").update();
            assertThatThrownBy(() -> pay(order, "rollback"))
                    .rootCause().hasMessageContaining("payment test failure on " + event.split(" ON ")[1]);
            assertThat(snapshot()).isEqualTo(before);
        } finally {
            jdbc.sql("DROP FUNCTION fail_payment_write() CASCADE").update();
        }
    }

    @Test
    void injectedDeadlockAfterCapacityWriteRetriesInNewTransaction() {
        long order = replacementOrder();
        jdbc.sql("CREATE SEQUENCE payment_attempt").update();
        try {
            jdbc.sql("""
                    CREATE FUNCTION fail_first_capacity_write() RETURNS trigger LANGUAGE plpgsql AS $$
                    BEGIN
                        IF nextval('payment_attempt') = 1 THEN
                            RAISE EXCEPTION 'injected conflict' USING ERRCODE = '40P01';
                        END IF;
                        RETURN NEW;
                    END $$
                    """).update();
            jdbc.sql("""
                    CREATE TRIGGER conflict AFTER UPDATE ON warehouse_capacities
                    FOR EACH ROW EXECUTE FUNCTION fail_first_capacity_write()
                    """).update();
            assertThat(pay(order, "retry").status()).isEqualTo(200);
            assertThat(count("SELECT last_value FROM payment_attempt")).isEqualTo(2);
            assertThat(count("SELECT sum(allocated_capacity) FROM warehouse_capacities")).isEqualTo(5);
            assertThat(count("SELECT count(*) FROM shipments")).isOne();
            assertThat(count("SELECT count(*) FROM idempotency_keys")).isOne();
            verify(processor).approve(order, new BigDecimal("5.00"));
        } finally {
            jdbc.sql("DROP FUNCTION IF EXISTS fail_first_capacity_write() CASCADE").update();
            jdbc.sql("DROP SEQUENCE payment_attempt").update();
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 3})
    void splitsOnlyShortfallAcrossTwoCentersAndPreservesHistory(int retained) {
        long original = data.stock(data.warehouse, data.product, 10, 10);
        long order = heldOrder(original, 10);
        String times = orderTimes(order);
        long incheon = center(20, "ALTERNATIVE");
        long bucheon = center(30, "ALTERNATIVE");
        int first = retained == 0 ? 6 : 4;
        int second = 10 - retained - first;
        long a = data.stock(incheon, data.product, first, 0);
        long b = data.stock(bucheon, data.product, second, 0);
        capacity(data.warehouse, retained);
        capacity(incheon, 10);
        capacity(bucheon, 10);

        assertThat(pay(order, "split-centers").status()).isEqualTo(200);
        assertThat(orderTimes(order)).isEqualTo(times);
        assertThat(data.status(order)).isEqualTo("CONFIRMED");
        assertThat(data.reserved(original)).isEqualTo(retained);
        assertThat(data.reserved(a)).isEqualTo(first);
        assertThat(data.reserved(b)).isEqualTo(second);
        assertThat(data.physical(original)).isEqualTo(10);
        assertThat(data.physical(a)).isEqualTo(first);
        assertThat(data.physical(b)).isEqualTo(second);
        assertThat(data.allocated(data.warehouse)).isEqualTo(retained);
        assertThat(data.allocated(incheon)).isEqualTo(first);
        assertThat(data.allocated(bucheon)).isEqualTo(second);
        assertThat(count("SELECT count(*) FROM reservations WHERE status='SUPERSEDED' AND quantity=10")).isOne();
        assertThat(count("SELECT count(DISTINCT priority_at) FROM reservations")).isOne();
        assertThat(count("SELECT count(*) FROM shipments WHERE status='READY'")).isEqualTo(retained == 0 ? 2 : 3);
        assertThat(count("""
                SELECT sum(r.quantity) FROM reservations r JOIN shipments s ON s.id=r.shipment_id
                JOIN inventory i ON i.id=r.inventory_id AND i.warehouse_id=s.warehouse_id
                WHERE r.status='CONFIRMED'
                """)).isEqualTo(10);
    }

    @Test
    void failureOnSecondReplacementRestoresAllRows() {
        long order = heldOrder(data.stock(data.warehouse, data.product, 10, 10), 10);
        capacity(data.warehouse, 0);
        data.stock(center(20, "ALTERNATIVE"), data.product, 6, 0);
        data.stock(center(30, "ALTERNATIVE"), data.product, 4, 0);
        var before = snapshot();
        jdbc.sql("""
                CREATE FUNCTION reject_second_move() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    IF (SELECT count(*) FROM inventory WHERE reserved_quantity > 0) = 3
                       AND (SELECT sum(allocated_capacity) FROM warehouse_capacities) = 10 THEN
                        RAISE EXCEPTION 'both replacements acquired';
                    END IF;
                    RETURN NEW;
                END $$
                """).update();
        try {
            jdbc.sql("CREATE TRIGGER reject_move AFTER UPDATE ON inventory FOR EACH ROW EXECUTE FUNCTION reject_second_move()").update();
            assertThatThrownBy(() -> pay(order, "fail-split"))
                    .rootCause().hasMessageContaining("both replacements acquired");
            assertThat(snapshot()).isEqualTo(before);
        } finally {
            jdbc.sql("DROP FUNCTION reject_second_move() CASCADE").update();
        }
    }

    @Test
    void twoOrdersCompeteForSameSplitStockAndCapacity() throws Exception {
        long original = data.stock(data.warehouse, data.product, 20, 20);
        long first = heldOrder(original, 10);
        long second = heldOrder(original, 10);
        capacity(data.warehouse, 0);
        long incheon = center(20, "ALTERNATIVE");
        long bucheon = center(30, "ALTERNATIVE");
        long a = data.stock(incheon, data.product, 6, 0);
        long b = data.stock(bucheon, data.product, 4, 0);
        capacity(incheon, 6);
        capacity(bucheon, 4);

        assertThat(race(first, second, false)).containsExactlyInAnyOrder(200, 409);
        assertThat(data.orderCount("CONFIRMED")).isOne();
        assertThat(data.orderCount("PENDING")).isOne();
        assertThat(data.reserved(original)).isEqualTo(10);
        assertThat(data.reserved(a)).isEqualTo(6);
        assertThat(data.reserved(b)).isEqualTo(4);
        assertThat(data.allocated(incheon)).isEqualTo(6);
        assertThat(data.allocated(bucheon)).isEqualTo(4);
        assertThat(count("SELECT sum(quantity) FROM reservations WHERE status='CONFIRMED'")).isEqualTo(10);
        assertThat(count("SELECT sum(quantity) FROM reservations WHERE status='HELD'")).isEqualTo(10);
        assertThat(count("SELECT count(*) FROM shipments")).isEqualTo(2);
        assertThat(count("SELECT count(*) FROM idempotency_keys")).isOne();
        verify(processor).approve(anyLong(), any());
    }

    private List<Integer> race(long a, long b, boolean sameKey) throws Exception {
        var gate = new CountDownLatch(2);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var first = executor.submit(() -> attempt(gate, a, "a"));
            var second = executor.submit(() -> attempt(gate, b, sameKey ? "a" : "b"));
            var results = List.of(first.get(15, TimeUnit.SECONDS), second.get(15, TimeUnit.SECONDS));
            System.out.printf("Competing payments: sameOrder=%b sameKey=%b statuses=%s%n", a == b, sameKey, results);
            return results;
        }
    }

    private int attempt(CountDownLatch gate, long order, String key) throws InterruptedException {
        gate.countDown();
        assertThat(gate.await(5, TimeUnit.SECONDS)).isTrue();
        try {
            return pay(order, key).status();
        } catch (ApiException failure) {
            return failure.status().value();
        }
    }

    private StoredResponse pay(long order, String key) {
        return payments.pay(data.customer, order, key);
    }

    private String conflict(long order, String key) {
        ApiException failure = assertThrows(ApiException.class, () -> pay(order, key));
        assertThat(failure.status()).isEqualTo(HttpStatus.CONFLICT);
        return failure.code();
    }

    private long replacementOrder() {
        long order = heldOrder(data.stock(data.warehouse, data.product, 5, 5), 5);
        capacity(data.warehouse, 0);
        data.stock(center(20, "ALTERNATIVE"), data.product, 5, 0);
        return order;
    }

    private long heldOrder(long stock, int quantity) {
        long order = order(quantity);
        data.held(data.item(order, data.product, quantity), stock, quantity);
        return order;
    }

    private long order(int quantity) {
        long order = data.order("PENDING", 590);
        jdbc.sql("UPDATE orders SET total_amount=?, delivery_deadline=? WHERE id=?")
                .params(quantity, deadline(tomorrow), order).update();
        return order;
    }

    private OffsetDateTime deadline(LocalDate day) {
        return day.atTime(20, 0).atZone(AllocationService.BUSINESS_ZONE).toOffsetDateTime();
    }

    private long center(int distance, String type) {
        long center = data.warehouse();
        route(center, distance, type);
        return center;
    }

    private void route(long center, int distance, String type) {
        jdbc.sql("""
                INSERT INTO warehouse_delivery_regions(warehouse_id,region_code,distance_km,estimated_minutes,region_type)
                VALUES (?, 'TEST', ?, 30, ?)
                """).params(center, distance, type).update();
        capacity(center, 100);
    }

    private void capacity(long center, int quantity) {
        jdbc.sql("UPDATE warehouse_capacities SET capacity_date=?, capacity=?, allocated_capacity=0 WHERE warehouse_id=?")
                .params(tomorrow, quantity, center).update();
    }

    private void secondDay(long order, long center, int first, int second) {
        capacity(center, first);
        LocalDate day = tomorrow.plusDays(1);
        jdbc.sql("INSERT INTO warehouse_capacities(warehouse_id, capacity_date, capacity) VALUES (?,?,?)")
                .params(center, day, second).update();
        jdbc.sql("UPDATE orders SET delivery_deadline=? WHERE id=?").params(deadline(day), order).update();
    }

    private int count(String sql) {
        return jdbc.sql(sql).query(Integer.class).single();
    }

    private String orderTimes(long order) {
        return jdbc.sql("SELECT concat(expires_at, delivery_deadline) FROM orders WHERE id=?")
                .param(order).query(String.class).single();
    }

    private List<String> snapshot() {
        return List.of("orders", "order_items", "inventory", "warehouse_capacities", "reservations", "shipments",
                "idempotency_keys").stream().map(table -> jdbc.sql(
                        "SELECT coalesce(jsonb_agg(t ORDER BY t.id)::text,'[]') FROM " + table + " t")
                        .query(String.class).single()).toList();
    }
}
