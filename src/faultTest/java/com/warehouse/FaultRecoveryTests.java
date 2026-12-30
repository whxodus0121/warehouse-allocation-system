package com.warehouse;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.testcontainers.postgresql.PostgreSQLContainer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertThrows;

@Timeout(180)
class FaultRecoveryTests {
    private static final String ORDER = "/api/v1/orders";
    private static final String BODY = """
            {"addressId":1,"items":[{"productId":1,"quantity":1}]}
            """;
    private final PostgreSQLContainer pg = new PostgreSQLContainer("postgres:18.7")
            .withDatabaseName("warehouse_dev").withPassword(UUID.randomUUID().toString())
            .withStartupTimeout(Duration.ofSeconds(60));
    private final String customer = UUID.randomUUID().toString();
    private final String operator = UUID.randomUUID().toString();
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    @TempDir Path root;
    private Path dir;
    private Process child;
    private SingleConnectionDataSource observer;
    private JdbcClient db;
    private TestSession session;
    private int port;

    @BeforeEach
    @Timeout(100)
    void database() throws Exception {
        pg.start();
        observer = new SingleConnectionDataSource(pg.createConnection("?socketTimeout=15"), true);
        db = JdbcClient.create(observer);
        db.sql("SET statement_timeout='10s'").update();
    }

    @AfterEach
    @Timeout(60)
    void close() throws Exception {
        try {
            if (child != null && child.isAlive()) {
                Files.createFile(dir.resolve("stop"));
                if (!child.waitFor(12, TimeUnit.SECONDS)) kill();
            }
        } finally {
            if (child != null && child.isAlive()) child.destroyForcibly().waitFor(10, TimeUnit.SECONDS);
            http.shutdownNow();
            if (observer != null) observer.destroy();
            pg.close();
        }
    }

