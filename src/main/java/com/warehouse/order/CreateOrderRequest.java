package com.warehouse.order;

import java.time.Instant;
import java.util.List;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;

public record CreateOrderRequest(
        @NotNull @Positive Long addressId,
        @NotEmpty List<@NotNull @Valid Item> items,
        Instant deliveryDeadline) {

    public record Item(@NotNull @Positive Long productId, @NotNull @Positive Integer quantity) {
    }
}
