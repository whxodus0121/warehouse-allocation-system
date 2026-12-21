package com.warehouse.inventory;

import java.time.Instant;

public record IncomingStock(
        long id, long warehouseId, long productId, int expectedQuantity, int reservedQuantity,
        Integer receivedQuantity, Instant expectedArrivalAt, Instant receivedAt, Status status) {
    public enum Status {
        SCHEDULED, DELAYED, RECEIVED, CANCELLED
    }
}
