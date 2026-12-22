package com.warehouse;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.testcontainers.postgresql.PostgreSQLContainer;

@TestConfiguration(proxyBeanMethods = false)
class ExpirationTestConfiguration {

    @Bean
    @ServiceConnection
    PostgreSQLContainer expirationPostgres() {
        return new PostgreSQLContainer("postgres:18.7").withDatabaseName("warehouse_expiration_test");
    }
}
