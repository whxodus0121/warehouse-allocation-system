package com.warehouse.idempotency;

import java.time.Instant;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

@Entity
@Table(name = "idempotency_keys")
public class IdempotencyKey {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, length = 128)
    private String requesterId;

    @Column(nullable = false, length = 80)
    private String operation;

    @Column(nullable = false, length = 100)
    private String requestKey;

    @Column(nullable = false, length = 64)
    private String requestHash;

    private Integer responseStatus;

    @Column(columnDefinition = "text")
    private String responseBody;

    @Column(columnDefinition = "text")
    private String responseLocation;

    @Column(nullable = false)
    private Instant createdAt;

    @Column(nullable = false)
    private Instant expiresAt;

    protected IdempotencyKey() {
    }

    public IdempotencyKey(String requesterId, String operation, String requestKey, String requestHash,
            Integer responseStatus, String responseBody, String responseLocation, Instant createdAt,
            Instant expiresAt) {
        this.requesterId = requesterId;
        this.operation = operation;
        this.requestKey = requestKey;
        this.requestHash = requestHash;
        this.responseStatus = responseStatus;
        this.responseBody = responseBody;
        this.responseLocation = responseLocation;
        this.createdAt = createdAt;
        this.expiresAt = expiresAt;
    }

    void complete(int status, String body, String location) {
        this.responseStatus = status;
        this.responseBody = body;
        this.responseLocation = location;
    }

    public Long getId() {
        return id;
    }

    public String getRequesterId() {
        return requesterId;
    }

    public String getOperation() {
        return operation;
    }

    public String getRequestKey() {
        return requestKey;
    }

    public String getRequestHash() {
        return requestHash;
    }

    public Integer getResponseStatus() {
        return responseStatus;
    }

    public String getResponseBody() {
        return responseBody;
    }

    public String getResponseLocation() {
        return responseLocation;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public Instant getExpiresAt() {
        return expiresAt;
    }
}
