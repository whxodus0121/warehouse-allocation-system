package load;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

final class Audit {
    record Request(int user,int status,int error,long order,int held,double ms,String products) {}
    final Map<String,Request> requests=new HashMap<>();
    final Statement db;
    final String shape;
    final int rate,seconds;
    int drops=-1,iterations;
    long start=Long.MAX_VALUE,end=0;

    Audit(Path log, Statement db, String prefix,String shape,int rate,int seconds) throws Exception {
        this.db=db;
        this.shape=shape;
        this.rate=rate;
        this.seconds=seconds;
        for(String line:Files.readAllLines(log)) {
            var c=line.split(",");
            if(c[0].equals("D")) {
                drops=Integer.parseInt(c[1]);
                iterations=Integer.parseInt(c[2]);
            } else if(c[0].equals("R")) {
                start=Math.min(start,Long.parseLong(c[3]));
                end=Math.max(end,Long.parseLong(c[4]));
                var q=new Request(Integer.parseInt(c[2]),Integer.parseInt(c[5]),Integer.parseInt(c[6]),
                        Long.parseLong(c[7]),Integer.parseInt(c[8]),Double.parseDouble(c[10]),c[11]);
                require(q.status!=201 || c[9].equals("1"),"Invalid 201 payload");
                require(requests.put(prefix+"-"+c[1],q)==null,"Duplicate request");
            }
        }
        require(drops>=0 && iterations==requests.size() && iterations>0,"Missing k6 records");
        end=Math.max(end,start+seconds*1000L);
    }

    static long number(Statement db,String query) throws Exception {
        try(var r=db.executeQuery(query)) { r.next(); return r.getLong(1); }
    }

    private static void require(boolean ok,String message) {
        if(!ok) throw new IllegalStateException(message);
    }

    int width() {
        return shape.equals("multi") ? 3 : shape.equals("inbound") ? 2 : 1;
    }

