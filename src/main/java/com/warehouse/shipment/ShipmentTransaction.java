package com.warehouse.shipment;

import java.time.Clock;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.Map;
import java.util.TreeMap;

import com.warehouse.common.ApiException;
import com.warehouse.idempotency.IdempotencyService;
import com.warehouse.idempotency.IdempotencyService.StoredResponse;
import com.warehouse.inventory.InventoryService;
import com.warehouse.order.OrderProgress;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

@Service
class ShipmentTransaction {

    private final ShipmentOperations operations;
    private final InventoryService inventory;
    private final OrderProgress progress;
    private final IdempotencyService keys;
    private final Clock clock;
    private final ObjectMapper json;

    ShipmentTransaction(ShipmentOperations operations, InventoryService inventory, OrderProgress progress,
            IdempotencyService keys, Clock clock, ObjectMapper json) {
        this.operations = operations;
        this.inventory = inventory;
        this.progress = progress;
        this.keys = keys;
        this.clock = clock;
        this.json = json;
    }

    record Result(long shipmentId, long orderId, Shipment.Status status, String orderStatus) {}

    @Transactional(isolation = Isolation.READ_COMMITTED, rollbackFor = Exception.class)
    public StoredResponse update(String operator, long id, String key, String hash, Shipment.Status target) {
        boolean dispatch = target == Shipment.Status.SHIPPED;
        String operation = dispatch ? "DISPATCH_SHIPMENT" : "DELIVER_SHIPMENT";
        String actor = "OPERATOR:" + operator;
        var replay = keys.claim(actor, operation, key, hash, clock.instant());
        if (replay.isPresent()) return replay.get();

        var order = operations.lockOrder(id);
        if (!"SHIPPING".equals(order.status()) && !(dispatch && "CONFIRMED".equals(order.status()))) {
            throw ShipmentOperations.invalid();
        }
        operations.lockItems(order.id(), id);
        var shipment = operations.snapshot(id, false);
        if (shipment.orderId() != order.id()) throw ApiException.temporary();
        if (!(dispatch ? "READY" : "SHIPPED").equals(shipment.status())) throw ShipmentOperations.invalid();

        Map<Long, Integer> quantities = new TreeMap<>();
        if (dispatch) {
            // A normal receipt can migrate reservations while we wait for the lot.
            inventory.lockIncoming(operations.incomingIds(id));
            var ids = operations.inventoryIds(id);
            if (!inventory.lockCandidates(ids).equals(ids)) throw ApiException.temporary();
            ids.forEach(stock -> quantities.put(stock, 0));
            operations.checkCapacity(shipment);
        }
        var rows = operations.lockReservations(id);
        if (!shipment.equals(operations.snapshot(id, true))) throw ApiException.temporary();
        if (rows.isEmpty()) throw ShipmentOperations.invalid();
        for (var row : rows) {
            if (row.orderId() != order.id() || !(dispatch ? "CONFIRMED" : "SHIPPED").equals(row.status())) {
                throw ShipmentOperations.invalid();
            }
            if (row.inventoryId() == null) {
                throw new ApiException(HttpStatus.CONFLICT, "NOT_RECEIVED", "실물 입고가 완료되지 않은 배송입니다.");
            }
            if (!row.valid() || row.warehouseId() != shipment.warehouseId()) throw ShipmentOperations.invalid();
            if (dispatch) {
                if (!quantities.containsKey(row.inventoryId())) throw ApiException.temporary();
                quantities.merge(row.inventoryId(), row.quantity(), Math::addExact);
            }
        }
        if (dispatch) {
            var shippedAt = operations.databaseTime();
            requireDispatchDate(shipment.scheduledShippingDate(), shippedAt);
            quantities.forEach(operations::deduct);
            operations.shipReservations(id, rows.size());
            operations.dispatch(id, shippedAt);
        } else {
            operations.deliver(id);
        }
        String status = progress.refresh(order.id());
        var result = new Result(id, order.id(), target, status);
        var response = new StoredResponse(200, json.writeValueAsString(result), null);
        keys.complete(actor, operation, key, response);
        return response;
    }

    static void requireDispatchDate(LocalDate scheduled, OffsetDateTime shippedAt) {
        if (!scheduled.equals(shippedAt.atZoneSameInstant(ZoneId.of("Asia/Seoul")).toLocalDate())) {
            throw new ApiException(HttpStatus.CONFLICT, "DISPATCH_DATE_MISMATCH", "예정 출고일 당일에만 출고할 수 있습니다.");
        }
    }
}
