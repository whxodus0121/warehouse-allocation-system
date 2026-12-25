package com.warehouse.order;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import com.warehouse.allocation.AllocationCandidateRepository;
import com.warehouse.allocation.AllocationService;
import com.warehouse.allocation.AllocationService.Candidate;
import com.warehouse.allocation.PaymentPlanner;
import com.warehouse.allocation.PaymentPlanner.Part;
import com.warehouse.common.ApiException;
import com.warehouse.idempotency.IdempotencyService;
import com.warehouse.idempotency.IdempotencyService.StoredResponse;
import com.warehouse.inventory.InventoryService;
import com.warehouse.inventory.StockSource;
import com.warehouse.order.PaymentRepository.Item;
import com.warehouse.reservation.PaymentReservationRepository;
import com.warehouse.reservation.PaymentReservationRepository.Hold;
import com.warehouse.reservation.Reservation;
import com.warehouse.reservation.ReservationRepository;
import com.warehouse.shipment.Shipment;
import com.warehouse.shipment.ShipmentRepository;
import com.warehouse.warehouse.WarehouseCapacityRepository;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

@Service
public class PaymentTransaction {

    private static final String OPERATION = "PAY_ORDER";

    private final Clock clock;
    private final IdempotencyService idempotency;
    private final PaymentRepository orders;
    private final AllocationCandidateRepository candidates;
    private final InventoryService inventory;
    private final WarehouseCapacityRepository capacities;
    private final PaymentReservationRepository reservations;
    private final ReservationRepository children;
    private final PaymentPlanner planner;
    private final MockPaymentProcessor processor;
    private final ShipmentRepository shipments;
    private final ObjectMapper json;

    public PaymentTransaction(Clock clock, IdempotencyService idempotency, PaymentRepository orders,
            AllocationCandidateRepository candidates, InventoryService inventory, WarehouseCapacityRepository capacities,
            PaymentReservationRepository reservations, ReservationRepository children, PaymentPlanner planner,
            MockPaymentProcessor processor, ShipmentRepository shipments, ObjectMapper json) {
        this.clock = clock;
        this.idempotency = idempotency;
        this.orders = orders;
        this.candidates = candidates;
        this.inventory = inventory;
        this.capacities = capacities;
        this.reservations = reservations;
        this.children = children;
        this.planner = planner;
        this.processor = processor;
        this.shipments = shipments;
        this.json = json;
    }

    record Result(long orderId, String status, BigDecimal amount, List<Long> shipmentIds) {}

    @Transactional(isolation = Isolation.READ_COMMITTED, rollbackFor = Exception.class)
    public StoredResponse pay(long customerId, long orderId, String key, String hash) {
        String actor = "CUSTOMER:" + customerId;
        var replay = idempotency.claim(actor, OPERATION, key, hash, clock.instant());
        if (replay.isPresent()) return replay.get();

        var order = orders.lockOwnedOrder(customerId, orderId);
        Instant now = orders.databaseTime();
        if ("EXPIRED".equals(order.status()) || ("PENDING".equals(order.status())
                && !isValidAt(now, order.expiresAt().toInstant()))) {
            throw new ApiException(HttpStatus.CONFLICT, "ORDER_EXPIRED", "주문 결제 기한이 지났습니다.");
        }
        if (!"PENDING".equals(order.status())) {
            throw new ApiException(HttpStatus.CONFLICT, "INVALID_STATE", "결제 가능한 주문 상태가 아닙니다.");
        }

        var items = orders.lockItems(orderId);
        var products = items.stream().filter(i -> i.quantity() > 0).map(Item::productId).toList();
        if (products.isEmpty()) throw insufficient();
        Instant deadline = order.deliveryDeadline().toInstant();
        var incomingIds = new TreeSet<>(candidates.findIncomingIds(order.regionCode(), products,
                deadline.atZone(AllocationService.BUSINESS_ZONE).toLocalDate()));
        incomingIds.addAll(reservations.incomingIds(orderId));
        Set<StockSource> locked = new HashSet<>();
        inventory.lockIncoming(List.copyOf(incomingIds)).forEach(id -> locked.add(new StockSource(null, id)));
        // Receipt can migrate an existing hold while we wait. Resolve physical IDs only after that wait.
        var ids = new TreeSet<>(candidates.findInventoryIds(order.regionCode(), products));
        ids.addAll(reservations.inventoryIds(orderId));
        inventory.lockCandidates(List.copyOf(ids)).forEach(id -> locked.add(new StockSource(id, null)));
        var routes = lockRoutes(order.regionCode(), products, now, deadline, locked);
        var holds = reservations.lockActive(orderId);
        validate(items, holds, locked);
        var parts = planner.plan(holds, routes, now, deadline);
        inventory.verifyIncoming(Stream.concat(holds.stream().map(Hold::source),
                parts.stream().map(part -> part.route().source())));
        var groups = parts.stream().collect(Collectors.groupingBy(p -> p.route().capacityId(),
                TreeMap::new, Collectors.toList()));
        for (var group : groups.entrySet()) {
            int quantity = group.getValue().stream().mapToInt(Part::quantity).reduce(0, Math::addExact);
            if (capacities.increaseAllocatedCapacity(group.getKey(), quantity) != 1) throw PaymentPlanner.unavailable();
        }
        transferStock(parts);

        var amount = items.stream().map(i -> i.unitPrice().multiply(BigDecimal.valueOf(i.quantity())))
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        if (!processor.approve(orderId, amount)) {
            throw new ApiException(HttpStatus.CONFLICT, "PAYMENT_FAILED", "모의 결제가 거절되었습니다.");
        }

        Map<Long, Long> shipmentIds = new TreeMap<>();
        for (var group : groups.entrySet()) {
            var route = group.getValue().getFirst().route();
            var shipment = shipments.save(new Shipment(orderId, route.warehouseId(), route.capacityDate(),
                    null, null, null, Shipment.Status.READY));
            shipmentIds.put(group.getKey(), shipment.getId());
        }
        confirmReservations(parts, shipmentIds, now);
        orders.confirm(orderId);
        var result = new Result(orderId, "CONFIRMED", amount, List.copyOf(shipmentIds.values()));
        var response = new StoredResponse(200, json.writeValueAsString(result), null);
        idempotency.complete(actor, OPERATION, key, response);
        return response;
    }

