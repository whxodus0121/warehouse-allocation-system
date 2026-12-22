package com.warehouse.order;

import java.time.Instant;

import com.warehouse.reservation.ReservationService;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class OrderExpirationTransaction {

    private final OrderExpirationRepository orders;
    private final ReservationService reservations;

    public OrderExpirationTransaction(OrderExpirationRepository orders, ReservationService reservations) {
        this.orders = orders;
        this.reservations = reservations;
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW, isolation = Isolation.READ_COMMITTED, rollbackFor = Exception.class)
    public boolean expire(long orderId) {
        var locked = orders.lock(orderId);
        if (locked.isEmpty()) return false;

        var order = locked.get();
        Instant now = orders.databaseTime().toInstant();
        if (!isDue(order.status(), order.expiresAt().toInstant(), now)) return false;

        orders.lockItems(orderId);
        reservations.expireHeldForOrder(orderId);
        if (orders.markExpired(orderId) != 1) {
            throw new IllegalStateException("Order expiration state changed");
        }
        return true;
    }

    static boolean isDue(String status, Instant expiresAt, Instant now) {
        return "PENDING".equals(status) && !now.isBefore(expiresAt);
    }
}
