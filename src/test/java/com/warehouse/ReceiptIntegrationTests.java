package com.warehouse;

import java.net.CookieManager;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.UUID;

import com.warehouse.common.ApiException;
import com.warehouse.inventory.IncomingStock;
import com.warehouse.inventory.IncomingStockRepository;
import com.warehouse.inventory.ReceiptService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertThrows;

@ActiveProfiles("local")
@Import(ExpirationTestConfiguration.class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "spring.flyway.locations=classpath:db/migration")
class ReceiptIntegrationTests {

    private static final String CUSTOMER_PASSWORD = UUID.randomUUID().toString();
    private static final String OPERATOR_PASSWORD = UUID.randomUUID().toString();

    @Autowired JdbcClient jdbc;
    @Autowired ReceiptService receipts;
    @Autowired IncomingStockRepository incoming;
    @LocalServerPort int port;

    private ExpirationTestData data;
    private final JsonMapper json = JsonMapper.builder().build();

    @DynamicPropertySource
    static void credentials(DynamicPropertyRegistry registry) {
        registry.add("warehouse.local.customer-password", () -> CUSTOMER_PASSWORD);
        registry.add("warehouse.local.operator-password", () -> OPERATOR_PASSWORD);
    }

    @BeforeEach
    void setup() {
        data = new ExpirationTestData(jdbc);
    }

    @ParameterizedTest
    @CsvSource({"0,0,0", "0,0,50", "20,0,30", "0,20,20", "12,8,30", "12,8,70"})
    void transfersOnlyActiveRightsAndAddsOnlyInspectedUnits(int held, int confirmed, int received) {
        long inventory = data.stock(data.warehouse, data.product, 100, 3);
        long other = data.held(data.item(data.order("PENDING", 500), data.product, 3), inventory, 3);
        long id = inbound(held, confirmed);
        long pastItem = data.item(data.order("EXPIRED", -10), data.product, 1);
        long history = jdbc.sql("""
                INSERT INTO reservations(order_item_id,incoming_stock_id,quantity,status,created_at,priority_at)
                VALUES (?,?,1,'EXPIRED',now(),now()) RETURNING id
                """).params(pastItem, id).query(Long.class).single();
        var rights = snapshot("orders", "order_items", "shipments", "warehouse_capacities");
        var reservations = reservationDetails();

        var result = receipts.receive("operator", id, "receive", received);

        assertThat(result.status()).isEqualTo(200);
        assertThat(snapshot("orders", "order_items", "shipments", "warehouse_capacities")).isEqualTo(rights);
        assertThat(reservationDetails()).isEqualTo(reservations);
        assertThat(data.reservationStatus(other)).isEqualTo("HELD");
        assertThat(jdbc.sql("SELECT incoming_stock_id FROM reservations WHERE id=?")
                .param(history).query(Long.class).single()).isEqualTo(id);
        assertReceipt(id, inventory, received, 100, 3 + held + confirmed);
    }

    @Test
    void absentInventoryIsCreatedOnceAndIdempotencyDoesNotDependOnOpenStatus() {
        long id = inbound(8, 2);
        long second = inbound(0, 0);
        var result = receipts.receive("operator", id, "initial", 10);
        long stock = jdbc.sql("SELECT id FROM inventory WHERE product_id=? AND warehouse_id=?")
                .params(data.product, data.warehouse).query(Long.class).single();
        assertReceipt(id, stock, 10, 0, 10);
        var committed = allRows();
        assertThat(receipts.receive("operator", id, "initial", 10)).isEqualTo(result);
        reject(id, "initial", 11, "IDEMPOTENCY_KEY_CONFLICT");
        reject(second, "initial", 10, "IDEMPOTENCY_KEY_CONFLICT");
        reject(id, "different", 10, "INVALID_STATE");
        assertThat(allRows()).isEqualTo(committed);

        assertThat(jdbc.sql("DELETE FROM idempotency_keys WHERE request_key='initial'").update()).isOne();
        var withoutKey = allRows();
        reject(id, "initial", 10, "INVALID_STATE");
        assertThat(allRows()).isEqualTo(withoutKey);
    }

