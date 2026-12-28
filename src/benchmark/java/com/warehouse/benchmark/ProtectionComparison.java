package com.warehouse.benchmark;

import java.io.BufferedWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;

import org.flywaydb.core.Flyway;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.ObjectMapper;

public final class ProtectionComparison {
    private final Connection db;
    private final Statement sql;
    private final BufferedWriter csv;
    private final String version;
    private final List<String> plans = new ArrayList<>();
    private final ObjectMapper json = new ObjectMapper();

    private ProtectionComparison(Connection db, Statement sql, BufferedWriter csv, String version) {
        this.db = db;
        this.sql = sql;
        this.csv = csv;
        this.version = version;
    }

    public static void main(String[] args) throws Exception {
        Path dir = Files.createDirectories(Path.of(args[0]));
        for (String distribution : List.of("skew","uniform")) {
            boolean skew = distribution.equals("skew");
            try (var pg = new PostgreSQLContainer("postgres:18.7")) {
                pg.withCommand("postgres","-c","fsync=on","-c","synchronous_commit=on","-c","full_page_writes=on");
                pg.start();
                Flyway.configure().locations("filesystem:src/main/resources/db/migration").target("3")
                        .dataSource(pg.getJdbcUrl(),pg.getUsername(),pg.getPassword()).load().migrate();
                try (var db = DriverManager.getConnection(pg.getJdbcUrl(),pg.getUsername(),pg.getPassword());
                        var sql = db.createStatement();
                        var csv = Files.newBufferedWriter(dir.resolve(distribution+".csv"))) {
                    db.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
                    var test = new ProtectionComparison(db,sql,csv,args[1]);
                    String seed = Files.readString(Path.of("src/benchmark/java/com/warehouse/benchmark/shortfall.sql"));
                    // Stop before the experimental column and index drops, preserving the production schema.
                    sql.execute(seed.substring(0,seed.indexOf("ALTER TABLE inventory ADD COLUMN"))
                            .replace("@size","1000000").replace("@skew",skew?"1":"0"));
                    sql.execute("DROP TABLE fixture");
                    sql.execute("ANALYZE");
                    String function = "'protected_quantity(bigint,bigint,bigint)'::regprocedure";
                    if (test.version.equals("v4")) {
                        // Keep an independent V3 control in this container. Measure V4 under its real name.
                        String definition = test.scalar("SELECT pg_get_functiondef("+function+")");
                        sql.execute(definition.replace("public.protected_quantity(", "public.protected_v3("));
                        var upgrade = Flyway.configure().locations("filesystem:src/main/resources/db/migration")
                                .dataSource(pg.getJdbcUrl(),pg.getUsername(),pg.getPassword()).target("4").load();
                        if (upgrade.migrate().migrationsExecuted != 1 || upgrade.migrate().migrationsExecuted != 0) {
                            throw new IllegalStateException("Expected one upgrade to V4");
                        }
                    } else {
                        ProtectionDiagnosis.installProbe(sql,test.scalar("SELECT prosrc FROM pg_proc WHERE oid="+function));
                    }
                    test.measure(skew);
                    Files.writeString(dir.resolve(distribution+".json"),"[\n"+String.join(",\n",test.plans)+"\n]");
                }
            }
        }
    }

    private String scalar(String query) throws Exception {
        try (var r = sql.executeQuery(query)) {
            if (!r.next()) throw new IllegalStateException("No result");
            return r.getString(1);
        }
    }