    static boolean isValidAt(Instant now, Instant expiresAt) {
        return now.isBefore(expiresAt);
    }

    private List<Candidate> lockRoutes(String region, List<Long> products, Instant now, Instant deadline,
            Set<StockSource> locked) {
        var start = now.atZone(AllocationService.BUSINESS_ZONE).toLocalDate();
        var end = deadline.atZone(AllocationService.BUSINESS_ZONE).toLocalDate();
        var ids = candidates.find(region, products, start, end).stream()
                .map(Candidate::capacityId).distinct().sorted().toList();
        var capacityIds = new HashSet<>(capacities.lockByIds(ids));
        // A concurrent payment may have consumed capacity while we waited.
        var fresh = candidates.find(region, products, start, end);
        if (fresh.stream().anyMatch(c -> !locked.contains(c.source()) || !capacityIds.contains(c.capacityId()))) {
            throw ApiException.temporary();
        }
        return fresh;
    }

    private void validate(List<Item> items, List<Hold> holds, Set<StockSource> locked) {
        Map<Long, Long> byItem = new HashMap<>();
        Map<StockSource, Long> byStock = new HashMap<>();
        for (var hold : holds) {
            if (!hold.valid()) throw insufficient();
            if (!locked.contains(hold.source())) throw ApiException.temporary();
            byItem.merge(hold.orderItemId(), (long) hold.quantity(), Long::sum);
            if (byStock.merge(hold.source(), (long) hold.quantity(), Long::sum) > hold.reservedQuantity()) {
                throw insufficient();
            }
        }
        for (var item : items) {
            if (byItem.getOrDefault(item.id(), 0L) != item.quantity()) throw insufficient();
        }
    }

    private ApiException insufficient() {
        return new ApiException(HttpStatus.CONFLICT, "INSUFFICIENT_RESERVATION",
                "주문 수량 전체에 유효한 예약이 필요합니다.");
    }

    private void transferStock(List<Part> parts) {
        for (var part : parts) {
            if (part.moved() && !inventory.reserve(part.route().source(), part.quantity())) {
                throw PaymentPlanner.unavailable();
            }
        }
        for (var part : parts) {
            if (part.moved() && !inventory.release(part.hold().source(), part.quantity())) throw insufficient();
        }
    }

    private void confirmReservations(List<Part> parts, Map<Long, Long> shipmentIds, Instant now) {
        var byHold = parts.stream().collect(Collectors.groupingBy(p -> p.hold().id(), TreeMap::new, Collectors.toList()));
        for (var group : byHold.values()) {
            var first = group.getFirst();
            var hold = first.hold();
            if (group.size() == 1 && !first.moved()) {
                reservations.transition(hold, Reservation.Status.CONFIRMED, shipmentIds.get(first.route().capacityId()));
                continue;
            }
            reservations.transition(hold, group.size() > 1 ? Reservation.Status.SUPERSEDED
                    : Reservation.Status.REALLOCATED, null);
            for (var part : group) {
                children.save(new Reservation(hold.orderItemId(), part.route().inventoryId(), part.route().incomingStockId(),
                        shipmentIds.get(part.route().capacityId()), part.quantity(), Reservation.Status.CONFIRMED,
                        now, hold.priorityAt().toInstant()));
            }
        }
    }
}
