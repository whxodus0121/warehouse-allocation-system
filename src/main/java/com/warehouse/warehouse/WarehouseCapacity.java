package com.warehouse.warehouse;

import java.time.LocalDate;

public record WarehouseCapacity(
        long id, long warehouseId, LocalDate capacityDate, int capacity, int allocatedCapacity) {
}
