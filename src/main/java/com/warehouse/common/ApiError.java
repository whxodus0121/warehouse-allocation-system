package com.warehouse.common;

import java.util.UUID;

public record ApiError(String code, String message, String requestId) {

    public static ApiError of(String code, String message) {
        return new ApiError(code, message, UUID.randomUUID().toString());
    }
}
