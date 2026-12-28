package com.warehouse.benchmark;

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
import java.util.Random;

import org.flywaydb.core.Flyway;
import org.testcontainers.postgresql.PostgreSQLContainer;

public final class DatabaseOptimization {
    private static final String SOURCE = "idx_shortfall_source ON reservations (incoming_stock_id, priority_at, id) WHERE status='SHORTFALL'";
    private static final String ORIGIN = "idx_incoming_origin ON incoming_stocks (warehouse_id, product_id, id)";
    private static final String GENERAL = "idx_reservations_incoming_priority ON reservations (incoming_stock_id, priority_at, id)";
    private final Connection db;
    private final Statement sql;
    private final DatabaseSamples samples;
    private final int size;
    private final boolean skew;
    private final Path dir;
    private long claim;
    private long units;

    private DatabaseOptimization(Connection db, Statement sql, DatabaseSamples samples, int size, boolean skew, Path dir) {
        this.db = db;
        this.sql = sql;
        this.samples = samples;
        this.size = size;
        this.skew = skew;
        this.dir = dir;
    }

    public static void main(String[] args) throws Exception {
        int size = Integer.parseInt(args[1]);
        if (!List.of(10000,100000,1000000).contains(size)) throw new IllegalArgumentException("Unsupported size");
        long start = System.nanoTime();
        for (boolean skew : List.of(false,true)) {
            Path dir = Path.of(args[0], size + (skew ? "-skew" : "-uniform"));
            try (var pg = new PostgreSQLContainer("postgres:18.7")) {
                pg.withCommand("postgres","-c","fsync=on","-c","synchronous_commit=on","-c","full_page_writes=on");
                pg.start();
                Flyway.configure().locations("filesystem:src/main/resources/db/migration").target("3")
                        .dataSource(pg.getJdbcUrl(),pg.getUsername(),pg.getPassword()).load().migrate();
                try (var db = DriverManager.getConnection(pg.getJdbcUrl(), pg.getUsername(), pg.getPassword());
                        var sql = db.createStatement(); var samples = new DatabaseSamples(dir)) {
                    db.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
                    new DatabaseOptimization(db,sql,samples,size,skew,dir).measure();
                }
            }
        }
        System.out.printf(Locale.ROOT, "Finished %d in %.3f s%n",size,(System.nanoTime()-start)/1e9);
    }

    private String scalar(String query) throws Exception {
        try (var rs = sql.executeQuery(query)) {
            if (!rs.next()) throw new IllegalStateException("No result: " + query);
            return rs.getString(1);
        }
    }

    private long number(String query) throws Exception {
        return Long.parseLong(scalar(query));
    }

    private static void require(boolean valid, String context) {
        if (!valid) throw new IllegalStateException(context);
    }

    private void measure() throws Exception {
        var label = dir.getFileName();
        long start = System.nanoTime();
        String seed = Files.readString(Path.of("src/benchmark/java/com/warehouse/benchmark/shortfall.sql"));
        sql.execute(seed.replace("@size",String.valueOf(size)).replace("@skew",skew ? "1" : "0"));
        sql.execute("ANALYZE");
        System.out.printf(Locale.ROOT,"%s load %.3fs%n",label,(System.nanoTime()-start)/1e9);
        var env = new StringBuilder();
        for (String key : List.of("server_version","transaction_isolation","shared_buffers","work_mem",
                "effective_cache_size","random_page_cost","fsync","synchronous_commit","full_page_writes")) {
            env.append(key).append('=').append(scalar("SHOW " + key)).append('\n');
        }
        Files.writeString(dir.resolve("settings.txt"),env);
        require(number("SELECT count(*) FROM reservations")==size,"rows");
        require(number("SELECT count(*) FROM reservations WHERE status='SHORTFALL'")==size/100,"ratio");
        require(number("SELECT count(*) FROM incoming_stocks WHERE status='RECEIVED'")==size*8/100,"history");
        try (var file = Files.newBufferedWriter(dir.resolve("targets.csv"));
                var rs = sql.executeQuery("""
                    SELECT s.warehouse_id,s.product_id,count(distinct s.id),count(r.id),coalesce(sum(r.quantity),0)
                    FROM incoming_stocks s LEFT JOIN reservations r
                      ON r.incoming_stock_id=s.id AND r.status='SHORTFALL'
                    WHERE s.status='RECEIVED'
                    GROUP BY s.warehouse_id,s.product_id ORDER BY 1,2
                    """)) {
            file.write("warehouse,product,received,claims,units\n");
            int pairs = 0;
            while (rs.next()) {
                pairs++;
                boolean hot = rs.getInt(1)==1 && rs.getInt(2)==1;
                if (!skew || hot) require(rs.getLong(4)==size/(skew ? 200 : 10000),"distribution");
                file.write(rs.getInt(1)+","+rs.getInt(2)+","+rs.getInt(3)+","+rs.getLong(4)+","+rs.getLong(5)+"\n");
            }
            require(pairs==100,"pairs");
        }
        claim = number("""
                SELECT r.id FROM reservations r JOIN incoming_stocks s ON s.id=r.incoming_stock_id
                WHERE r.status='SHORTFALL' AND s.warehouse_id=1 AND s.product_id=1
                ORDER BY r.priority_at,r.id LIMIT 1
                """);
        units = number("SELECT quantity FROM reservations WHERE id="+claim);
        require(number("SELECT count(*) FROM inventory WHERE protected_total<>protected_quantity(warehouse_id,product_id,NULL)")==0,"totals");
        policy();
        var variants = new ArrayList<>(List.of("A","B","C"));
        if (size==1000000 && skew) variants.addAll(List.of("S","O","NONE"));
        Collections.rotate(variants, (skew ? 1 : 0) + String.valueOf(size).length());
        for (String variant : variants) {
            samples.index = variant;
            indexes(variant);
            reads(variant);
            writes(variant);
            samples.flush();
            System.out.println(label+" verified "+variant);
        }
    }

