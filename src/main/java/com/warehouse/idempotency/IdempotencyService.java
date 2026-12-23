package com.warehouse.idempotency;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Optional;

import com.warehouse.common.ApiException;
import org.springframework.stereotype.Service;

@Service
public class IdempotencyService {

    private final IdempotencyKeyRepository keys;

    public IdempotencyService(IdempotencyKeyRepository keys) {
        this.keys = keys;
    }

    public record StoredResponse(int status, String body, String location) {}

    public Optional<StoredResponse> claim(String actor, String operation, String key, String hash, Instant now) {
        if (keys.claim(actor, operation, key, hash, now, now.plus(7, ChronoUnit.DAYS)) == 1) {
            return Optional.empty();
        }
        IdempotencyKey existing = find(actor, operation, key);
        if (!existing.getRequestHash().equals(hash)) throw ApiException.conflict();
        if (existing.getResponseStatus() == null || existing.getResponseBody() == null
                || (existing.getResponseStatus() == 201 && existing.getResponseLocation() == null)) throw ApiException.temporary();
        return Optional.of(new StoredResponse(existing.getResponseStatus(), existing.getResponseBody(),
                existing.getResponseLocation()));
    }

    public void complete(String actor, String operation, String key, StoredResponse response) {
        find(actor, operation, key).complete(response.status(), response.body(), response.location());
    }

    private IdempotencyKey find(String actor, String operation, String key) {
        return keys.findByRequesterIdAndOperationAndRequestKey(actor, operation, key)
                .orElseThrow(ApiException::temporary);
    }
}
