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
import com.warehouse.inventory.StockSource;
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

    public boolean hold(long orderItemId, StockSource source, int quantity) {
        if (!inventory.reserve(source, quantity)) return false;
        Instant acquired = clock.instant().truncatedTo(ChronoUnit.MICROS);
        reservations.save(new Reservation(orderItemId, source.inventoryId(), source.incomingStockId(), null, quantity,
                Reservation.Status.HELD, acquired, acquired));
        return true;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void expireHeldForOrder(long orderId) {
        var before = expiration.find(orderId, false);
        var incomingIds = validatePending(before).stream().map(ReservationExpirationRepository.Row::incomingStockId)
                .filter(Objects::nonNull).distinct().sorted().toList();
        var incoming = Set.copyOf(inventory.lockIncoming(incomingIds));
        // A normal receipt can move HELD rows without taking the order lock.
        if (!incomingIds.isEmpty()) before = expiration.find(orderId, false);
        var held = validatePending(before);
        if (held.stream().anyMatch(row -> row.incomingStockId() != null && !incoming.contains(row.incomingStockId()))) {
            throw new IllegalStateException("Incoming reservation changed during expiration");
        }
        var inventoryIds = held.stream().map(row -> row.shortfall() ? row.originInventoryId() : row.inventoryId())
                .filter(Objects::nonNull).distinct().sorted().toList();
        if (!inventory.lockCandidates(inventoryIds).equals(inventoryIds)) {
            throw new IllegalStateException("Missing inventory for expiration");
        }

        // Order/item and inventory locks precede reservation locks, including on competing release paths.
        var locked = expiration.find(orderId, true);
        if (!locked.equals(before)) {
            throw new IllegalStateException("Reservation set changed during expiration");
        }

        inventory.verifyIncoming(held.stream().map(ReservationExpirationRepository.Row::source));
        Map<StockSource, Integer> released = new TreeMap<>();
        for (var row : held) {
            int quantity = expiration.expire(row);
            if (!row.shortfall()) released.merge(row.source(), quantity, Math::addExact);
        }
        for (var entry : released.entrySet()) {
            if (!inventory.release(entry.getKey(), entry.getValue())) {
                throw new IllegalStateException("Reserved inventory quantity insufficient for expiration");
            }
        }
        expiration.cancelJobs(held.stream().filter(ReservationExpirationRepository.Row::shortfall)
                .map(ReservationExpirationRepository.Row::id).toList());
    }

    private List<ReservationExpirationRepository.Row> validatePending(List<ReservationExpirationRepository.Row> rows) {
        Map<Long, Long> quantities = new HashMap<>();
        for (var row : rows) {
            if (HISTORICAL.contains(row.status())) continue;
            if ((!row.shortfall() && !"HELD".equals(row.status()))
                    || (row.shortfall() && row.originInventoryId() == null)
                    || (row.inventoryId() == null) == (row.incomingStockId() == null)
                    || row.shipmentId() != null || row.quantity() <= 0
                    || !Objects.equals(row.sourceProductId(), row.productId())) {
                throw new IllegalStateException("Unsupported reservation state or source for expiration");
            }
            long quantity = quantities.merge(row.orderItemId(), (long) row.quantity(), Math::addExact);
            if (quantity > row.itemQuantity() - row.cancelledQuantity()) {
                throw new IllegalStateException("Held reservation quantity exceeds order item quantity");
            }
        }
        return rows.stream().filter(row -> row.shortfall() || "HELD".equals(row.status())).toList();
    }
}
