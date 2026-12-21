package com.warehouse.reservation;

import java.time.Instant;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

@Entity
@Table(name = "reservations")
public class Reservation {

    public enum Status {
        HELD, CONFIRMED, SHORTFALL, SHIPPED, CANCELLED, EXPIRED, REALLOCATED, SUPERSEDED, RECOVERED
    }

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false)
    private long orderItemId;

    private Long inventoryId;

    private Long incomingStockId;

    private Long shipmentId;

    @Column(nullable = false)
    private int quantity;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 30)
    private Status status;

    @Column(nullable = false)
    private Instant createdAt;

    @Column(nullable = false)
    private Instant priorityAt;

    protected Reservation() {
    }

    public Reservation(long orderItemId, Long inventoryId, Long incomingStockId, Long shipmentId,
            int quantity, Status status, Instant createdAt, Instant priorityAt) {
        this.orderItemId = orderItemId;
        this.inventoryId = inventoryId;
        this.incomingStockId = incomingStockId;
        this.shipmentId = shipmentId;
        this.quantity = quantity;
        this.status = status;
        this.createdAt = createdAt;
        this.priorityAt = priorityAt;
        if ((inventoryId == null) == (incomingStockId == null)) {
            throw new IllegalArgumentException("A reservation must reference exactly one stock source");
        }
    }

    public Long getId() {
        return id;
    }

    public long getOrderItemId() {
        return orderItemId;
    }

    public Long getInventoryId() {
        return inventoryId;
    }

    public Long getIncomingStockId() {
        return incomingStockId;
    }

    public Long getShipmentId() {
        return shipmentId;
    }

    public int getQuantity() {
        return quantity;
    }

    public Status getStatus() {
        return status;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public Instant getPriorityAt() {
        return priorityAt;
    }
}