    @Test
    void inconsistentPhysicalReservationCounterBlocksTransfer() {
        long stock = data.stock(data.warehouse, data.product, 5, 0);
        data.held(data.item(data.order("PENDING", 500), data.product, 2), stock, 2);
        long id = inbound(3, 0);
        var before = allRows();
        reject(id, "counter", 3, "INVALID_STATE");
        assertThat(allRows()).isEqualTo(before);
    }

    @Test
    void physicalOverflowRollsBackButExactIntegerLimitIsAccepted() {
        long stock = data.stock(data.warehouse, data.product, Integer.MAX_VALUE - 1, 0);
        long id = inbound(1, 0);
        var before = allRows();
        reject(id, "limit", 2, "INVALID_STATE");
        assertThat(allRows()).isEqualTo(before);
        assertThat(receipts.receive("operator", id, "limit", 1).status()).isEqualTo(200);
        assertReceipt(id, stock, 1, Integer.MAX_VALUE - 1, 1);
    }

    @Test
    void partialDeliverySplitsHeldReservationAndReplaysReceiptOnlyOnce() {
        long id = inbound(8, 12);
        var orders = snapshot("orders", "order_items", "shipments", "warehouse_capacities");
        var result = receipts.receive("operator", id, "short", 19);
        assertThat(result.status()).isEqualTo(200);
        var body = json.readTree(result.body());
        assertThat(body.path("transferredQuantity").asInt()).isEqualTo(19);
        assertReceipt(id, body.path("inventoryId").asLong(), 19, 0, 19);
        assertThat(snapshot("orders", "order_items", "shipments", "warehouse_capacities")).isEqualTo(orders);
        assertThat(number("SELECT quantity FROM reservations WHERE status='SUPERSEDED'")).isEqualTo(8);
        assertThat(number("SELECT quantity FROM reservations WHERE status='HELD'")).isEqualTo(7);
        assertThat(number("SELECT quantity FROM reservations WHERE status='CONFIRMED'")).isEqualTo(12);
        assertThat(number("""
                SELECT count(DISTINCT priority_at) FROM reservations
                WHERE status IN ('HELD','SHORTFALL','SUPERSEDED')
                """)).isOne();
        assertThat(number("""
                SELECT quantity FROM reservations r JOIN reallocation_jobs j ON j.reservation_id=r.id
                WHERE j.status='PENDING' AND r.status='SHORTFALL' AND r.incoming_stock_id IS NOT NULL
                """)).isOne();
        var committed = allRows();
        assertThat(receipts.receive("operator", id, "short", 19)).isEqualTo(result);
        reject(id, "short", 20, "IDEMPOTENCY_KEY_CONFLICT");
        reject(id, "other", 19, "INVALID_STATE");
        assertThat(allRows()).isEqualTo(committed);
    }

    @Test
    void confirmedOrdersTakePrecedenceEvenOverOlderUnpaidReservations() {
        long id = inbound(0, 0);
        jdbc.sql("UPDATE incoming_stocks SET expected_quantity=100,reserved_quantity=100").update();
        jdbc.sql("UPDATE warehouse_capacities SET allocated_capacity=0").update();
        reserve(id, 30, true);
        reserve(id, 20, false);
        reserve(id, 30, true);
        reserve(id, 20, false);
        jdbc.sql("UPDATE reservations SET priority_at=priority_at-interval '3 minutes' WHERE status='HELD'").update();
        var unchanged = snapshot("orders", "order_items", "shipments", "warehouse_capacities");
        var result = receipts.receive("operator", id, "split", 60);
        assertThat(result.status()).isEqualTo(200);
        assertThat(jdbc.sql("SELECT status FROM reservations ORDER BY id").query(String.class).list())
                .containsExactly("CONFIRMED", "SHORTFALL", "CONFIRMED", "SHORTFALL");
        assertThat(number("SELECT sum(quantity) FROM reservations WHERE status='SHORTFALL'")).isEqualTo(40);
        assertThat(number("SELECT count(*) FROM reallocation_jobs")).isEqualTo(2);
        assertThat(number("SELECT physical_quantity FROM inventory")).isEqualTo(60);
        assertThat(number("SELECT reserved_quantity FROM inventory")).isEqualTo(60);
        assertThat(number("SELECT reserved_quantity FROM incoming_stocks")).isZero();
        assertThat(snapshot("orders", "order_items", "shipments", "warehouse_capacities")).isEqualTo(unchanged);
    }

