package com.warehouse.inventory;

import java.time.Clock;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

import com.warehouse.common.ApiException;
import com.warehouse.idempotency.IdempotencyService;
import com.warehouse.idempotency.IdempotencyService.StoredResponse;
import com.warehouse.inventory.ReceiptRepository.ActiveReservation;
import com.warehouse.inventory.ReceiptRepository.Incoming;
import com.warehouse.inventory.ShortReceiptRepository.Order;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

@Service
class ReceiptTransaction {

    private static final String OPERATION = "RECEIVE_INCOMING_STOCK";

    private final Clock clock;
    private final IdempotencyService idempotency;
    private final ReceiptRepository receipts;
    private final ShortReceiptRepository shortages;
    private final ObjectMapper json;

    ReceiptTransaction(Clock clock, IdempotencyService idempotency, ReceiptRepository receipts,
            ShortReceiptRepository shortages, ObjectMapper json) {
        this.clock = clock;
        this.idempotency = idempotency;
        this.receipts = receipts;
        this.shortages = shortages;
        this.json = json;
    }

    record Result(long incomingStockId, String status, int expectedQuantity, int receivedQuantity,
            int transferredQuantity, long inventoryId) {}

    @Transactional(isolation = Isolation.READ_COMMITTED, rollbackFor = Exception.class)
    public StoredResponse receive(String operator, long incomingId, String key, String hash, int receivedQuantity) {
        String actor = "OPERATOR:" + operator;
        var replay = idempotency.claim(actor, OPERATION, key, hash, clock.instant());
        if (replay.isPresent()) return replay.get();

        boolean shortage = receipts.expectsShortage(incomingId, receivedQuantity);
        Map<Long, Order> orders = shortage ? shortages.lockOrdersByItem(incomingId) : Map.of();
        var incoming = receipts.lockIncoming(incomingId);
        if (!"SCHEDULED".equals(incoming.status()) && !"DELAYED".equals(incoming.status())) {
            throw new ApiException(HttpStatus.CONFLICT, "INVALID_STATE", "입고를 완료할 수 없는 상태입니다.");
        }
        int reserved = incoming.reservedQuantity();
        if (shortage != (receivedQuantity < reserved)) throw ApiException.temporary();
        long inventoryId = receipts.lockOrCreateInventory(incoming);
        Set<Long> capacities = shortage ? shortages.lockCapacities(incoming) : Set.of();
        var reservations = receipts.lockReservations(incoming);
        if (reservations.stream().anyMatch(row -> !row.valid())
                || reservations.stream().mapToLong(ActiveReservation::quantity).sum() != reserved) {
            throw new ApiException(HttpStatus.CONFLICT, "INVALID_STATE", "입고 건과 연결된 예약 정보를 확인해 주세요.");
        }
        int transferred = Math.min(receivedQuantity, reserved);
        if (shortage) {
            distribute(incoming, inventoryId, receivedQuantity, orders, capacities, reservations);
        } else {
            receipts.addInventory(inventoryId, receivedQuantity, reserved);
            receipts.transfer(incomingId, inventoryId, reservations.size());
        }
        receipts.complete(incomingId, receivedQuantity, reserved);

        var result = new Result(incomingId, "RECEIVED", incoming.expectedQuantity(), receivedQuantity, transferred, inventoryId);
        var response = new StoredResponse(200, json.writeValueAsString(result), null);
        idempotency.complete(actor, OPERATION, key, response);
        return response;
    }

    private void distribute(Incoming incoming, long inventoryId, int received, Map<Long, Order> orders,
            Set<Long> capacities, List<ActiveReservation> reservations) {
        var shipmentIds = reservations.stream().map(ActiveReservation::shipmentId)
                .filter(Objects::nonNull).distinct().toList();
        var shipments = shortages.lockShipments(shipmentIds, incoming.warehouseId());
        var now = shortages.databaseTime();
        var expired = new TreeSet<Long>();
        for (var row : reservations) {
            var order = orders.get(row.orderItemId());
            if (order == null) throw ApiException.temporary();
            if ("HELD".equals(row.status())) {
                if (!"PENDING".equals(order.status())) throw ShortReceiptRepository.invalid();
                if (!now.isBefore(order.expiresAt())) expired.add(order.id());
            } else {
                if (row.shipmentId() == null) throw ShortReceiptRepository.invalid();
                var shipment = shipments.get(row.shipmentId());
                boolean paid = "CONFIRMED".equals(order.status()) || "SHIPPING".equals(order.status());
                if (!paid || shipment == null || shipment.orderId() != order.id()
                        || shipment.capacityId() == null) throw ShortReceiptRepository.invalid();
                if (!capacities.contains(shipment.capacityId())) throw ApiException.temporary();
            }
        }
        if (!expired.isEmpty()) throw new ExpiredOrders(List.copyOf(expired));

        // Acquisition order is by row ID. Allocation order is a separate business decision.
        var ranked = reservations.stream().sorted(Comparator
                .comparing((ActiveReservation row) -> !"CONFIRMED".equals(row.status()))
                .thenComparing(ActiveReservation::priorityAt).thenComparingLong(ActiveReservation::id)).toList();
        receipts.addInventory(inventoryId, received, received);
        int remaining = received;
        int jobs = 0;
        Map<Long, Integer> released = new TreeMap<>();
        for (var row : ranked) {
            int assigned = Math.min(remaining, row.quantity());
            remaining -= assigned;
            if (assigned == row.quantity()) {
                shortages.transfer(row, inventoryId);
            } else {
                shortages.recordShortfall(row, incoming.id(), inventoryId, assigned);
                jobs++;
                if (row.shipmentId() != null) {
                    long capacityId = shipments.get(row.shipmentId()).capacityId();
                    released.merge(capacityId, row.quantity() - assigned, Math::addExact);
                }
            }
        }
        released.forEach(shortages::releaseCapacity);
        shortages.cancelEmptyShipments(shipmentIds);
        shortages.enqueue(incoming.id(), jobs);
    }

    static final class ExpiredOrders extends RuntimeException {
        final List<Long> ids;

        ExpiredOrders(List<Long> ids) {
            this.ids = ids;
        }
    }
}
