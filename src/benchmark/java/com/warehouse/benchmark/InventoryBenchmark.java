package com.warehouse.benchmark;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import com.warehouse.benchmark.Reservation.Method;
import com.warehouse.benchmark.Reservation.Outcome;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.testcontainers.postgresql.PostgreSQLContainer;

public class InventoryBenchmark {
    private static final long SEED = 301492L;
    private static final int SUFFICIENT = 10000;
    private static final int LIMITED = 100;
    private final HikariDataSource pool;
    private final int attempts;
    private final int delay;

    InventoryBenchmark(HikariDataSource pool, int attempts, int delay) {
        this.pool = pool;
        this.attempts = attempts;
        this.delay = delay;
    }

    public static void main(String[] args) throws Exception {
        long start = System.nanoTime();
        var directory = Files.createDirectories(Path.of(args[0]));
        int attempts = Integer.parseInt(args[1]);
        int delay = Integer.parseInt(args[2]);
        if (attempts < 1 || delay < 0) throw new IllegalArgumentException("Invalid retry policy");
        try (var db = new PostgreSQLContainer("postgres:18.7")) {
            db.withCommand("postgres", "-c", "fsync=on", "-c", "synchronous_commit=on", "-c", "full_page_writes=on");
            db.start();
            var config = new HikariConfig();
            config.setJdbcUrl(db.getJdbcUrl());
            config.setUsername(db.getUsername());
            config.setPassword(db.getPassword());
            config.setMaximumPoolSize(50);
            config.setAutoCommit(false);
            config.setTransactionIsolation("TRANSACTION_READ_COMMITTED");
            try (var pool = new HikariDataSource(config)) {
                var pilot = new InventoryBenchmark(pool, attempts, delay);
                pilot.prepare();
                pilot.measure(directory, args[3].equals("main"));
            }
        }
        System.out.printf(Locale.ROOT, "Benchmark total %.3f s%n", (System.nanoTime()-start)/1e9);
    }

    private void prepare() throws Exception {
        var connections = new ArrayList<Connection>();
        try {
            for (int i = 0; i < 50; i++) connections.add(pool.getConnection());
            var c = connections.getFirst();
            try (var s = c.createStatement()) {
                for (String setting : List.of("server_version", "max_connections", "transaction_isolation",
                        "shared_buffers", "fsync", "synchronous_commit", "full_page_writes")) {
                    try (var r = s.executeQuery("SHOW " + setting)) {
                        r.next();
                        System.out.println(setting + "=" + r.getString(1));
                    }
                }
                System.out.println("Java=" + Runtime.version() + " connections=" + connections.size()
                        + " attempts=" + attempts + " delayMs=" + delay);
                s.execute("""
                        CREATE TABLE bench_inventory (
                            id integer PRIMARY KEY,
                            physical_quantity integer NOT NULL CHECK (physical_quantity >= 0),
                            reserved_quantity integer NOT NULL CHECK (reserved_quantity BETWEEN 0 AND physical_quantity),
                            version integer NOT NULL CHECK (version >= 0))
                        """);
                c.commit();
            }
        } finally {
            for (var c : connections) c.close();
        }
    }

