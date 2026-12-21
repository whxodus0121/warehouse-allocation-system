package com.warehouse.order;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import jakarta.persistence.CascadeType;
import jakarta.persistence.Column;
import jakarta.persistence.Embedded;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.OneToMany;
import jakarta.persistence.Table;

@Entity(name = "WarehouseOrder")
@Table(name = "orders")
public class Order {

    public enum Status {
        PENDING, CONFIRMED, SHIPPING, DELIVERED, CANCELLED, EXPIRED
    }

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @OneToMany(mappedBy = "order", cascade = {CascadeType.PERSIST, CascadeType.MERGE})
    private List<OrderItem> items = new ArrayList<>();

    @Column(nullable = false)
    private long customerId;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 30)
    private Status status;

    @Column(nullable = false)
    private Instant createdAt;

    @Column(nullable = false)
    private Instant expiresAt;

    @Column(nullable = false)
    private Instant deliveryDeadline;

    @Column(nullable = false, precision = 19, scale = 2)
    private BigDecimal totalAmount;

    @Embedded
    private ShippingAddress shippingAddress;

    protected Order() {
    }

    public Order(long customerId, Status status, Instant createdAt, Instant expiresAt,
            Instant deliveryDeadline, BigDecimal totalAmount, ShippingAddress shippingAddress,
            List<OrderItem> items) {
        this.customerId = customerId;
        this.status = status;
        this.createdAt = createdAt;
        this.expiresAt = expiresAt;
        this.deliveryDeadline = deliveryDeadline;
        this.totalAmount = totalAmount;
        this.shippingAddress = shippingAddress;
        for (OrderItem item : items) {
            item.attachTo(this);
            this.items.add(item);
        }
    }

    public Long getId() {
        return id;
    }

    public long getCustomerId() {
        return customerId;
    }

    public Status getStatus() {
        return status;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public Instant getExpiresAt() {
        return expiresAt;
    }

    public Instant getDeliveryDeadline() {
        return deliveryDeadline;
    }

    public BigDecimal getTotalAmount() {
        return totalAmount;
    }

    public ShippingAddress getShippingAddress() {
        return shippingAddress;
    }

    public List<OrderItem> getItems() {
        return List.copyOf(items);
    }
}
