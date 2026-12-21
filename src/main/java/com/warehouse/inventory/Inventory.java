package com.warehouse.inventory;

public record Inventory(
        long id, long warehouseId, long productId, int physicalQuantity, int reservedQuantity) {
}
