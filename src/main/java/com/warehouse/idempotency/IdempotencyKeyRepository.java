package com.warehouse.idempotency;

import java.time.Instant;
import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface IdempotencyKeyRepository extends JpaRepository<IdempotencyKey, Long> {

    @Modifying
    @Query(value = """
            INSERT INTO idempotency_keys
                (requester_id, operation, request_key, request_hash, created_at, expires_at)
            VALUES (:actor, :operation, :key, :hash, :createdAt, :expiresAt)
            ON CONFLICT (requester_id, operation, request_key) DO NOTHING
            """, nativeQuery = true)
    int claim(@Param("actor") String actor, @Param("operation") String operation,
              @Param("key") String key, @Param("hash") String hash,
              @Param("createdAt") Instant createdAt, @Param("expiresAt") Instant expiresAt);

    Optional<IdempotencyKey> findByRequesterIdAndOperationAndRequestKey(String requesterId,
            String operation, String requestKey);
}
