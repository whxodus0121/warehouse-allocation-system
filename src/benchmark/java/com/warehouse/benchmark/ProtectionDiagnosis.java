package com.warehouse.benchmark;

import java.io.BufferedWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.sql.Types;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import org.flywaydb.core.Flyway;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.ObjectMapper;

public final class ProtectionDiagnosis {
    private static final String CALL = "SELECT protected_quantity(1,1,NULL)";
    private static final String EXPLAIN = "EXPLAIN (ANALYZE, BUFFERS, MEMORY, SETTINGS, FORMAT JSON) ";
    private final Path out;
    private final Connection db;
    private final Statement sql;
    private final BufferedWriter runs;
    private final BufferedWriter stats;
    private final String body;
    private final long expected;
    private final List<String> plans;

    public static void main(String[] args) throws Exception {
        for (boolean skew : List.of(true,false)) diagnose(Path.of(args[0]),skew);
    }

    private static void diagnose(Path root, boolean skew) throws Exception {
        Path dir = Files.createDirectories(root.resolve(skew ? "skew" : "uniform"));
        try (var pg = new PostgreSQLContainer("postgres:18.7")) {
            pg.withCommand("postgres","-c","fsync=on","-c","synchronous_commit=on","-c","full_page_writes=on");
            pg.start();
            Flyway.configure().locations("filesystem:src/main/resources/db/migration").target("3")
                    .dataSource(pg.getJdbcUrl(),pg.getUsername(),pg.getPassword()).load().migrate();
            try (var db = DriverManager.getConnection(pg.getJdbcUrl(),pg.getUsername(),pg.getPassword());
                    var sql = db.createStatement();
                    var runs = Files.newBufferedWriter(dir.resolve("runs.csv"));
                    var stats = Files.newBufferedWriter(dir.resolve("context.csv"))) {
                db.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
                String seed = Files.readString(Path.of("src/benchmark/java/com/warehouse/benchmark/shortfall.sql"));
                sql.execute(seed.replace("@size","1000000").replace("@skew",skew ? "1" : "0"));
                sql.execute("ANALYZE");
                var phases = skew ? List.of("rotation","freshO","freshA","freshC","modes",
                        "stats0","stats1","stats2","stats3","rewrite") : List.of("rewrite");
                var plans = new ArrayList<String>();
                runs.write("phase,query,iteration,ms,result\n");
                stats.write("phase,plan_cache_mode,jit,stats_target,estimated_shortfall,autoanalyze,autovacuum,prepared_generic,prepared_custom\n");
                for (String phase : phases) {
                    try (var session = DriverManager.getConnection(pg.getJdbcUrl(),pg.getUsername(),pg.getPassword());
                            var statement = session.createStatement()) {
                        var test = new ProtectionDiagnosis(dir,session,statement,runs,stats,plans,skew);
                        if (phase.startsWith("fresh")) {
                            test.indexes(phase.charAt(5));
                            test.fresh(phase);
                        } else if (phase.startsWith("stats")) {
                            if (!phase.equals("stats0")) statement.execute("ANALYZE");
                            test.fresh(phase);
                        } else if (phase.equals("rewrite")) {
                            test.indexes('O');
                            test.rewrite();
                        } else if (phase.equals("rotation")) test.rotate();
                        else test.modes();
                    }
                }
            }
        }
    }

    private ProtectionDiagnosis(Path out, Connection db, Statement sql, BufferedWriter runs, BufferedWriter stats, List<String> plans, boolean skew)
            throws Exception {
        this.out = out;
        this.db = db;
        this.sql = sql;
        this.runs = runs;
        this.stats = stats;
        this.plans = plans;
        sql.execute("LOAD 'auto_explain'");
        sql.execute("SET auto_explain.log_level=notice");
        sql.execute("SET auto_explain.log_format=json");
        sql.execute("SET auto_explain.log_nested_statements=on");
        sql.execute("SET auto_explain.log_analyze=on");
        sql.execute("SET auto_explain.log_buffers=on");
        sql.execute("SET auto_explain.log_timing=off");
        sql.execute("SET auto_explain.log_min_duration=-1");
        body = scalar("SELECT prosrc FROM pg_proc WHERE oid='protected_quantity(bigint,bigint,bigint)'::regprocedure");
        expected = Long.parseLong(scalar("SELECT protected_total FROM inventory WHERE warehouse_id=1 AND product_id=1"));
        String distribution = scalar("""
                SELECT concat_ws('/',count(distinct s.id),count(r.id),sum(r.quantity))
                FROM incoming_stocks s LEFT JOIN reservations r ON r.incoming_stock_id=s.id AND r.status='SHORTFALL'
                WHERE s.warehouse_id=1 AND s.product_id=1 AND s.status='RECEIVED'
                """);
        if (!distribution.equals(skew ? "800/5000/14975" : "800/100/335") || expected!=(skew ? 14975 : 335)
                || !scalar("SELECT count(*) FROM reservations").equals("1000000")) {
            throw new IllegalStateException(distribution);
        }
        var settings = new StringBuilder("received/claims/units="+distribution+"\n");
        for (String name : List.of("server_version","transaction_isolation","fsync","synchronous_commit",
                "full_page_writes","shared_buffers","work_mem","jit","jit_above_cost","plan_cache_mode",
                "auto_explain.log_nested_statements","auto_explain.log_buffers","auto_explain.log_timing",
                "auto_explain.log_analyze","track_io_timing")) {
            settings.append(name).append('=').append(scalar("SHOW "+name)).append('\n');
        }
        Files.writeString(out.resolve("settings.txt"),settings);
    }

