package com.warehouse;

import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.annotation.DirtiesContext;

import static org.assertj.core.api.Assertions.assertThat;

@Import(ExpirationTestConfiguration.class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"server.address=127.0.0.1", "warehouse.expiration.enabled=true",
                "warehouse.expiration.fixed-delay-ms=200", "warehouse.expiration.batch-size=2"})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class AutomaticExpirationTests {

    @Autowired JdbcClient jdbc;

    @Test
    void schedulerAutomaticallyExpiresDatabaseDueOrder() throws Exception {
        var data = new ExpirationTestData(jdbc);
        long stock = data.stock(data.warehouse, data.product, 10, 2);
        long order = data.order("PENDING", 3600);
        long held = data.held(data.item(order, data.product, 2), stock, 2);
        jdbc.sql("""
                UPDATE orders
                SET created_at=statement_timestamp()-interval '11 minutes',
                    expires_at=statement_timestamp()-interval '1 minute'
                WHERE id=?
                """).param(order).update();
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        while (!"EXPIRED".equals(data.status(order)) && System.nanoTime() < until) {
            Thread.sleep(50);
        }
        assertThat(data.status(order)).isEqualTo("EXPIRED");
        assertThat(data.reservationStatus(held)).isEqualTo("EXPIRED");
        assertThat(data.reserved(stock)).isZero();
        assertThat(data.physical(stock)).isEqualTo(10);
        assertThat(data.allocated(data.warehouse)).isEqualTo(4);
    }
}
