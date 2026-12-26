package com.warehouse.shipment;

import java.time.LocalDate;
import java.time.OffsetDateTime;

import com.warehouse.common.ApiException;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

class DispatchDateTests {
    @Test
    void seoulNewYearStartsAtFifteenUtc() {
        var midnight = OffsetDateTime.parse("2026-12-31T15:00:00Z");
        var date = LocalDate.of(2027, 1, 1);
        ShipmentTransaction.requireDispatchDate(date.minusDays(1), midnight.minusNanos(1));
        ShipmentTransaction.requireDispatchDate(date, midnight);
        assertThat(assertThrows(ApiException.class,
                () -> ShipmentTransaction.requireDispatchDate(date, midnight.minusNanos(1))).code())
                .isEqualTo("DISPATCH_DATE_MISMATCH");
        assertThat(assertThrows(ApiException.class,
                () -> ShipmentTransaction.requireDispatchDate(date, midnight.plusDays(1))).code())
                .isEqualTo("DISPATCH_DATE_MISMATCH");
    }
}
