package com.warehouse.benchmark;

import java.io.IOException;
import java.io.Writer;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.stream.LongStream;

import com.warehouse.benchmark.Reservation.Method;
import com.warehouse.benchmark.Reservation.Outcome;

record Results(Method method, int workers, int rows, int repeat, int physical, long start, long elapsed, Reservation[] requests) {
    static final String HEADER = "method,workers,rows,repeat,requests,success,shortage,exhausted,errors,transactions,"
            + "elapsed_ms,rps,tps,goodput,mean_ms,p50_ms,p95_ms,p99_ms,max_ms,success_mean_ms,success_p95_ms,"
            + "success_p99_ms,retries,conflicts,pool_total_ms,pool_mean_ms,sql,"
            + "physical,success_pct,shortage_pct,exhausted_pct,success_p50_ms,success_max_ms,"
            + "rps_median,rps_min,rps_max,rps_cv_pct,tps_median,tps_min,tps_max,tps_cv_pct,"
            + "goodput_median,goodput_min,goodput_max,goodput_cv_pct,"
            + "fill_ms,fill_min_ms,fill_max_ms,shortage_rps,shortage_mean_ms,shortage_p50_ms,"
            + "shortage_p95_ms,shortage_p99_ms,shortage_max_ms,tail_shortages,tail_ms,tail_rps\n";

    private double goodput() {
        return Arrays.stream(requests).filter(r -> r.outcome == Outcome.SUCCESS).count() * 1e9 / elapsed;
    }

    void write(Writer out, List<Results> runs) throws IOException {
        boolean total = runs.stream().anyMatch(r -> r.workers != workers || r.rows != rows);
        var all = runs.stream().flatMap(r -> Arrays.stream(r.requests)).toList();
        long[] latency = all.stream().mapToLong(r -> r.nanos).sorted().toArray();
        long[] successful = all.stream().filter(r -> r.outcome == Outcome.SUCCESS)
                .mapToLong(r -> r.nanos).sorted().toArray();
        int n = all.size();
        long shortage = count(all, Outcome.SHORTAGE);
        long exhausted = count(all, Outcome.EXHAUSTED);
        long errors = count(all, Outcome.ERROR);
        if (successful.length + shortage + exhausted + errors != n) throw new IllegalStateException();
        long tx = all.stream().mapToLong(r -> r.attempts).sum();
        long conflicts = all.stream().mapToLong(r -> r.conflicts).sum();
        long sql = all.stream().mapToLong(r -> r.sql).sum();
        double pool = all.stream().mapToLong(r -> r.poolNanos).sum() / 1e6;
        double seconds = runs.stream().mapToLong(Results::elapsed).sum() / 1e9;
        long[] rejected = all.stream().filter(r -> r.outcome == Outcome.SHORTAGE)
                .mapToLong(r -> r.nanos).sorted().toArray();
        var extra = new StringBuilder();
        try (var csv = new java.util.Formatter(extra, Locale.ROOT)) {
            csv.format(",%d,%.6f,%.6f,%.6f,%.6f,%.6f", physical, successful.length * 100.0 / n,
                    shortage * 100.0 / n, exhausted * 100.0 / n, percentile(successful, 50), percentile(successful, 100));
            distribution(csv, runs, r -> r.requests.length * 1e9 / r.elapsed);
            distribution(csv, runs, r -> Arrays.stream(r.requests).mapToLong(q -> q.attempts).sum() * 1e9 / r.elapsed);
            distribution(csv, runs, Results::goodput);
            if (physical == 100) {
                long tail = 0, tailNanos = 0;
                double[] fill = new double[runs.size()];
                for (int i = 0; i < runs.size(); i++) {
                    var run = runs.get(i);
                    long last = Arrays.stream(run.requests).filter(q -> q.outcome == Outcome.SUCCESS)
                            .mapToLong(q -> q.finished - run.start).max().orElseThrow();
                    fill[i] = last / 1e6;
                    tailNanos += run.elapsed - last;
                    // Exclude requests already in flight when the client saw success number 100.
                    tail += Arrays.stream(run.requests).filter(q -> q.finished - q.nanos - run.start >= last
                            && q.outcome == Outcome.SHORTAGE).count();
                }
                Arrays.sort(fill);
                csv.format(",%.6f,%.6f,%.6f,%.6f,%.6f,%.6f,%.6f,%.6f,%.6f,%d,%.6f,%.6f",
                        fill[fill.length / 2], fill[0], fill[fill.length - 1], shortage / seconds,
                        mean(rejected), percentile(rejected, 50), percentile(rejected, 95), percentile(rejected, 99),
                        percentile(rejected, 100), tail, tailNanos / 1e6, tail * 1e9 / tailNanos);
            } else {
                extra.append(",".repeat(12));
            }
        }
        out.write(String.format(Locale.ROOT,
                "%s,%s,%s,%s,%d,%d,%d,%d,%d,%d,%.6f,%.3f,%.3f,%.3f,%.6f,%.6f,%.6f,%.6f,%.6f,"
                        + "%.6f,%.6f,%.6f,%d,%d,%.6f,%.6f,%d%s%n",
                method, total ? "all" : workers, total ? "all" : rows, runs.size() == 1 ? repeat : "all",
                n, successful.length, shortage, exhausted, errors, tx, seconds * 1000, n / seconds,
                tx / seconds, successful.length / seconds, mean(latency), percentile(latency, 50),
                percentile(latency, 95), percentile(latency, 99), percentile(latency, 100),
                mean(successful), percentile(successful, 95), percentile(successful, 99), tx - n, conflicts,
                pool, pool / n, sql, extra));
    }

    private static void distribution(java.util.Formatter csv, List<Results> runs,
            java.util.function.ToDoubleFunction<Results> metric) {
        var sorted = runs.stream().mapToDouble(metric).sorted().toArray();
        double average = Arrays.stream(sorted).average().orElseThrow();
        double squares = Arrays.stream(sorted).map(x -> (x - average) * (x - average)).sum();
        double cv = sorted.length == 1 ? 0 : Math.sqrt(squares / (sorted.length - 1)) / average * 100;
        csv.format(",%.3f,%.3f,%.3f,%.4f", sorted[sorted.length / 2], sorted[0], sorted[sorted.length - 1], cv);
    }

    private static long count(List<Reservation> all, Outcome outcome) {
        return all.stream().filter(r -> r.outcome == outcome).count();
    }

    private static double mean(long[] values) {
        return LongStream.of(values).average().orElse(Double.NaN) / 1e6;
    }

    private static double percentile(long[] values, int p) {
        return values.length == 0 ? Double.NaN : values[(values.length * p + 99) / 100 - 1] / 1e6;
    }
}
