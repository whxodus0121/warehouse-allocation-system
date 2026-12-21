package com.warehouse.auth;

import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.core.userdetails.User;

public final class WarehousePrincipal extends User {

    private final Long customerId;

    WarehousePrincipal(String username, String passwordHash, Long customerId) {
        super(username, passwordHash, AuthorityUtils.createAuthorityList(
                customerId == null ? "ROLE_OPERATOR" : "ROLE_CUSTOMER"));
        this.customerId = customerId;
    }

    public Long customerId() {
        return customerId;
    }

    public long requireCustomerId() {
        if (customerId == null) {
            throw new AccessDeniedException("Customer role required");
        }
        return customerId;
    }
}
