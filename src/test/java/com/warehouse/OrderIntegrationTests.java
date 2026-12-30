package com.warehouse;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import javax.sql.DataSource;

import com.warehouse.order.CreateOrderRequest;
import com.warehouse.order.OrderService;
import com.warehouse.order.OrderExpirationTransaction;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;

@ActiveProfiles("local")
@Import(OrderIntegrationTests.Config.class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class OrderIntegrationTests {

    private static final Instant NOW = Instant.parse("2030-01-02T00:00:00Z");
    private static final Instant TODAY = Instant.parse("2030-01-02T11:00:00Z");
    private static final Instant TOMORROW = Instant.parse("2030-01-03T11:00:00Z");
    private static final LocalDate DAY = LocalDate.of(2030, 1, 2);
    private static final String CUSTOMER_PASSWORD = UUID.randomUUID().toString();
    private static final String OPERATOR_PASSWORD = UUID.randomUUID().toString();

    @Autowired io.micrometer.core.instrument.MeterRegistry meters;
    @Autowired org.springframework.transaction.PlatformTransactionManager manager;
    @Autowired JdbcClient jdbc;
    @Autowired DataSource dataSource;
    @Autowired OrderService orders;
    @Autowired OrderExpirationTransaction expiration;
    @Autowired TestClock clock;
    @LocalServerPort int port;

    private final JsonMapper json = JsonMapper.builder().build();
    private HttpClient client;
    private String region;
    private long addressId;
    private long product;
    private long warehouse;
    private long inventory;
    private TestSession customer;
    @Autowired private CountingEncoder encoder;

    @DynamicPropertySource
    static void credentials(DynamicPropertyRegistry registry) {
        registry.add("warehouse.local.customer-password", () -> CUSTOMER_PASSWORD);
        registry.add("warehouse.local.operator-password", () -> OPERATOR_PASSWORD);
    }

    @BeforeEach
    void fixture() throws Exception {
        clock.set(NOW);
        region = "T-" + UUID.randomUUID().toString().substring(0, 16);
        addressId = address(1);
        product = product("ACTIVE");
        warehouse = warehouse(region, "PRIMARY", 10, 100, DAY);
        inventory = stock(warehouse, product, 30);
        client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
        encoder.checks.set(0);
        customer = TestSession.login(client, port, "customer001", CUSTOMER_PASSWORD);
    }

    @AfterEach
    void closeClient() {
        client.close();
    }

    @Test
    void createsPendingOrderAndPersistsSnapshotsAndExactExpiry() throws Exception {
        String key = key();
        var response = post(key, request(product, 4), customer, true);
        assertThat(response.statusCode()).isEqualTo(201);
        var body = json.readTree(response.body());
        long orderId = body.path("orderId").asLong();
        assertThat(response.headers().firstValue("Location")).contains("/api/v1/orders/" + orderId);
        assertThat(body.path("status").asString()).isEqualTo("PENDING");
        assertThat(Instant.parse(body.path("expiresAt").asString())).isEqualTo(NOW.plusSeconds(600));
        assertThat(Instant.parse(body.path("deliveryDeadline").asString())).isEqualTo(TODAY);
        assertThat(body.path("paymentAvailable").asBoolean()).isTrue();
        assertItem(body, 4, 4, 0);
        assertThat(reserved(inventory)).isEqualTo(4);
        assertThat(held(inventory)).isEqualTo(4);
        jdbc.sql("UPDATE products SET name = 'Changed', unit_price = 99 WHERE id=?").param(product).update();
        jdbc.sql("UPDATE customer_addresses SET address='Changed' WHERE id=?").param(addressId).update();
        var row = jdbc.sql("""
                SELECT o.address, o.total_amount, o.customer_id, i.product_name, i.unit_price,
                       extract(epoch FROM (o.expires_at - o.created_at))::int AS ttl
                FROM orders o JOIN order_items i ON i.order_id=o.id WHERE o.id=?
                """).param(orderId).query().singleRow();
        assertThat(row.get("address")).isEqualTo("Test address");
        assertThat(row.get("product_name")).isEqualTo("Test product");
        assertThat(row.get("unit_price").toString()).isEqualTo("12.50");
        assertThat(row.get("total_amount").toString()).isEqualTo("50.00");
        assertThat(((Number) row.get("customer_id")).longValue()).isEqualTo(1);
        assertThat(row.get("ttl")).isEqualTo(600);
        assertThat(jdbc.sql("""
                SELECT count(*) FROM reservations r JOIN order_items i ON r.order_item_id=i.id
                WHERE i.order_id=? AND r.status='HELD' AND r.priority_at=r.created_at
                  AND r.incoming_stock_id IS NULL AND r.shipment_id IS NULL
                """).param(orderId).query(Long.class).single()).isEqualTo(1);
        assertThat(jdbc.sql("SELECT allocated_capacity FROM warehouse_capacities WHERE warehouse_id=?")
                .param(warehouse).query(Integer.class).single()).isZero();
        var replay = post(key, request(product, 4), customer, true);
        assertThat(replay.body()).isEqualTo(response.body());
    }

    @Test
    void multipleItemsShareCapacityAndAlternativeCoversRemainder() throws Exception {
        jdbc.sql("UPDATE warehouse_capacities SET capacity=5 WHERE warehouse_id=?").param(warehouse).update();
        long second = product("ACTIVE");
        long secondStock = stock(warehouse, second, 30);
        long alternative = warehouse(region, "ALTERNATIVE", 20, 30, DAY);
        long alternativeStock = stock(alternative, second, 30);
        long outside = warehouse(region + "X", "PRIMARY", 1, 100, DAY);
        long outsideStock = stock(outside, second, 100);
        var request = new CreateOrderRequest(addressId, List.of(new CreateOrderRequest.Item(product, 4),
                new CreateOrderRequest.Item(second, 4)), TODAY);
        var body = created(post(key(), request, customer, true));
        assertThat(body.path("paymentAvailable").asBoolean()).isTrue();
        assertThat(reserved(inventory)).isEqualTo(4);
        assertThat(reserved(secondStock)).isEqualTo(1);
        assertThat(reserved(alternativeStock)).isEqualTo(3);
        assertThat(reserved(outsideStock)).isZero();
        assertThat(jdbc.sql("SELECT sum(allocated_capacity) FROM warehouse_capacities WHERE warehouse_id IN (?,?)")
                .params(warehouse, alternative).query(Long.class).single()).isZero();
    }

    @Test
    void restrictedBananaOrderIsFullyReservedThroughHttpAndReorderedRequestReplays() throws Exception {
        jdbc.sql("UPDATE inventory SET physical_quantity=8 WHERE id=?").param(inventory).update();
        jdbc.sql("UPDATE warehouse_capacities SET capacity=10 WHERE warehouse_id=?").param(warehouse).update();
        long banana = product("ACTIVE");
        long bananaStock = stock(warehouse, banana, 10);
        long incheon = warehouse(region, "PRIMARY", 20, 20, DAY);
        long incheonApple = stock(incheon, product, 15);
        var items = List.of(new CreateOrderRequest.Item(product, 10), new CreateOrderRequest.Item(banana, 5));
        var key = key();
        var first = post(key, new CreateOrderRequest(addressId, items, TODAY), customer, true);
        var body = created(first);
        assertThat(body.path("paymentAvailable").asBoolean()).isTrue();
        assertThat(body.path("items").get(0).path("reservedQuantity").asInt()).isEqualTo(10);
        assertThat(body.path("items").get(1).path("reservedQuantity").asInt()).isEqualTo(5);
        assertThat(reserved(inventory)).isEqualTo(5);
        assertThat(reserved(bananaStock)).isEqualTo(5);
        assertThat(reserved(incheonApple)).isEqualTo(5);
        var replay = post(key, new CreateOrderRequest(addressId, items.reversed(), TODAY), customer, true);
        assertThat(replay.statusCode()).isEqualTo(201);
        assertThat(replay.body()).isEqualTo(first.body());
        assertThat(orderCount()).isOne();
        assertThat(held(inventory) + held(bananaStock) + held(incheonApple)).isEqualTo(15);
        assertThat(jdbc.sql("SELECT sum(allocated_capacity) FROM warehouse_capacities WHERE warehouse_id IN (?,?)")
                .params(warehouse, incheon).query(Long.class).single()).isZero();
    }

    @Test
    void implicitDeadlineChoosesCheaperTomorrowAndExplicitTodayStaysFixedOverHttp() throws Exception {
        jdbc.sql("UPDATE warehouse_delivery_regions SET distance_km=40 WHERE warehouse_id=?").param(warehouse).update();
        long cheaper = warehouse(region, "PRIMARY", 15, 100, DAY.plusDays(1));
        long cheaperStock = stock(cheaper, product, 30);
        var implicit = created(post(key(), request(product, 2), customer, true));
        assertThat(Instant.parse(implicit.path("deliveryDeadline").asString())).isEqualTo(TOMORROW);
        assertItem(implicit, 2, 2, 0);
        assertThat(reserved(cheaperStock)).isEqualTo(2);
        assertThat(reserved(inventory)).isZero();

        var explicit = created(post(key(), new CreateOrderRequest(addressId,
                List.of(new CreateOrderRequest.Item(product, 2)), TODAY), customer, true));
        assertThat(Instant.parse(explicit.path("deliveryDeadline").asString())).isEqualTo(TODAY);
        assertItem(explicit, 2, 2, 0);
        assertThat(reserved(inventory)).isEqualTo(2);
        assertThat(jdbc.sql("SELECT sum(allocated_capacity) FROM warehouse_capacities WHERE warehouse_id IN (?,?)")
                .params(warehouse, cheaper).query(Long.class).single()).isZero();
    }

    @Test
    void implicitEqualCostPlansPreferTodayOverHttp() throws Exception {
        long tomorrowCenter = warehouse(region, "PRIMARY", 10, 100, DAY.plusDays(1));
        long tomorrowStock = stock(tomorrowCenter, product, 30);
        var body = created(post(key(), request(product, 1), customer, true));
        assertThat(Instant.parse(body.path("deliveryDeadline").asString())).isEqualTo(TODAY);
        assertThat(reserved(inventory)).isOne();
        assertThat(reserved(tomorrowStock)).isZero();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void lockWaitReplansLatestStockAndRespectsExplicitDeadline(boolean explicit) throws Exception {
        long tomorrowCenter = warehouse(region, "PRIMARY", 10, 100, DAY.plusDays(1));
        long tomorrowStock = stock(tomorrowCenter, product, 30);
        try (var connection = dataSource.getConnection();
             var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            connection.setAutoCommit(false);
            int blocker;
            try (var statement = connection.createStatement();
                 var rows = statement.executeQuery("SELECT pg_backend_pid()")) {
                rows.next();
                blocker = rows.getInt(1);
            }
            try (var lock = connection.prepareStatement("SELECT id FROM inventory WHERE id=? FOR UPDATE")) {
                lock.setLong(1, inventory);
                lock.executeQuery().close();
            }
            var request = new CreateOrderRequest(addressId, List.of(new CreateOrderRequest.Item(product, 2)), explicit ? TODAY : null);
            String requestKey = key();
            var future = executor.submit(() -> post(requestKey, request, customer, true));
            try {
                long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
                boolean waiting = false;
                while (System.nanoTime() < until && !future.isDone()) {
                    waiting = jdbc.sql("SELECT count(*) FROM pg_stat_activity WHERE ? = ANY(pg_blocking_pids(pid))")
                            .param(blocker).query(Long.class).single() > 0;
                    if (waiting) break;
                    Thread.sleep(50);
                }
                assertThat(waiting).as("order is waiting for the inventory lock after candidate collection").isTrue();
                clock.set(NOW.plusSeconds(90));
                try (var update = connection.prepareStatement("UPDATE inventory SET physical_quantity=0 WHERE id=?")) {
                    update.setLong(1, inventory);
                    assertThat(update.executeUpdate()).isOne();
                }
                connection.commit();
            } finally {
                // Release the lock before closing the executor even if the assertion fails.
                connection.rollback();
            }
            var response = future.get(30, TimeUnit.SECONDS);
            var body = created(response);
            assertThat(Instant.parse(body.path("deliveryDeadline").asString())).isEqualTo(explicit ? TODAY : TOMORROW);
            assertThat(Instant.parse(body.path("expiresAt").asString())).isEqualTo(NOW.plusSeconds(600));
            assertItem(body, 2, explicit ? 0 : 2, explicit ? 2 : 0);
            assertThat(body.path("paymentAvailable").asBoolean()).isEqualTo(!explicit);
            assertThat(reserved(inventory)).isZero();
            assertThat(reserved(tomorrowStock)).isEqualTo(explicit ? 0 : 2);
            assertThat(held(tomorrowStock)).isEqualTo(explicit ? 0 : 2);
            assertThat(orderCount()).isOne();
            assertThat(keyCount(requestKey)).isOne();
            var replay = post(requestKey, request, customer, true);
            assertThat(replay.statusCode()).isEqualTo(201);
            assertThat(replay.body()).isEqualTo(response.body());
            assertThat(replay.headers().firstValue("Location")).isEqualTo(response.headers().firstValue("Location"));
            assertThat(orderCount()).isOne();
            assertThat(held(tomorrowStock)).isEqualTo(explicit ? 0 : 2);
        }
    }

    @Test
    void automaticDeadlineAndOriginalResponseReplayEvenAfterActualExpiration() throws Exception {
        String requestKey = key();
        var request = request(product, 2);
        var first = post(requestKey, request, customer, true);
        var body = created(first);
        long orderId = body.path("orderId").asLong();
        assertThat(reserved(inventory)).isEqualTo(2);
        // Expiration uses database time, not the fixed future Clock used by order creation.
        jdbc.sql("""
                UPDATE orders SET created_at=statement_timestamp()-interval '11 minutes',
                    expires_at=statement_timestamp()-interval '1 minute' WHERE id=?
                """).param(orderId).update();
        assertThat(expiration.expire(orderId)).isTrue();
        assertThat(reserved(inventory)).isZero();
        assertThat(held(inventory)).isZero();
        var replay = post(requestKey, request, customer, true);
        assertThat(replay.statusCode()).isEqualTo(201);
        assertThat(replay.body()).isEqualTo(first.body());
        assertThat(replay.headers().firstValue("Location")).isEqualTo(first.headers().firstValue("Location"));
        assertThat(orderCount()).isOne();
        assertThat(keyCount(requestKey)).isOne();
        assertThat(reserved(inventory)).isZero();
        assertThat(jdbc.sql("SELECT status FROM orders WHERE id=?").param(orderId).query(String.class).single())
                .isEqualTo("EXPIRED");
        assertThat(jdbc.sql("SELECT count(*) FROM reservations WHERE inventory_id=? AND status='EXPIRED'")
                .param(inventory).query(Long.class).single()).isOne();
    }

    @Test
    void partialAndZeroAvailabilityAreNormalResults() throws Exception {
        var partial = created(post(key(), request(product, 35), customer, true));
        assertItem(partial, 35, 30, 5);
        assertThat(partial.path("paymentAvailable").asBoolean()).isFalse();
        var none = created(post(key(), request(product, 2), customer, true));
        assertItem(none, 2, 0, 2);
        assertThat(none.path("paymentAvailable").asBoolean()).isFalse();
        assertThat(reserved(inventory)).isEqualTo(30);
        assertThat(held(inventory)).isEqualTo(30);
        assertThat(orderCount()).isEqualTo(2);
    }

    @Test
    void explicitDeadlineIsPreservedAndLateRouteIsExcluded() throws Exception {
        jdbc.sql("UPDATE warehouse_delivery_regions SET estimated_minutes=700 WHERE warehouse_id=?")
                .param(warehouse).update();
        jdbc.sql("""
                INSERT INTO warehouse_capacities (warehouse_id, capacity_date, capacity)
                VALUES (?,?,100)
                """).params(warehouse, DAY.plusDays(1)).update();
        var explicit = created(post(key(), new CreateOrderRequest(addressId,
                List.of(new CreateOrderRequest.Item(product, 1)), TODAY), customer, true));
        assertItem(explicit, 1, 0, 1);
        assertThat(Instant.parse(explicit.path("deliveryDeadline").asString())).isEqualTo(TODAY);
        var implicit = created(post(key(), request(product, 1), customer, true));
        assertItem(implicit, 1, 1, 0);
        assertThat(Instant.parse(implicit.path("deliveryDeadline").asString())).isEqualTo(TOMORROW);
    }

    @Test
    void invalidItemsAndOwnershipAreRejectedWithoutKeys() throws Exception {
        long inactive = product("INACTIVE");
        long foreignAddress = address(2);
        String invalidKey = key();
        assertError(post(invalidKey, request(inactive, 1), customer, true), 400, "INVALID_REQUEST");
        assertError(post(key(), request(product, 0), customer, true), 400, "INVALID_REQUEST");
        assertError(post(key(), new CreateOrderRequest(addressId, List.of(new CreateOrderRequest.Item(product, 1),
                new CreateOrderRequest.Item(product, 2)), null), customer, true), 400, "INVALID_REQUEST");
        assertError(post(key(), new CreateOrderRequest(foreignAddress, List.of(new CreateOrderRequest.Item(product, 1)), null),
                customer, true), 404, "RESOURCE_NOT_FOUND");
        assertError(post(null, request(product, 1), customer, true), 400, "INVALID_REQUEST");
        var decimal = HttpRequest.newBuilder(uri("/api/v1/orders")).header("Content-Type", "application/json")
                .header("Idempotency-Key", key()).header("Cookie", customer.cookie).header(customer.header, customer.token)
                .POST(HttpRequest.BodyPublishers.ofString("""
                        {"addressId":%d,"items":[{"productId":%d,"quantity":1.9}]}
                        """.formatted(addressId, product))).build();
        assertError(client.send(decimal, HttpResponse.BodyHandlers.ofString()), 400, "INVALID_REQUEST");
        assertThat(orderCount()).isZero();
        assertThat(keyCount(invalidKey)).isZero();
        assertThat(reserved(inventory)).isZero();
    }

    @Test
    void rejectsMissingAuthenticationWrongRoleAndCsrf() throws Exception {
        assertError(post(key(), request(product, 1), null, true), 401, "UNAUTHENTICATED");
        assertError(post(key(), request(product, 1), TestSession.login(client, port, "operator", OPERATOR_PASSWORD), true), 403, "FORBIDDEN");
        assertError(post(key(), request(product, 1), customer, false), 403, "FORBIDDEN");
        assertThat(orderCount()).isZero();
    }

    @Test
    void idempotencyReusesCanonicalResponseAndRejectsDifferentRequest() throws Exception {
        long second = product("ACTIVE");
        stock(warehouse, second, 10);
        String key = key();
        var original = new CreateOrderRequest(addressId, List.of(new CreateOrderRequest.Item(product, 2),
                new CreateOrderRequest.Item(second, 3)), TODAY);
        var reordered = new CreateOrderRequest(addressId, List.of(new CreateOrderRequest.Item(second, 3),
                new CreateOrderRequest.Item(product, 2)), TODAY);
        var first = post(key, original, customer, true);
        assertThat(first.statusCode()).isEqualTo(201);
        var replay = post(key, reordered, customer, true);
        assertThat(replay.statusCode()).isEqualTo(201);
        assertThat(replay.body()).isEqualTo(first.body());
        assertThat(replay.headers().firstValue("Location")).isEqualTo(first.headers().firstValue("Location"));
        assertError(post(key, request(product, 3), customer, true), 409, "IDEMPOTENCY_KEY_CONFLICT");
        assertThat(orderCount()).isOne();
        assertThat(keyCount(key)).isOne();
        assertThat(reserved(inventory)).isEqualTo(2);
    }

    @Test
    void simultaneousDuplicateRequestsCreateExactlyOneOrder() throws Exception {
        String key = key();
        var request = request(product, 2);
        var gate = new CountDownLatch(1);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var first = executor.submit(() -> { gate.await(); return orders.create(1, key, request); });
            var second = executor.submit(() -> { gate.await(); return orders.create(1, key, request); });
            gate.countDown();
            var a = first.get(30, TimeUnit.SECONDS);
            var b = second.get(30, TimeUnit.SECONDS);
            assertThat(a).isEqualTo(b);
        }
        assertThat(orderCount()).isOne();
        assertThat(keyCount(key)).isOne();
        assertThat(reserved(inventory)).isEqualTo(2);
        assertThat(held(inventory)).isEqualTo(2);
        System.out.println("Duplicate requests=2, successful responses=2, orders=1, reserved=2, held=2");
    }

    @Test
    void concurrentRequestsCannotOverReserveThirtyUnits() throws Exception {
        var start = new CountDownLatch(1);
        var ready = new CountDownLatch(100);
        int success = 0, shortage = 0, failed = 0;
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var tasks = new ArrayList<java.util.concurrent.Future<Integer>>();
            for (int i = 0; i < 100; i++) {
                tasks.add(executor.submit(() -> {
                    ready.countDown();
                    start.await();
                    var response = orders.create(1, key(), request(product, 1));
                    if (response.status() != 201) return -1;
                    return json.readTree(response.body()).path("items").get(0).path("reservedQuantity").asInt();
                }));
            }
            try {
                assertThat(ready.await(20, TimeUnit.SECONDS)).isTrue();
            } finally {
                start.countDown();
            }
            for (var task : tasks) {
                try {
                    int count = task.get(60, TimeUnit.SECONDS);
                    if (count == 1) success++;
                    else if (count == 0) shortage++;
                    else failed++;
                } catch (java.util.concurrent.ExecutionException failure) {
                    failed++;
                }
            }
        }
        System.out.printf("Concurrent requests=100 acquired=%d shortage=%d failed=%d physical=%d reserved=%d held=%d%n",
                success, shortage, failed, physical(inventory), reserved(inventory), held(inventory));
        assertThat(success).isEqualTo(30);
        assertThat(shortage).isEqualTo(70);
        assertThat(failed).isZero();
        assertThat(orderCount()).isEqualTo(100);
        assertThat(physical(inventory)).isEqualTo(30);
        assertThat(reserved(inventory)).isEqualTo(30);
        assertThat(held(inventory)).isEqualTo(30);
    }

    @Test
    void concurrentMultipleItemOrdersWithOppositeInputOrderPreserveBothStocks() throws Exception {
        long second = product("ACTIVE");
        long secondStock = stock(warehouse, second, 30);
        var first = new CreateOrderRequest(addressId, List.of(new CreateOrderRequest.Item(product, 20),
                new CreateOrderRequest.Item(second, 20)), TODAY);
        var reversed = new CreateOrderRequest(addressId, List.of(new CreateOrderRequest.Item(second, 20),
                new CreateOrderRequest.Item(product, 20)), TODAY);
        var gate = new CountDownLatch(1);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var a = executor.submit(() -> { gate.await(); return orders.create(1, key(), first); });
            var b = executor.submit(() -> { gate.await(); return orders.create(1, key(), reversed); });
            gate.countDown();
            var one = json.readTree(a.get(30, TimeUnit.SECONDS).body());
            var two = json.readTree(b.get(30, TimeUnit.SECONDS).body());
            assertThat(List.of(one.path("paymentAvailable").asBoolean(), two.path("paymentAvailable").asBoolean()))
                    .containsExactlyInAnyOrder(true, false);
        }
        assertThat(orderCount()).isEqualTo(2);
        assertThat(reserved(inventory)).isEqualTo(30);
        assertThat(reserved(secondStock)).isEqualTo(30);
        assertThat(held(inventory)).isEqualTo(30);
        assertThat(held(secondStock)).isEqualTo(30);
        System.out.println("Multi-row requests=2, full=1, partial=1, failed=0, reserved=30+30, held=30+30");
    }

    @Test
    void transientDeadlockSqlStateRestartsWholeTransaction() throws Exception {
        long second = product("ACTIVE");
        long secondStock = stock(warehouse, second, 10);
        String key = key();
        var request = new CreateOrderRequest(addressId, List.of(new CreateOrderRequest.Item(product, 2),
                new CreateOrderRequest.Item(second, 3)), TODAY);
        jdbc.sql("CREATE SEQUENCE test_deadlock_probe").update();
        jdbc.sql("""
                CREATE FUNCTION test_deadlock_once() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                  IF NEW.inventory_id = %d THEN
                    IF nextval('test_deadlock_probe') = 1 THEN
                      RAISE EXCEPTION 'Injected deadlock SQLSTATE' USING ERRCODE = '40P01';
                    END IF;
                  END IF;
                  RETURN NEW;
                END $$
                """.formatted(secondStock)).update();
        jdbc.sql("CREATE TRIGGER test_deadlock_once BEFORE INSERT ON reservations FOR EACH ROW EXECUTE FUNCTION test_deadlock_once()").update();
        try {
            var body = created(post(key, request, customer, true));
            assertThat(body.path("paymentAvailable").asBoolean()).isTrue();
            assertThat(jdbc.sql("SELECT last_value FROM test_deadlock_probe").query(Long.class).single()).isEqualTo(2);
            assertThat(orderCount()).isOne();
            assertThat(keyCount(key)).isOne();
            assertThat(reserved(inventory)).isEqualTo(2);
            assertThat(reserved(secondStock)).isEqualTo(3);
            assertThat(held(inventory)).isEqualTo(2);
            assertThat(held(secondStock)).isEqualTo(3);
        } finally {
            jdbc.sql("DROP TRIGGER test_deadlock_once ON reservations").update();
            jdbc.sql("DROP FUNCTION test_deadlock_once()").update();
            jdbc.sql("DROP SEQUENCE test_deadlock_probe").update();
        }
    }

    @Test
    void failureDuringSecondReservationRollsBackAllWritesAndKey() throws Exception {
        long second = product("ACTIVE");
        long secondStock = stock(warehouse, second, 10);
        String key = key();
        var request = new CreateOrderRequest(addressId, List.of(new CreateOrderRequest.Item(product, 2),
                new CreateOrderRequest.Item(second, 3)), TODAY);
        jdbc.sql("CREATE SEQUENCE test_order_failure_probe").update();
        jdbc.sql("""
                CREATE FUNCTION test_order_failure() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                  IF NEW.inventory_id = %d THEN
                    IF (SELECT reserved_quantity FROM inventory WHERE id = %d) <> 2 THEN
                      RAISE EXCEPTION 'First reservation did not run';
                    END IF;
                    PERFORM nextval('test_order_failure_probe');
                    RAISE EXCEPTION 'Forced second reservation failure';
                  END IF;
                  RETURN NEW;
                END $$
                """.formatted(secondStock, inventory)).update();
        jdbc.sql("CREATE TRIGGER test_order_failure BEFORE INSERT ON reservations FOR EACH ROW EXECUTE FUNCTION test_order_failure()").update();
        try {
            assertError(post(key, request, customer, true), 500, "INTERNAL_ERROR");
            assertThat(jdbc.sql("SELECT is_called FROM test_order_failure_probe").query(Boolean.class).single()).isTrue();
            assertThat(orderCount()).isZero();
            assertThat(keyCount(key)).isZero();
            assertThat(reserved(inventory)).isZero();
            assertThat(reserved(secondStock)).isZero();
            assertThat(held(inventory)).isZero();
            assertThat(held(secondStock)).isZero();
        } finally {
            jdbc.sql("DROP TRIGGER test_order_failure ON reservations").update();
            jdbc.sql("DROP FUNCTION test_order_failure()").update();
            jdbc.sql("DROP SEQUENCE test_order_failure_probe").update();
        }
        assertThat(post(key, request, customer, true).statusCode()).isEqualTo(201);
        assertThat(orderCount()).isOne();
        assertThat(held(inventory)).isEqualTo(2);
        assertThat(held(secondStock)).isEqualTo(3);
    }

    @Test
    void conditionalUpdateReturningZeroDoesNotCreateReservation() throws Exception {
        jdbc.sql("""
                CREATE FUNCTION test_skip_inventory() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                  IF NEW.id = %d THEN RETURN NULL; END IF;
                  RETURN NEW;
                END $$
                """.formatted(inventory)).update();
        jdbc.sql("CREATE TRIGGER test_skip_inventory BEFORE UPDATE ON inventory FOR EACH ROW EXECUTE FUNCTION test_skip_inventory()").update();
        try {
            var body = created(post(key(), request(product, 2), customer, true));
            assertItem(body, 2, 0, 2);
            assertThat(reserved(inventory)).isZero();
            assertThat(held(inventory)).isZero();
            assertThat(orderCount()).isOne();
        } finally {
            jdbc.sql("DROP TRIGGER test_skip_inventory ON inventory").update();
            jdbc.sql("DROP FUNCTION test_skip_inventory()").update();
        }
    }

    @Test
    void paymentUsesOrderSnapshotsAndReplaysWithoutLocationOrDuplicateShipment() throws Exception {
        useDatabaseTimeForPayments();
        String key = key();
        long orderId = created(post(key, request(product, 4), customer, true)).path("orderId").asLong();
        long otherId = created(post(key(), request(product, 2), customer, true)).path("orderId").asLong();
        jdbc.sql("UPDATE products SET unit_price = 99 WHERE id=?").param(product).update();
        jdbc.sql("UPDATE customer_addresses SET region_code='NO_ROUTE' WHERE id=?").param(addressId).update();

        // The same key is valid for order creation and payment because the operations differ.
        var first = pay(orderId, key, customer, true);
        assertThat(first.statusCode()).as(first.body()).isEqualTo(200);
        assertThat(first.headers().firstValue("Location")).isEmpty();
        var body = json.readTree(first.body());
        assertThat(body.path("orderId").asLong()).isEqualTo(orderId);
        assertThat(body.path("status").asString()).isEqualTo("CONFIRMED");
        assertThat(body.path("amount").asDouble()).isEqualTo(50.0);
        assertThat(body.path("shipmentIds").size()).isOne();

        var replay = pay(orderId, key, customer, true);
        assertThat(replay.statusCode()).isEqualTo(200);
        assertThat(replay.headers().firstValue("Location")).isEmpty();
        assertThat(replay.body()).isEqualTo(first.body());
        assertError(pay(otherId, key, customer, true), 409, "IDEMPOTENCY_KEY_CONFLICT");
        assertThat(keyCount(key)).isEqualTo(2);
        assertThat(jdbc.sql("SELECT id FROM shipments WHERE order_id=? AND status='READY'")
                .param(orderId).query(Long.class).single()).isEqualTo(body.path("shipmentIds").get(0).asLong());
        assertThat(jdbc.sql("SELECT allocated_capacity FROM warehouse_capacities WHERE warehouse_id=?")
                .param(warehouse).query(Integer.class).single()).isEqualTo(4);
        assertThat(held(inventory)).isEqualTo(2);
        assertThat(reserved(inventory)).isEqualTo(6);
    }

    @Test
    void paymentRejectsNineAvailableAcrossTwoSubstitutesForTenHeldWithoutChangingOrder() throws Exception {
        useDatabaseTimeForPayments();
        String creationKey = key();
        var order = created(post(creationKey, request(product, 10), customer, true));
        assertItem(order, 10, 10, 0);
        long orderId = order.path("orderId").asLong();
        var day = Instant.parse(order.path("deliveryDeadline").asString()).atZone(ZoneId.of("Asia/Seoul")).toLocalDate();
        jdbc.sql("UPDATE warehouse_capacities SET capacity=0 WHERE warehouse_id=?").param(warehouse).update();
        long incheon = warehouse(region, "ALTERNATIVE", 20, 10, day);
        long bucheon = warehouse(region, "ALTERNATIVE", 25, 10, day);
        long first = stock(incheon, product, 6);
        long second = stock(bucheon, product, 3);
        String snapshot = """
                SELECT o.status, o.expires_at, o.delivery_deadline, r.id, r.status AS reservation_status,
                       r.quantity, r.inventory_id, r.priority_at, r.shipment_id
                FROM orders o JOIN order_items i ON i.order_id=o.id JOIN reservations r ON r.order_item_id=i.id
                WHERE o.id=?
                """;
        var before = jdbc.sql(snapshot).param(orderId).query().singleRow();
        String paymentKey = key();

        assertError(pay(orderId, paymentKey, customer, true), 409, "CAPACITY_UNAVAILABLE");

        assertThat(jdbc.sql(snapshot).param(orderId).query().singleRow()).isEqualTo(before);
        assertThat(held(inventory)).isEqualTo(10);
        assertThat(List.of(reserved(inventory), reserved(first), reserved(second))).containsExactly(10, 0, 0);
        assertThat(List.of(physical(inventory), physical(first), physical(second))).containsExactly(30, 6, 3);
        assertThat(jdbc.sql("SELECT sum(allocated_capacity) FROM warehouse_capacities WHERE warehouse_id IN (?,?,?)")
                .params(warehouse, incheon, bucheon).query(Long.class).single()).isZero();
        assertThat(jdbc.sql("SELECT count(*) FROM shipments WHERE order_id=?").param(orderId).query(Long.class).single())
                .isZero();
        assertThat(keyCount(paymentKey)).isZero();
        assertThat(keyCount(creationKey)).isOne();
    }

    @Test
    void paymentRequiresOwnerCustomerCsrfAndKeyAndRejectsClientSuppliedDetails() throws Exception {
        useDatabaseTimeForPayments();
        long orderId = created(post(key(), request(product, 1), customer, true)).path("orderId").asLong();
        String key = key();
        assertError(pay(orderId, key, null, true), 401, "UNAUTHENTICATED");
        assertError(pay(orderId, key, TestSession.login(client, port, "operator", OPERATOR_PASSWORD), true), 403, "FORBIDDEN");
        assertError(pay(orderId, key, customer, false), 403, "FORBIDDEN");
        assertError(pay(orderId, key, TestSession.login(client, port, "customer002", CUSTOMER_PASSWORD), true), 404, "RESOURCE_NOT_FOUND");
        assertError(pay(orderId, null, customer, true), 400, "INVALID_REQUEST");
        var forged = HttpRequest.newBuilder(uri("/api/v1/orders/" + orderId + "/payments"))
                .header("Content-Type", "application/json").header("Idempotency-Key", key)
                .header("Cookie", customer.cookie).header(customer.header, customer.token)
                .POST(HttpRequest.BodyPublishers.ofString("{\"customerId\":2,\"amount\":1}")).build();
        assertError(client.send(forged, HttpResponse.BodyHandlers.ofString()), 400, "INVALID_REQUEST");
        assertThat(keyCount(key)).isZero();
        assertThat(jdbc.sql("SELECT status FROM orders WHERE id=?").param(orderId).query(String.class).single())
                .isEqualTo("PENDING");
        assertThat(held(inventory)).isOne();
        assertThat(jdbc.sql("SELECT allocated_capacity FROM warehouse_capacities WHERE warehouse_id=?")
                .param(warehouse).query(Integer.class).single()).isZero();
        assertThat(jdbc.sql("SELECT count(*) FROM shipments WHERE order_id=?").param(orderId).query(Long.class).single())
                .isZero();
    }

    @Test
    void ownerCanCancelAndOnlyOperatorCanDispatchAndDeliverWithCsrfAndIdempotency() throws Exception {
        useDatabaseTimeForPayments();
        long orderId = created(post(key(), request(product, 4), customer, true)).path("orderId").asLong();
        long itemId = jdbc.sql("SELECT id FROM order_items WHERE order_id=?").param(orderId).query(Long.class).single();
        String path = "/api/v1/orders/" + orderId + "/cancellations";
        String item = "{\"orderItemId\":" + itemId + ",\"quantity\":1}";
        String body = "{\"items\":[" + item + "]}";
        TestSession operator = TestSession.login(client, port, "operator", OPERATOR_PASSWORD);
        String key = key();
        assertError(command(path, body, key, null, true), 401, "UNAUTHENTICATED");
        assertError(command(path, body, key, operator, true), 403, "FORBIDDEN");
        assertError(command(path, body, key, customer, false), 403, "FORBIDDEN");
        assertError(command(path, body, key, TestSession.login(client, port, "customer002", CUSTOMER_PASSWORD), true), 404, "RESOURCE_NOT_FOUND");
        assertError(command(path, body, null, customer, true), 400, "INVALID_REQUEST");
        for (var invalid : List.of("{}", "{\"items\":[" + item + "," + item + "]}",
                body.replace("\"quantity\":1", "\"quantity\":0"))) {
            assertError(command(path, invalid, key, customer, true), 400, "INVALID_REQUEST");
        }
        var cancelled = command(path, body, key, customer, true);
        assertThat(cancelled.statusCode()).as(cancelled.body()).isEqualTo(200);
        assertThat(command(path, body, key, customer, true).body()).isEqualTo(cancelled.body());
        assertError(command(path, body.replace("\"quantity\":1", "\"quantity\":2"), key, customer, true),
                409, "IDEMPOTENCY_KEY_CONFLICT");
        assertThat(pay(orderId, key, customer, true).statusCode()).isEqualTo(200);
        long shipment = jdbc.sql("SELECT id FROM shipments WHERE order_id=?").param(orderId).query(Long.class).single();
        for (int offset : List.of(1, -1)) {
            DispatchTestData.schedule(jdbc, warehouse, offset);
            assertError(command("/api/v1/shipments/" + shipment + "/dispatch", null, key, operator, true),
                    409, "DISPATCH_DATE_MISMATCH");
        }
        DispatchTestData.schedule(jdbc, warehouse, 0);
        for (String action : List.of("dispatch", "deliver")) {
            String endpoint = "/api/v1/shipments/" + shipment + "/" + action;
            assertError(command(endpoint, null, key, null, true), 401, "UNAUTHENTICATED");
            assertError(command(endpoint, null, key, customer, true), 403, "FORBIDDEN");
            assertError(command(endpoint, null, key, operator, false), 403, "FORBIDDEN");
            assertError(command(endpoint, null, null, operator, true), 400, "INVALID_REQUEST");
            assertError(command(endpoint, "{}", key, operator, true), 400, "INVALID_REQUEST");
            var result = command(endpoint, null, key, operator, true);
            assertThat(result.statusCode()).as(result.body()).isEqualTo(200);
            assertThat(json.readTree(result.body()).path("orderStatus").asString())
                    .isEqualTo(action.equals("dispatch") ? "SHIPPING" : "DELIVERED");
            assertThat(command(endpoint, null, key, operator, true).body()).isEqualTo(result.body());
            assertThat(command(endpoint, null, key(), operator, true).statusCode()).isEqualTo(409);
        }
        assertThat(physical(inventory)).isEqualTo(27);
        assertThat(reserved(inventory)).isZero();
    }

    private HttpResponse<String> command(String path, String body, String key, TestSession auth, boolean csrf) throws Exception {
        var builder = HttpRequest.newBuilder(uri(path)).timeout(Duration.ofSeconds(15))
                .header("Content-Type", "application/json")
                .POST(body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        if (key != null) builder.header("Idempotency-Key", key);
        if (auth == null) auth = new TestSession(client, port);
        auth.apply(builder, csrf);
        return client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private void useDatabaseTimeForPayments() {
        var now = jdbc.sql("SELECT clock_timestamp()").query(java.time.OffsetDateTime.class).single().toInstant();
        clock.set(now);
        var tomorrow = now.atZone(ZoneId.of("Asia/Seoul")).toLocalDate().plusDays(1);
        jdbc.sql("UPDATE warehouse_capacities SET capacity_date=? WHERE warehouse_id=?")
                .params(tomorrow, warehouse).update();
    }

    private HttpResponse<String> pay(long orderId, String key, TestSession auth, boolean csrf) throws Exception {
        var builder = HttpRequest.newBuilder(uri("/api/v1/orders/" + orderId + "/payments"))
                .timeout(Duration.ofSeconds(30)).POST(HttpRequest.BodyPublishers.noBody());
        if (key != null) builder.header("Idempotency-Key", key);
        if (auth == null) auth = new TestSession(client, port);
        auth.apply(builder, csrf);
        return client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private long address(long owner) {
        return jdbc.sql("""
                INSERT INTO customer_addresses(customer_id, recipient_name, phone_number, address, postal_code, region_code)
                VALUES (?, 'Recipient', 'TEST', 'Test address', '00000', ?) RETURNING id
                """).params(owner, region).query(Long.class).single();
    }

    private long product(String status) {
        return jdbc.sql("INSERT INTO products(name, unit_price, status) VALUES ('Test product',12.50,?) RETURNING id")
                .param(status).query(Long.class).single();
    }

    private long warehouse(String regionCode, String type, int minutes, int capacity, LocalDate date) {
        long id = jdbc.sql("INSERT INTO warehouses(name,region,daily_capacity) VALUES ('Test warehouse',?,?) RETURNING id")
                .params(regionCode, capacity).query(Long.class).single();
        jdbc.sql("""
                INSERT INTO warehouse_delivery_regions(warehouse_id,region_code,distance_km,estimated_minutes,region_type)
                VALUES (?,?,?,?,?)
                """).params(id, regionCode, minutes, minutes, type).update();
        jdbc.sql("INSERT INTO warehouse_capacities(warehouse_id,capacity_date,capacity) VALUES (?,?,?)")
                .params(id, date, capacity).update();
        return id;
    }

    private long stock(long warehouseId, long productId, int quantity) {
        return jdbc.sql("INSERT INTO inventory(warehouse_id,product_id,physical_quantity) VALUES (?,?,?) RETURNING id")
                .params(warehouseId, productId, quantity).query(Long.class).single();
    }

    private int physical(long inventoryId) {
        return jdbc.sql("SELECT physical_quantity FROM inventory WHERE id=?").param(inventoryId).query(Integer.class).single();
    }

    private int reserved(long inventoryId) {
        return jdbc.sql("SELECT reserved_quantity FROM inventory WHERE id=?").param(inventoryId).query(Integer.class).single();
    }

    private int held(long inventoryId) {
        return jdbc.sql("SELECT coalesce(sum(quantity),0) FROM reservations WHERE inventory_id=? AND status='HELD'")
                .param(inventoryId).query(Integer.class).single();
    }

    private long orderCount() {
        return jdbc.sql("SELECT count(*) FROM orders WHERE region_code=?").param(region).query(Long.class).single();
    }

    private long keyCount(String key) {
        return jdbc.sql("SELECT count(*) FROM idempotency_keys WHERE request_key=?").param(key).query(Long.class).single();
    }

    private CreateOrderRequest request(long productId, int quantity) {
        return new CreateOrderRequest(addressId, List.of(new CreateOrderRequest.Item(productId, quantity)), null);
    }

    private JsonNode created(HttpResponse<String> response) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
        return json.readTree(response.body());
    }

    private void assertItem(JsonNode body, int requested, int reserved, int shortage) {
        var item = body.path("items").get(0);
        assertThat(item.path("requestedQuantity").asInt()).isEqualTo(requested);
        assertThat(item.path("reservedQuantity").asInt()).isEqualTo(reserved);
        assertThat(item.path("shortageQuantity").asInt()).isEqualTo(shortage);
    }

    private void assertError(HttpResponse<String> response, int status, String code) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
        var body = json.readTree(response.body());
        assertThat(body.path("code").asString()).isEqualTo(code);
        assertThat(body.path("requestId").asString()).isNotBlank();
    }

    private HttpResponse<String> post(String key, CreateOrderRequest request, TestSession auth, boolean csrf) throws Exception {
        var builder = HttpRequest.newBuilder(uri("/api/v1/orders"))
                .timeout(Duration.ofSeconds(30)).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(request)));
        if (key != null) builder.header("Idempotency-Key", key);
        if (auth == null) auth = new TestSession(client, port);
        auth.apply(builder, csrf);
        return client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private URI uri(String path) { return URI.create("http://127.0.0.1:" + port + path); }
    private static String key() { return UUID.randomUUID().toString(); }

    @Test
    void repeatedOrdersReuseLoginWithoutRecheckingPassword() throws Exception {
        for (int i = 0; i < 3; i++) {
            assertThat(post(key(), request(product, 1), customer, true).statusCode()).isEqualTo(201);
        }
        assertThat(encoder.checks.get()).isOne();
    }

    private double createdCount(String allocation) {
        var counter = meters.find("warehouse.orders.created").tag("allocation", allocation).counter();
        return counter == null ? 0 : counter.count();
    }

    @Test
    void countsActualAllocationOncePerCommittedOrder() throws Exception {
        double full = createdCount("full");
        double partial = createdCount("partial");
        double empty = createdCount("empty");
        String key = key();
        var request = request(product, 29);
        var original = created(post(key, request, customer, true));
        assertThat(created(post(key, request, customer, true))).isEqualTo(original);
        assertItem(created(post(key(), request(product, 2), customer, true)), 2, 1, 1);
        assertItem(created(post(key(), request(product, 1), customer, true)), 1, 0, 1);
        assertThat(createdCount("full")).isEqualTo(full + 1);
        assertThat(createdCount("partial")).isEqualTo(partial + 1);
        assertThat(createdCount("empty")).isEqualTo(empty + 1);
    }

    @Test
    void rolledBackOrderDoesNotIncrementMetrics() {
        double before = createdCount("full");
        String key = key();
        new org.springframework.transaction.support.TransactionTemplate(manager).executeWithoutResult(status -> {
            assertThat(orders.create(1, key, request(product, 1)).status()).isEqualTo(201);
            assertThat(createdCount("full")).isEqualTo(before);
            status.setRollbackOnly();
        });
        assertThat(createdCount("full")).isEqualTo(before);
        assertThat(keyCount(key)).isZero();
        assertThat(reserved(inventory)).isZero();
    }

    static class CountingEncoder implements PasswordEncoder {
        final AtomicInteger checks = new AtomicInteger();
        private final PasswordEncoder delegate;

        CountingEncoder(PasswordEncoder delegate) { this.delegate = delegate; }

        @Override public String encode(CharSequence raw) { return delegate.encode(raw); }

        @Override
        public boolean matches(CharSequence raw, String encoded) {
            checks.incrementAndGet();
            return delegate.matches(raw, encoded);
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class Config {
        @Bean @Primary
        CountingEncoder countingEncoder(PasswordEncoder passwordEncoder) { return new CountingEncoder(passwordEncoder); }

        @Bean @ServiceConnection
        PostgreSQLContainer postgres() {
            return new PostgreSQLContainer("postgres:18.7").withDatabaseName("warehouse_dev");
        }

        @Bean @Primary
        TestClock fixedClock() { return new TestClock(new AtomicReference<>(NOW), ZoneOffset.UTC); }
    }

    static final class TestClock extends Clock {
        private final AtomicReference<Instant> time;
        private final ZoneId zone;

        TestClock(AtomicReference<Instant> time, ZoneId zone) {
            this.time = time;
            this.zone = zone;
        }

        void set(Instant instant) { time.set(instant); }
        @Override public Instant instant() { return time.get(); }
        @Override public ZoneId getZone() { return zone; }
        @Override public Clock withZone(ZoneId newZone) { return new TestClock(time, newZone); }
    }
}