    private void policy() throws Exception {
        db.setAutoCommit(false);
        try {
            long all = number("SELECT protected_quantity(1,1,NULL)");
            require(number("SELECT protected_quantity(1,1,"+claim+")")==0,"first self");
            sql.executeUpdate("UPDATE orders SET status='SHIPPING' WHERE id="+claim);
            require(number("SELECT protected_quantity(1,1,NULL)")==all,"shipping");
            sql.executeUpdate("UPDATE orders SET status='PENDING',created_at=statement_timestamp(),"
                    +"expires_at=statement_timestamp()+interval '10 min' WHERE id="+claim);
            require(number("SELECT protected_quantity(1,1,"+claim+")")==all-units,"paid priority");
            sql.executeUpdate("UPDATE orders SET created_at=statement_timestamp()-interval '11 min',"
                    +"expires_at=statement_timestamp()-interval '1 min' WHERE id="+claim);
            require(number("SELECT protected_quantity(1,1,NULL)")==all-units,"expiry");
            sql.executeUpdate("UPDATE orders SET status='CONFIRMED',delivery_deadline=statement_timestamp() WHERE id="+claim);
            require(number("SELECT protected_quantity(1,1,NULL)")==all-units,"deadline");
        } finally {
            db.rollback();
            db.setAutoCommit(true);
        }
    }

    private void indexes(String variant) throws Exception {
        boolean general = !variant.equals("NONE");
        boolean source = variant.equals("C") || variant.equals("S");
        boolean origin = variant.equals("C") || variant.equals("O") || variant.equals("B");
        for (int i=0;i<=3;i++) {
            sql.execute("DROP INDEX IF EXISTS idx_shortfall_source,idx_incoming_origin,idx_reservations_incoming_priority");
            if (general) create(GENERAL,i);
            if (source) create(SOURCE,i);
            if (origin) create(ORIGIN + (variant.equals("B") ? "" : " WHERE status='RECEIVED'"),i);
            samples.add("total","index_bytes",i,number("""
                    SELECT coalesce(sum(pg_relation_size(oid)),0) FROM pg_class WHERE relname IN
                    ('idx_shortfall_source','idx_incoming_origin','idx_reservations_incoming_priority')
                    """));
        }
    }

    private void create(String definition, int i) throws Exception {
        String name = definition.split(" ")[0];
        long start = System.nanoTime();
        sql.execute("CREATE INDEX "+definition);
        samples.elapsed(name,i,start);
        samples.add(name,"index_bytes",i,number("SELECT pg_relation_size('"+name+"')"));
    }
    static String candidate(LocalDate day) throws Exception {
        var java = Files.readString(Path.of("src/main/java/com/warehouse/allocation/AllocationCandidateRepository.java"));
        int from = java.indexOf("SELECT i.inventory_id, i.product_id");
        int to = java.indexOf("\"\"\"",from);
        require(from>=0 && to>from,"candidate SQL changed");
        return java.substring(from,to).replace(":products","1").replace(":recovering","NULL::bigint")
                .replace(":region","'TEST'").replace(":until","TIMESTAMPTZ '"+day.plusDays(2)+" 00:00:00+09'")
                .replace(":start","DATE '"+day+"'").replace(":end","DATE '"+day.plusDays(1)+"'");
    }

