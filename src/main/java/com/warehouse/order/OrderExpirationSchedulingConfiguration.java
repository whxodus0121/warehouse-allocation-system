package com.warehouse.order;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

@Configuration(proxyBeanMethods = false)
@EnableScheduling
@ConditionalOnProperty(prefix = "warehouse.expiration", name = "enabled", havingValue = "true", matchIfMissing = true)
class OrderExpirationSchedulingConfiguration {

    private final OrderExpirationScheduler scheduler;

    OrderExpirationSchedulingConfiguration(OrderExpirationScheduler scheduler) {
        this.scheduler = scheduler;
    }

    @Scheduled(fixedDelayString = "${warehouse.expiration.fixed-delay-ms:10000}")
    void scheduled() {
        scheduler.runOnce();
    }
}