    private String scalar(String query) throws Exception {
        try (var rs = sql.executeQuery(query)) {
            if (!rs.next()) throw new IllegalStateException(query);
            return rs.getString(1);
        }
    }

    private String direct(String center, String product, String own) {
        return body.replaceAll("\\bcenter\\b",center).replaceAll("\\bproduct\\b",product)
                .replaceAll("\\brecovering\\b",own);
    }

    private void indexes(char index) throws Exception {
        sql.execute("DROP INDEX IF EXISTS idx_shortfall_source,idx_incoming_origin,idx_reservations_incoming_priority");
        sql.execute("CREATE INDEX idx_reservations_incoming_priority ON reservations(incoming_stock_id,priority_at,id)");
        if (index=='C') sql.execute("CREATE INDEX idx_shortfall_source ON reservations(incoming_stock_id,priority_at,id) WHERE status='SHORTFALL'");
        if (index!='A') sql.execute("CREATE INDEX idx_incoming_origin ON incoming_stocks(warehouse_id,product_id,id) WHERE status='RECEIVED'");
    }

    private void state(String phase) throws Exception {
        stats.write(phase + "," + scalar("""
                SELECT concat_ws(',',current_setting('plan_cache_mode'),current_setting('jit'),
                  current_setting('default_statistics_target'),
                  (SELECT round((most_common_freqs[array_position(most_common_vals::text::text[],'SHORTFALL')]*1000000)::numeric)
                   FROM pg_stats WHERE tablename='reservations' AND attname='status'),
                  autoanalyze_count,autovacuum_count,
                  coalesce((SELECT sum(generic_plans) FROM pg_prepared_statements WHERE statement LIKE '/*trace*/%'),0),
                  coalesce((SELECT sum(custom_plans) FROM pg_prepared_statements WHERE statement LIKE '/*trace*/%'),0))
                FROM pg_stat_user_tables WHERE relname='reservations'
                """) + "\n");
        stats.flush();
    }

    private void record(String phase, String query, int i, long start, long result) throws Exception {
        double elapsed = (System.nanoTime()-start)/1e6;
        if (result!=expected) throw new IllegalStateException(phase+" "+query+" "+result);
        runs.write(String.format(Locale.ROOT,"%s,%s,%d,%.6f,%d%n",phase,query,i,elapsed,result));
    }

    private void trace(String phase, String call, String literal) throws Exception {
        sql.execute("SET track_io_timing=on");
        sql.execute("SET auto_explain.log_min_duration=0");
        String outer = scalar(EXPLAIN+call);
        int found = 0;
        for (var w=sql.getWarnings(); w!=null; w=w.getNextWarning()) {
            String msg = w.getMessage();
            int pos = msg.indexOf('{');
            if (pos<0 || !msg.contains("WITH claims")) continue;
            String nested = msg.substring(pos,msg.lastIndexOf('}')+1);
            new ObjectMapper().readTree(nested);
            String duration = msg.substring(msg.indexOf("duration:")+9,msg.indexOf(" ms")).trim();
            plans.add("{\"phase\":\""+phase+"\",\"kind\":\"nested\",\"duration_ms\":"+duration+",\"trace\":"+nested+"}");
            found++;
        }
        sql.execute("SET auto_explain.log_min_duration=-1");
        plans.add("{\"phase\":\""+phase+"\",\"kind\":\"outer\",\"trace\":"+outer+"}");
        if (literal!=null) plans.add("{\"phase\":\""+phase+"\",\"kind\":\"direct\",\"trace\":"+scalar(EXPLAIN+literal)+"}");
        sql.execute("SET track_io_timing=off");
        Files.writeString(out.resolve("plans.json"),"[\n"+String.join(",\n",plans)+"\n]");
        System.out.println(phase+" nested="+found);
    }

    private void pair(String phase, String function, String literal, int repeats) throws Exception {
        state(phase);
        for (int i=-1;i<=repeats;i++) {
            for (int k=0;k<2;k++) {
                boolean call=(i+k)%2==0;
                long start=System.nanoTime();
                record(phase,call?"function":"body",i,start,Long.parseLong(scalar(call?function:literal)));
            }
        }
        runs.flush();
        trace(phase,function,literal);
    }

