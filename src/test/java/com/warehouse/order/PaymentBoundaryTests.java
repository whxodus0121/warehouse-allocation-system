package com.warehouse.order;

import java.time.Instant;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class PaymentBoundaryTests {

    @Test
    void paymentAndExpirationNeverOverlapAtMicrosecondBoundary() {
        Instant expiry = Instant.parse("2030-01-02T00:10:00Z");
        assertThat(PaymentTransaction.isValidAt(expiry.minusNanos(1000), expiry)).isTrue();
        assertThat(PaymentTransaction.isValidAt(expiry, expiry)).isFalse();
        assertThat(PaymentTransaction.isValidAt(expiry.plusNanos(1000), expiry)).isFalse();
        for (var now : new Instant[] {expiry.minusNanos(1000), expiry, expiry.plusNanos(1000)}) {
            assertThat(PaymentTransaction.isValidAt(now, expiry))
                    .isNotEqualTo(OrderExpirationTransaction.isDue("PENDING", expiry, now));
        }
    }
}
