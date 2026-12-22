package com.warehouse.order;

import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public class OrderExpirationScheduler {

    private static final Logger log = LoggerFactory.getLogger(OrderExpirationScheduler.class);
    private static final int MAX_PAGES = 5;

    private final OrderExpirationRepository orders;
    private final OrderExpirationTransaction transaction;
    private final int batchSize;
    private OrderExpirationRepository.DueOrder cursor;

    public OrderExpirationScheduler(OrderExpirationRepository orders, OrderExpirationTransaction transaction,
            @Value("${warehouse.expiration.batch-size:100}") int batchSize) {
        if (batchSize < 1 || batchSize > 100) {
            throw new IllegalArgumentException("Order expiration batch size must be between 1 and 100");
        }
        this.orders = orders;
        this.transaction = transaction;
        this.batchSize = batchSize;
    }

    public record RunSummary(int pages, int read, int expired, int skipped, int failed) {}

    @Scheduled(fixedDelayString = "${warehouse.expiration.fixed-delay-ms:10000}")
    public void scheduled() {
        runOnce();
    }

    // No outer transaction: each candidate completes or rolls back before the next one starts.
    public synchronized RunSummary runOnce() {
        long start = System.nanoTime();
        int pages = 0, read = 0, expired = 0, skipped = 0, failed = 0;
        for (int page = 0; page < MAX_PAGES; page++) {
            var due = orders.findDue(cursor, batchSize);
            pages++;
            read += due.size();
            for (var candidate : due) {
                try {
                    if (transaction.expire(candidate.id())) expired++;
                    else skipped++;
                } catch (RuntimeException failure) {
                    failed++;
                    log.warn("Order expiration failed: orderId={}, error={}", candidate.id(),
                            failure.getClass().getSimpleName());
                }
            }
            if (due.size() < batchSize) {
                cursor = null;
                break;
            }
            cursor = due.getLast();
        }
        log.info("Order expiration: pages={}, read={}, expired={}, skipped={}, failed={}, elapsedMs={}",
                pages, read, expired, skipped, failed, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start));
        return new RunSummary(pages, read, expired, skipped, failed);
    }
}
