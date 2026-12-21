package com.warehouse.common;

import org.springframework.http.HttpStatus;

public class ApiException extends RuntimeException {

    private final HttpStatus status;
    private final String code;

    public ApiException(HttpStatus status, String code, String message) {
        super(message);
        this.status = status;
        this.code = code;
    }

    public HttpStatus status() { return status; }
    public String code() { return code; }

    public static ApiException invalid(String message) {
        return new ApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", message);
    }

    public static ApiException notFound() {
        return new ApiException(HttpStatus.NOT_FOUND, "RESOURCE_NOT_FOUND", "요청한 리소스를 찾을 수 없습니다.");
    }

    public static ApiException conflict() {
        return new ApiException(HttpStatus.CONFLICT, "IDEMPOTENCY_KEY_CONFLICT", "동일 키에 다른 요청이 등록되어 있습니다.");
    }

    public static ApiException temporary() {
        return new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "TEMPORARY_CONFLICT", "잠시 후 동일 키로 재시도해 주세요.");
    }
}