    private void start(String mode) throws Exception {
        dir = Files.createDirectory(root.resolve(mode));
        var pb = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Xmx256m", "@" + System.getProperty("fault.child.args"), FaultServer.class.getName(),
                dir.toString(), mode);
        var env = pb.environment();
        env.keySet().removeIf(k -> k.startsWith("SPRING_") || k.startsWith("WAREHOUSE_"));
        env.put("SPRING_DATASOURCE_URL", pg.getJdbcUrl());
        env.put("SPRING_DATASOURCE_USERNAME", pg.getUsername());
        env.put("SPRING_DATASOURCE_PASSWORD", pg.getPassword());
        env.put("DEV_CUSTOMER_PASSWORD", customer);
        env.put("DEV_OPERATOR_PASSWORD", operator);
        child = pb.redirectErrorStream(true).redirectOutput(dir.resolve("child.log").toFile()).start();
        port = Integer.parseInt(signal("ready", 75));
        session = TestSession.login(http, port, "customer001", customer);
    }

    private String signal(String name, int seconds) throws Exception {
        Path path = dir.resolve(name);
        await().atMost(Duration.ofSeconds(seconds)).until(() -> Files.exists(path) || !child.isAlive());
        if (!Files.exists(path)) {
            var causes = Files.readAllLines(dir.resolve("child.log")).stream()
                    .filter(line -> line.startsWith("Caused by:") || line.contains("Exception:"))
                    .map(line -> line.replace(customer, "***").replace(operator, "***").replace(pg.getPassword(), "***"))
                    .limit(5).toList();
            throw new AssertionError("Child exited before " + name + ": " + causes);
        }
        return Files.readString(path);
    }

    private void kill() throws Exception {
        assertThat(child.isAlive()).isTrue();
        child.destroyForcibly();
        assertThat(child.waitFor(10, TimeUnit.SECONDS)).isTrue();
        assertThat(child.exitValue()).isNotZero();
    }

    private CompletableFuture<HttpResponse<String>> post(TestSession user, String path, String key, String body) {
        var req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(40)).header("Content-Type", "application/json")
                .header("Idempotency-Key", key).POST(HttpRequest.BodyPublishers.ofString(body));
        user.apply(req, true);
        return http.sendAsync(req.build(), HttpResponse.BodyHandlers.ofString());
    }

    private CompletableFuture<HttpResponse<String>> order(String key) {
        return post(session, ORDER, key, BODY);
    }

    private long number(String sql) {
        return db.sql(sql).query(Long.class).single();
    }

    private void prepare(String mode) throws Exception {
        start(mode);
        db.sql("UPDATE inventory SET physical_quantity=20 WHERE product_id=1").update();
    }

    private int uncommitted() throws Exception {
        int pid = Integer.parseInt(signal("reached", 20));
        assertThat(number("SELECT count(*) FROM pg_stat_activity WHERE datname=current_database() "
                + "AND application_name='fault-child' AND state='idle in transaction' AND pid=" + pid)).isOne();
        assertThat(number("SELECT count(*) FROM pg_locks WHERE granted AND relation='inventory'::regclass "
                + "AND mode='RowExclusiveLock' AND pid=" + pid)).isOne();
        return pid;
    }

    private void released(int pid) {
        await().atMost(Duration.ofSeconds(15)).until(() ->
                number("SELECT count(*) FROM pg_stat_activity WHERE pid=" + pid) == 0);
        assertThat(db.sql("SELECT reserved_quantity FROM inventory WHERE product_id=1 AND warehouse_id=1 FOR UPDATE NOWAIT")
                .query(Integer.class).single()).isZero();
    }

    private void noOrder() {
        for (String table : new String[]{"orders","order_items","reservations","idempotency_keys"})
            assertThat(number("SELECT count(*) FROM " + table)).as(table).isZero();
        assertThat(number("SELECT sum(reserved_quantity) FROM inventory")).isZero();
    }

    private void committed(int count) {
        assertThat(number("SELECT count(*) FROM orders WHERE status='PENDING'")).isEqualTo(count);
        assertThat(number("SELECT count(*) FROM order_items")).isEqualTo(count);
        assertThat(number("SELECT count(*) FROM idempotency_keys WHERE response_status=201")).isEqualTo(count);
        assertThat(number("SELECT count(*) FROM reservations WHERE status='HELD' AND quantity=1")).isEqualTo(count);
        assertThat(number("SELECT sum(reserved_quantity) FROM inventory")).isEqualTo(count);
        assertThat(number("""
                SELECT count(*) FROM inventory i WHERE reserved_quantity<0 OR reserved_quantity>physical_quantity
                  OR reserved_quantity<>(SELECT coalesce(sum(quantity),0) FROM reservations
                      WHERE inventory_id=i.id AND status='HELD')
                """)).isZero();
    }

    private void replay(String key) throws Exception {
        var original = db.sql("SELECT response_body FROM idempotency_keys WHERE request_key=?")
                .param(key).query(String.class).single();
        var response = order(key).get(15, TimeUnit.SECONDS);
        assertThat(response.statusCode()).isEqualTo(201);
        assertThat(response.body()).isEqualTo(original);
        assertThat(response.headers().firstValue("Location")).contains(
                db.sql("SELECT response_location FROM idempotency_keys WHERE request_key=?")
                        .param(key).query(String.class).single());
    }

    private void lostResponse(CompletableFuture<HttpResponse<String>> pending) throws Exception {
        assertThat(pending.isDone()).isFalse();
        kill();
        var failure = assertThrows(ExecutionException.class, () -> pending.get(10, TimeUnit.SECONDS));
        assertThat(failure.getCause()).isInstanceOf(IOException.class);
    }

    @Test
    void killedBeforeCommitReleasesLocksAndRollsBack() throws Exception {
        prepare("before");
        var pending = order("before");
        int pid = uncommitted();
        lostResponse(pending);
        released(pid);
        noOrder();
        start("restart");
        assertThat(order("before").get(15, TimeUnit.SECONDS).statusCode()).isEqualTo(201);
        replay("before");
        committed(1);
    }

    @Test
    void killedAfterCommitBeforeHttpResponseReplaysStoredResult() throws Exception {
        prepare("after");
        var pending = order("after");
        assertThat(signal("reached", 20)).isEqualTo("committed");
        committed(1);
        lostResponse(pending);
        start("restart");
        replay("after");
        committed(1);
    }

    @Test
    void terminatedBackendIsReplacedAndSameKeyCanRetry() throws Exception {
        prepare("disconnect");
        String backends = "SELECT pid FROM pg_stat_activity WHERE application_name='fault-child'";
        await().atMost(Duration.ofSeconds(8)).until(() -> db.sql(backends).query(Integer.class).list().size()==2);
        var initial = db.sql(backends).query(Integer.class).list();
        var pending = order("disconnect");
        int pid = uncommitted();
        assertThat(db.sql("""
                SELECT pg_terminate_backend(pid,5000) FROM pg_stat_activity
                WHERE datname=current_database() AND application_name='fault-child'
                  AND state='idle in transaction' AND pid=?
                """).param(pid).query(Boolean.class).single()).isTrue();
        released(pid);
        noOrder();
        Files.createFile(dir.resolve("release"));
        int status = pending.get(15, TimeUnit.SECONDS).statusCode();
        assertThat(status).isBetween(500,599);
        noOrder();
        assertThat(order("disconnect").get(15, TimeUnit.SECONDS).statusCode()).isEqualTo(201);
        assertThat(initial).contains(pid);
        await().atMost(Duration.ofSeconds(10)).until(() -> db.sql(backends).query(Integer.class).list().size()==2);
        var current = db.sql(backends).query(Integer.class).list();
        assertThat(current).doesNotContain(pid);
        var added = current.stream().filter(id -> !initial.contains(id)).toList();
        assertThat(added).hasSize(1);
        int replacement = added.getFirst();
        System.out.printf("Backend %d -> %d, initial HTTP %d%n", pid, replacement, status);
        replay("disconnect");
        committed(1);
    }

    @Test
    void postgresDeadlockRetriesOnlyVictimInFreshOrderTransaction() throws Exception {
        prepare("cycle");
        // A test-only trigger creates the reverse edge before the normal sorted inventory locks.
        db.sql("""
                CREATE SEQUENCE attempts;
                CREATE SEQUENCE victims;
                CREATE FUNCTION wait_for_peer() RETURNS trigger LANGUAGE plpgsql AS $$
                DECLARE first_id bigint := CASE WHEN NEW.request_key='left' THEN 1 ELSE 2 END;
                BEGIN
                    PERFORM nextval('attempts');
                    UPDATE inventory SET physical_quantity=physical_quantity-1
                        WHERE warehouse_id=first_id AND product_id=1;
                    PERFORM pg_advisory_xact_lock_shared(7462);
                    PERFORM id FROM inventory WHERE warehouse_id=3-first_id AND product_id=1 FOR UPDATE;
                    RETURN NEW;
                EXCEPTION WHEN SQLSTATE '40P01' THEN
                    PERFORM nextval('victims');
                    RAISE;
                END $$;
                CREATE TRIGGER cycle AFTER INSERT ON idempotency_keys
                    FOR EACH ROW EXECUTE FUNCTION wait_for_peer()
                """).update();
        db.sql("SELECT pg_advisory_lock(7462)").query().singleRow();
        var a = order("left");
        var b = order("right");
        String waiting = """
                SELECT backend_xid::text FROM pg_stat_activity WHERE datname=current_database()
                AND application_name='fault-child' AND pg_backend_pid()=ANY(pg_blocking_pids(pid))
                """;
        java.util.List<String> original;
        try {
            await().atMost(Duration.ofSeconds(12)).until(() -> db.sql(waiting).query(String.class).list().size()==2);
            original = db.sql(waiting).query(String.class).list();
            assertThat(original).hasSize(2).doesNotHaveDuplicates();
        } finally {
            db.sql("SELECT pg_advisory_unlock(7462)").query().singleRow();
        }
        assertThat(a.get(20, TimeUnit.SECONDS).statusCode()).isEqualTo(201);
        assertThat(b.get(20, TimeUnit.SECONDS).statusCode()).isEqualTo(201);
        assertThat(number("SELECT last_value FROM attempts")).isEqualTo(3);
        assertThat(number("SELECT last_value FROM victims WHERE is_called")).isOne();
        await().atMost(Duration.ofSeconds(8)).until(() ->
                number("SELECT deadlocks FROM pg_stat_database WHERE datname=current_database()")==1);
        var committed = db.sql("SELECT xmin::text FROM orders").query(String.class).list();
        assertThat(committed).hasSize(2).doesNotHaveDuplicates();
        assertThat(committed.stream().filter(original::contains).count()).isOne();
        assertThat(number("SELECT count(*) FROM inventory WHERE product_id=1 AND warehouse_id IN (1,2) "
                + "AND physical_quantity=19")).isEqualTo(2);
        System.out.printf("40P01 original XIDs %s, committed XIDs %s%n", original, committed);
        replay("left");
        replay("right");
        committed(2);
    }

    @Test
    void interruptedRecoveryIsRediscoveredOnce() throws Exception {
        start("job");
        db.sql("UPDATE inventory SET physical_quantity=0 WHERE product_id=1").update();
        long lot = db.sql("""
                INSERT INTO incoming_stocks(warehouse_id,product_id,expected_quantity,expected_arrival_at,status)
                VALUES(1,1,1,((clock_timestamp() AT TIME ZONE 'Asia/Seoul')::date+1+time '10:00')
                    AT TIME ZONE 'Asia/Seoul','SCHEDULED') RETURNING id
                """).query(Long.class).single();
        assertThat(order("job").get(15, TimeUnit.SECONDS).statusCode()).isEqualTo(201);
        assertThat(number("SELECT reserved_quantity FROM incoming_stocks WHERE id=" + lot)).isOne();
        var staff = TestSession.login(http, port, "operator", operator);
        var receipt = post(staff, "/api/v1/incoming-stocks/" + lot + "/receive", "short",
                "{\"receivedQuantity\":0}").get(15, TimeUnit.SECONDS);
        assertThat(receipt.statusCode()).isEqualTo(200);
        long job = number("SELECT id FROM reallocation_jobs WHERE status='PENDING'");
        assertThat(number("SELECT quantity FROM reservations WHERE status='SHORTFALL'")).isOne();
        db.sql("UPDATE inventory SET physical_quantity=1 WHERE warehouse_id=1 AND product_id=1").update();
        Files.createFile(dir.resolve("process"));
        int pid = uncommitted();
        kill();
        released(pid);
        assertThat(number("SELECT id FROM reallocation_jobs WHERE status='PENDING' AND retry_count=0")).isEqualTo(job);
        assertThat(number("SELECT quantity FROM reservations WHERE status='SHORTFALL'")).isOne();
        assertThat(number("SELECT count(*) FROM reservations WHERE status='HELD'")).isZero();
        start("recover");
        assertThat(number("SELECT id FROM reallocation_jobs WHERE status='COMPLETED' AND completed_at IS NOT NULL"))
                .isEqualTo(job);
        assertThat(number("SELECT count(*) FROM reservations WHERE status='REALLOCATED'")).isOne();
        assertThat(number("SELECT count(*) FROM reservations WHERE status='SHORTFALL'")).isZero();
        assertThat(number("SELECT count(DISTINCT priority_at) FROM reservations")).isOne();
        committed(1);
    }
}
