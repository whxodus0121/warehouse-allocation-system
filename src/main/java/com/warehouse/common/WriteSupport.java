package com.warehouse.common;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.SQLException;
import java.util.HexFormat;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Supplier;

import com.warehouse.idempotency.IdempotencyService.StoredResponse;

public final class WriteSupport {

    private WriteSupport() {}

    public static StoredResponse retry(BusinessMetrics metrics, Supplier<StoredResponse> write) {
        for (int attempt = 0; ; attempt++) {
            if (attempt > 0) metrics.retry();
            try {
                return write.get();
            } catch (RuntimeException failure) {
                if (!retryable(failure)) throw failure;
                if (attempt == 2) {
                    metrics.exhausted();
                    throw ApiException.temporary();
                }
                // Retry only after the transactional proxy has rolled back the previous attempt.
                try {
                    Thread.sleep(ThreadLocalRandom.current().nextLong(10, 41));
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw ApiException.temporary();
                }
            }
        }
    }

    public static String hash(String canonical) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(canonical.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException failure) {
            throw new IllegalStateException("SHA-256 unavailable", failure);
        }
    }

    private static boolean retryable(Throwable failure) {
        if (failure instanceof ApiException api && "TEMPORARY_CONFLICT".equals(api.code())) return true;
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof SQLException sql && "40P01".equals(sql.getSQLState())) return true;
        }
        return false;
    }
}
