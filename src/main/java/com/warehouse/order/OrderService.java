package com.warehouse.order;

import java.util.Comparator;
import java.util.HashSet;
import java.util.List;

import com.warehouse.allocation.AllocationCandidateRepository;
import com.warehouse.allocation.AllocationService;
import com.warehouse.common.ApiException;
import com.warehouse.common.BusinessMetrics;
import com.warehouse.common.WriteSupport;
import com.warehouse.customer.CustomerService;
import com.warehouse.idempotency.IdempotencyService.StoredResponse;
import org.springframework.stereotype.Service;

@Service
public class OrderService {

    private final BusinessMetrics metrics;
    private final CustomerService customers;
    private final AllocationCandidateRepository candidates;
    private final OrderCreationTransaction transaction;

    public OrderService(CustomerService customers, AllocationCandidateRepository candidates,
            OrderCreationTransaction transaction, BusinessMetrics metrics) {
        this.metrics = metrics;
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

        return WriteSupport.retry(metrics, () -> {
            CandidateSelection selection = collectCandidates(customerId, request, demands);
            return transaction.create(customerId, key, hash, request, demands, selection);
        });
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
        return WriteSupport.hash(canonical.toString());
    }

    record CandidateSelection(String region, List<Long> inventoryIds) {}
}
