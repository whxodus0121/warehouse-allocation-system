package com.warehouse.auth;

import java.io.IOException;

import com.warehouse.common.ApiError;
import com.warehouse.customer.CustomerRepository;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpMethod;
import org.springframework.security.authentication.AuthenticationServiceException;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.intercept.AuthorizationFilter;
import org.springframework.security.web.authentication.logout.CompositeLogoutHandler;
import org.springframework.security.web.authentication.logout.CookieClearingLogoutHandler;
import org.springframework.security.web.authentication.logout.SecurityContextLogoutHandler;
import tools.jackson.databind.ObjectMapper;

@Configuration(proxyBeanMethods = false)
class SecurityConfiguration {

    @Bean
    @Profile("local")
    SecurityFilterChain localSecurity(HttpSecurity http, ObjectMapper json, CustomerRepository customers)
            throws Exception {
        AuthenticationEntryPoint unauthorized = (request, response, failure) ->
                writeError(response, json, 401, "UNAUTHENTICATED", "인증이 필요합니다.");
        var revoke = new CompositeLogoutHandler(new SecurityContextLogoutHandler(),
                new CookieClearingLogoutHandler("JSESSIONID"));
        return http
                .httpBasic(basic -> basic.disable())
                .formLogin(login -> login.loginPage("/api/v1/auth/login")
                        .loginProcessingUrl("/api/v1/auth/login")
                        .successHandler((request, response, auth) -> {
                            response.setContentType("application/json");
                            response.getWriter().write(json.writeValueAsString(
                                    LocalAuthController.Requester.from((WarehousePrincipal) auth.getPrincipal())));
                        })
                        .failureHandler((request, response, failure) -> {
                            if (failure instanceof AuthenticationServiceException) {
                                unavailable(response, json);
                            } else {
                                unauthorized.commence(request, response, failure);
                            }
                        }))
                .sessionManagement(session -> session.sessionFixation(fixation -> fixation.changeSessionId()))
                .logout(logout -> logout.logoutUrl("/api/v1/auth/logout")
                        .invalidateHttpSession(true).deleteCookies("JSESSIONID")
                        .logoutSuccessHandler((request, response, auth) -> response.setStatus(204)))
                .exceptionHandling(errors -> errors.authenticationEntryPoint(unauthorized)
                        .accessDeniedHandler((request, response, failure) ->
                                writeError(response, json, 403, "FORBIDDEN", "접근 권한이 없거나 CSRF 토큰이 유효하지 않습니다.")))
                .addFilterBefore((request, response, chain) -> {
                    var auth = SecurityContextHolder.getContext().getAuthentication();
                    if (request.getDispatcherType() == DispatcherType.REQUEST && auth != null
                            && auth.getPrincipal() instanceof WarehousePrincipal user && user.customerId() != null) {
                        var req = (HttpServletRequest) request;
                        var res = (HttpServletResponse) response;
                        boolean exists;
                        try {
                            exists = customers.existsById(user.customerId());
                        } catch (DataAccessException failure) {
                            unavailable(res, json);
                            return;
                        }
                        if (!exists) {
                            revoke.logout(req, res, auth);
                            writeError(res, json, 401, "UNAUTHENTICATED", "인증이 필요합니다.");
                            return;
                        }
                    }
                    chain.doFilter(request, response);
                }, AuthorizationFilter.class)
                .requestCache(cache -> cache.disable())
                .authorizeHttpRequests(requests -> requests
                        .dispatcherTypeMatchers(DispatcherType.ERROR).permitAll()
                        .requestMatchers(HttpMethod.GET, "/actuator/health", "/csrf").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/v1/auth/me").hasAnyRole("CUSTOMER", "OPERATOR")
                        .requestMatchers("/api/v1/orders", "/api/v1/orders/**",
                                "/api/v1/addresses", "/api/v1/addresses/**").hasRole("CUSTOMER")
                        .requestMatchers("/actuator/metrics", "/actuator/metrics/**",
                                "/api/v1/incoming-stocks/**", "/api/v1/shipments/**",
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

    private void unavailable(HttpServletResponse response, ObjectMapper json) throws IOException {
        writeError(response, json, 503, "CUSTOMER_LOOKUP_UNAVAILABLE", "고객 정보를 확인할 수 없습니다.");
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
