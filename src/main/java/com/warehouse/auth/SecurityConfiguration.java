package com.warehouse.auth;

import java.io.IOException;

import com.warehouse.common.ApiError;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.context.RequestAttributeSecurityContextRepository;
import tools.jackson.databind.ObjectMapper;

@Configuration(proxyBeanMethods = false)
class SecurityConfiguration {

    @Bean
    @Profile("local")
    SecurityFilterChain localSecurity(HttpSecurity http, ObjectMapper json) throws Exception {
        AuthenticationEntryPoint unauthorized = (request, response, failure) -> {
            response.setHeader("WWW-Authenticate", "Basic realm=\"Warehouse\"");
            writeError(response, json, 401, "UNAUTHENTICATED", "인증이 필요합니다.");
        };
        return http
                .logout(logout -> logout.disable())
                .httpBasic(basic -> basic.authenticationEntryPoint(unauthorized))
                .exceptionHandling(errors -> errors.authenticationEntryPoint(unauthorized)
                        .accessDeniedHandler((request, response, failure) ->
                                writeError(response, json, 403, "FORBIDDEN", "접근 권한이 없거나 CSRF 토큰이 유효하지 않습니다.")))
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
    SecurityFilterChain closedSecurity(HttpSecurity http, ObjectMapper json) throws Exception {
        return http
                .logout(logout -> logout.disable())
                .exceptionHandling(errors -> errors.authenticationEntryPoint(
                        (request, response, failure) -> writeError(response, json, 401, "UNAUTHENTICATED", "인증이 필요합니다."))
                        .accessDeniedHandler((request, response, failure) ->
                                writeError(response, json, 403, "FORBIDDEN", "접근 권한이 없습니다.")))
                .authorizeHttpRequests(requests -> requests
                        .dispatcherTypeMatchers(DispatcherType.ERROR).permitAll()
                        .requestMatchers(HttpMethod.GET, "/actuator/health").permitAll()
                        .anyRequest().denyAll())
                .build();
    }

    private void writeError(HttpServletResponse response, ObjectMapper json, int status, String code, String message)
            throws IOException {
        response.setStatus(status);
        response.setContentType("application/json");
        response.setCharacterEncoding("UTF-8");
        response.getWriter().write(json.writeValueAsString(ApiError.of(code, message)));
    }

    @Bean
    @Profile("!local")
    UserDetailsService noLocalAccounts() {
        // Suppress Spring Boot's generated default user outside the local profile.
        return username -> { throw new UsernameNotFoundException("Local accounts are disabled"); };
    }
}
