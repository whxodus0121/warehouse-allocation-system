package com.warehouse.auth;

import jakarta.servlet.DispatcherType;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.context.RequestAttributeSecurityContextRepository;

@Configuration(proxyBeanMethods = false)
class SecurityConfiguration {

    @Bean
    @Profile("local")
    SecurityFilterChain localSecurity(HttpSecurity http) throws Exception {
        return http
                .logout(logout -> logout.disable())
                .httpBasic(Customizer.withDefaults())
                .securityContext(context -> context.securityContextRepository(
                        new RequestAttributeSecurityContextRepository()))
                .requestCache(cache -> cache.disable())
                .authorizeHttpRequests(requests -> requests
                        .dispatcherTypeMatchers(DispatcherType.ERROR).permitAll()
                        .requestMatchers(HttpMethod.GET, "/actuator/health").permitAll()
                        .requestMatchers(HttpMethod.GET, "/csrf", "/api/v1/auth/me").hasAnyRole("CUSTOMER", "OPERATOR")
                        .requestMatchers("/api/v1/orders", "/api/v1/orders/**",
                                "/api/v1/addresses", "/api/v1/addresses/**").hasRole("CUSTOMER")
                        .requestMatchers("/api/v1/incoming-stocks/**", "/api/v1/shipments/**",
                                "/api/v1/return-items/**", "/api/v1/background-jobs/**").hasRole("OPERATOR")
                        .anyRequest().denyAll())
                .build();
    }

    @Bean
    @Profile("!local")
    SecurityFilterChain closedSecurity(HttpSecurity http) throws Exception {
        return http
                .logout(logout -> logout.disable())
                .exceptionHandling(errors -> errors.authenticationEntryPoint(
                        (request, response, failure) -> response.sendError(HttpServletResponse.SC_UNAUTHORIZED)))
                .authorizeHttpRequests(requests -> requests
                        .dispatcherTypeMatchers(DispatcherType.ERROR).permitAll()
                        .requestMatchers(HttpMethod.GET, "/actuator/health").permitAll()
                        .anyRequest().denyAll())
                .build();
    }

    @Bean
    @Profile("!local")
    UserDetailsService noLocalAccounts() {
        // Suppress Spring Boot's generated default user outside the local profile.
        return username -> { throw new UsernameNotFoundException("Local accounts are disabled"); };
    }
}
