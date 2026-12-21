package com.warehouse.order;

import jakarta.persistence.Column;
import jakarta.persistence.Embeddable;

@Embeddable
public record ShippingAddress(
        @Column(nullable = false, length = 100) String recipientName,
        @Column(nullable = false, length = 30) String phoneNumber,
        @Column(nullable = false) String address,
        String detailAddress,
        @Column(nullable = false, length = 20) String postalCode,
        @Column(nullable = false, length = 20) String regionCode) {
}
