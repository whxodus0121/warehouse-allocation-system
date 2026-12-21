package com.warehouse;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

import com.warehouse.allocation.AllocationService;
import com.warehouse.allocation.AllocationService.Candidate;
import com.warehouse.allocation.AllocationService.Demand;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class AllocationServiceTests {

    private final AllocationService allocation = new AllocationService();
    private static final LocalDate DAY = LocalDate.of(2030, 1, 2);
    private static final Instant MORNING = Instant.parse("2030-01-02T00:00:00Z");
    private static final Instant DEADLINE = Instant.parse("2030-01-02T11:00:00Z");

    @Test
    void prefersOneShipmentAtTwentyKilometerTieAndSplitWhenBetter() {
        var demands = List.of(new Demand(1, 1), new Demand(2, 1));
        var tie = List.of(candidate(1, 1, 1, 30, true), candidate(2, 2, 1, 30, true),
                candidate(3, 1, 2, 5, true), candidate(4, 2, 3, 5, true));
        var single = allocation.plan(demands, tie, MORNING, DEADLINE);
        assertThat(single.expectedShipments()).isOne();
        assertThat(single.distanceKm()).isEqualByComparingTo("30");
        var splitCandidates = List.of(candidate(1, 1, 1, 31, true), candidate(2, 2, 1, 31, true),
                candidate(3, 1, 2, 5, true), candidate(4, 2, 3, 5, true));
        var split = allocation.plan(demands, splitCandidates, MORNING, DEADLINE);
        assertThat(split.expectedShipments()).isEqualTo(2);
        assertThat(split.distanceKm()).isEqualByComparingTo("10");
    }

    @Test
    void primaryFullPlanDoesNotUseAlternativeAndClosingTimeIsEnforced() {
        var demand = List.of(new Demand(1, 1));
        var candidates = List.of(candidate(1, 1, 1, 40, true), candidate(2, 1, 2, 1, false));
        var plan = allocation.plan(demand, candidates, MORNING, DEADLINE);
        assertThat(plan.allocations()).singleElement().extracting(AllocationService.Allocation::inventoryId).isEqualTo(1L);
        Instant atClosing = Instant.parse("2030-01-02T08:30:00Z");
        assertThat(allocation.plan(demand, candidates, atClosing, DEADLINE).allocations()).hasSize(1);
        assertThat(allocation.plan(demand, candidates, atClosing.plusSeconds(1), DEADLINE).allocations()).isEmpty();
    }

    @Test
    void oneInventoryRowCannotBeCountedTwiceAcrossShippingDates() {
        var candidates = List.of(new Candidate(1, 1, 1, 3, 1, DAY, 2, true, BigDecimal.ONE, 10),
                new Candidate(1, 1, 1, 3, 2, DAY.plusDays(1), 2, true, BigDecimal.ONE, 10));
        var plan = allocation.plan(List.of(new Demand(1, 5)), candidates, MORNING, DEADLINE.plusSeconds(86400));
        assertThat(plan.allocations()).singleElement().extracting(AllocationService.Allocation::quantity).isEqualTo(3);
        assertThat(plan.expectedShipments()).isEqualTo(2);
    }

    @Test
    void restrictedBananaUsesGoyangBeforeAppleAndInputOrderDoesNotMatter() {
        var demands = List.of(new Demand(1, 10), new Demand(2, 5));
        var candidates = List.of(
                candidate(1, 1, 1, 8, 1, DAY, 10, 5),
                candidate(2, 2, 1, 10, 1, DAY, 10, 5),
                candidate(3, 1, 2, 15, 2, DAY, 20, 15));
        var plan = allocation.plan(demands, candidates, MORNING, DEADLINE);
        assertThat(plan.allocations()).containsExactly(
                new AllocationService.Allocation(1, 1, 5),
                new AllocationService.Allocation(2, 2, 5),
                new AllocationService.Allocation(3, 1, 5));
        assertThat(allocation.plan(demands.reversed(), candidates.reversed(), MORNING, DEADLINE)).isEqualTo(plan);
    }

    @Test
    void higherDemandToStockRatioWinsWhenCenterCountsTie() {
        var demands = List.of(new Demand(1, 4), new Demand(2, 5));
        var candidates = List.of(candidate(1, 1, 1, 20, 1, DAY, 5, 5),
                candidate(2, 2, 1, 5, 1, DAY, 5, 5));
        assertThat(allocation.plan(demands, candidates, MORNING, DEADLINE).allocations())
                .containsExactly(new AllocationService.Allocation(2, 2, 5));
    }

    @Test
    void repeatedDatesCountOneCenterAndOneInventoryQuantityForPriority() {
        var demands = List.of(new Demand(1, 5), new Demand(2, 5));
        var candidates = List.of(
                candidate(1, 1, 1, 5, 1, DAY, 5, 1),
                candidate(2, 2, 1, 5, 1, DAY, 5, 1),
                candidate(3, 1, 2, 10, 2, DAY, 2, 3),
                candidate(4, 2, 3, 6, 3, DAY, 1, 3),
                candidate(4, 2, 3, 6, 4, DAY.plusDays(1), 1, 3));
        var plan = allocation.plan(demands, candidates, MORNING, DEADLINE.plusSeconds(86400));
        assertThat(plan.allocations()).containsExactly(
                new AllocationService.Allocation(2, 2, 5),
                new AllocationService.Allocation(3, 1, 2));
        assertThat(plan.expectedShipments()).isEqualTo(2);
    }

    @Test
    void zeroStockDoesNotCountAsAnAvailableCenterOrDivideByZero() {
        var demands = List.of(new Demand(1, 5), new Demand(2, 5), new Demand(3, 1));
        var candidates = List.of(
                candidate(1, 1, 1, 5, 1, DAY, 5, 1),
                candidate(2, 2, 1, 5, 1, DAY, 5, 1),
                candidate(3, 1, 2, 5, 2, DAY, 5, 10),
                candidate(4, 2, 2, 0, 2, DAY, 5, 10),
                candidate(5, 3, 2, 0, 2, DAY, 5, 10));
        assertThat(allocation.plan(demands, candidates, MORNING, DEADLINE).allocations())
                .containsExactly(new AllocationService.Allocation(2, 2, 5), new AllocationService.Allocation(3, 1, 5));
    }

    @Test
    void ratioComparisonIsExactWhenCrossProductsExceedLongRange() {
        int max = Integer.MAX_VALUE;
        var demands = List.of(new Demand(1, max - 1), new Demand(2, max));
        var candidates = List.of(candidate(1, 1, 1, max, 1, DAY, 1, 1),
                candidate(2, 2, 1, max, 1, DAY, 1, 1),
                candidate(3, 1, 2, max, 2, DAY, 1, 1),
                candidate(4, 2, 2, max, 2, DAY, 1, 1),
                candidate(5, 1, 3, max, 3, DAY, 1, 1),
                candidate(6, 2, 3, max, 3, DAY, 1, 1));
        assertThat(allocation.plan(demands, candidates, MORNING, DEADLINE).allocations())
                .containsExactly(new AllocationService.Allocation(2, 2, 1),
                        new AllocationService.Allocation(4, 2, 1), new AllocationService.Allocation(6, 2, 1));
    }

    @Test
    void expandedPlanCountsAlternativeCenterWhenRankingPrimaryAllocations() {
        var demands = List.of(new Demand(1, 5), new Demand(2, 5));
        var candidates = List.of(candidate(1, 1, 1, 5, 1, DAY, 5, 5),
                candidate(2, 2, 1, 5, 1, DAY, 5, 5),
                new Candidate(3, 1, 2, 5, 2, DAY, 5, false, BigDecimal.TEN, 10));
        assertThat(allocation.plan(demands, candidates, MORNING, DEADLINE).allocations())
                .containsExactly(new AllocationService.Allocation(2, 2, 5),
                        new AllocationService.Allocation(3, 1, 5));
    }

    @Test
    void retainsBetterPrimaryPartialPlanIfExpandedGreedyIsWorse() {
        var demands = List.of(new Demand(1, 5), new Demand(2, 4), new Demand(3, 5));
        var candidates = List.of(candidate(1, 1, 1, 4, 1, DAY, 6, 5),
                candidate(2, 2, 1, 5, 1, DAY, 6, 5),
                candidate(3, 3, 1, 4, 1, DAY, 6, 5),
                candidate(4, 1, 2, 2, 2, DAY, 6, 10),
                candidate(5, 2, 2, 2, 2, DAY, 6, 10),
                candidate(6, 3, 2, 1, 2, DAY, 6, 10),
                new Candidate(7, 1, 3, 3, 3, DAY, 1, false, BigDecimal.valueOf(15), 10),
                new Candidate(8, 3, 3, 2, 3, DAY, 1, false, BigDecimal.valueOf(15), 10));
        var plan = allocation.plan(demands, candidates, MORNING, DEADLINE);
        assertThat(plan.allocations().stream().mapToInt(AllocationService.Allocation::quantity).sum()).isEqualTo(11);
        assertThat(plan.allocations()).allMatch(entry -> entry.inventoryId() <= 6);
    }

    @Test
    void equalRatioUsesProductIdRegardlessOfInputOrder() {
        var demands = List.of(new Demand(2, 2), new Demand(1, 1));
        var candidates = List.of(candidate(2, 2, 1, 4, 1, DAY, 1, 5),
                candidate(1, 1, 1, 2, 1, DAY, 1, 5));
        var plan = allocation.plan(demands, candidates, MORNING, DEADLINE);
        assertThat(plan.allocations()).containsExactly(new AllocationService.Allocation(1, 1, 1));
        assertThat(allocation.plan(demands.reversed(), candidates.reversed(), MORNING, DEADLINE)).isEqualTo(plan);
    }

    @Test
    void nextDayOnlyShipmentBeatsFourPlusSixSplitForSameStock() {
        var candidates = List.of(candidate(1, 1, 1, 10, 1, DAY, 4, 15),
                candidate(1, 1, 1, 10, 2, DAY.plusDays(1), 10, 15));
        var plan = allocation.plan(List.of(new Demand(1, 10)), candidates, MORNING, DEADLINE.plusSeconds(86400));
        assertThat(plan.allocations()).containsExactly(new AllocationService.Allocation(1, 1, 10));
        assertThat(plan.expectedShipments()).isOne();
        assertThat(plan.distanceKm()).isEqualByComparingTo("15");
    }

    @Test
    void implicitDeadlineComparesFullPlansAndExplicitDeadlineStaysFixed() {
        var candidates = List.of(candidate(1, 1, 1, 10, 1, DAY, 10, 40),
                candidate(2, 1, 2, 10, 2, DAY.plusDays(1), 10, 15));
        var demands = List.of(new Demand(1, 10));
        var implicit = allocation.choose(demands, candidates, MORNING, null);
        assertThat(implicit.deadline()).isEqualTo(DEADLINE.plusSeconds(86400));
        assertThat(implicit.allocations()).containsExactly(new AllocationService.Allocation(2, 1, 10));
        var explicit = allocation.choose(demands, candidates, MORNING, DEADLINE);
        assertThat(explicit.deadline()).isEqualTo(DEADLINE);
        assertThat(explicit.allocations()).containsExactly(new AllocationService.Allocation(1, 1, 10));
    }

    @Test
    void equalCostAndFulfillmentPreferEarlierDeadline() {
        var candidates = List.of(candidate(1, 1, 1, 10, 1, DAY, 10, 15),
                candidate(2, 1, 2, 10, 2, DAY.plusDays(1), 10, 15));
        var plan = allocation.choose(List.of(new Demand(1, 10)), candidates, MORNING, null);
        assertThat(plan.deadline()).isEqualTo(DEADLINE);
        assertThat(plan.allocations()).containsExactly(new AllocationService.Allocation(1, 1, 10));
    }

    private Candidate candidate(long inventoryId, long productId, long warehouseId, int available,
            long capacityId, LocalDate date, int capacity, int distance) {
        return new Candidate(inventoryId, productId, warehouseId, available, capacityId, date, capacity,
                true, BigDecimal.valueOf(distance), 10);
    }

    private Candidate candidate(long inventoryId, long productId, long warehouseId, int distance, boolean primary) {
        return new Candidate(inventoryId, productId, warehouseId, 10, warehouseId, DAY, 10,
                primary, BigDecimal.valueOf(distance), 10);
    }
}
