package com.warehouse.shipment;

import java.time.Instant;
import java.time.LocalDate;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

@Entity
@Table(name = "shipments")
public class Shipment {

    public enum Status {
        READY, SHIPPED, INTERCEPT_REQUESTED, DELIVERED, CANCELLED, RECOVERED
    }

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false)
    private long orderId;

    @Column(nullable = false)
    private long warehouseId;

    @Column(nullable = false)
    private LocalDate scheduledShippingDate;

    private Instant shippedAt;

    private Instant deliveredAt;

    private Instant recoveredAt;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 30)
    private Status status;

    protected Shipment() {
    }

    public Shipment(long orderId, long warehouseId, LocalDate scheduledShippingDate, Instant shippedAt,
            Instant deliveredAt, Instant recoveredAt, Status status) {
        this.orderId = orderId;
        this.warehouseId = warehouseId;
        this.scheduledShippingDate = scheduledShippingDate;
        this.shippedAt = shippedAt;
        this.deliveredAt = deliveredAt;
        this.recoveredAt = recoveredAt;
        this.status = status;
    }

    public Long getId() {
        return id;
    }

    public long getOrderId() {
        return orderId;
    }

    public long getWarehouseId() {
        return warehouseId;
    }

    public LocalDate getScheduledShippingDate() {
        return scheduledShippingDate;
    }

    public Instant getShippedAt() {
        return shippedAt;
    }

    public Instant getDeliveredAt() {
        return deliveredAt;
    }

    public Instant getRecoveredAt() {
        return recoveredAt;
    }

    public Status getStatus() {
        return status;
    }
}