    private void measure(boolean skew) throws Exception {
        var ids = new ArrayList<Long>();
        var sums = new ArrayList<Long>();
        long total = 0;
        try (var r=sql.executeQuery("""
                SELECT r.id,r.quantity FROM reservations r JOIN incoming_stocks s ON s.id=r.incoming_stock_id
                WHERE s.warehouse_id=1 AND s.product_id=1 AND r.status='SHORTFALL'
                ORDER BY r.priority_at,r.id
                """)) {
            while (r.next()) {
                ids.add(r.getLong(1));
                sums.add(total);
                total+=r.getLong(2);
            }
        }
        if (ids.size()!=(skew?5000:100) || total!=(skew?14975:335)
                || !scalar("SELECT count(*) FROM reservations").equals("1000000")
                || !scalar("SELECT count(*) FROM pg_indexes WHERE indexname IN "
                +"('idx_shortfall_source','idx_incoming_origin','idx_reservations_incoming_priority')").equals("3")) {
            throw new IllegalStateException("Unexpected data or indexes");
        }
        int mid=ids.size()/2;
        var cases=new LinkedHashMap<String,String>();
        cases.put("new","NULL::bigint");
        cases.put("first",ids.getFirst().toString());
        cases.put("middle",ids.get(mid).toString());
        cases.put("last",ids.getLast().toString());
        cases.put("missing","-1");
        List<Long> expected=List.of(total,0L,sums.get(mid),sums.getLast(),total);
        String candidate=DatabaseOptimization.candidate(LocalDate.parse(scalar("SELECT day FROM epoch")));
        String source=Files.readString(Path.of("src/main/java/com/warehouse/inventory/InventoryRepository.java"));
        int start=source.indexOf("UPDATE inventory");
        String update=source.substring(start,source.indexOf("\"\"\"",start))
                .replace(":quantity","1").replace(":id","1");
        if (!update.contains("protected_quantity")) throw new IllegalStateException("UPDATE changed");
        sql.execute("LOAD 'auto_explain'");
        sql.execute("SET auto_explain.log_level=notice");
        sql.execute("SET auto_explain.log_format=json");
        sql.execute("SET auto_explain.log_nested_statements=on");
        sql.execute("SET auto_explain.log_analyze=on");
        sql.execute("SET auto_explain.log_buffers=on");
        sql.execute("SET auto_explain.log_timing=on");
        sql.execute("SET auto_explain.log_min_duration=-1");
        csv.write("mode,case_name,version,iteration,ms,value_or_rows\n");
        for (String mode : List.of("auto","force_generic_plan","force_custom_plan")) {
            sql.execute("SET plan_cache_mode="+mode);
            sql.execute("DISCARD PLANS");
            int pos=0;
            for (var e : cases.entrySet()) {
                String query="SELECT protected_quantity(1,1,"+e.getValue()+")";
                pair(mode,e.getKey(),query,expected.get(pos++));
            }
            for (String key : List.of("new","middle")) {
                pair(mode,"candidate_"+key,candidate.replace("product_id, NULL::bigint)","product_id, "+cases.get(key)+")"),4020);
                pair(mode,"update_"+key,update.replace(":recovering",cases.get(key)),1);
            }
            if (!scalar("SELECT reserved_quantity FROM inventory WHERE id=1").equals("0")) {
                throw new IllegalStateException("UPDATE rollback");
            }
            csv.flush();
            System.out.println("Verified "+(skew?"skew":"uniform")+" "+mode);
        }
    }

    private void pair(String mode, String name, String original, long expected) throws Exception {
        String changed=original;
        if (version.equals("v4")) original=original.replace("protected_quantity","protected_v3");
        else changed=original.replace("protected_quantity","protected_probe");
        if (changed.equals(original)) throw new IllegalStateException("Missing function");
        boolean update=name.startsWith("update");
        boolean candidate=name.startsWith("candidate");
        if (name.equals("candidate_middle") && original.contains("product_id, NULL::bigint)")) {
            throw new IllegalStateException("Missing recovery parameter");
        }
        List<String> reference=null;
        for (int i=-1;i<=7;i++) {
            for (int j=0;j<2;j++) {
                boolean old=(i+j)%2==0;
                String query=old?original:changed;
                String label=old?"v3":version;
                if (update) db.setAutoCommit(false);
                try {
                    if (update) scalar("SELECT id FROM inventory WHERE id=1 FOR UPDATE");
                    long value;
                    var rows=new ArrayList<String>();
                    long begin=System.nanoTime();
                    if (update) {
                        value=sql.executeUpdate(query);
                    } else if (candidate) {
                        try (var rs=sql.executeQuery(query)) {
                            int columns=rs.getMetaData().getColumnCount();
                            while (rs.next()) {
                                var row=new StringBuilder();
                                for (int k=1;k<=columns;k++) row.append(rs.getString(k)).append('|');
                                rows.add(row.toString());
                            }
                        }
                        value=rows.size();
                    } else value=Long.parseLong(scalar(query));
                    double elapsed=(System.nanoTime()-begin)/1e6;
                    if (value!=expected) throw new IllegalStateException(name+" "+value+" != "+expected);
                    if (candidate) {
                        Collections.sort(rows);
                        if (reference==null) reference=rows;
                        if (!reference.equals(rows)) throw new IllegalStateException("Candidate mismatch");
                    }
                    if (update && !scalar("SELECT reserved_quantity FROM inventory WHERE id=1").equals("1")) {
                        throw new IllegalStateException("Wrong stock");
                    }
                    csv.write(String.format(Locale.ROOT,"%s,%s,%s,%d,%.6f,%d%n",mode,name,label,i,elapsed,value));
                } finally {
                    if (update) {
                        db.rollback();
                        db.setAutoCommit(true);
                    }
                }
            }
        }
        if (!candidate && !update) {
            capture(mode,name,"v3",original,expected);
            capture(mode,name,version,changed,expected);
        }
    }

    private void capture(String mode, String name, String version, String query, long expected) throws Exception {
        sql.execute("SET auto_explain.log_min_duration=0");
        if (Long.parseLong(scalar(query))!=expected) throw new IllegalStateException(name);
        int count=0;
        for (var w=sql.getWarnings();w!=null;w=w.getNextWarning()) {
            String msg=w.getMessage();
            if (!msg.contains("WITH claims")) continue;
            var plan=json.readTree(msg.substring(msg.indexOf('{'),msg.lastIndexOf('}')+1));
            plans.add("{\"mode\":\""+mode+"\",\"case_name\":\""+name+"\",\"version\":\""+version+"\",\"nested\":"+plan+"}");
            count++;
        }
        sql.execute("SET auto_explain.log_min_duration=-1");
        if (count!=1) throw new IllegalStateException("Missing or ambiguous nested plan");
    }
}
