package com.warehouse.inventory;

import java.time.Clock;

import com.warehouse.common.ApiException;
import com.warehouse.idempotency.IdempotencyService;
import com.warehouse.idempotency.IdempotencyService.StoredResponse;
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
    private final ObjectMapper json;

    ReceiptTransaction(Clock clock, IdempotencyService idempotency, ReceiptRepository receipts, ObjectMapper json) {
        this.clock = clock;
        this.idempotency = idempotency;
        this.receipts = receipts;
        this.json = json;
    }

    record Result(long incomingStockId, String status, int expectedQuantity, int receivedQuantity,
            int transferredQuantity, long inventoryId) {}

    @Transactional(isolation = Isolation.READ_COMMITTED, rollbackFor = Exception.class)
    public StoredResponse receive(String operator, long incomingId, String key, String hash, int receivedQuantity) {
        String actor = "OPERATOR:" + operator;
        var replay = idempotency.claim(actor, OPERATION, key, hash, clock.instant());
        if (replay.isPresent()) return replay.get();

        var incoming = receipts.lockIncoming(incomingId);
        if (!"SCHEDULED".equals(incoming.status()) && !"DELAYED".equals(incoming.status())) {
            throw new ApiException(HttpStatus.CONFLICT, "INVALID_STATE", "입고를 완료할 수 없는 상태입니다.");
        }
        long inventoryId = receipts.lockOrCreateInventory(incoming);
        var reservations = receipts.lockReservations(incoming);
        int reserved = incoming.reservedQuantity();
        if (reservations.stream().anyMatch(row -> !row.valid())
                || reservations.stream().mapToLong(ReceiptRepository.ActiveReservation::quantity).sum() != reserved) {
            throw new ApiException(HttpStatus.CONFLICT, "INVALID_STATE", "입고 건과 연결된 예약 정보를 확인해 주세요.");
        }
        if (receivedQuantity < reserved) {
            throw new ApiException(HttpStatus.CONFLICT, "INSUFFICIENT_RECEIPT", "검수 수량이 활성 예약량보다 적습니다.");
        }

        receipts.addInventory(inventoryId, receivedQuantity, reserved);
        receipts.transfer(incomingId, inventoryId, reservations.size());
        receipts.complete(incomingId, receivedQuantity, reserved);

        var result = new Result(incomingId, "RECEIVED", incoming.expectedQuantity(), receivedQuantity, reserved, inventoryId);
        var response = new StoredResponse(200, json.writeValueAsString(result), null);
        idempotency.complete(actor, OPERATION, key, response);
        return response;
    }
}
