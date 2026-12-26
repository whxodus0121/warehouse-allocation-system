package com.warehouse.order;

import java.math.BigDecimal;
import java.time.Clock;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.stream.Collectors;

import com.warehouse.common.ApiException;
import com.warehouse.idempotency.IdempotencyService;
import com.warehouse.idempotency.IdempotencyService.StoredResponse;
import com.warehouse.inventory.InventoryService;
import com.warehouse.order.CancellationRepository.Row;
import com.warehouse.order.PaymentRepository.Item;
import com.warehouse.warehouse.WarehouseCapacityRepository;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

@Service
class CancellationTransaction {

    private final PaymentRepository orders;
    private final CancellationRepository cancellations;
    private final InventoryService inventory;
    private final WarehouseCapacityRepository capacities;
    private final OrderProgress progress;
    private final IdempotencyService idempotency;
    private final Clock clock;
    private final ObjectMapper json;

    CancellationTransaction(PaymentRepository orders, CancellationRepository cancellations,
            InventoryService inventory, WarehouseCapacityRepository capacities, OrderProgress progress,
            IdempotencyService idempotency, Clock clock, ObjectMapper json) {
        this.orders = orders;
        this.cancellations = cancellations;
        this.inventory = inventory;
        this.capacities = capacities;
        this.progress = progress;
        this.idempotency = idempotency;
        this.clock = clock;
        this.json = json;
    }

    record Result(long orderId, String status, BigDecimal cancelledAmount, BigDecimal refundAmount) {}

    @Transactional(isolation = Isolation.READ_COMMITTED, rollbackFor = Exception.class)
    public StoredResponse cancel(long customerId, long orderId, String key, String hash, Map<Long, Integer> quantities) {
        String actor = "CUSTOMER:" + customerId;
        var replay = idempotency.claim(actor, "CANCEL_ORDER", key, hash, clock.instant());
        if (replay.isPresent()) return replay.get();

        var order = orders.lockOwnedOrder(customerId, orderId);
        boolean pending = "PENDING".equals(order.status());
        if ("EXPIRED".equals(order.status()) || (pending && !orders.databaseTime().isBefore(order.expiresAt().toInstant()))) {
            throw new ApiException(HttpStatus.CONFLICT, "ORDER_EXPIRED", "이미 만료된 주문입니다.");
        }
        if ("DELIVERED".equals(order.status())) throw shipped();
        if (!pending && !"CONFIRMED".equals(order.status()) && !"SHIPPING".equals(order.status())) {
            throw CancellationRepository.invalid();
        }

        var items = orders.lockItems(orderId).stream().filter(i -> quantities.containsKey(i.id())).toList();
        if (items.size() != quantities.size()) throw ApiException.notFound();
        var rows = cancellations.find(quantities.keySet(), false);
        var changes = plan(items, quantities, rows, pending);
        if (!changes.isEmpty()) release(orderId, quantities, rows, changes);
        quantities.forEach(cancellations::cancelItem);
        var amount = items.stream().map(i -> i.unitPrice().multiply(BigDecimal.valueOf(quantities.get(i.id()))))
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        var result = new Result(orderId, progress.refresh(orderId), amount, pending ? BigDecimal.ZERO : amount);
        var response = new StoredResponse(200, json.writeValueAsString(result), null);
        idempotency.complete(actor, "CANCEL_ORDER", key, response);
        return response;
    }

    private Map<Long, Integer> plan(List<Item> items, Map<Long, Integer> quantities, List<Row> rows, boolean pending) {
        var byItem = rows.stream().collect(Collectors.groupingBy(Row::orderItemId));
        var changes = new TreeMap<Long, Integer>();
        for (var item : items) {
            int requested = quantities.get(item.id());
            if (requested > item.quantity()) {
                throw new ApiException(HttpStatus.CONFLICT, "CANCEL_QUANTITY_EXCEEDED", "남은 주문 수량을 초과했습니다.");
            }
            var rights = byItem.getOrDefault(item.id(), List.of());
            for (var row : rights) {
                if (!row.valid() || (!row.shortfall() && pending != "HELD".equals(row.status()))) {
                    throw CancellationRepository.invalid();
                }
            }
            long missing = item.quantity() - rights.stream().mapToLong(Row::quantity).sum();
            if (missing < 0 || (!pending && missing > 0)) throw CancellationRepository.invalid();
            int left = Math.max(0, requested - (int) missing);
            for (var row : rights.stream().filter(r -> !"SHIPPED".equals(r.status()))
                    .sorted(Comparator.comparing(Row::shortfall).reversed().thenComparingLong(Row::id)).toList()) {
                if (left == 0) break;
                int quantity = Math.min(left, row.quantity());
                changes.put(row.id(), quantity);
                left -= quantity;
            }
            if (left > 0) throw shipped();
        }
        return changes;
    }

    private void release(long orderId, Map<Long, Integer> quantities, List<Row> initial, Map<Long, Integer> changes) {
        var lots = initial.stream().filter(r -> changes.containsKey(r.id())).map(Row::incomingStockId)
                .filter(Objects::nonNull).distinct().sorted().toList();
        if (!inventory.lockIncoming(lots).equals(lots)) throw ApiException.temporary();
        // A normal receipt may change the source, but never the reservation ID or quantity.
        var current = lots.isEmpty() ? initial : cancellations.find(quantities.keySet(), false);
        var targets = current.stream().filter(r -> changes.containsKey(r.id())).toList();
        if (targets.size() != changes.size() || targets.stream().anyMatch(r -> !r.valid()
                || (r.incomingStockId() != null && !lots.contains(r.incomingStockId())))) {
            throw ApiException.temporary();
        }
        var stock = targets.stream().map(r -> r.shortfall() ? r.originId() : r.inventoryId())
                .filter(Objects::nonNull).distinct().sorted().toList();
        if (!inventory.lockCandidates(stock).equals(stock)) throw ApiException.temporary();
        var capacity = targets.stream().map(Row::capacityId).filter(Objects::nonNull).distinct().sorted().toList();
        if (!capacities.lockByIds(capacity).equals(capacity)) throw ApiException.temporary();
        if (!targets.equals(cancellations.find(changes.keySet(), true))) throw ApiException.temporary();
        var shipments = targets.stream().map(Row::shipmentId).filter(Objects::nonNull).distinct().sorted().toList();
        cancellations.lockShipments(shipments, orderId);
        cancellations.lockJobs(targets.stream().filter(Row::shortfall).map(Row::id).toList());

        inventory.verifyIncoming(targets.stream().map(Row::source));
        var returned = new TreeMap<Long, Integer>();
        for (var row : targets) {
            int quantity = changes.get(row.id());
            cancellations.cancel(row, quantity);
            if (!row.shortfall() && !inventory.release(row.source(), quantity)) throw CancellationRepository.invalid();
            if (row.capacityId() != null) returned.merge(row.capacityId(), quantity, Math::addExact);
        }
        returned.forEach(cancellations::releaseCapacity);
        cancellations.cancelEmptyShipments(shipments);
    }

    private ApiException shipped() {
        return new ApiException(HttpStatus.CONFLICT, "ALREADY_SHIPPED", "출고된 수량은 즉시 취소할 수 없습니다.");
    }
}
