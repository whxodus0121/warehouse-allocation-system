package com.warehouse.order;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

import com.warehouse.allocation.AllocationCandidateRepository;
import com.warehouse.allocation.AllocationService;
import com.warehouse.common.ApiException;
import com.warehouse.common.BusinessMetrics;
import com.warehouse.customer.CustomerService;
import com.warehouse.idempotency.IdempotencyService;
import com.warehouse.idempotency.IdempotencyService.StoredResponse;
import com.warehouse.inventory.InventoryService;
import com.warehouse.product.ProductService;
import com.warehouse.reservation.ReservationService;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

@Service
public class OrderCreationTransaction {

    private static final String OPERATION = "CREATE_ORDER";

    private final BusinessMetrics metrics;
    private final Clock clock;
    private final CustomerService customers;
    private final ProductService products;
    private final AllocationCandidateRepository candidates;
    private final AllocationService allocation;
    private final InventoryService inventory;
    private final OrderRepository orders;
    private final ReservationService reservations;
    private final IdempotencyService idempotency;
    private final ObjectMapper json;

    public OrderCreationTransaction(Clock clock, CustomerService customers, ProductService products,
            AllocationCandidateRepository candidates, AllocationService allocation, InventoryService inventory,
            OrderRepository orders, ReservationService reservations, IdempotencyService idempotency, ObjectMapper json,
            BusinessMetrics metrics) {
        this.metrics = metrics;
        this.clock = clock;
        this.customers = customers;
        this.products = products;
        this.candidates = candidates;
        this.allocation = allocation;
        this.inventory = inventory;
        this.orders = orders;
        this.reservations = reservations;
        this.idempotency = idempotency;
        this.json = json;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED, rollbackFor = Exception.class)
    public StoredResponse create(long customerId, String key, String hash, CreateOrderRequest request,
            List<AllocationService.Demand> demands, OrderService.CandidateSelection selection) {
        String actor = "CUSTOMER:" + customerId;
        var replay = idempotency.claim(actor, OPERATION, key, hash, clock.instant().truncatedTo(ChronoUnit.MICROS));
        if (replay.isPresent()) return replay.get();

        var address = customers.findOwnedAddress(customerId, request.addressId()).orElseThrow(ApiException::notFound);
        if (!Objects.equals(address.regionCode(), selection.region())) throw ApiException.temporary();
        var productIds = demands.stream().map(AllocationService.Demand::productId).toList();
        var snapshots = products.findActiveProducts(productIds);
        if (snapshots.size() != demands.size()) throw ApiException.invalid("판매 가능한 상품만 주문할 수 있습니다.");

        // Preserve the creation-time anchor before any inventory lock wait.
        Instant created = clock.instant().truncatedTo(ChronoUnit.MICROS);
        Instant expiresAt = created.plus(10, ChronoUnit.MINUTES);

        var items = demands.stream().map(demand -> {
            var snapshot = snapshots.get(demand.productId());
            return new OrderItem(demand.productId(), snapshot.name(), snapshot.unitPrice(), demand.quantity(), 0);
        }).toList();
        BigDecimal total = items.stream().map(item -> item.getUnitPrice().multiply(BigDecimal.valueOf(item.getQuantity())))
                .reduce(BigDecimal.ZERO, BigDecimal::add).setScale(2);
        if (total.precision() > 19) throw ApiException.invalid("주문 금액 범위를 초과했습니다.");

        var shipping = new ShippingAddress(address.recipientName(), address.phoneNumber(), address.address(),
                address.detailAddress(), address.postalCode(), address.regionCode());
        var plan = lockAndPlan(address.regionCode(), productIds, selection.inventoryIds(), demands,
                created, expiresAt, request.deliveryDeadline());
        if (!clock.instant().isBefore(expiresAt)) throw ApiException.temporary();

        inventory.verifyIncoming(plan.allocations().stream().map(AllocationService.Allocation::source));
        Order order = orders.saveAndFlush(new Order(customerId, Order.Status.PENDING, created,
                expiresAt, plan.deadline(), total, shipping, items));
        Map<Long, OrderItem> byProduct = order.getItems().stream().collect(Collectors.toMap(OrderItem::getProductId, item -> item));
        Map<Long, Integer> reserved = new HashMap<>();
        for (var entry : plan.allocations()) {
            if (reservations.hold(byProduct.get(entry.productId()).getId(), entry.source(), entry.quantity())) {
                reserved.merge(entry.productId(), entry.quantity(), Integer::sum);
            }
        }

        if (!clock.instant().isBefore(expiresAt)) throw ApiException.temporary();
        var responseItems = order.getItems().stream().map(item -> {
            int quantity = reserved.getOrDefault(item.getProductId(), 0);
            return new CreateOrderResponse.Item(item.getId(), item.getProductId(), item.getQuantity(), 0,
                    quantity, item.getQuantity() - quantity);
        }).toList();
        boolean available = responseItems.stream().allMatch(item -> item.shortageQuantity() == 0)
                && clock.instant().isBefore(order.getExpiresAt());
        var response = new CreateOrderResponse(order.getId(), order.getStatus(), order.getExpiresAt(),
                order.getDeliveryDeadline(), order.getTotalAmount(), available, responseItems);
        var stored = new StoredResponse(201, json.writeValueAsString(response), "/api/v1/orders/" + order.getId());
        idempotency.complete(actor, OPERATION, key, stored);
        metrics.orderAfterCommit(responseItems.stream().allMatch(item -> item.shortageQuantity() == 0),
                !reserved.isEmpty());
        return stored;
    }

    protected AllocationService.Plan lockAndPlan(String region, List<Long> productIds, List<Long> inventoryIds,
            List<AllocationService.Demand> demands, Instant created, Instant expiresAt, Instant deadline) {
        var through = created.atZone(AllocationService.BUSINESS_ZONE).toLocalDate().plusDays(1);
        if (deadline != null) {
            if (!allocation.defaultDeadlines(created).contains(deadline)) {
                throw ApiException.invalid("배송 기한은 미래의 당일 또는 익일 20시여야 합니다.");
            }
            through = deadline.atZone(AllocationService.BUSINESS_ZONE).toLocalDate();
        }
        var incoming = new HashSet<>(inventory.lockIncoming(
                candidates.findIncomingIds(region, productIds, through)));
        var locked = new HashSet<>(inventory.lockCandidates(inventoryIds));
        Instant currentTime = clock.instant();
        if (!currentTime.isBefore(expiresAt)) throw ApiException.temporary();
        if (deadline != null
                && !allocation.defaultDeadlines(currentTime).contains(deadline)) {
            throw ApiException.invalid("배송 기한은 미래의 당일 또는 익일 20시여야 합니다.");
        }
        var day = currentTime.atZone(AllocationService.BUSINESS_ZONE).toLocalDate();
        if (deadline == null) through = day.plusDays(1);
        var fresh = candidates.find(region, productIds, day, through);
        if (fresh.stream().anyMatch(candidate -> candidate.incomingStockId() == null
                ? !locked.contains(candidate.inventoryId()) : !incoming.contains(candidate.incomingStockId()))) {
            throw ApiException.temporary();
        }
        return allocation.choose(demands, fresh, currentTime, deadline);
    }
}
