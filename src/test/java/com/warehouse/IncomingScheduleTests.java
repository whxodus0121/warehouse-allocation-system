package com.warehouse;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;

import com.warehouse.allocation.AllocationService;
import com.warehouse.allocation.AllocationService.Candidate;
import com.warehouse.allocation.AllocationService.Demand;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class IncomingScheduleTests {

    private final AllocationService allocation = new AllocationService();
    private final LocalDate day = LocalDate.of(2030, 1, 2);
    private final Instant now = local(8, 0).toInstant();
    private final Instant deadline = local(20, 0).toInstant();

    @Test
    void inspectionPackingAndIncomingBufferEndExactlyAtClosing() {
        var latest = local(16, 30);
        assertThat(assigned(latest, deadline)).isOne();
        assertThat(assigned(latest.plusNanos(1000), deadline)).isZero();
        // 16:30 + 90 min for readiness + 30 min transit + 30 min delivery buffer.
        assertThat(assigned(latest, local(19, 0).toInstant())).isOne();
        assertThat(assigned(latest, local(19, 0).toInstant().minusNanos(1000))).isZero();
        assertThat(assigned(local(8, 0), deadline)).isZero();
        assertThat(assigned(null, deadline)).isZero();
    }

    @Test
    void oneLotDoesNotBecomeTwoStocksAcrossDispatchDates() {
        var arrival = local(10, 0);
        var plan = allocation.plan(List.of(new Demand(1, 8)),
                List.of(lot(day, 1, arrival), lot(day.plusDays(1), 2, arrival)), now, deadline.plusSeconds(86400));
        assertThat(plan.allocations()).singleElement().satisfies(a -> {
            assertThat(a.quantity()).isEqualTo(5);
            assertThat(a.source().incomingStockId()).isEqualTo(1);
            assertThat(a.source().inventoryId()).isNull();
        });
    }

    private int assigned(OffsetDateTime arrival, Instant due) {
        return allocation.plan(List.of(new Demand(1, 1)), List.of(lot(day, 1, arrival)), now, due)
                .allocations().stream().mapToInt(AllocationService.Allocation::quantity).sum();
    }

    private Candidate lot(LocalDate date, long capacityId, OffsetDateTime arrival) {
        return new Candidate(null, 1, 1, 5, capacityId, date, 4, true, BigDecimal.ONE, 30, 1L, arrival);
    }

    private OffsetDateTime local(int hour, int minute) {
        return day.atTime(hour, minute).atZone(AllocationService.BUSINESS_ZONE).toOffsetDateTime();
    }
}
