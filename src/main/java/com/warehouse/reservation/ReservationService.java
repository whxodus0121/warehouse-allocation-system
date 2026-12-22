package com.warehouse.reservation;

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;

import com.warehouse.inventory.InventoryService;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class ReservationService {

    private static final Set<String> HISTORICAL = Set.of("CANCELLED", "EXPIRED", "REALLOCATED", "SUPERSEDED");

    private final Clock clock;
    private final InventoryService inventory;
    private final ReservationRepository reservations;
    private final ReservationExpirationRepository expiration;

    public ReservationService(Clock clock, InventoryService inventory, ReservationRepository reservations,
            ReservationExpirationRepository expiration) {
        this.clock = clock;
        this.inventory = inventory;
        this.reservations = reservations;
        this.expiration = expiration;
    }

    public boolean hold(long orderItemId, long inventoryId, int quantity) {
        if (!inventory.reserve(inventoryId, quantity)) return false;
        Instant acquired = clock.instant().truncatedTo(ChronoUnit.MICROS);
        reservations.save(new Reservation(orderItemId, inventoryId, null, null, quantity,
                Reservation.Status.HELD, acquired, acquired));
        return true;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void expireHeldForOrder(long orderId) {
        var before = expiration.find(orderId, false);
        var held = validateHeld(before);
        var inventoryIds = held.stream().map(ReservationExpirationRepository.Row::inventoryId)
                .distinct().sorted().toList();
        if (!inventory.lockCandidates(inventoryIds).equals(inventoryIds)) {
            throw new IllegalStateException("Missing inventory for expiration");
        }

        // Order/item and inventory locks precede reservation locks, including on competing release paths.
        var locked = expiration.find(orderId, true);
        if (!locked.equals(before)) {
            throw new IllegalStateException("Reservation set changed during expiration");
        }

        Map<Long, Integer> released = new TreeMap<>();
        for (var row : held) {
            int quantity = expiration.expire(row);
            released.merge(row.inventoryId(), quantity, Math::addExact);
        }
        for (var entry : released.entrySet()) {
            if (!inventory.release(entry.getKey(), entry.getValue())) {
                throw new IllegalStateException("Reserved inventory quantity insufficient for expiration");
            }
        }
    }

    private List<ReservationExpirationRepository.Row> validateHeld(List<ReservationExpirationRepository.Row> rows) {
        Map<Long, Long> quantities = new HashMap<>();
        for (var row : rows) {
            if (HISTORICAL.contains(row.status())) continue;
            if (!"HELD".equals(row.status()) || row.inventoryId() == null || row.incomingStockId() != null
                    || row.shipmentId() != null || row.quantity() <= 0
                    || !Objects.equals(row.inventoryProductId(), row.productId())) {
                throw new IllegalStateException("Unsupported reservation state or source for expiration");
            }
            long quantity = quantities.merge(row.orderItemId(), (long) row.quantity(), Math::addExact);
            if (quantity > row.itemQuantity() - row.cancelledQuantity()) {
                throw new IllegalStateException("Held reservation quantity exceeds order item quantity");
            }
        }
        return rows.stream().filter(row -> "HELD".equals(row.status())).toList();
    }
}