    @Test
    void sameStatusUsesPriorityTimeThenIdAndReturnsOnlyLostCapacity() {
        long id = inbound(0, 0);
        jdbc.sql("UPDATE incoming_stocks SET reserved_quantity=15").update();
        jdbc.sql("UPDATE warehouse_capacities SET allocated_capacity=0").update();
        for (int i = 0; i < 3; i++) reserve(id, 5, true);
        jdbc.sql("""
                UPDATE reservations SET priority_at=statement_timestamp() -
                    CASE WHEN id=1 THEN interval '1 minute' ELSE interval '2 minutes' END
                """).update();
        var orders = snapshot("orders", "order_items");
        receipts.receive("operator", id, "rank", 7);
        assertThat(jdbc.sql("SELECT status FROM reservations ORDER BY id").query(String.class).list())
                .containsExactly("SHORTFALL", "CONFIRMED", "SUPERSEDED", "CONFIRMED", "SHORTFALL");
        assertThat(jdbc.sql("SELECT status FROM shipments ORDER BY id").query(String.class).list())
                .containsExactly("CANCELLED", "READY", "READY");
        assertThat(number("SELECT quantity FROM reservations WHERE shipment_id=3 AND status='CONFIRMED'")).isEqualTo(2);
        assertThat(number("SELECT shipment_id FROM reservations WHERE id=3 AND status='SUPERSEDED'")).isEqualTo(3);
        assertThat(data.allocated(data.warehouse)).isEqualTo(7);
        assertThat(number("SELECT sum(quantity) FROM reservations WHERE status='SHORTFALL'")).isEqualTo(8);
        assertThat(snapshot("orders", "order_items")).isEqualTo(orders);
    }

    @Test
    void unpaidOrderPastExpiryCannotTakeUnitsBeforeSchedulerRuns() {
        long id = inbound(3, 0);
        reserve(id, 2, false);
        jdbc.sql("UPDATE incoming_stocks SET reserved_quantity=5").update();
        jdbc.sql("""
                UPDATE orders SET created_at=statement_timestamp()-interval '11 minutes',
                    expires_at=statement_timestamp()-interval '1 minute' WHERE id=1
                """).update();
        assertThat(receipts.receive("operator", id, "expired", 2).status()).isEqualTo(200);
        assertThat(data.status(1)).isEqualTo("EXPIRED");
        assertThat(data.reservationStatus(1)).isEqualTo("EXPIRED");
        assertThat(data.reservationStatus(2)).isEqualTo("HELD");
        assertThat(number("SELECT reserved_quantity FROM inventory")).isEqualTo(2);
        assertThat(number("SELECT count(*) FROM reallocation_jobs")).isZero();
    }

    @ParameterizedTest
    @CsvSource({"INSERT,reallocation_jobs", "UPDATE,incoming_stocks"})
    void shortfallAndJobAreAtomicEvenWhenFailureFollowsEnqueue(String event, String table) {
        long id = inbound(8, 12);
        var before = allRows();
        jdbc.sql("""
                CREATE FUNCTION fail_receipt() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    RAISE EXCEPTION 'short receipt failure on %', TG_TABLE_NAME;
                END $$
                """).update();
        try {
            jdbc.sql("CREATE TRIGGER reject_receipt AFTER " + event + " ON " + table
                    + " FOR EACH ROW EXECUTE FUNCTION fail_receipt()").update();
            assertThatThrownBy(() -> receipts.receive("operator", id, "atomic", 0))
                    .rootCause().hasMessageContaining("short receipt failure on " + table);
            assertThat(allRows()).isEqualTo(before);
        } finally {
            removeFault();
        }
        var response = receipts.receive("operator", id, "atomic", 0);
        assertThat(response.status()).isEqualTo(200);
        assertThat(number("SELECT count(*) FROM reallocation_jobs")).isEqualTo(2);
        assertThat(number("SELECT sum(quantity) FROM reservations WHERE status='SHORTFALL'")).isEqualTo(20);
        assertThat(number("SELECT physical_quantity FROM inventory")).isZero();
        assertThat(number("SELECT reserved_quantity FROM inventory")).isZero();
        assertThat(number("SELECT count(*) FROM shipments WHERE status='CANCELLED'")).isOne();
        assertThat(data.allocated(data.warehouse)).isEqualTo(4);
    }

