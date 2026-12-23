package com.warehouse.order;

import java.math.BigDecimal;

import org.springframework.stereotype.Component;

@Component
public class MockPaymentProcessor {

    // No external side effects. Tests substitute a rejection without an HTTP switch.
    public boolean approve(long orderId, BigDecimal amount) {
        return orderId > 0 && amount.signum() >= 0;
    }
}
