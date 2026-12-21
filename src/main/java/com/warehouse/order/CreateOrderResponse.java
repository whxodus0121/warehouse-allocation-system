package com.warehouse.order;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

public record CreateOrderResponse(long orderId, Order.Status status, Instant expiresAt,
        Instant deliveryDeadline, BigDecimal totalAmount, boolean paymentAvailable, List<Item> items) {

    public record Item(long orderItemId, long productId, int requestedQuantity, int cancelledQuantity,
            int reservedQuantity, int shortageQuantity) {
    }
}
