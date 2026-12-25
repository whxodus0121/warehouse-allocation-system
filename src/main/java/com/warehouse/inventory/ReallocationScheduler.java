package com.warehouse.inventory;

import com.warehouse.common.ApiException;
import com.warehouse.inventory.ReallocationRepository.Job;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionException;

@Component
public class ReallocationScheduler {

    private static final Logger log = LoggerFactory.getLogger(ReallocationScheduler.class);
    private final ReallocationTransaction transaction;

    public ReallocationScheduler(ReallocationTransaction transaction) {
        this.transaction = transaction;
    }

    public void runOnce() {
        transaction.due(null).forEach(this::process);
    }

    public void process(long jobId) {
        transaction.due(jobId).forEach(this::process);
    }

    private void process(Job job) {
        try {
            transaction.recover(job);
        } catch (RuntimeException failure) {
            boolean retry = (failure instanceof DataAccessException && !(failure instanceof DataIntegrityViolationException))
                    || failure instanceof TransactionException
                    || (failure instanceof ApiException api && "TEMPORARY_CONFLICT".equals(api.code()));
            try {
                transaction.recordFailure(job.id(), job.retryCount(), retry);
            } catch (RuntimeException unavailable) {
                // The original claim rolled back. A later scan can rediscover it even if this write fails.
                log.warn("Reallocation failure record unavailable: jobId={}, type={}",
                        job.id(), unavailable.getClass().getSimpleName());
            }
        }
    }

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnProperty(prefix = "warehouse.reallocation", name = "enabled", havingValue = "true")
    @EnableScheduling
    static class Schedule {
        private final ReallocationScheduler scheduler;

        Schedule(ReallocationScheduler scheduler) {
            this.scheduler = scheduler;
        }

        @Scheduled(fixedDelayString = "${warehouse.reallocation.fixed-delay-ms}")
        void scheduled() {
            scheduler.runOnce();
        }
    }
}
