package com.warehouse;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;

import com.warehouse.inventory.ReallocationScheduler;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.springframework.boot.SpringApplication;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.TransactionExecution;
import org.springframework.transaction.TransactionExecutionListener;

import static org.awaitility.Awaitility.await;

// Registered explicitly in this child only. No HTTP control endpoints.
public class FaultServer implements TransactionExecutionListener {
    private static Path directory;
    private static String mode;

    @PersistenceContext EntityManager entityManager;
    private final JdbcClient db;

    public FaultServer(JdbcClient db) {
        this.db = db;
    }

    public static void main(String[] args) throws Exception {
        directory = Path.of(args[0]);
        mode = args[1];
        try (var app = new SpringApplication(WarehouseApplication.class, FaultServer.class).run(
                "--server.address=127.0.0.1", "--server.port=0", "--spring.profiles.active=local",
                "--warehouse.expiration.enabled=false", "--warehouse.reallocation.enabled=false",
                "--spring.datasource.hikari.maximum-pool-size=2",
                "--spring.datasource.hikari.connection-timeout=5000",
                "--spring.datasource.hikari.data-source-properties.ApplicationName=fault-child",
                "--spring.datasource.hikari.data-source-properties.socketTimeout=35",
                "--logging.level.root=WARN")) {
            if (mode.equals("recover")) {
                var worker = app.getBean(ReallocationScheduler.class);
                worker.runOnce();
                worker.runOnce();
            }
            signal("ready", app.getEnvironment().getRequiredProperty("local.server.port"));
            if (mode.equals("job")) {
                await().atMost(Duration.ofSeconds(60)).until(() -> Files.exists(directory.resolve("process"))
                        || Files.exists(directory.resolve("stop")));
                if (Files.exists(directory.resolve("process"))) app.getBean(ReallocationScheduler.class).runOnce();
            }
            await().atMost(Duration.ofMinutes(3)).until(() -> Files.exists(directory.resolve("stop")));
        }
    }

    @Override
    public void beforeCommit(TransactionExecution tx) {
        boolean job = mode.equals("job") && tx.getTransactionName().endsWith("ReallocationTransaction.recover");
        if (!job && !((mode.equals("before") || mode.equals("disconnect"))
                && tx.getTransactionName().endsWith("OrderCreationTransaction.create"))) return;
        if (Files.exists(directory.resolve("release"))) return;
        entityManager.flush();
        // Prove the writes exist inside this very transaction before exposing its backend PID.
        String extra = job
                ? "EXISTS (SELECT FROM reallocation_jobs WHERE status='COMPLETED')"
                : "EXISTS (SELECT FROM idempotency_keys WHERE response_status=201)";
        int pid = db.sql("""
                SELECT pg_backend_pid() WHERE
                  (SELECT sum(reserved_quantity) FROM inventory)=1 AND
                  (SELECT sum(quantity) FROM reservations WHERE status='HELD' AND inventory_id IS NOT NULL)=1
                  AND
                """ + extra).query(Integer.class).single();
        pause(String.valueOf(pid));
    }

    @Override
    public void afterCommit(TransactionExecution tx, Throwable failure) {
        if (mode.equals("after") && failure == null && tx.getTransactionName().endsWith("OrderCreationTransaction.create"))
            pause("committed");
    }

    private static void pause(String value) {
        signal("reached", value);
        await().atMost(Duration.ofSeconds(30)).until(() -> Files.exists(directory.resolve("release")));
    }

    private static void signal(String file, String value) {
        try {
            Files.move(Files.writeString(directory.resolve(file + ".tmp"), value), directory.resolve(file));
        } catch (java.io.IOException ex) {
            throw new IllegalStateException(ex);
        }
    }
}
