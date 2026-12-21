package com.warehouse.order;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.util.Comparator;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;

import com.warehouse.allocation.AllocationCandidateRepository;
import com.warehouse.allocation.AllocationService;
import com.warehouse.common.ApiException;
import com.warehouse.customer.CustomerService;
import com.warehouse.idempotency.IdempotencyService.StoredResponse;
import org.springframework.stereotype.Service;

@Service
public class OrderService {

    private final Clock clock;
    private final CustomerService customers;
    private final AllocationCandidateRepository candidates;
    private final AllocationService allocation;
    private final OrderCreationTransaction transaction;

    public OrderService(Clock clock, CustomerService customers, AllocationCandidateRepository candidates,
            AllocationService allocation, OrderCreationTransaction transaction) {
        this.clock = clock;
        this.customers = customers;
        this.candidates = candidates;
        this.allocation = allocation;
        this.transaction = transaction;
    }

    public StoredResponse create(long customerId, String key, CreateOrderRequest request) {
        var items = request.items().stream().sorted(Comparator.comparing(CreateOrderRequest.Item::productId)).toList();
        var unique = new HashSet<Long>();
        for (var item : items) {
            if (!unique.add(item.productId())) throw ApiException.invalid("동일 상품을 중복 요청할 수 없습니다.");
        }
        var demands = items.stream().map(item -> new AllocationService.Demand(item.productId(), item.quantity())).toList();
        String hash = hash(request, items);

        Instant selectedDeadline = request.deliveryDeadline();
        for (int attempt = 0; ; attempt++) {
            try {
                Preview preview = preview(customerId, request, demands, selectedDeadline);
                // Keep the first selected deadline even if a new attempt observes different inventory.
                selectedDeadline = preview.deadline();
                return transaction.create(customerId, key, hash, request, demands, preview);
            } catch (RuntimeException failure) {
                if (!retryable(failure)) throw failure;
                if (attempt == 2) throw ApiException.temporary();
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

    private Preview preview(long customerId, CreateOrderRequest request, List<AllocationService.Demand> demands,
            Instant selectedDeadline) {
        Instant now = clock.instant();
        var day = now.atZone(AllocationService.BUSINESS_ZONE).toLocalDate();
        String region = customers.findOwnedAddress(customerId, request.addressId())
                .map(CustomerService.AddressSnapshot::regionCode).orElse(null);
        var rows = region == null ? List.<AllocationService.Candidate>of() : candidates.find(region,
                demands.stream().map(AllocationService.Demand::productId).toList(), day, day.plusDays(1));
        var plan = allocation.choose(demands, rows, now, selectedDeadline);
        return new Preview(region, plan.deadline(), rows.stream().map(AllocationService.Candidate::inventoryId)
                .distinct().sorted().toList());
    }

    private static String hash(CreateOrderRequest request, List<CreateOrderRequest.Item> items) {
        StringBuilder canonical = new StringBuilder("POST\n/api/v1/orders\n").append(request.addressId())
                .append('\n').append(request.deliveryDeadline()).append('\n');
        items.forEach(item -> canonical.append(item.productId()).append(':').append(item.quantity()).append('\n'));
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(canonical.toString().getBytes(StandardCharsets.UTF_8)));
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

    record Preview(String region, Instant deadline, List<Long> inventoryIds) {}
}