    private void prepared(String phase, String query) throws Exception {
        try (var p = db.prepareStatement("/*trace*/ "+query)) {
            p.setLong(1,1);
            p.setLong(2,1);
            if (phase.equals("jdbc_body")) {
                p.setLong(3,1);
                p.setNull(4,Types.BIGINT);
            } else p.setNull(3,Types.BIGINT);
            for (int i=1;i<=12;i++) {
                long start = System.nanoTime();
                try (var rs=p.executeQuery()) {
                    rs.next();
                    record(phase,"jdbc",i,start,rs.getLong(1));
                }
            }
            state(phase);
            runs.flush();
        }
    }

    private void mode(String mode) throws Exception {
        sql.execute("SET plan_cache_mode="+mode);
        sql.execute("DISCARD PLANS");
    }

    private void fresh(String phase) throws Exception {
        state(phase);
        for (int i=1;i<=10;i++) {
            // The instrumented calls at positions five and six do not enter the latency samples.
            if (i==5 || i==6) {
                trace(phase+i,CALL,null);
            } else {
                long start=System.nanoTime();
                record(phase,"function",i,start,Long.parseLong(scalar(CALL)));
            }
        }
        runs.flush();
    }

    private void compare(String phase, String left, String right) throws Exception {
        state(phase);
        for (int i=-1;i<=7;i++) {
            for (int k=0;k<2;k++) {
                boolean original=(i+k)%2==0;
                long start = System.nanoTime();
                record(phase,original?"original":"rewrite",i,start,Long.parseLong(scalar(original?left:right)));
            }
        }
        runs.flush();
        trace(phase+"_original",left,null);
        trace(phase+"_rewrite",right,null);
    }

    static void installProbe(Statement sql, String body) throws Exception {
        // Keep the original claims and aggregation. Look up the unique owner in uncorrelated subqueries.
        String changed = body.substring(0,body.indexOf("FROM claims c LEFT JOIN")) + """
                FROM claims c
                WHERE recovering IS NULL
                   OR NOT EXISTS (SELECT 1 FROM claims WHERE id=recovering)
                   OR (c.unpaid,c.priority_at,c.id) <
                      (SELECT unpaid,priority_at,id FROM claims WHERE id=recovering)
                """;
        sql.execute("CREATE FUNCTION protected_probe(center bigint, product bigint, recovering bigint) "
                +"RETURNS bigint LANGUAGE SQL STABLE AS $$"+changed+"$$");
    }

    private void rewrite() throws Exception {
        installProbe(sql,body);
        String other = CALL.replace("protected_quantity","protected_probe");
        for (String setting : List.of("force_generic_plan","force_custom_plan","auto")) {
            mode(setting);
            compare("compare_"+setting,CALL,other);
        }
        mode("force_custom_plan");
        String check = """
                WITH sample AS (
                    SELECT r.id, r.priority_at, row_number() OVER (ORDER BY r.priority_at,r.id) AS pos,
                           count(*) OVER () AS n
                    FROM reservations r JOIN incoming_stocks s ON r.incoming_stock_id=s.id
                    WHERE s.warehouse_id=1 AND s.product_id=1 AND r.status='SHORTFALL'
                ), ids AS (
                    SELECT id FROM sample WHERE pos IN (1,2,n/2,n)
                    UNION ALL SELECT NULL::bigint UNION ALL SELECT -1
                )
                SELECT count(*) FROM ids WHERE protected_quantity(1,1,id)
                    IS NOT DISTINCT FROM protected_probe(1,1,id)
                """;
        for (String setting : List.of("force_generic_plan","force_custom_plan")) {
            mode(setting);
            if (!scalar(check).equals("6")) throw new IllegalStateException("claim comparison");
            if (!scalar("SELECT count(*) FROM inventory WHERE protected_quantity(warehouse_id,product_id,NULL)"
                    +" IS NOT DISTINCT FROM protected_probe(warehouse_id,product_id,NULL)").equals("100")) {
                throw new IllegalStateException("inventory comparison");
            }
        }
        System.out.println("Validated 6 owner cases and 100 pairs in both forced modes for new orders");
    }

    private void rotate() throws Exception {
        String literal = direct("1::bigint","1::bigint","NULL::bigint");
        int round=0;
        for (String order : List.of("OAC","ACO","COA")) {
            round++;
            for (char index : order.toCharArray()) {
                indexes(index);
                pair("r"+round+index,CALL,literal,8);
            }
        }
    }

    private void modes() throws Exception {
        String literal = direct("1::bigint","1::bigint","NULL::bigint");
        indexes('O');
        prepared("jdbc_call","SELECT protected_quantity(?,?,?)");
        prepared("jdbc_body",direct("?::bigint","?::bigint","?::bigint"));
        sql.execute("PREPARE probe(bigint,bigint,bigint) AS "+direct("\\$1","\\$2","\\$3"));
        for (var setting : List.of("force_generic_plan","force_custom_plan","auto")) {
            mode(setting);
            pair(setting,CALL,"EXECUTE probe(1,1,NULL)",5);
        }
        sql.execute("SET jit=off");
        mode("auto");
        pair("no_jit",CALL,literal,5);
        sql.execute("RESET jit");
        mode("auto");
        pair("before_analyze",CALL,literal,5);
        sql.execute("ANALYZE");
        pair("after_analyze",CALL,literal,5);
    }
}
