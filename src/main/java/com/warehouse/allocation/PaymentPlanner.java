package com.warehouse.allocation;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import com.warehouse.allocation.AllocationService.Allocation;
import com.warehouse.allocation.AllocationService.Candidate;
import com.warehouse.allocation.AllocationService.Demand;
import com.warehouse.allocation.AllocationService.Plan;
import com.warehouse.common.ApiException;
import com.warehouse.inventory.StockSource;
import com.warehouse.reservation.PaymentReservationRepository.Hold;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

@Service
public class PaymentPlanner {

    private final AllocationService allocation;

    public PaymentPlanner(AllocationService allocation) {
        this.allocation = allocation;
    }

    public record Part(Hold hold, Candidate route, int quantity) {
        public boolean moved() { return !route.source().equals(hold.source()); }
    }

    public List<Part> plan(List<Hold> holds, List<Candidate> candidates, Instant now, Instant deadline) {
        return plan(holds, candidates, now, deadline, Set.of());
    }

    public List<Part> plan(List<Hold> holds, List<Candidate> candidates, Instant now, Instant deadline,
            Set<Long> readyCapacityIds) {
        var routes = candidates.stream().filter(c -> c.availableCapacity() > 0
                        && AllocationService.meetsDeadline(c, now, deadline))
                .sorted(Comparator.comparing(Candidate::capacityDate).thenComparingLong(Candidate::warehouseId).thenComparing(AllocationService.sourceOrder()))
                .toList();
        Map<Long, Integer> capacity = new HashMap<>();
        Map<StockSource, Integer> stock = new HashMap<>();
        for (var route : routes) {
            capacity.put(route.capacityId(), route.availableCapacity());
            stock.put(route.source(), route.availableQuantity());
        }

        // All original holds have first claim on capacity. Their stock is already reserved.
        var byInventory = routes.stream().collect(Collectors.groupingBy(Candidate::source));
        Map<Long, Long> originalTotals = new HashMap<>();
        for (var hold : holds) {
            var dates = byInventory.get(hold.source());
            if (dates != null) originalTotals.merge(dates.getFirst().warehouseId(), (long) hold.quantity(), Long::sum);
        }
        List<Part> parts = new ArrayList<>();
        Map<Hold, Integer> missing = new HashMap<>();
        for (var hold : holds) {
            var dates = byInventory.getOrDefault(hold.source(), List.of());
            if (!dates.isEmpty()) {
                long total = originalTotals.get(dates.getFirst().warehouseId());
                var single = dates.stream().filter(c -> c.availableCapacity() >= total).findFirst();
                if (single.isPresent()) dates = List.of(single.get());
            }
            var retained = fill(hold, hold.quantity(), dates, capacity, stock);
            parts.addAll(retained);
            int shortfall = hold.quantity() - retained.stream().mapToInt(Part::quantity).sum();
            if (shortfall > 0) missing.put(hold, shortfall);
        }

        if (missing.isEmpty()) return parts;
        // Keep scarce products from losing shared capacity to more flexible shortfalls.
        var options = routes.stream().filter(c -> stock.get(c.source()) > 0 && capacity.get(c.capacityId()) > 0)
                .collect(Collectors.groupingBy(Candidate::productId));
        Map<Long, Long> centers = new HashMap<>();
        options.forEach((product, choices) -> centers.put(product,
                choices.stream().map(Candidate::warehouseId).distinct().count()));
        var pending = new ArrayList<>(missing.keySet());
        pending.sort(Comparator.comparingLong((Hold hold) -> centers.getOrDefault(hold.productId(), 0L))
                .thenComparingLong(Hold::id));

        for (var hold : pending) {
            var available = options.getOrDefault(hold.productId(), List.of()).stream()
                    .filter(c -> !c.source().equals(hold.source()) && stock.get(c.source()) > 0
                            && capacity.get(c.capacityId()) > 0).toList();
            var replacement = bestReplacement(hold, missing.get(hold), available, capacity, stock, parts, deadline,
                    readyCapacityIds);
            if (replacement.isEmpty()) throw unavailable();
            for (var part : replacement) consume(part, capacity, stock);
            parts.addAll(replacement);
        }
        return parts;
    }

