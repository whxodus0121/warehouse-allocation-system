package com.warehouse.inventory;

import java.util.List;
import java.util.Objects;
import java.util.stream.Stream;

import com.warehouse.common.ApiException;
import org.springframework.http.HttpStatus;

import org.springframework.stereotype.Service;

@Service
public class InventoryService {

    private final InventoryRepository inventory;
    private final IncomingStockRepository incoming;

    public InventoryService(InventoryRepository inventory, IncomingStockRepository incoming) {
        this.incoming = incoming;
        this.inventory = inventory;
    }

    public List<Long> lockIncoming(List<Long> ids) {
        return ids.isEmpty() ? List.of() : incoming.lockByIds(ids);
    }

    public List<Long> lockCandidates(List<Long> ids) {
        return ids.isEmpty() ? List.of() : inventory.lockByIds(ids);
    }

    // Call once under the source locks, before changing either counters or reservation rows.
    public void verifyIncoming(Stream<StockSource> sources) {
        var ids = sources.map(StockSource::incomingStockId).filter(Objects::nonNull).distinct().toList();
        if (!ids.isEmpty() && !incoming.matchesActiveReservations(ids)) {
            throw new ApiException(HttpStatus.CONFLICT, "INVALID_STATE", "입고 예정 예약량이 활성 예약 합계와 다릅니다.");
        }
    }

    public boolean reserve(StockSource source, int quantity) {
        return reserve(source, quantity, null);
    }

    boolean reserve(StockSource source, int quantity, Long recoveringReservation) {
        return source.incoming() ? incoming.increaseReservedQuantity(source.incomingStockId(), quantity) == 1
                : inventory.increaseReservedQuantity(source.inventoryId(), quantity, recoveringReservation) == 1;
    }

    public boolean release(StockSource source, int quantity) {
        return source.incoming() ? incoming.decreaseReservedQuantity(source.incomingStockId(), quantity) == 1
                : inventory.decreaseReservedQuantity(source.inventoryId(), quantity) == 1;
    }
}
