package load;

import java.sql.Statement;
import java.util.Map;

final class TrialData {
    static void prepare(Statement db, String shape) throws Exception {
        switch (shape) {
            case "edge" -> db.execute("""
                    UPDATE inventory SET physical_quantity=CASE WHEN warehouse_id=1 THEN 4 ELSE 3 END;
                    ANALYZE inventory
                    """);
            case "protected" -> db.execute("""
                    UPDATE inventory SET physical_quantity=1 WHERE warehouse_id=1;
                    ANALYZE inventory
                    """);
            case "inbound" -> db.execute("""
                    UPDATE inventory SET physical_quantity=CASE WHEN warehouse_id=1 THEN 1 ELSE 0 END
                    WHERE product_id%2=0;
                    UPDATE inventory SET physical_quantity=0 WHERE product_id%2=1 AND warehouse_id<>1;
                    INSERT INTO incoming_stocks(warehouse_id,product_id,expected_quantity,expected_arrival_at,status)
                    SELECT 2,p.id,100000,(c.capacity_date+time '10:00') AT TIME ZONE 'Asia/Seoul','SCHEDULED'
                    FROM products p JOIN warehouse_capacities c ON c.warehouse_id=2
                    WHERE p.id%2=0 ORDER BY p.id;
                    ANALYZE inventory;
                    ANALYZE incoming_stocks
                    """);
            default -> { }
        }
    }

    static long calls(Statement db) throws Exception {
        return Audit.number(db, """
                SELECT coalesce(sum(calls),0) FROM pg_stat_statements
                WHERE dbid=(SELECT oid FROM pg_database WHERE datname=current_database())
                AND query ~* '^(select|insert|update|delete|with) ' AND query NOT ILIKE '%pg_stat%'
                """);
    }

    static void verify(Statement db, String shape, Map<String,Object> out) throws Exception {
        // The fixture has only one shipping day. Reconstruct the committed groups independently of Java.
        try (var rows = db.executeQuery("""
                WITH groups AS (
                    SELECT o.id,o.customer_id,oi.product_id,coalesce(i.warehouse_id,s.warehouse_id) AS center,
                           r.inventory_id IS NULL AS inbound,d.distance_km
                    FROM orders o JOIN order_items oi ON oi.order_id=o.id
                    JOIN reservations r ON r.order_item_id=oi.id
                    LEFT JOIN inventory i ON i.id=r.inventory_id
                    LEFT JOIN incoming_stocks s ON s.id=r.incoming_stock_id
                    LEFT JOIN warehouse_delivery_regions d ON d.warehouse_id=coalesce(i.warehouse_id,s.warehouse_id)
                        AND d.region_code=o.region_code
                    WHERE r.status='HELD'
                ), per_order AS (
                    SELECT id,count(DISTINCT center) AS shipments,
                        bool_and(distance_km IS NOT NULL AND CASE '%s'
                            WHEN 'distinct' THEN center=customer_id+5
                            WHEN 'split' THEN center=(customer_id-1)%%5+1
                            WHEN 'protected' THEN center=2
                            WHEN 'inbound' THEN (inbound AND center=2 AND product_id%%2=0)
                                OR (NOT inbound AND center=1 AND product_id%%2=1)
                            WHEN 'edge' THEN true
                            WHEN 'disjoint' THEN center=1 AND product_id=customer_id
                            ELSE center=1 END) AS valid
                    FROM groups GROUP BY id
                )
                SELECT coalesce(sum(shipments),0),count(*) FILTER(WHERE shipments>1),coalesce(bool_and(valid),true),
                    (SELECT coalesce(sum(distance_km),0) FROM (SELECT DISTINCT id,center,distance_km FROM groups) d)
                FROM per_order
                """.formatted(shape))) {
            rows.next();
            if (rows.getLong(1) != (long)out.get("shipments") || rows.getLong(2) != (long)out.get("split_orders")
                    || !rows.getBoolean(3) || rows.getDouble(4) != (double)out.get("distance_km"))
                throw new IllegalStateException("Committed routing differs from plan");
        }
    }
}
