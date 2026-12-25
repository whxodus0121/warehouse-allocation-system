package com.warehouse.allocation;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Collectors;

import com.warehouse.inventory.StockSource;
import org.springframework.stereotype.Service;

@Service
public class AllocationService {

    public static final ZoneId BUSINESS_ZONE = ZoneId.of("Asia/Seoul");

    public record Demand(long productId, int quantity) {}
    public record Candidate(Long inventoryId, long productId, long warehouseId, int availableQuantity,
            long capacityId, LocalDate capacityDate, int availableCapacity, boolean primaryRegion,
            BigDecimal distanceKm, int estimatedMinutes, Long incomingStockId, OffsetDateTime expectedArrivalAt) {

        public Candidate(long inventoryId, long productId, long warehouseId, int availableQuantity,
                long capacityId, LocalDate capacityDate, int availableCapacity, boolean primaryRegion,
                BigDecimal distanceKm, int estimatedMinutes) {
            this(inventoryId, productId, warehouseId, availableQuantity, capacityId, capacityDate,
                    availableCapacity, primaryRegion, distanceKm, estimatedMinutes, null, null);
        }

        public StockSource source() {
            return new StockSource(inventoryId, incomingStockId);
        }
    }

    public record Allocation(StockSource source, long productId, int quantity) {
        public Allocation(long inventoryId, long productId, int quantity) {
            this(new StockSource(inventoryId, null), productId, quantity);
        }

        public Long inventoryId() { return source.inventoryId(); }
    }
    public record Plan(Instant deadline, List<Allocation> allocations, int expectedShipments, BigDecimal distanceKm) {}

    private record Priority(long productId, int quantity, int centers, long availableStock) {}

    public List<Instant> defaultDeadlines(Instant now) {
        LocalDate day = now.atZone(BUSINESS_ZONE).toLocalDate();
        return List.of(deadline(day), deadline(day.plusDays(1))).stream().filter(value -> value.isAfter(now)).toList();
    }

    private Instant deadline(LocalDate day) {
        return day.atTime(20, 0).atZone(BUSINESS_ZONE).toInstant();
    }

    public Plan choose(List<Demand> demands, List<Candidate> candidates, Instant now, Instant selected) {
        if (selected != null) {
            return plan(demands, candidates, now, selected);
        }
        Plan best = null;
        for (Instant deadline : defaultDeadlines(now)) {
            Plan current = plan(demands, candidates, now, deadline);
            if (best == null || better(current, best, demands)) {
                best = current;
            }
        }
        return best;
    }

    public Plan plan(List<Demand> demands, List<Candidate> candidates, Instant now, Instant deadline) {
        var eligible = candidates.stream().filter(candidate -> canShip(candidate, now, deadline))
                .sorted(Comparator.comparing(Candidate::capacityDate)
                        .thenComparing(Candidate::distanceKm).thenComparingInt(Candidate::estimatedMinutes)
                        .thenComparingLong(Candidate::warehouseId).thenComparing(sourceOrder()))
                .toList();
        var primary = eligible.stream().filter(Candidate::primaryRegion).toList();
        Plan bestPrimary = bestAcrossDates(demands, primary, deadline);
        if (total(bestPrimary) == demands.stream().mapToLong(Demand::quantity).sum()) return bestPrimary;
        Plan expanded = bestAcrossDates(demands, eligible, deadline);
        return better(expanded, bestPrimary, demands) ? expanded : bestPrimary;
    }

    private Plan bestAcrossDates(List<Demand> demands, List<Candidate> eligible, Instant deadline) {
        Plan best = bestOfSingleAndGreedy(demands, eligible, deadline);
        // Compare a last-day-only plan with the usual date-ordered plan to avoid an unnecessary split.
        LocalDate deadlineDay = deadline.atZone(BUSINESS_ZONE).toLocalDate();
        var lastDay = eligible.stream().filter(candidate -> candidate.capacityDate().equals(deadlineDay)).toList();
        if (!lastDay.isEmpty() && lastDay.size() < eligible.size()) {
            Plan batched = bestOfSingleAndGreedy(demands, lastDay, deadline);
            if (better(batched, best, demands)) best = batched;
        }
        return best;
    }

