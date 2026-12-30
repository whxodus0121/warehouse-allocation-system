package load;

import org.springframework.context.annotation.Bean;
import org.springframework.core.annotation.Order;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.context.RequestAttributeSecurityContextRepository;

// Registered only by OrderLoad for the historical Basic benchmarks.
class BasicBaseline {
    @Bean
    @Order(1)
    SecurityFilterChain basicChain(HttpSecurity http) throws Exception {
        return http.securityMatcher("/csrf", "/api/v1/orders")
                .logout(logout -> logout.disable())
                .httpBasic(basic -> {})
                .securityContext(context -> context.securityContextRepository(
                        new RequestAttributeSecurityContextRepository()))
                .requestCache(cache -> cache.disable())
                .authorizeHttpRequests(requests -> requests
                        .requestMatchers("/csrf").hasAnyRole("CUSTOMER", "OPERATOR")
                        .anyRequest().hasRole("CUSTOMER"))
                .build();
    }
}
