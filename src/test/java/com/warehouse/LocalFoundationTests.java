package com.warehouse;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneId;
import javax.sql.DataSource;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.FlywayException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.context.TestComponent;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import com.warehouse.auth.WarehousePrincipal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

@ActiveProfiles("local")
@Import(LocalFoundationTests.LocalTestConfiguration.class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class LocalFoundationTests {

    private static final LocalDate START_DATE = LocalDate.now(ZoneId.of("Asia/Seoul"));
    private static final String CUSTOMER_PASSWORD = UUID.randomUUID().toString();
    private static final String OPERATOR_PASSWORD = UUID.randomUUID().toString();
    private static final String ME = "/api/v1/auth/me";
    private static final String CUSTOMER_PROBE = "/api/v1/orders/security-probe";
    private static final String OPERATOR_PROBE = "/api/v1/incoming-stocks/security-probe";

    @LocalServerPort int port;
    @Autowired JdbcClient jdbc;
    @Autowired Flyway flyway;
    @Autowired DataSource dataSource;
    @Autowired UserDetailsService accounts;
    @Autowired PasswordEncoder encoder;

    private final JsonMapper json = JsonMapper.builder().build();
    private HttpClient client;

    @DynamicPropertySource
    static void passwords(DynamicPropertyRegistry registry) {
        registry.add("warehouse.local.customer-password", () -> CUSTOMER_PASSWORD);
        registry.add("warehouse.local.operator-password", () -> OPERATOR_PASSWORD);
    }

    @BeforeEach
    void openClient() {
        client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5)).build();
    }

    @AfterEach
    void closeClient() {
        client.close();
    }

    @Test
    void seedCreatesExpectedDataAndFutureDates() {
        assertThat(count("customers")).isEqualTo(100);
        assertThat(count("customer_addresses")).isEqualTo(100);
        assertThat(count("products")).isEqualTo(100);
        assertThat(count("warehouses")).isEqualTo(5);
        assertThat(count("warehouse_delivery_regions")).isEqualTo(15);
        assertThat(count("inventory")).isEqualTo(500);
        assertThat(count("incoming_stocks")).isEqualTo(100);
        assertThat(count("warehouse_capacities")).isEqualTo(70);
        assertThat(count("orders")).isZero();

        assertThat(jdbc.sql("""
                SELECT count(*) FROM customers c
                JOIN customer_addresses a ON a.customer_id = c.id
                WHERE c.id BETWEEN 1 AND 100 AND EXISTS (
                    SELECT 1 FROM warehouse_delivery_regions r WHERE r.region_code = a.region_code
                )
                """).query(Long.class).single()).isEqualTo(100);
        assertThat(jdbc.sql("""
                SELECT count(*) FROM (
                    SELECT region_code FROM warehouse_delivery_regions GROUP BY region_code
                    HAVING count(*) FILTER (WHERE region_type = 'PRIMARY') = 2
                       AND count(*) FILTER (WHERE region_type = 'ALTERNATIVE') = 1
                       AND max(estimated_minutes) FILTER (WHERE region_type = 'PRIMARY')
                           < min(estimated_minutes) FILTER (WHERE region_type = 'ALTERNATIVE')
                ) regions
                """).query(Long.class).single()).isEqualTo(5);
        assertThat(jdbc.sql("""
                SELECT count(*) FROM incoming_stocks
                WHERE status = 'SCHEDULED' AND expected_arrival_at > now()
                    AND reserved_quantity = 0
                """).query(Long.class).single()).isEqualTo(100);
        LocalDate firstDay = jdbc.sql("SELECT min(capacity_date) FROM warehouse_capacities")
                .query(LocalDate.class).single();
        assertThat(firstDay).isBetween(START_DATE, LocalDate.now(ZoneId.of("Asia/Seoul")));
        assertThat(jdbc.sql("""
                SELECT count(*) FROM warehouse_capacities c JOIN warehouses w ON w.id = c.warehouse_id
                WHERE capacity_date BETWEEN ? AND ? AND allocated_capacity = 0
                    AND capacity = w.daily_capacity
                """).params(firstDay, firstDay.plusDays(13)).query(Long.class).single()).isEqualTo(70);
    }

    @Test
    void migrationDoesNotDuplicateOrOverwriteExistingData() {
        var before = jdbc.sql("SELECT id, physical_quantity FROM inventory ORDER BY id")
                .query().listOfRows();
        var arrivals = jdbc.sql("SELECT id, expected_arrival_at FROM incoming_stocks ORDER BY id")
                .query().listOfRows();
        assertThat(flyway.info().applied()).extracting(m -> m.getVersion().toString())
                .containsExactly("1", "1.1", "2", "3", "4");
        assertThat(flyway.migrate().migrationsExecuted).isZero();
        assertThat(flyway.info().applied()).hasSize(5);
        assertThat(count("customers")).isEqualTo(100);
        assertThat(count("customer_addresses")).isEqualTo(100);
        assertThat(jdbc.sql("SELECT id, physical_quantity FROM inventory ORDER BY id").query().listOfRows())
                .isEqualTo(before);
        assertThat(jdbc.sql("SELECT id, expected_arrival_at FROM incoming_stocks ORDER BY id").query().listOfRows())
                .isEqualTo(arrivals);
    }

    @Test
    void upgradesExistingSeededSchemaWithoutReseeding() {
        String schema = "existing_dev";
        Flyway.configure().dataSource(dataSource).schemas(schema).defaultSchema(schema)
                .locations("classpath:db/migration", "classpath:db/local").target("1.1").load().migrate();
        jdbc.sql("UPDATE existing_dev.inventory SET physical_quantity=200 WHERE id=1").update();
        var v2 = Flyway.configure().dataSource(dataSource).schemas(schema).defaultSchema(schema)
                .locations("classpath:db/migration", "classpath:db/local").target("2").load();
        assertThat(v2.migrate().migrationsExecuted).isOne();
        assertThat(v2.migrate().migrationsExecuted).isZero();
        var v3 = Flyway.configure().dataSource(dataSource).schemas(schema).defaultSchema(schema)
                .locations("classpath:db/migration", "classpath:db/local").target("3").load();
        assertThat(v3.migrate().migrationsExecuted).isOne();
        assertThat(v3.migrate().migrationsExecuted).isZero();
        var upgrade = Flyway.configure().dataSource(dataSource).schemas(schema).defaultSchema(schema)
                .locations("classpath:db/migration", "classpath:db/local").load();
        assertThat(upgrade.migrate().migrationsExecuted).isOne();
        assertThat(upgrade.migrate().migrationsExecuted).isZero();
        assertThat(jdbc.sql("SELECT physical_quantity FROM existing_dev.inventory WHERE id=1")
                .query(Integer.class).single()).isEqualTo(200);
        assertThat(jdbc.sql("SELECT count(*) FROM existing_dev.reallocation_jobs").query(Integer.class).single()).isZero();
    }

    @Test
    void seedRefusesToOverwritePopulatedDatabase() {
        // A separate schema within this disposable Testcontainers database.
        String schema = "seed_guard";
        Flyway.configure().dataSource(dataSource).schemas(schema).defaultSchema(schema)
                .locations("classpath:db/migration").target("1").load().migrate();
        jdbc.sql("INSERT INTO seed_guard.customers (name, phone_number) VALUES ('Existing', 'TEST')").update();

        var localMigration = Flyway.configure().dataSource(dataSource).schemas(schema).defaultSchema(schema)
                .locations("classpath:db/migration", "classpath:db/local").load();
        var failure = assertThrows(FlywayException.class, localMigration::migrate);
        assertThat(failure).rootCause().isInstanceOfSatisfying(SQLException.class, cause -> {
            assertThat(cause.getSQLState()).isEqualTo("P0001");
            assertThat(cause.getMessage()).contains("Local seed requires empty business tables");
        });
        assertThat(jdbc.sql("SELECT name FROM seed_guard.customers").query(String.class).single())
                .isEqualTo("Existing");
        assertThat(jdbc.sql("SELECT count(*) FROM seed_guard.products").query(Long.class).single()).isZero();
    }

    @Test
    void fixedAccountsMapToRealCustomerIdsAndStoreOnlyHashes() {
        for (int id = 1; id <= 100; id++) {
            var principal = (WarehousePrincipal) accounts.loadUserByUsername("customer%03d".formatted(id));
            assertThat(principal.requireCustomerId()).isEqualTo(id);
            assertThat(principal.getPassword()).isNotEqualTo(CUSTOMER_PASSWORD);
        }
        var customer = accounts.loadUserByUsername("customer001");
        assertThat(encoder.matches(CUSTOMER_PASSWORD, customer.getPassword())).isTrue();
        var operator = (WarehousePrincipal) accounts.loadUserByUsername("operator");
        assertThat(encoder.matches(OPERATOR_PASSWORD, operator.getPassword())).isTrue();
        assertThat(operator.customerId()).isNull();
        assertThrows(org.springframework.security.access.AccessDeniedException.class, operator::requireCustomerId);
    }

    @Test
    void authenticatedCustomerIdComesFromPrincipalEvenWithAnotherIdInRequest() throws Exception {
        var response = get(ME + "?customerId=100", login("customer001", CUSTOMER_PASSWORD).cookie);
        assertThat(response.statusCode()).isEqualTo(200);
        JsonNode body = json.readTree(response.body());
        assertThat(body.path("customerId").asLong()).isEqualTo(1);
        assertThat(body.path("role").asString()).isEqualTo("CUSTOMER");
        assertThat(body.path("username").asString()).isEqualTo("customer001");
        assertThat(body.has("password")).isFalse();

        var other = get(ME, login("customer100", CUSTOMER_PASSWORD).cookie);
        assertThat(other.statusCode()).isEqualTo(200);
        assertThat(json.readTree(other.body()).path("customerId").asLong()).isEqualTo(100);
    }

    @Test
    void operatorAuthenticatesWithoutCustomerId() throws Exception {
        var response = get(ME, login("operator", OPERATOR_PASSWORD).cookie);
        assertThat(response.statusCode()).isEqualTo(200);
        JsonNode body = json.readTree(response.body());
        assertThat(body.path("role").asString()).isEqualTo("OPERATOR");
        assertThat(body.path("customerId").isNull()).isTrue();
    }

    @Test
    void missingWrongAndUnknownCredentialsAreRejected() throws Exception {
        assertThat(get(ME, null).statusCode()).isEqualTo(401);
        var guest = new TestSession(client, port);
        assertThat(guest.signIn("customer001", OPERATOR_PASSWORD, true).statusCode()).isEqualTo(401);
        assertThat(guest.signIn("operator", CUSTOMER_PASSWORD, true).statusCode()).isEqualTo(401);
        assertThat(guest.signIn("customer101", CUSTOMER_PASSWORD, true).statusCode()).isEqualTo(401);
        assertThat(get(ME, guest.cookie).statusCode()).isEqualTo(401);
        var basic = send("GET", ME, null, Map.of("Authorization", basic("customer001", CUSTOMER_PASSWORD)));
        assertThat(basic.statusCode()).isEqualTo(401);
        assertThat(basic.headers().firstValue("WWW-Authenticate")).isEmpty();
    }

    @Test
    void roleBoundariesAndCsrfAreEnforcedByActualFilters() throws Exception {
        var customer = login("customer001", CUSTOMER_PASSWORD);
        var operator = login("operator", OPERATOR_PASSWORD);
        var guest = new TestSession(client, port);
        assertThat(get(CUSTOMER_PROBE, customer.cookie).statusCode()).isEqualTo(200);
        assertThat(get(CUSTOMER_PROBE, operator.cookie).statusCode()).isEqualTo(403);
        assertThat(get(CUSTOMER_PROBE, null).statusCode()).isEqualTo(401);
        assertThat(send("POST", OPERATOR_PROBE, operator.cookie, Map.of()).statusCode()).isEqualTo(403);
        assertThat(post(OPERATOR_PROBE, operator, "invalid")).isEqualTo(403);
        assertThat(post(OPERATOR_PROBE, operator, operator.token)).isEqualTo(204);
        assertThat(post(OPERATOR_PROBE, customer, customer.token)).isEqualTo(403);
        assertThat(post(OPERATOR_PROBE, guest, guest.token)).isEqualTo(401);
    }

    @Test
    void loginRotatesSessionAndCsrfThenLogoutRevokesBoth() throws Exception {
        String logout = "/api/v1/auth/logout";
        var session = new TestSession(client, port);
        var before = session.cookie;
        var oldToken = session.token;
        assertThat(session.signIn("customer001", CUSTOMER_PASSWORD, false).statusCode()).isEqualTo(403);
        var success = session.signIn("customer001", CUSTOMER_PASSWORD, true);
        assertThat(success.statusCode()).isEqualTo(200);
        assertThat(success.headers().firstValue("Location")).isEmpty();
        assertThat(json.readTree(success.body())).isEqualTo(json.readTree(get(ME, session.cookie).body()));
        assertThat(before.equals(session.cookie)).isFalse();
        assertThat(get(ME, before).statusCode()).isEqualTo(401);
        String setCookie = success.headers().firstValue("Set-Cookie").orElseThrow();
        assertThat(setCookie.contains("HttpOnly") && setCookie.contains("SameSite=Lax")).isTrue();
        assertThat(post(logout, session, oldToken)).isEqualTo(403);
        session.refresh();
        assertThat(post(logout, session, oldToken)).isEqualTo(403);
        var result = send("POST", logout, session.cookie, Map.of(session.header, session.token));
        assertThat(result.statusCode()).isEqualTo(204);
        assertThat(result.headers().allValues("Set-Cookie").stream()
                .map(value -> value.replaceFirst("=[^;]*", "=<redacted>")).toList())
                .anyMatch(v -> v.startsWith("JSESSIONID=") && java.net.HttpCookie.parse(v).getFirst().hasExpired());
        assertThat(get(ME, session.cookie).statusCode()).isEqualTo(401);
        var fresh = new TestSession(client, port);
        String token = fresh.token;
        fresh.token = session.token;
        assertThat(fresh.signIn("operator", OPERATOR_PASSWORD, true).statusCode()).isEqualTo(403);
        fresh.token = token;
        var again = fresh.signIn("operator", OPERATOR_PASSWORD, true);
        assertThat(again.statusCode()).isEqualTo(200);
        assertThat(json.readTree(again.body()).path("role").asString()).isEqualTo("OPERATOR");
    }

    @Test
    void inactiveSessionRequiresAnotherLogin() throws Exception {
        var user = login("customer001", CUSTOMER_PASSWORD);
        var timeout = get(CUSTOMER_PROBE + "/timeout", user.cookie);
        assertThat(timeout.body()).isEqualTo("1800");
        Thread.sleep(1500);
        assertThat(get(ME, user.cookie).statusCode()).isEqualTo(401);
    }

    @Test
    void removedCustomerLosesSessionEvenAfterRestoration() throws Exception {
        var user = login("customer100", CUSTOMER_PASSWORD);
        long address = jdbc.sql("SELECT id FROM customer_addresses WHERE customer_id=100").query(Long.class).single();
        jdbc.sql("UPDATE customer_addresses SET customer_id=99 WHERE id=?").param(address).update();
        try {
            jdbc.sql("DELETE FROM customers WHERE id=100").update();
            assertThat(get(CUSTOMER_PROBE, user.cookie).statusCode()).isEqualTo(401);
            assertThat(new TestSession(client, port).signIn("customer100", CUSTOMER_PASSWORD, true)
                    .statusCode()).isEqualTo(401);
        } finally {
            jdbc.sql("INSERT INTO customers OVERRIDING SYSTEM VALUE VALUES (100,'Dev customer 100','DEV-0100')").update();
            jdbc.sql("UPDATE customer_addresses SET customer_id=100 WHERE id=?").param(address).update();
        }
        assertThat(get(ME, user.cookie).statusCode()).isEqualTo(401);
    }

    @Test
    void lookupOutageFailsClosedWithoutRevokingValidIdentity() throws Exception {
        var user = login("customer001", CUSTOMER_PASSWORD);
        var operator = login("operator", OPERATOR_PASSWORD);
        jdbc.sql("ALTER TABLE customers RENAME TO unavailable_customers").update();
        try {
            assertThat(get(ME, user.cookie).statusCode()).isEqualTo(503);
            assertThat(new TestSession(client, port).signIn("customer001", CUSTOMER_PASSWORD, true)
                    .statusCode()).isEqualTo(503);
            assertThat(get(ME, operator.cookie).statusCode()).isEqualTo(200);
        } finally {
            jdbc.sql("ALTER TABLE unavailable_customers RENAME TO customers").update();
        }
        assertThat(get(ME, user.cookie).statusCode()).isEqualTo(200);
    }

    @Test
    void onlyOperatorsCanInspectLocalMetrics() throws Exception {
        String path = "/actuator/metrics";
        var customer = login("customer001", CUSTOMER_PASSWORD);
        var operator = login("operator", OPERATOR_PASSWORD);
        assertThat(get("/actuator/health", null).statusCode()).isEqualTo(200);
        for (String url : new String[]{path, path + "/jvm.memory.used"}) {
            assertThat(get(url, null).statusCode()).isEqualTo(401);
            assertThat(get(url, customer.cookie).statusCode()).isEqualTo(403);
            assertThat(get(url, operator.cookie).statusCode()).isEqualTo(200);
        }
        var names = get(path, operator.cookie).body();
        assertThat(names).contains("http.server.requests", "jvm.memory.used", "jvm.gc.pause",
                "process.cpu.usage", "hikaricp.connections.active", "hikaricp.connections.idle",
                "hikaricp.connections.pending", "warehouse.reallocation.jobs");
        for (String endpoint : new String[]{"env", "configprops", "heapdump"}) {
            assertThat(get("/actuator/" + endpoint, operator.cookie).statusCode()).isEqualTo(403);
        }
    }

    private TestSession login(String name, String password) throws Exception {
        return TestSession.login(client, port, name, password);
    }

    private int post(String path, TestSession session, String token) throws Exception {
        return send("POST", path, session.cookie, Map.of(session.header, token)).statusCode();
    }

    private long count(String table) {
        return jdbc.sql("SELECT count(*) FROM " + table).query(Long.class).single();
    }

    private HttpResponse<String> get(String path, String cookie) throws Exception {
        return send("GET", path, cookie, Map.of());
    }

    private HttpResponse<String> send(String method, String path, String cookie,
                                      Map<String, String> headers) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(10)).method(method, HttpRequest.BodyPublishers.noBody());
        if (cookie != null) {
            request.header("Cookie", cookie);
        }
        headers.forEach(request::header);
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static String basic(String username, String password) {
        return "Basic " + Base64.getEncoder().encodeToString(
                (username + ":" + password).getBytes(StandardCharsets.UTF_8));
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class LocalTestConfiguration {

        @Bean
        @ServiceConnection
        PostgreSQLContainer localPostgres() {
            return new PostgreSQLContainer("postgres:18.7").withDatabaseName("warehouse_dev");
        }

        @Bean
        SecurityProbe securityProbe() {
            return new SecurityProbe();
        }
    }

    // Only registered in this test context. No application business endpoints are created.
    @TestComponent
    @RestController
    static class SecurityProbe {

        @GetMapping(CUSTOMER_PROBE)
        long customer(@AuthenticationPrincipal WarehousePrincipal principal) {
            return principal.requireCustomerId();
        }

        @GetMapping(CUSTOMER_PROBE + "/timeout")
        int shorten(jakarta.servlet.http.HttpSession session) {
            int original = session.getMaxInactiveInterval();
            session.setMaxInactiveInterval(1);
            return original;
        }

        @PostMapping(OPERATOR_PROBE)
        @ResponseStatus(HttpStatus.NO_CONTENT)
        void operator() {
        }
    }
}
