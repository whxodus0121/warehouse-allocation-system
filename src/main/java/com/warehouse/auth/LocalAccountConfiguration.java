package com.warehouse.auth;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

import com.warehouse.customer.CustomerRepository;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;

@Configuration(proxyBeanMethods = false)
@Profile("local")
class LocalAccountConfiguration {

    @Bean
    PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }

    @Bean
    UserDetailsService localAccounts(
            @Value("${warehouse.local.customer-password}") String customerPassword,
            @Value("${warehouse.local.operator-password}") String operatorPassword,
            PasswordEncoder encoder, CustomerRepository customers) {
        validatePassword(customerPassword, "DEV_CUSTOMER_PASSWORD");
        validatePassword(operatorPassword, "DEV_OPERATOR_PASSWORD");
        if (customerPassword.equals(operatorPassword)) {
            throw new IllegalArgumentException("Local customer and operator passwords must differ");
        }

        String customerHash = encoder.encode(customerPassword);
        String operatorHash = encoder.encode(operatorPassword);
        Map<String, Long> ids = new HashMap<>();
        for (long id = 1; id <= 100; id++) {
            ids.put(String.format(Locale.ROOT, "customer%03d", id), id);
        }

        return username -> {
            if ("operator".equals(username)) {
                return new WarehousePrincipal(username, operatorHash, null);
            }
            Long id = ids.get(username);
            if (id == null || !customers.existsById(id)) {
                throw new UsernameNotFoundException("Unknown local account");
            }
            // A fresh principal allows the authentication provider to erase credentials safely.
            return new WarehousePrincipal(username, customerHash, id);
        };
    }

    private static void validatePassword(String password, String variable) {
        int bytes = password.getBytes(StandardCharsets.UTF_8).length;
        if (password.isBlank() || bytes < 12 || bytes > 72) {
            throw new IllegalArgumentException(variable + " must contain 12 to 72 UTF-8 bytes");
        }
    }
}
