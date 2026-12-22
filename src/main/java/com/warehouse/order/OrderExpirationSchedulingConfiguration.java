package com.warehouse.order;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

@Configuration(proxyBeanMethods = false)
@EnableScheduling
@ConditionalOnProperty(prefix = "warehouse.expiration", name = "enabled", havingValue = "true", matchIfMissing = true)
class OrderExpirationSchedulingConfiguration {
}