    private Plan bestOfSingleAndGreedy(List<Demand> demands, List<Candidate> eligible, Instant deadline) {
        Plan best = greedy(demands, eligible, deadline);
        // The basic comparison implements the existing 20 km/shipment policy without advanced weights.
        var warehouses = eligible.stream().map(Candidate::warehouseId).distinct().sorted().toList();
        for (long warehouse : warehouses) {
            Plan single = greedy(demands, eligible.stream()
                    .filter(candidate -> candidate.warehouseId() == warehouse).toList(), deadline);
            if (better(single, best, demands)) best = single;
        }
        return best;
    }

    boolean better(Plan candidate, Plan current, List<Demand> demands) {
        int quantity = Long.compare(total(candidate), total(current));
        if (quantity != 0) return quantity > 0;
        int complete = Long.compare(completeItems(candidate, demands), completeItems(current, demands));
        if (complete != 0) return complete > 0;
        int score = baseCost(candidate).compareTo(baseCost(current));
        if (score != 0) return score < 0;
        if (candidate.expectedShipments() != current.expectedShipments()) {
            return candidate.expectedShipments() < current.expectedShipments();
        }
        int distance = candidate.distanceKm().compareTo(current.distanceKm());
        if (distance != 0) return distance < 0;
        return candidate.deadline().isBefore(current.deadline());
    }

    private BigDecimal baseCost(Plan plan) {
        return plan.distanceKm().add(BigDecimal.valueOf(20L * Math.max(0, plan.expectedShipments() - 1)));
    }

    private Plan greedy(List<Demand> demands, List<Candidate> eligible, Instant deadline) {
        Map<StockSource, Integer> stock = new HashMap<>();
        Map<Long, Integer> capacity = new HashMap<>();
        Map<Long, Integer> remaining = new TreeMap<>();
        Map<StockSource, Allocation> allocated = new TreeMap<>();
        Map<Long, BigDecimal> shipments = new HashMap<>();
        demands.forEach(demand -> remaining.put(demand.productId(), demand.quantity()));
        eligible.forEach(candidate -> {
            stock.put(candidate.source(), candidate.availableQuantity());
            capacity.put(candidate.capacityId(), candidate.availableCapacity());
        });

        var allByProduct = eligible.stream().collect(Collectors.groupingBy(Candidate::productId));
        // Finish the primary pass for every product before considering alternatives.
        for (boolean primary : List.of(true, false)) {
            var byProduct = eligible.stream().filter(candidate -> candidate.primaryRegion() == primary)
                    .collect(Collectors.groupingBy(Candidate::productId));
            var pending = new ArrayList<>(remaining.keySet());
            while (!pending.isEmpty()) {
                Priority next = null;
                for (long productId : pending) {
                    int quantity = remaining.get(productId);
                    if (quantity == 0) continue;
                    Priority phase = priority(productId, quantity, byProduct.getOrDefault(productId, List.of()),
                            stock, capacity);
                    if (phase.centers() == 0) continue;
                    // In an expanded plan, preserve primary capacity for products with no alternative.
                    Priority priority = primary
                            ? priority(productId, quantity, allByProduct.get(productId), stock, capacity) : phase;
                    if (next == null || comparePriority(priority, next) < 0) {
                        next = priority;
                    }
                }
                // Capacity and stock only decrease during a pass, so zero-candidate products cannot become available.
                if (next == null) break;
                long productId = next.productId();
                pending.remove(Long.valueOf(productId));
                for (Candidate candidate : byProduct.get(productId)) {
                    if (remaining.get(productId) == 0) break;
                    int quantity = Math.min(remaining.get(productId),
                            Math.min(stock.get(candidate.source()), capacity.get(candidate.capacityId())));
                    if (quantity <= 0) continue;
                    stock.compute(candidate.source(), (id, value) -> value - quantity);
                    capacity.compute(candidate.capacityId(), (id, value) -> value - quantity);
                    remaining.compute(productId, (id, value) -> value - quantity);
                    shipments.put(candidate.capacityId(), candidate.distanceKm());
                    allocated.merge(candidate.source(),
                            new Allocation(candidate.source(), candidate.productId(), quantity),
                            (left, right) -> new Allocation(left.source(), left.productId(), left.quantity() + right.quantity()));
                }
            }
        }
        return new Plan(deadline, List.copyOf(allocated.values()), shipments.size(),
                shipments.values().stream().reduce(BigDecimal.ZERO, BigDecimal::add));
    }