    void validate(Map<String,Object> out) throws Exception {
        var status=new TreeMap<Integer,Integer>();
        var ok=new ArrayList<Double>();
        var failed=new ArrayList<Double>();
        var products=new HashMap<String,Integer>();
        int timeout=0;
        for(var q:requests.values()) {
            status.merge(q.status,1,Integer::sum);
            if(q.error==1050) timeout++;
            (q.status==201?ok:failed).add(q.ms);
            for(String p:q.products.split(":")) products.merge(p,1,Integer::sum);
        }
        double span=(end-start)/1000d;
        out.put("sent",iterations);
        out.put("drops",drops);
        out.put("offered_rps",iterations/(double)seconds);
        out.put("elapsed_s",span);
        out.put("completed_rps",iterations/span);
        out.put("statuses",status.toString().replace(", ","|"));
        out.put("created",ok.size());
        out.put("network_errors",status.getOrDefault(0,0));
        out.put("timeouts",timeout);
        latency(out,"",requests.values().stream().map(Request::ms).toList());
        latency(out,"ok_",ok);
        latency(out,"fail_",failed);
        out.put("candidate_rows",products.size()*5);
        out.put("max_requests_per_row",products.values().stream().mapToInt(i -> i).max().orElseThrow());
        require(number(db,"""
                SELECT count(*) FROM inventory i LEFT JOIN
                    (SELECT inventory_id,sum(quantity) AS reserved FROM reservations
                     WHERE status IN ('HELD','CONFIRMED') GROUP BY inventory_id) r ON r.inventory_id=i.id
                WHERE i.reserved_quantity<>coalesce(r.reserved,0) OR i.reserved_quantity<0
                   OR i.physical_quantity<i.reserved_quantity+protected_quantity(i.warehouse_id,i.product_id,NULL)
                """)==0,"Inventory mismatch");
        require(number(db,"""
                SELECT count(*) FROM reservations r JOIN order_items oi ON oi.id=r.order_item_id
                LEFT JOIN inventory i ON i.id=r.inventory_id
                LEFT JOIN incoming_stocks s ON s.id=r.incoming_stock_id
                WHERE r.status<>'SHORTFALL' AND (r.status<>'HELD' OR coalesce(i.product_id,s.product_id) IS DISTINCT FROM oi.product_id
                                                OR r.quantity<>1)
                """)==0,"Invalid reservation");
        require(number(db,"SELECT count(*) FROM reservations WHERE status='SHORTFALL'")==100
                && number(db,"SELECT sum(allocated_capacity) FROM warehouse_capacities")==0
                && number(db,"SELECT count(*) FROM reallocation_jobs")==0,"Fixture changed");
        int committed=0,full=0,partial=0,empty=0,units=0,afterTimeout=0,accepted=0,success=0;
        int width=width();
        var seen=new java.util.HashSet<String>();
        try(var r=db.executeQuery("""
                WITH items AS (
                    SELECT oi.order_id, string_agg(oi.product_id::text,':' ORDER BY oi.product_id) AS products,
                        count(*) AS lines, sum(oi.quantity) AS requested, count(r.id) AS held
                    FROM order_items oi LEFT JOIN reservations r ON r.order_item_id=oi.id
                    WHERE oi.order_id>100 GROUP BY oi.order_id
                )
                SELECT k.request_key,o.customer_id,o.id,i.products,i.lines,i.requested,i.held,
                       o.status='PENDING' AND o.expires_at=o.created_at+interval '10 minutes'
                       AND o.expires_at>statement_timestamp() AND o.address='TEST-'||o.customer_id
                       AND k.operation='CREATE_ORDER' AND k.requester_id='CUSTOMER:'||o.customer_id
                       AND k.response_status=201 AND k.response_location='/api/v1/orders/'||o.id
                FROM idempotency_keys k JOIN orders o ON o.id=(k.response_body::jsonb->>'orderId')::bigint
                JOIN items i ON i.order_id=o.id
                """)) {
            var ids=new java.util.HashSet<Long>();
            while(r.next()) {
                String key=r.getString(1);
                var q=requests.get(key);
                int held=r.getInt(7);
                require(q!=null && seen.add(key) && ids.add(r.getLong(3)) && q.user==r.getInt(2)
                        && q.products.equals(r.getString(4)) && r.getInt(5)==width && r.getInt(6)==width
                        && held<=width && r.getBoolean(8),"Commit or ownership mismatch");
                if(q.status==201) {
                    require(q.order==r.getLong(3) && q.held==held,"Response mismatch");
                    success++;
                    if(held==width) accepted++;
                } else if(q.error==1050) afterTimeout++;
                else throw new IllegalStateException("Unexpected commit");
                committed++;
                units+=held;
                if(held==width) full++;
                else if(held==0) empty++;
                else partial++;
            }
        }
        require(success==ok.size() && committed==number(db,"SELECT count(*)-100 FROM orders")
                && committed==number(db,"SELECT count(*) FROM idempotency_keys")
                && units==number(db,"SELECT count(*) FROM reservations WHERE status='HELD'"),"Missing/duplicate orders");
        if (shape.equals("edge")) {
            int expected = products.values().stream().mapToInt(n -> Math.min(n,15)).sum();
            require(units == expected, "Depletion count mismatch");
        } else {
            require(shape.equals("short") ? units==Math.min(committed,20) : full==committed,"Unexpected shortage");
        }
        if (shape.equals("inbound")) {
            require(number(db, """
                    SELECT count(*) FROM incoming_stocks s WHERE s.reserved_quantity <>
                      (SELECT coalesce(sum(quantity),0) FROM reservations WHERE incoming_stock_id=s.id
                        AND status IN ('HELD','CONFIRMED'))
                    """)==0 && number(db, "SELECT sum(reserved_quantity) FROM incoming_stocks")==committed,
                    "Incoming quantity mismatch");
        } else {
            require(number(db,"SELECT count(*) FROM reservations WHERE status='HELD' AND inventory_id IS NULL")==0,
                    "Unexpected incoming reservation");
        }
        out.put("orders",committed);
        out.put("full",full);
        out.put("partial",partial);
        out.put("empty",empty);
        out.put("held",units);
        out.put("missing",committed*width-units);
        out.put("goodput",accepted/span);
        out.put("committed_after_timeout",afterTimeout);
        out.put("audit","PASS");
        require(failed.size()<=iterations*0.05,"Error rate safety cutoff");
    }

    private static void latency(Map<String,Object> out,String prefix,List<Double> samples) {
        var a=samples.stream().mapToDouble(v -> v).sorted().toArray();
        out.put(prefix+"mean_ms",a.length==0?"":java.util.Arrays.stream(a).average().orElseThrow());
        for(int p:List.of(50,95,99,100))
            out.put(prefix+(p==100?"max":"p"+p)+"_ms",a.length==0?"":a[(int)Math.ceil(a.length*p/100d)-1]);
    }
}