    private int number(String sql) {
        return jdbc.sql(sql).query(Integer.class).single();
    }

    @ParameterizedTest
    @ValueSource(strings = {"counter", "product", "warehouse", "cancelled"})
    void invalidAggregateProductCenterOrStateCannotBeReceived(String defect) {
        long id = "cancelled".equals(defect) ? inbound(0, 0) : inbound(3, 4);
        switch (defect) {
            case "counter" -> jdbc.sql("UPDATE incoming_stocks SET reserved_quantity=6").update();
            case "product" -> jdbc.sql("UPDATE order_items SET product_id=?").param(data.product()).update();
            case "warehouse" -> jdbc.sql("UPDATE shipments SET warehouse_id=?").param(data.warehouse()).update();
            case "cancelled" -> jdbc.sql("UPDATE incoming_stocks SET status='CANCELLED'").update();
        }
        var before = allRows();
        reject(id, "invalid", 50, "INVALID_STATE");
        assertThat(allRows()).isEqualTo(before);
    }

    @ParameterizedTest
    @CsvSource({"AFTER,inventory", "AFTER,reservations", "BEFORE,incoming_stocks"})
    void failedWriteRollsBackAndTheSameKeyCanRetry(String timing, String table) {
        long stock = data.stock(data.warehouse, data.product, 100, 0);
        long id = inbound(12, 8);
        var before = allRows();
        jdbc.sql("""
                CREATE FUNCTION fail_receipt() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    RAISE EXCEPTION 'injected receipt failure on %', TG_TABLE_NAME;
                END $$
                """).update();
        try {
            jdbc.sql("CREATE TRIGGER reject_receipt " + timing + " UPDATE ON " + table
                    + " FOR EACH ROW EXECUTE FUNCTION fail_receipt()").update();
            assertThatThrownBy(() -> receipts.receive("operator", id, "retry", 30))
                    .rootCause().hasMessageContaining("injected receipt failure on " + table);
            assertThat(allRows()).isEqualTo(before);
        } finally {
            removeFault();
        }
        var result = receipts.receive("operator", id, "retry", 30);
        assertThat(receipts.receive("operator", id, "retry", 30)).isEqualTo(result);
        assertReceipt(id, stock, 30, 100, 20);
    }

    @Test
    void silentlySkippedReservationAbortsEntireBulkTransfer() {
        long stock = data.stock(data.warehouse, data.product, 100, 0);
        long id = inbound(12, 8);
        var before = allRows();
        jdbc.sql("""
                CREATE FUNCTION fail_receipt() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    IF OLD.status = 'CONFIRMED' THEN RETURN NULL; END IF;
                    RETURN NEW;
                END $$
                """).update();
        try {
            jdbc.sql("""
                    CREATE TRIGGER reject_receipt BEFORE UPDATE ON reservations
                    FOR EACH ROW EXECUTE FUNCTION fail_receipt()
                    """).update();
            var failure = assertThrows(ApiException.class, () -> receipts.receive("operator", id, "bulk", 30));
            assertThat(failure.status().value()).isEqualTo(503);
            assertThat(failure.code()).isEqualTo("TEMPORARY_CONFLICT");
            assertThat(allRows()).isEqualTo(before);
        } finally {
            removeFault();
        }
        assertThat(receipts.receive("operator", id, "bulk", 30).status()).isEqualTo(200);
        assertReceipt(id, stock, 30, 100, 20);
    }

