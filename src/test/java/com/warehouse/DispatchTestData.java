package com.warehouse;

import org.springframework.jdbc.core.simple.JdbcClient;

// Payment plans tomorrow even after cutoff. Move the fixture's single booked day as a unit.
final class DispatchTestData {
    static void schedule(JdbcClient jdbc, long warehouse, int daysFromToday) {
        jdbc.sql("""
                WITH booked AS (
                    UPDATE warehouse_capacities
                    SET capacity_date=(clock_timestamp() AT TIME ZONE 'Asia/Seoul')::date + ?
                    WHERE warehouse_id=? RETURNING warehouse_id, capacity_date
                )
                UPDATE shipments s SET scheduled_shipping_date=b.capacity_date
                FROM booked b WHERE s.warehouse_id=b.warehouse_id AND s.status='READY'
                """).params(daysFromToday, warehouse).update();
    }
}