    private void measure(Path directory, boolean full) throws Exception {
        var random = new Random(SEED);
        var methods = new ArrayList<>(List.of(Method.values()));
        var pilot = new ArrayList<Results>();
        int completed = 0;
        int expected = full ? 220 : 108;
        try (var raw = Files.newBufferedWriter(directory.resolve("runs.csv"));
                var summary = Files.newBufferedWriter(directory.resolve("summary.csv"))) {
            raw.write(Results.HEADER);
            summary.write(Results.HEADER);
            for (int workers : new int[]{1, 10, 50}) {
                try (var threads = Executors.newFixedThreadPool(workers)) {
                    for (var method : methods) run(threads, workers, 100, method, 0, 200, SUFFICIENT);
                    int[] cases = full && workers > 1 ? new int[]{1, 100, 10000, 1} : new int[]{1, 100, 10000};
                    for (int index = 0; index < cases.length; index++) {
                        int rows = cases[index];
                        int physical = index == 3 ? LIMITED : SUFFICIENT;
                        if (physical == LIMITED) {
                            for (var method : methods) run(threads, workers, rows, method, 0, 500, physical);
                        }
                        var group = new ArrayList<Results>();
                        Collections.shuffle(methods, random);
                        for (int repeat = 1; repeat <= (full ? 5 : 3); repeat++) {
                            Collections.rotate(methods, 1);
                            for (var method : methods) {
                                var result = run(threads, workers, rows, method, repeat, full ? 5000 : 1000, physical);
                                result.write(raw, List.of(result));
                                raw.flush();
                                group.add(result);
                                System.out.printf("Verified %d/%d stock=%d workers=%d rows=%d repeat=%d method=%s%n",
                                        ++completed, expected, physical, workers, rows, repeat, method);
                            }
                        }
                        for (var method : Method.values()) {
                            var runs = group.stream().filter(r -> r.method() == method).toList();
                            runs.getFirst().write(summary, runs);
                        }
                        summary.flush();
                        if (!full) pilot.addAll(group);
                        System.out.println("Verified workers=" + workers + " rows=" + rows);
                    }
                }
            }
            if (completed != expected) throw new IllegalStateException();
            if (full) return;
            try (var totals = Files.newBufferedWriter(directory.resolve("methods.csv"))) {
                totals.write(Results.HEADER);
                for (var method : Method.values()) {
                    var runs = pilot.stream().filter(r -> r.method() == method).toList();
                    runs.getFirst().write(totals, runs);
                }
            }
        }
    }

    private Results run(ExecutorService threads, int workers, int rows, Method method, int repeat, int size, int physical)
            throws Exception {
        try (var c = pool.getConnection(); var s = c.createStatement()) {
            s.execute("TRUNCATE bench_inventory");
            s.execute("INSERT INTO bench_inventory SELECT i," + physical + ",0,0 FROM generate_series(1," + rows + ") i");
            s.execute("ANALYZE bench_inventory");
            c.commit();
        }
        var requests = new Random(SEED + repeat).ints(size, 1, rows + 1)
                .mapToObj(Reservation::new).toArray(Reservation[]::new);
        var ready = new CountDownLatch(workers);
        var go = new CountDownLatch(1);
        var next = new AtomicInteger(workers);
        var tasks = new ArrayList<Future<Long>>();
        for (int w = 0; w < workers; w++) {
            int first = w;
            tasks.add(threads.submit(() -> {
                ready.countDown();
                go.await();
                for (int i = first; i < size; i = next.getAndIncrement()) {
                    requests[i].execute(pool, method, attempts, delay);
                }
                return System.nanoTime();
            }));
        }
        ready.await();
        long start = System.nanoTime();
        go.countDown();
        long end = start;
        for (var task : tasks) end = Math.max(end, task.get());
        verify(rows, physical, requests, method);
        return new Results(method, workers, rows, repeat, physical, start, end - start, requests);
    }

    private void verify(int rows, int physical, Reservation[] requests, Method method) throws Exception {
        int[] expected = new int[rows + 1];
        int successes = 0;
        for (var r : requests) {
            boolean ok = r.outcome == Outcome.SUCCESS;
            boolean shortage = r.outcome == Outcome.SHORTAGE && physical == LIMITED;
            boolean exhausted = r.outcome == Outcome.EXHAUSTED && method == Method.C && r.attempts == attempts;
            if (r.executions != 1 || !(ok || shortage || exhausted) || r.commits != (ok ? 1 : 0)
                    || r.attempts != r.conflicts + (exhausted ? 0 : 1) || r.attempts > attempts) {
                throw new IllegalStateException("Invalid request " + r.outcome + " SQLState=" + r.error);
            }
            expected[r.id] += r.commits;
            successes += r.commits;
        }
        if (physical == LIMITED && successes != LIMITED) {
            throw new IllegalStateException("Expected 100 successful reservations, got " + successes);
        }
        try (var c = pool.getConnection(); var s = c.createStatement();
                var rs = s.executeQuery("SELECT id,physical_quantity,reserved_quantity,version FROM bench_inventory ORDER BY id")) {
            for (int i = 1; i <= rows; i++) {
                if (!rs.next() || rs.getInt(1) != i || rs.getInt(2) != physical
                        || rs.getInt(3) != expected[i] || rs.getInt(4) != expected[i] || expected[i] > physical) {
                    throw new IllegalStateException("Stock mismatch at " + i);
                }
            }
            if (rs.next()) throw new IllegalStateException("Extra rows");
            c.commit();
        }
    }
}
