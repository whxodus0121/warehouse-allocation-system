package com.warehouse.inventory;

import java.util.List;

import org.springframework.stereotype.Service;

@Service
public class InventoryService {

    private final InventoryRepository inventory;

    public InventoryService(InventoryRepository inventory) {
        this.inventory = inventory;
    }

    public List<Long> lockCandidates(List<Long> ids) {
        return ids.isEmpty() ? List.of() : inventory.lockByIds(ids);
    }

    public boolean reserve(long id, int quantity) {
        return inventory.increaseReservedQuantity(id, quantity) == 1;
    }

    public boolean release(long id, int quantity) {
        return inventory.decreaseReservedQuantity(id, quantity) == 1;
    }
}
