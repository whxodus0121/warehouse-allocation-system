package com.warehouse.inventory;

import java.util.List;

import org.springframework.stereotype.Service;

@Service
public class InventoryService {

    private final InventoryRepository inventory;

    public InventoryService(InventoryRepository inventory) {
        this.inventory = inventory;
    }

    public void lockCandidates(List<Long> ids) {
        if (!ids.isEmpty()) inventory.lockByIds(ids);
    }

    public boolean reserve(long id, int quantity) {
        return inventory.increaseReservedQuantity(id, quantity) == 1;
    }
}
