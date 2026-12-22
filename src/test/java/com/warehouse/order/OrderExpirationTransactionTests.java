package com.warehouse.order;

import java.time.Instant;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class OrderExpirationTransactionTests {

    @Test
    void exactExpiryBoundaryUsesGreaterThanOrEqualAndPendingStatus() {
        Instant deadline = Instant.parse("2030-01-02T00:10:00Z");
        assertThat(OrderExpirationTransaction.isDue("PENDING", deadline, deadline.minusNanos(1000))).isFalse();
        assertThat(OrderExpirationTransaction.isDue("PENDING", deadline, deadline)).isTrue();
        assertThat(OrderExpirationTransaction.isDue("PENDING", deadline, deadline.plusNanos(1000))).isTrue();
        assertThat(OrderExpirationTransaction.isDue("CONFIRMED", deadline, deadline)).isFalse();
        assertThat(OrderExpirationTransaction.isDue("CANCELLED", deadline, deadline)).isFalse();
        assertThat(OrderExpirationTransaction.isDue("EXPIRED", deadline, deadline)).isFalse();
    }
}