    private void reads(String variant) throws Exception {
        String body = scalar("SELECT prosrc FROM pg_proc WHERE oid='protected_quantity(bigint,bigint,bigint)'::regprocedure");
        var queries = new LinkedHashMap<String,String>();
        for (int center : List.of(1,2)) {
            String key = center==1 ? "hot" : "normal";
            queries.put(key+"_function", "SELECT protected_quantity("+center+",1,NULL)");
            queries.put(key+"_body",body.replaceAll("\\bcenter\\b",center+"::bigint")
                    .replaceAll("\\bproduct\\b","1::bigint").replaceAll("\\brecovering\\b","NULL::bigint"));
            if (variant.equals("C")) queries.put(key+"_stored",
                    "SELECT protected_total FROM inventory WHERE warehouse_id="+center+" AND product_id=1");
        }
        var query = candidate(LocalDate.parse(scalar("SELECT day FROM epoch")));
        queries.put("candidate_function",query);
        if (variant.equals("C")) {
            var stored = query.replace("protected_quantity(warehouse_id, product_id, NULL::bigint)","protected_total");
            require(!stored.equals(query),"candidate replacement");
            queries.put("candidate_stored",stored);
        }
        var expected = new LinkedHashMap<String,List<String>>();
        for (var e : queries.entrySet()) {
            var rows = fetch(e.getValue());
            Collections.sort(rows);
            String key = e.getKey().split("_")[0];
            require(rows.size()==(key.equals("candidate") ? 20+size/250 : 1),"candidate cardinality "+rows.size());
            var previous = expected.putIfAbsent(key,rows);
            require(previous==null || previous.equals(rows),"different result "+e.getKey());
        }
        var keys = new ArrayList<>(queries.keySet());
        Random order = new Random(301492);
        for (int i=-1;i<=15;i++) {
            Collections.shuffle(keys,order);
            for (var key : keys) {
                long start = System.nanoTime();
                var rows = fetch(queries.get(key));
                samples.elapsed(key,i,start);
                Collections.sort(rows);
                require(rows.equals(expected.get(key.split("_")[0])),"unstable result");
            }
        }
        for (int i=0;i<=7;i++) {
            Collections.shuffle(keys,order);
            for (var key : keys) {
                var raw = scalar("EXPLAIN (ANALYZE, BUFFERS, FORMAT JSON) "+queries.get(key));
                if (i>0) samples.explain(key,i,raw);
            }
        }
    }

    private List<String> fetch(String query) throws Exception {
        var rows = new ArrayList<String>();
        try (var rs = sql.executeQuery(query)) {
            int columns = rs.getMetaData().getColumnCount();
            while (rs.next()) {
                var row = new StringBuilder();
                for (int col=1;col<=columns;col++) row.append(rs.getString(col)).append('|');
                rows.add(row.toString());
            }
        }
        return rows;
    }
    private void writes(String variant) throws Exception {
        db.setAutoCommit(false);
        try {
            var cases = new ArrayList<>(List.of("insert32","update32"));
            if (variant.equals("C")) {
                for (var action : List.of("create","cancel","recover")) {
                    cases.add(action+"_live");
                    cases.add(action+"_stored");
                }
            }
            var random = new Random(301492);
            for (int i=-2;i<=21;i++) {
                Collections.shuffle(cases,random);
                for (var test : cases) {
                    try {
                        if (test.endsWith("32")) batch(test,i);
                        else change(test,i);
                    } finally {
                        db.rollback();
                    }
                }
            }
        } finally {
            db.setAutoCommit(true);
        }
        require(number("SELECT count(*) FROM reservations")==size,"write rollback");
        require(number("SELECT 1 FROM inventory WHERE id=1 AND protected_total=protected_quantity(1,1,NULL)")==1,"counter rollback");
    }

