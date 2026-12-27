package com.warehouse.benchmark;

import java.sql.Connection;
import java.sql.SQLException;
import javax.sql.DataSource;

final class Reservation {
    enum Method { A, B, C, D }
    enum Outcome { SUCCESS, SHORTAGE, EXHAUSTED, ERROR }

    private static final String READ = "SELECT physical_quantity,reserved_quantity,version FROM bench_inventory WHERE id=?";
    private static final String WRITE = "UPDATE bench_inventory SET reserved_quantity=reserved_quantity+1,version=version+1 WHERE id=?";
    private static final String GUARDED = WRITE + " AND reserved_quantity<physical_quantity";

    final int id;
    long nanos, poolNanos, finished;
    int executions;
    int attempts, conflicts, sql, commits;
    Outcome outcome;
    String error;

    Reservation(int id) {
        this.id = id;
    }

    void execute(DataSource pool, Method method, int limit, int delay) {
        executions++;
        long start = System.nanoTime();
        try {
            while (true) {
                long requesting = System.nanoTime();
                try (var c = pool.getConnection()) {
                    poolNanos += System.nanoTime() - requesting;
                    attempts++;
                    try {
                        outcome = attempt(c, method);
                        if (outcome == Outcome.SUCCESS) {
                            c.commit();
                            commits++;
                            return;
                        }
                        c.rollback();
                        if (outcome == Outcome.SHORTAGE) return;
                        conflicts++;
                        if (attempts == limit) return;
                    } catch (SQLException ex) {
                        c.rollback();
                        throw ex;
                    }
                }
                if (delay > 0) Thread.sleep(delay);
            }
        } catch (SQLException | InterruptedException ex) {
            outcome = Outcome.ERROR;
            error = ex instanceof SQLException e ? e.getSQLState() : "interrupted";
            if (ex instanceof InterruptedException) Thread.currentThread().interrupt();
        } finally {
            finished = System.nanoTime();
            nanos = finished - start;
        }
    }

    private Outcome attempt(Connection c, Method method) throws SQLException {
        int version = 0;
        if (method != Method.A) {
            try (var read = c.prepareStatement(method == Method.C ? READ : READ + " FOR UPDATE")) {
                read.setInt(1, id);
                sql++;
                try (var row = read.executeQuery()) {
                    if (!row.next()) throw new SQLException("Missing stock");
                    if (row.getInt(1) <= row.getInt(2)) return Outcome.SHORTAGE;
                    version = row.getInt(3);
                }
            }
        }
        String statement = switch (method) {
            case A, D -> GUARDED;
            case B -> WRITE;
            case C -> GUARDED + " AND version=?";
        };
        try (var update = c.prepareStatement(statement)) {
            update.setInt(1, id);
            if (method == Method.C) update.setInt(2, version);
            sql++;
            if (update.executeUpdate() == 1) return Outcome.SUCCESS;
            // Every writer increments version. A stale read must retry in a new transaction.
            if (method == Method.C) return Outcome.EXHAUSTED;
            if (method == Method.A) return Outcome.SHORTAGE;
            throw new SQLException("Locked stock did not update");
        }
    }
}
