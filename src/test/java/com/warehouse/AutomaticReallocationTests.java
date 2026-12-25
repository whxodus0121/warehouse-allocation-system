package com.warehouse;

import java.util.concurrent.TimeUnit;

import com.warehouse.inventory.ReceiptService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.annotation.DirtiesContext;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

@Import(ExpirationTestConfiguration.class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"server.address=127.0.0.1", "warehouse.expiration.enabled=false",
                "warehouse.reallocation.enabled=true", "warehouse.reallocation.fixed-delay-ms=200"})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class AutomaticReallocationTests {

    @Test
    void scheduledWorkerUsesCommittedShortfallWithoutExpirationScheduler(
            @Autowired JdbcClient jdbc, @Autowired ReceiptService receipts) {
        var data = new ExpirationTestData(jdbc);
        long stock = data.stock(data.warehouse, data.product, 2, 0);
        long order = data.order("PENDING", 500);
        long item = data.item(order, data.product, 2);
        long reservation = data.incomingHeld(item, 2);
        long lot = jdbc.sql("SELECT incoming_stock_id FROM reservations WHERE id=?")
                .param(reservation).query(Long.class).single();
        jdbc.sql("""
                INSERT INTO warehouse_delivery_regions(warehouse_id,region_code,distance_km,estimated_minutes,region_type)
                VALUES (?, 'TEST', 5, 30, 'PRIMARY')
                """).param(data.warehouse).update();
        jdbc.sql("""
                UPDATE warehouse_capacities SET capacity_date=(statement_timestamp() AT TIME ZONE 'Asia/Seoul')::date+1,
                    allocated_capacity=0
                """).update();
        jdbc.sql("""
                UPDATE orders SET delivery_deadline=(SELECT (capacity_date + time '20:00') AT TIME ZONE 'Asia/Seoul'
                    FROM warehouse_capacities)
                """).update();
        receipts.receive("operator", lot, "zero", 0);
        await().atMost(15, TimeUnit.SECONDS).untilAsserted(() ->
                assertThat(jdbc.sql("SELECT status FROM reallocation_jobs").query(String.class).single())
                        .isEqualTo("COMPLETED"));
        assertThat(data.reserved(stock)).isEqualTo(2);
        assertThat(data.allocated(data.warehouse)).isZero();
        assertThat(data.reservationStatus(reservation)).isEqualTo("REALLOCATED");
    }
}
