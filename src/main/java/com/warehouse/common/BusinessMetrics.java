package com.warehouse.common;

import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Component
public class BusinessMetrics {
    private static final Logger log = LoggerFactory.getLogger(BusinessMetrics.class);
    private final MeterRegistry registry;

    public BusinessMetrics(MeterRegistry registry) {
        this.registry = registry;
    }

    public void orderAfterCommit(boolean full, boolean any) {
        String outcome = full ? "full" : any ? "partial" : "empty";
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override public void afterCommit() {
                increment("warehouse.orders.created", "allocation", outcome);
            }
        });
    }

    void retry() {
        increment("warehouse.transaction.retries", "event", "attempt");
    }

    void exhausted() {
        increment("warehouse.transaction.retries", "event", "exhausted");
    }

    private void increment(String name, String tag, String value) {
        try {
            registry.counter(name, tag, value).increment();
        } catch (RuntimeException failure) {
            log.warn("Could not record {}", name);
        }
    }
}
