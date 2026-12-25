package com.warehouse.inventory;

// The two identity sequences can issue the same number. A row ID alone is not a stock key.
public record StockSource(Long inventoryId, Long incomingStockId) implements Comparable<StockSource> {

    public StockSource {
        if ((inventoryId == null) == (incomingStockId == null)) {
            throw new IllegalArgumentException("Exactly one stock source required");
        }
    }

    public boolean incoming() {
        return incomingStockId != null;
    }

    @Override
    public int compareTo(StockSource other) {
        if (incoming() != other.incoming()) return incoming() ? -1 : 1;
        return incoming() ? incomingStockId.compareTo(other.incomingStockId)
                : inventoryId.compareTo(other.inventoryId);
    }
}