    private void removeFault() {
        jdbc.sql("DROP FUNCTION fail_receipt() CASCADE").update();
        assertThat(jdbc.sql("""
                SELECT to_regprocedure('fail_receipt()') IS NULL
                  AND NOT EXISTS (SELECT 1 FROM pg_trigger WHERE tgname = 'reject_receipt')
                """).query(Boolean.class).single()).isTrue();
    }

    private void reject(long id, String key, int quantity, String code) {
        var failure = assertThrows(ApiException.class, () -> receipts.receive("operator", id, key, quantity));
        assertThat(failure.status().value()).isEqualTo(409);
        assertThat(failure.code()).isEqualTo(code);
    }

    private long inbound(int held, int confirmed) {
        long id = jdbc.sql("""
                INSERT INTO incoming_stocks(warehouse_id, product_id, expected_quantity, reserved_quantity,
                    expected_arrival_at, status) VALUES (?,?,50,?,clock_timestamp() + interval '1 hour','SCHEDULED')
                RETURNING id
                """).params(data.warehouse, data.product, held + confirmed).query(Long.class).single();
        if (held > 0) reserve(id, held, false);
        if (confirmed > 0) reserve(id, confirmed, true);
        return id;
    }

    private void reserve(long inbound, int quantity, boolean confirmed) {
        long order = data.order(confirmed ? "CONFIRMED" : "PENDING", 500);
        long item = data.item(order, data.product, quantity);
        Long shipment = null;
        if (confirmed) {
            shipment = jdbc.sql("""
                    INSERT INTO shipments(order_id,warehouse_id,scheduled_shipping_date,status)
                    VALUES (?,?,CURRENT_DATE,'READY') RETURNING id
                    """).params(order, data.warehouse).query(Long.class).single();
            jdbc.sql("UPDATE warehouse_capacities SET allocated_capacity=allocated_capacity+? WHERE warehouse_id=?")
                    .params(quantity, data.warehouse).update();
        }
        jdbc.sql("""
                INSERT INTO reservations(order_item_id,incoming_stock_id,shipment_id,quantity,status,created_at,priority_at)
                VALUES (?,?,?,?,?,statement_timestamp(),statement_timestamp() - interval '1 minute')
                """).params(item, inbound, shipment, quantity, confirmed ? "CONFIRMED" : "HELD").update();
    }

    private void assertReceipt(long id, long inventory, int received, int physicalBefore, int reservedAfter) {
        var row = incoming.findById(id).orElseThrow();
        assertThat(row.status()).isEqualTo(IncomingStock.Status.RECEIVED);
        assertThat(row.expectedQuantity()).isEqualTo(50);
        assertThat(row.receivedQuantity()).isEqualTo(received);
        assertThat(row.receivedAt()).isNotNull();
        assertThat(row.reservedQuantity()).isZero();
        assertThat(data.physical(inventory)).isEqualTo(physicalBefore + received);
        assertThat(data.reserved(inventory)).isEqualTo(reservedAfter);
        assertThat(jdbc.sql("""
                SELECT coalesce(sum(quantity),0) FROM reservations
                WHERE status IN ('HELD','CONFIRMED') AND inventory_id=? AND incoming_stock_id IS NULL
                """).param(inventory).query(Integer.class).single()).isEqualTo(reservedAfter);
        assertThat(jdbc.sql("SELECT count(*) FROM idempotency_keys").query(Integer.class).single()).isOne();
    }

    private List<String> reservationDetails() {
        return jdbc.sql("""
                SELECT (to_jsonb(r) - 'incoming_stock_id' - 'inventory_id')::text FROM reservations r ORDER BY id
                """).query(String.class).list();
    }

    private List<String> allRows() {
        return snapshot("orders", "order_items", "inventory", "incoming_stocks", "reservations",
                "warehouse_capacities", "shipments", "idempotency_keys", "reallocation_jobs");
    }