    private void batch(String test, int i) throws Exception {
        // Exclude preparation of new orders/items from the two table write probes.
        sql.execute("""
                CREATE TEMP TABLE batch_items ON COMMIT DROP AS
                WITH o AS (INSERT INTO orders(customer_id,status,created_at,expires_at,delivery_deadline,total_amount,
                    recipient_name,phone_number,address,postal_code,region_code)
                    SELECT 1,'CONFIRMED',t-interval '2 hours',t-interval '110 minutes',t+interval '1 day',
                           1,'fixture','synthetic','test','00000','TEST' FROM epoch,generate_series(1,32)
                    RETURNING id),
                items AS (INSERT INTO order_items(order_id,product_id,product_name,unit_price,quantity)
                    SELECT id,1,'P1',1,1 FROM o RETURNING id)
                SELECT id FROM items
                """);
        String insert = """
                INSERT INTO reservations(order_item_id,incoming_stock_id,quantity,status,created_at,priority_at)
                SELECT id,1,1,'SHORTFALL',statement_timestamp(),statement_timestamp() FROM batch_items
                """;
        boolean update = test.equals("update32");
        if (update) {
            require(sql.executeUpdate(insert)==32,"setup");
            sql.execute("ANALYZE batch_items");
        }
        long start = System.nanoTime();
        int n = sql.executeUpdate(update ? """
                UPDATE reservations SET status='CANCELLED' WHERE order_item_id IN (SELECT id FROM batch_items)
                """ : insert);
        samples.elapsed(test+"_reservations",i,start);
        require(n==32,"reservation batch");
        start = System.nanoTime();
        n = sql.executeUpdate(update ? """
                UPDATE incoming_stocks SET received_quantity=expected_quantity,received_at=statement_timestamp(),
                status='RECEIVED' WHERE id BETWEEN 401 AND 432
                """ : """
                INSERT INTO incoming_stocks(warehouse_id,product_id,expected_quantity,received_quantity,received_at,status)
                SELECT 1,1,1,1,statement_timestamp(),'RECEIVED' FROM generate_series(1,32)
                """);
        samples.elapsed(test+"_incoming",i,start);
        require(n==32,"incoming batch");
    }

    private void change(String test, int i) throws Exception {
        boolean stored = test.endsWith("stored");
        boolean create = test.startsWith("create");
        boolean cancel = test.startsWith("cancel");
        long before = number("SELECT protected_total FROM inventory WHERE id=1");
        if (create) {
            sql.executeUpdate("DELETE FROM reallocation_jobs WHERE reservation_id="+claim);
            sql.executeUpdate("DELETE FROM reservations WHERE id="+claim);
            sql.executeUpdate("UPDATE inventory SET protected_total=protected_total-"+units+" WHERE id=1");
        }
        long start = System.nanoTime();
        if (create) {
            long id = number("INSERT INTO reservations(order_item_id,incoming_stock_id,quantity,status,created_at,priority_at)"
                    +" SELECT id,1,total_amount::int,'SHORTFALL',statement_timestamp(),created_at FROM orders"+" WHERE id="+claim+" RETURNING id");
            one("INSERT INTO reallocation_jobs(reservation_id) VALUES ("+id+")");
        } else {
            one("UPDATE reservations SET status='"+(cancel ? "CANCELLED" : "REALLOCATED")+"' WHERE id="+claim);
            one("UPDATE reallocation_jobs SET status='"+(cancel ? "CANCELLED" : "COMPLETED")
                    +"',completed_at=statement_timestamp() WHERE reservation_id="+claim);
            if (cancel) {
                one("UPDATE order_items SET cancelled_quantity=quantity WHERE id="+claim);
                one("UPDATE orders SET status='CANCELLED' WHERE id="+claim);
            } else {
                one("UPDATE inventory SET reserved_quantity=reserved_quantity+"+units
                        +" WHERE id=1 AND physical_quantity-reserved_quantity>="+units);
                one("UPDATE warehouse_capacities SET allocated_capacity=allocated_capacity+"+units
                        +" WHERE warehouse_id=1 AND capacity_date=(SELECT day+1 FROM epoch)");
                long shipment = number("INSERT INTO shipments(order_id,warehouse_id,scheduled_shipping_date,status)"
                        +" SELECT "+claim+",1,day+1,'READY' FROM epoch RETURNING id");
                one("INSERT INTO reservations(order_item_id,inventory_id,quantity,status,created_at,priority_at,shipment_id)"
                        +" SELECT order_item_id,1,quantity,'CONFIRMED',statement_timestamp(),priority_at,"+shipment
                        +" FROM reservations WHERE id="+claim);
            }
        }
        if (stored) one("UPDATE inventory SET protected_total=protected_total"+(create ? "+" : "-")+units+" WHERE id=1");
        samples.elapsed(test,i,start);
        long expected = create ? before : before-units;
        require(number("SELECT protected_quantity(1,1,NULL)")==expected,"live "+test);
        if (stored) require(number("SELECT protected_total FROM inventory WHERE id=1")==expected,"stored "+test);
    }

    private void one(String query) throws Exception {
        require(sql.executeUpdate(query)==1,"write count");
    }
}
