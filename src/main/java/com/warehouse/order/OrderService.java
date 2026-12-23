package com.warehouse.order;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.SQLException;
import java.util.Comparator;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Supplier;

import com.warehouse.allocation.AllocationCandidateRepository;
import com.warehouse.allocation.AllocationService;
import com.warehouse.common.ApiException;
import com.warehouse.customer.CustomerService;
import com.warehouse.idempotency.IdempotencyService.StoredResponse;
import org.springframework.stereotype.Service;

@Service
public class OrderService {

    private final CustomerService customers;
    private final AllocationCandidateRepository candidates;
    private final OrderCreationTransaction transaction;

    public OrderService(CustomerService customers, AllocationCandidateRepository candidates,
            OrderCreationTransaction transaction) {
        this.customers = customers;
        this.candidates = candidates;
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

        return retry(() -> {
            CandidateSelection selection = collectCandidates(customerId, request, demands);
            return transaction.create(customerId, key, hash, request, demands, selection);
        });
    }

    static StoredResponse retry(Supplier<StoredResponse> write) {
        for (int attempt = 0; ; attempt++) {
            try {
                return write.get();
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

    private CandidateSelection collectCandidates(long customerId, CreateOrderRequest request,
            List<AllocationService.Demand> demands) {
        String region = customers.findOwnedAddress(customerId, request.addressId())
                .map(CustomerService.AddressSnapshot::regionCode).orElse(null);
        var ids = region == null ? List.<Long>of() : candidates.findInventoryIds(region,
                demands.stream().map(AllocationService.Demand::productId).toList());
        return new CandidateSelection(region, ids.stream().distinct().sorted().toList());
    }

    private static String hash(CreateOrderRequest request, List<CreateOrderRequest.Item> items) {
        StringBuilder canonical = new StringBuilder("POST\n/api/v1/orders\n").append(request.addressId())
                .append('\n').append(request.deliveryDeadline()).append('\n');
        items.forEach(item -> canonical.append(item.productId()).append(':').append(item.quantity()).append('\n'));
        return hash(canonical.toString());
    }

    static String hash(String canonical) {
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

    record CandidateSelection(String region, List<Long> inventoryIds) {}
}