    private List<String> snapshot(String... tables) {
        return java.util.Arrays.stream(tables).map(table -> jdbc.sql(
                "SELECT coalesce(jsonb_agg(t ORDER BY t.id)::text,'[]') FROM " + table + " t")
                .query(String.class).single()).toList();
    }

    @Test
    void onlyAuthenticatedOperatorWithKeyAndCsrfCanReceiveValidatedQuantity() throws Exception {
        long id = inbound(0, 0);
        String operator = basic("operator", OPERATOR_PASSWORD);
        String customer = basic("customer001", CUSTOMER_PASSWORD);
        String quantity = "{\"receivedQuantity\":0}";
        var before = allRows();
        try (var client = HttpClient.newBuilder().cookieHandler(new CookieManager()).build()) {
            var csrf = client.send(HttpRequest.newBuilder(uri("/csrf")).header("Authorization", operator)
                    .GET().build(), HttpResponse.BodyHandlers.ofString());
            assertThat(csrf.statusCode()).isEqualTo(200);
            var token = json.readTree(csrf.body());
            assertThat(post(client, id, null, token, "http", quantity).statusCode()).isEqualTo(401);
            assertThat(post(client, id, customer, token, "http", quantity).statusCode()).isEqualTo(403);
            assertThat(post(client, id, operator, null, "http", quantity).statusCode()).isEqualTo(403);
            assertThat(post(client, id, operator, token, null, quantity).statusCode()).isEqualTo(400);
            for (String invalid : List.of("{}", "{\"receivedQuantity\":-1}", "{\"receivedQuantity\":1.5}")) {
                assertThat(post(client, id, operator, token, "http", invalid).statusCode()).isEqualTo(400);
            }
            assertThat(post(client, id + 1, operator, token, "http", quantity).statusCode()).isEqualTo(404);
            assertThat(allRows()).isEqualTo(before);

            var response = post(client, id, operator, token, "http", quantity);
            assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
            var body = json.readTree(response.body());
            assertThat(body.path("incomingStockId").asLong()).isEqualTo(id);
            assertThat(body.path("status").asString()).isEqualTo("RECEIVED");
            assertThat(body.path("expectedQuantity").asInt()).isEqualTo(50);
            assertThat(body.path("receivedQuantity").asInt(-1)).isZero();
            assertThat(body.path("transferredQuantity").asInt(-1)).isZero();
            assertReceipt(id, body.path("inventoryId").asLong(), 0, 0, 0);
            var replay = post(client, id, operator, token, "http", quantity);
            assertThat(replay.statusCode()).isEqualTo(200);
            assertThat(replay.body()).isEqualTo(response.body());

            long shortage = inbound(2, 0);
            var shortResponse = post(client, shortage, operator, token, "short-http", quantity);
            assertThat(shortResponse.statusCode()).isEqualTo(200);
            assertThat(json.readTree(shortResponse.body()).path("transferredQuantity").asInt(-1)).isZero();
            assertThat(post(client, shortage, operator, token, "short-http", quantity).body())
                    .isEqualTo(shortResponse.body());
            assertThat(number("SELECT count(*) FROM reallocation_jobs")).isOne();
            assertThat(number("SELECT quantity FROM reservations WHERE status='SHORTFALL'")).isEqualTo(2);
        }
    }

    private HttpResponse<String> post(HttpClient client, long id, String auth, JsonNode token, String key, String body)
            throws Exception {
        var request = HttpRequest.newBuilder(uri("/api/v1/incoming-stocks/" + id + "/receive"))
                .timeout(Duration.ofSeconds(15)).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body));
        if (auth != null) request.header("Authorization", auth);
        if (token != null) request.header(token.path("headerName").asString(), token.path("token").asString());
        if (key != null) request.header("Idempotency-Key", key);
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private URI uri(String path) {
        return URI.create("http://127.0.0.1:" + port + path);
    }

    private static String basic(String user, String password) {
        return "Basic " + Base64.getEncoder().encodeToString((user + ":" + password).getBytes(StandardCharsets.UTF_8));
    }
}