    private List<Part> bestReplacement(Hold hold, int needed, List<Candidate> available,
            Map<Long, Integer> capacity, Map<StockSource, Integer> stock, List<Part> assigned, Instant deadline,
            Set<Long> readyCapacityIds) {
        var demands = List.of(new Demand(hold.productId(), needed));
        Map<Long, BigDecimal> existing = new HashMap<>();
        // READY departures are already paid for. Their distance is constant across recovery alternatives.
        readyCapacityIds.forEach(id -> existing.put(id, BigDecimal.ZERO));
        for (var part : assigned) existing.put(part.route().capacityId(), part.route().distanceKm());
        var preference = Comparator.comparing(Candidate::primaryRegion).reversed()
                .thenComparing(c -> !existing.containsKey(c.capacityId()))
                .thenComparing(Candidate::distanceKm).thenComparing(Candidate::capacityDate)
                .thenComparingLong(Candidate::warehouseId).thenComparing(AllocationService.sourceOrder());

        // First require a complete primary plan. Expand to registered alternatives only if necessary.
        for (boolean primaryOnly : List.of(true, false)) {
            var routes = available.stream().filter(c -> !primaryOnly || c.primaryRegion()).sorted(preference).toList();
            Plan best = null;
            List<Part> chosen = List.of();
            // Try each departure first, both alone with its other dates and with all eligible centers.
            for (var first : routes) {
                for (boolean single : List.of(true, false)) {
                    var trial = new ArrayList<Candidate>();
                    trial.add(first);
                    for (var route : routes) {
                        if (route == first) continue;
                        if (!single || route.warehouseId() == first.warehouseId()) trial.add(route);
                    }
                    var parts = fill(hold, needed, trial, new HashMap<>(capacity), new HashMap<>(stock));
                    if (parts.stream().mapToInt(Part::quantity).sum() != needed) continue;
                    var distances = new HashMap<>(existing);
                    for (var part : parts) distances.putIfAbsent(part.route().capacityId(), part.route().distanceKm());
                    var transfers = parts.stream().map(p -> new Allocation(p.route().source(),
                            hold.productId(), p.quantity())).toList();
                    var score = new Plan(deadline, transfers, distances.size(),
                            distances.values().stream().reduce(BigDecimal.ZERO, BigDecimal::add));
                    if (best == null || allocation.better(score, best, demands)) {
                        best = score;
                        chosen = parts;
                    }
                }
            }
            if (best != null) return chosen;
        }
        return List.of();
    }

    private List<Part> fill(Hold hold, int needed, List<Candidate> routes,
            Map<Long, Integer> capacity, Map<StockSource, Integer> stock) {
        List<Part> parts = new ArrayList<>();
        for (var route : routes) {
            int quantity = Math.min(needed, capacity.get(route.capacityId()));
            if (!route.source().equals(hold.source())) {
                quantity = Math.min(quantity, stock.get(route.source()));
            }
            if (quantity <= 0) continue;
            var part = new Part(hold, route, quantity);
            consume(part, capacity, stock);
            parts.add(part);
            needed -= quantity;
            if (needed == 0) break;
        }
        return parts;
    }

    private void consume(Part part, Map<Long, Integer> capacity, Map<StockSource, Integer> stock) {
        capacity.compute(part.route().capacityId(), (id, left) -> left - part.quantity());
        if (part.moved()) stock.compute(part.route().source(), (id, left) -> left - part.quantity());
    }

    public static ApiException unavailable() {
        return new ApiException(HttpStatus.CONFLICT, "CAPACITY_UNAVAILABLE",
                "현재 배송 기한에 전량 출고할 수 없습니다. 예약 만료 전에 다시 확인해 주세요.");
    }
}
