package com.warehouse.reservation;

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;

import com.warehouse.inventory.InventoryService;
import org.springframework.stereotype.Service;

@Service
public class ReservationService {

    private final Clock clock;
    private final InventoryService inventory;
    private final ReservationRepository reservations;

    public ReservationService(Clock clock, InventoryService inventory, ReservationRepository reservations) {
        this.clock = clock;
        this.inventory = inventory;
        this.reservations = reservations;
    }

    public boolean hold(long orderItemId, long inventoryId, int quantity) {
        if (!inventory.reserve(inventoryId, quantity)) return false;
        Instant acquired = clock.instant().truncatedTo(ChronoUnit.MICROS);
        reservations.save(new Reservation(orderItemId, inventoryId, null, null, quantity,
                Reservation.Status.HELD, acquired, acquired));
        return true;
    }
}
