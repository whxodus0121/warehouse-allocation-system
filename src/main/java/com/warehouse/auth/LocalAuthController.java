package com.warehouse.auth;

import org.springframework.context.annotation.Profile;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@Profile("local")
class LocalAuthController {

    @GetMapping("/api/v1/auth/me")
    Requester me(@AuthenticationPrincipal WarehousePrincipal principal) {
        return Requester.from(principal);
    }

    @GetMapping("/csrf")
    CsrfToken csrf(CsrfToken token) {
        return token;
    }

    record Requester(String username, String role, Long customerId) {
        static Requester from(WarehousePrincipal principal) {
            String role = principal.customerId() == null ? "OPERATOR" : "CUSTOMER";
            return new Requester(principal.getUsername(), role, principal.customerId());
        }
    }
}
