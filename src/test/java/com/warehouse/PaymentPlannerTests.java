package com.warehouse;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;

import com.warehouse.allocation.AllocationService;
import com.warehouse.allocation.AllocationService.Candidate;
import com.warehouse.allocation.PaymentPlanner;
import com.warehouse.common.ApiException;
import com.warehouse.reservation.PaymentReservationRepository.Hold;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

class PaymentPlannerTests {

    private final PaymentPlanner planner = new PaymentPlanner(new AllocationService());
    private final LocalDate today = LocalDate.of(2030, 1, 2);
    private final OffsetDateTime placed = today.atTime(17, 30).atZone(AllocationService.BUSINESS_ZONE).toOffsetDateTime();
    private final Hold held = new Hold(1, 1, 1, 1L, 5, placed, true, 5);

    @Test
    void paymentTimeReplacesOrderTimeForPackingAndTransitBuffer() {
        var route = route(1, 1, today, 5, 0, 10);
        var deadline = placed.plusHours(2).plusMinutes(30).toInstant();
        assertThat(planner.plan(List.of(held), List.of(route), placed.toInstant(), deadline)).hasSize(1);
        var pay = placed.plusMinutes(9).toInstant();
        assertThrows(ApiException.class, () -> planner.plan(List.of(held), List.of(route), pay, deadline));
        var next = route(1, 2, today.plusDays(1), 5, 0, 10);
        var later = planner.plan(List.of(held), List.of(route, next), pay, deadline.plusSeconds(86400));
        assertThat(later.getFirst().route()).isEqualTo(next);
        // 18:00 dispatch + 30 minutes in transit + 30 minutes of buffer.
        assertThrows(ApiException.class, () -> planner.plan(List.of(held), List.of(route),
                placed.toInstant(), placed.plusMinutes(90).minusSeconds(1).toInstant()));
    }

    @Test
    void prefersCheaperSingleShipmentButCombinesSubstitutesWhenNecessary() {
        var first = route(2, 2, today, 3, 5, 5);
        var second = route(2, 3, today.plusDays(1), 2, 5, 5);
        var single = route(3, 4, today.plusDays(1), 5, 5, 25);
        var deadline = placed.plusDays(1).plusHours(2).toInstant();
        var parts = planner.plan(List.of(held), List.of(single, first, second), placed.toInstant(), deadline);
        assertThat(parts).containsExactly(new PaymentPlanner.Part(held, single, 5));
        var partial = route(3, 4, today.plusDays(1), 2, 5, 25);
        assertThat(planner.plan(List.of(held), List.of(first, partial), placed.toInstant(), deadline))
                .containsExactlyInAnyOrder(new PaymentPlanner.Part(held, first, 3),
                        new PaymentPlanner.Part(held, partial, 2));
    }

    @Test
    void existingShipmentCostsFiftyAndBeatsNewNearbyGroupAtSeventyFive() {
        var goyang = new Hold(1, 1, 1, 1L, 1, placed, true, 1);
        var incheon = new Hold(2, 2, 2, 2L, 1, placed, true, 1);
        var missing = new Hold(3, 3, 3, 3L, 2, placed, true, 2);
        var a = new Candidate(1, 1, 1, 0, 1, today, 1, true, BigDecimal.TEN, 30);
        var b = new Candidate(2, 2, 2, 0, 2, today, 3, true, BigDecimal.valueOf(20), 30);
        var combined = new Candidate(4, 3, 2, 2, 2, today, 3, true, BigDecimal.valueOf(20), 30);
        var nearby = new Candidate(5, 3, 3, 2, 3, today, 2, true, BigDecimal.valueOf(5), 30);
        var result = planner.plan(List.of(goyang, incheon, missing), List.of(nearby, a, b, combined),
                placed.toInstant(), placed.plusHours(2).toInstant());
        assertThat(result).containsExactlyInAnyOrder(new PaymentPlanner.Part(goyang, a, 1),
                new PaymentPlanner.Part(incheon, b, 1), new PaymentPlanner.Part(missing, combined, 2));
    }

    @Test
    void cheaperSplitBeatsDistantSingleCenterWithoutConsumingOtherTrialsStock() {
        var a = route(2, 2, today, 3, 3, 5);
        var b = route(3, 3, today, 2, 2, 7);
        var far = route(4, 4, today, 5, 5, 40);
        var deadline = placed.plusHours(2).toInstant();
        for (var routes : List.of(List.of(far, a, b), List.of(b, a, far))) {
            assertThat(planner.plan(List.of(held), routes, placed.toInstant(), deadline))
                    .containsExactlyInAnyOrder(new PaymentPlanner.Part(held, a, 3), new PaymentPlanner.Part(held, b, 2));
        }
    }

    @Test
    void combinedPrimaryCentersTakePrecedenceOverCloserAlternative() {
        var a = new Candidate(2, 1, 2, 3, 2, today, 3, true, BigDecimal.TEN, 30);
        var b = new Candidate(3, 1, 3, 2, 3, today, 2, true, BigDecimal.TEN, 30);
        var alternative = route(4, 4, today, 5, 5, 1);
        assertThat(planner.plan(List.of(held), List.of(alternative, a, b),
                placed.toInstant(), placed.plusHours(2).toInstant()))
                .containsExactlyInAnyOrder(new PaymentPlanner.Part(held, a, 3), new PaymentPlanner.Part(held, b, 2));
    }

    @Test
    void reservesSharedCapacityForProductWithoutAnotherCenter() {
        var banana = new Hold(2, 2, 2, 5L, 2, placed, true, 2);
        var apples = route(2, 2, today, 4, 5, 5);
        var bananas = new Candidate(6, 2, 2, 2, 2, today, 4, false, BigDecimal.valueOf(5), 30);
        var overflow = route(3, 3, today, 3, 3, 10);
        var parts = planner.plan(List.of(held, banana), List.of(apples, bananas, overflow),
                placed.toInstant(), placed.plusHours(2).toInstant());
        assertThat(parts).containsExactlyInAnyOrder(new PaymentPlanner.Part(held, apples, 2),
                new PaymentPlanner.Part(held, overflow, 3), new PaymentPlanner.Part(banana, bananas, 2));
    }

    @Test
    void twoShortfallsCannotReuseStockOnTheNextDay() {
        var other = new Hold(2, 1, 1, 4L, 3, placed, true, 3);
        var todayOnly = route(2, 2, today, 5, 7, 5);
        var tomorrow = route(2, 3, today.plusDays(1), 5, 7, 5);
        var deadline = placed.plusDays(1).plusHours(2).toInstant();
        assertThrows(ApiException.class, () -> planner.plan(List.of(held, other), List.of(todayOnly, tomorrow),
                placed.toInstant(), deadline));
        var extra = route(3, 4, today, 1, 1, 10);
        var result = planner.plan(List.of(held, other), List.of(todayOnly, tomorrow, extra),
                placed.toInstant(), deadline);
        assertThat(result).containsExactlyInAnyOrder(new PaymentPlanner.Part(held, todayOnly, 5),
                new PaymentPlanner.Part(other, tomorrow, 2), new PaymentPlanner.Part(other, extra, 1));
    }

    private Candidate route(long center, long capacityId, LocalDate day, int capacity, int stock, int distance) {
        return new Candidate(center, 1, center, stock, capacityId, day, capacity, center == 1,
                BigDecimal.valueOf(distance), 30);
    }
}
