package com.warehouse.inventory;

import java.util.concurrent.TimeUnit;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

@Component
class ReallocationMetrics {
    private final JdbcClient jdbc;
    private long sampledAt;
    private double pending;
    private double failed;

    ReallocationMetrics(JdbcClient jdbc, MeterRegistry registry) {
        this.jdbc = jdbc;
        for (String status : new String[]{"PENDING", "FAILED"}) {
            Gauge.builder("warehouse.reallocation.jobs", this, metrics -> metrics.count(status))
                    .tag("status", status).register(registry);
        }
    }

    // A single on-demand aggregate serves both tags. Never query jobs on a write path.
    private synchronized double count(String status) {
        if (sampledAt == 0 || System.nanoTime() - sampledAt >= TimeUnit.SECONDS.toNanos(5)) {
            try {
                var counts = jdbc.sql("""
                        SELECT count(*) FILTER (WHERE status='PENDING'),
                               count(*) FILTER (WHERE status='FAILED')
                        FROM reallocation_jobs WHERE status IN ('PENDING','FAILED')
                        """).query((rs, row) -> new long[]{rs.getLong(1), rs.getLong(2)}).single();
                pending = counts[0];
                failed = counts[1];
            } catch (RuntimeException unavailable) {
                pending = failed = Double.NaN;
            }
            sampledAt = System.nanoTime();
        }
        return status.equals("PENDING") ? pending : failed;
    }
}
