package com.warehouse;

import java.util.concurrent.atomic.AtomicInteger;

import com.warehouse.common.ApiException;
import com.warehouse.common.BusinessMetrics;
import com.warehouse.common.WriteSupport;
import com.warehouse.idempotency.IdempotencyService.StoredResponse;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class BusinessMetricsTests {
    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final BusinessMetrics metrics = new BusinessMetrics(registry);

    @Test
    void countsOnlyAdditionalAttemptsAndOneExhaustion() {
        var calls = new AtomicInteger();
        assertThrows(ApiException.class, () -> WriteSupport.retry(metrics, () -> {
            calls.incrementAndGet();
            throw ApiException.temporary();
        }));
        assertThat(calls.get()).isEqualTo(3);
        assertThat(registry.get("warehouse.transaction.retries").tag("event", "attempt").counter().count()).isEqualTo(2);
        assertThat(registry.get("warehouse.transaction.retries").tag("event", "exhausted").counter().count()).isOne();
    }

    @Test
    void counterFailureDoesNotPreventRetry() {
        var broken = mock(MeterRegistry.class);
        when(broken.counter("warehouse.transaction.retries", "event", "attempt")).thenThrow(new IllegalStateException());
        var calls = new AtomicInteger();
        var result = WriteSupport.retry(new BusinessMetrics(broken), () -> {
            if (calls.incrementAndGet() == 1) throw ApiException.temporary();
            return new StoredResponse(201, "{}", null);
        });
        assertThat(result.status()).isEqualTo(201);
        assertThat(calls.get()).isEqualTo(2);
    }
}