    private Priority priority(long productId, int quantity, List<Candidate> candidates,
            Map<StockSource, Integer> stock, Map<Long, Integer> capacity) {
        var warehouses = new HashSet<Long>();
        var inventories = new HashSet<StockSource>();
        long availableStock = 0;
        for (Candidate candidate : candidates) {
            int available = stock.get(candidate.source());
            if (available <= 0 || capacity.get(candidate.capacityId()) <= 0) continue;
            warehouses.add(candidate.warehouseId());
            if (inventories.add(candidate.source())) availableStock += available;
        }
        return new Priority(productId, quantity, warehouses.size(), availableStock);
    }

    private int comparePriority(Priority left, Priority right) {
        int centers = Integer.compare(left.centers(), right.centers());
        if (centers != 0) return centers;
        // Compare demand / stock descending with exact cross-products. Only positive-stock priorities reach this method.
        int ratio = BigInteger.valueOf(right.quantity()).multiply(BigInteger.valueOf(left.availableStock()))
                .compareTo(BigInteger.valueOf(left.quantity()).multiply(BigInteger.valueOf(right.availableStock())));
        if (ratio != 0) return ratio;
        return Long.compare(left.productId(), right.productId());
    }

    private boolean canShip(Candidate candidate, Instant now, Instant deadline) {
        if (candidate.availableQuantity() <= 0 || candidate.availableCapacity() <= 0) return false;
        return meetsDeadline(candidate, now, deadline);
    }

    static Comparator<Candidate> sourceOrder() {
        return Comparator.comparing(Candidate::expectedArrivalAt, Comparator.nullsFirst(Comparator.naturalOrder()))
                .thenComparing(Candidate::source);
    }

    static boolean meetsDeadline(Candidate candidate, Instant now, Instant deadline) {
        Instant ready;
        if (candidate.incomingStockId() != null) {
            var arrival = candidate.expectedArrivalAt();
            if (arrival == null || !arrival.toInstant().isAfter(now)) return false;
            // Inspection, picking/packing and the incoming-only buffer, once each.
            ready = arrival.toInstant().plus(90, ChronoUnit.MINUTES);
        } else {
            ready = now.plus(30, ChronoUnit.MINUTES);
        }
        Instant opening = candidate.capacityDate().atTime(LocalTime.of(9, 0)).atZone(BUSINESS_ZONE).toInstant();
        Instant closing = candidate.capacityDate().atTime(LocalTime.of(18, 0)).atZone(BUSINESS_ZONE).toInstant();
        Instant dispatch = ready.isAfter(opening) ? ready : opening;
        return !dispatch.isAfter(closing)
                && !dispatch.plus(candidate.estimatedMinutes() + 30L, ChronoUnit.MINUTES).isAfter(deadline);
    }

    private long total(Plan plan) {
        return plan.allocations().stream().mapToLong(Allocation::quantity).sum();
    }

    private long completeItems(Plan plan, List<Demand> demands) {
        Map<Long, Long> totals = new HashMap<>();
        plan.allocations().forEach(value -> totals.merge(value.productId(), (long) value.quantity(), Long::sum));
        return demands.stream().filter(demand -> totals.getOrDefault(demand.productId(), 0L) == demand.quantity()).count();
    }
}
