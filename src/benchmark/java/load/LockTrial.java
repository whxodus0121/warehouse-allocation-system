package load;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.function.Consumer;
import java.util.stream.Collectors;

import com.warehouse.allocation.AllocationCandidateRepository;
import com.warehouse.allocation.AllocationService;
import com.warehouse.allocation.AllocationService.Allocation;
import com.warehouse.allocation.AllocationService.Candidate;
import com.warehouse.allocation.AllocationService.Demand;
import com.warehouse.allocation.AllocationService.Plan;
import com.warehouse.common.ApiException;
import com.warehouse.common.BusinessMetrics;
import com.warehouse.customer.CustomerService;
import com.warehouse.idempotency.IdempotencyService;
import com.warehouse.idempotency.IdempotencyService.StoredResponse;
import com.warehouse.inventory.IncomingStockRepository;
import com.warehouse.inventory.InventoryRepository;
import com.warehouse.inventory.InventoryService;
import com.warehouse.inventory.StockSource;
import com.warehouse.order.CreateOrderRequest;
import com.warehouse.order.OrderCreationTransaction;
import com.warehouse.order.OrderRepository;
import com.warehouse.order.OrderService;
import com.warehouse.product.ProductService;
import com.warehouse.reservation.ReservationService;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.transaction.TransactionExecution;
import org.springframework.transaction.TransactionExecutionListener;
import tools.jackson.databind.ObjectMapper;

import static com.warehouse.allocation.AllocationService.BUSINESS_ZONE;

// Explicitly loaded in the disposable benchmark and its tests only.
@Import(LockTrial.TrialOrderCreationTransaction.class)
public class LockTrial implements TransactionExecutionListener {
    enum Policy {
        A(0), B(1), C(2);
        final int limit;
        Policy(int limit) { this.limit = limit; }
    }

    static final class Trace {
        int attempts, selective, full, targets, acquired, rollbacks;
        long start, txNs, preNs, lockNs, lockedAt, verifyNs;
        boolean selected;
        Plan plan;
    }

    private final ThreadLocal<Trace> current = new ThreadLocal<>();
    final ConcurrentLinkedQueue<Trace> results = new ConcurrentLinkedQueue<>();
    private volatile Policy policy = Policy.A;
    Consumer<Plan> beforeLock = plan -> {};
    Consumer<List<StockSource>> onLock;

    void reset(Policy next) {
        policy = next;
        results.clear();
    }

    void report(Map<String,Object> out) {
        long requests = results.size();
        if (requests != (int)out.get("orders")) throw new IllegalStateException("Request count");
        long retried = 0, exhausted = 0;
        long retries = 0, selected = 0, full = 0, attempts = 0, fallback = 0;
        long targets = 0, acquired = 0, pre = 0, lock = 0, verify = 0, transaction = 0;
        long split = 0, shipments = 0;
        double distance = 0;
        for (var t : results) {
            if (t.attempts > 3 || t.attempts != t.rollbacks + 1 || t.plan == null
                    || t.attempts != t.full + t.selective || t.targets != t.acquired)
                throw new IllegalStateException("Attempts="+t.attempts+" rollbacks="+t.rollbacks+" plan="+(t.plan!=null)
                        +" full="+t.full+" selective="+t.selective+" rows="+t.acquired+"/"+t.targets);
            attempts += t.selective;
            if (t.selected) selected++;
            else if (t.selective > 0) fallback++;
            full += t.full;
            if (t.rollbacks > 0) retried++;
            if (!t.selected && t.selective > 0 && t.selective == policy.limit) exhausted++;
            retries += t.rollbacks;
            targets += t.targets;
            acquired += t.acquired;
            pre += t.preNs;
            lock += t.lockNs;
            verify += t.verifyNs;
            transaction += t.txNs;
            shipments += t.plan.expectedShipments();
            if (t.plan.expectedShipments() > 1) split++;
            distance += t.plan.distanceKm().doubleValue();
        }
        if (requests + retries != ((Number)out.get("write_attempts")).longValue())
            throw new IllegalStateException("Transaction count");
        double divisor = requests * 1e6;
        out.put("strategy", policy);
        out.put("selective_attempts", attempts);
        out.put("selective_success", selected);
        out.put("full_attempts", full);
        out.put("fallback", fallback);
        out.put("retries", retries);
        out.put("retried_requests", retried);
        out.put("budget_fallback", exhausted);
        out.put("target_rows", targets);
        out.put("locked_rows", acquired);
        out.put("pre_ms", pre / divisor);
        out.put("lock_ms", lock / divisor);
        out.put("verify_ms", verify / divisor);
        out.put("tx_ms", transaction / divisor);
        out.put("shipments", shipments);
        out.put("split_orders", split);
        out.put("distance_km", distance);
    }

    @Bean @Primary
    OrderService measuredOrders(CustomerService customers, AllocationCandidateRepository candidates,
            OrderCreationTransaction transaction, BusinessMetrics metrics) {
        // Boot registers TransactionExecutionListener beans on the transaction manager.
        return new OrderService(customers, candidates, transaction, metrics) {
            @Override public StoredResponse create(long customer, String key, CreateOrderRequest request) {
                var trace = new Trace();
                current.set(trace);
                try {
                    return super.create(customer, key, request);
                } finally {
                    current.remove();
                    results.add(trace);
                }
            }
        };
    }

    private Trace trace(TransactionExecution tx) {
        return tx.getTransactionName().endsWith("OrderCreationTransaction.create") ? current.get() : null;
    }

    @Override public void beforeBegin(TransactionExecution tx) {
        var t = trace(tx);
        if (t == null) return;
        t.start = System.nanoTime();
        t.attempts++;
        t.selected = false;
        t.plan = null;
        t.lockedAt = 0;
    }

    @Override public void afterCommit(TransactionExecution tx, Throwable failure) {
        var t = trace(tx);
        if (t != null) t.txNs += System.nanoTime() - t.start;
    }

    @Override public void afterRollback(TransactionExecution tx, Throwable failure) {
        var t = trace(tx);
        if (t != null) {
            t.txNs += System.nanoTime() - t.start;
            t.rollbacks++;
        }
    }

    @Bean @Primary
    InventoryService measuredInventory(InventoryRepository inventory, IncomingStockRepository incoming) {
        return new InventoryService(inventory, incoming) {
            @Override public List<Long> lockIncoming(List<Long> ids) { return lock(ids, true); }
            @Override public List<Long> lockCandidates(List<Long> ids) { return lock(ids, false); }

            private List<Long> lock(List<Long> ids, boolean inbound) {
                var t = current.get();
                if (t != null) t.targets += ids.size();
                long start = System.nanoTime();
                var rows = inbound ? super.lockIncoming(ids) : super.lockCandidates(ids);
                if (t != null) {
                    t.lockedAt = System.nanoTime();
                    t.lockNs += t.lockedAt - start;
                    t.acquired += rows.size();
                    if (onLock != null && !rows.isEmpty())
                        onLock.accept(rows.stream().map(id -> inbound
                                ? new StockSource(null, id) : new StockSource(id, null)).toList());
                }
                return rows;
            }

            @Override public boolean reserve(StockSource source, int quantity) {
                boolean held = super.reserve(source, quantity);
                var t = current.get();
                if (!held && t != null && t.selected) throw ApiException.temporary();
                return held;
            }
        };
    }

    @Primary
    static class TrialOrderCreationTransaction extends OrderCreationTransaction {
        private final LockTrial trial;
        private final Clock clock;
        private final AllocationCandidateRepository candidates;
        private final AllocationService allocation;
        private final InventoryService inventory;

        TrialOrderCreationTransaction(LockTrial trial, Clock clock, CustomerService customers, ProductService products,
                AllocationCandidateRepository candidates, AllocationService allocation, InventoryService inventory,
                OrderRepository orders, ReservationService reservations, IdempotencyService idempotency, ObjectMapper json,
                BusinessMetrics metrics) {
            super(clock, customers, products, candidates, allocation, inventory, orders, reservations, idempotency, json, metrics);
            this.trial = trial;
            this.clock = clock;
            this.candidates = candidates;
            this.allocation = allocation;
            this.inventory = inventory;
        }

        @Override
        protected Plan lockAndPlan(String region, List<Long> products, List<Long> ids, List<Demand> demands,
                Instant created, Instant expires, Instant deadline) {
            Trace t = trial.current.get();
            if (t == null || t.attempts < 1) throw new IllegalStateException("Missing transaction observation");
            try {
                // Count all attempts against the existing three-transaction budget, including deadlocks.
                if (t.attempts <= trial.policy.limit) {
                    long start = System.nanoTime();
                    if (deadline != null && !allocation.defaultDeadlines(created).contains(deadline))
                        throw ApiException.invalid("배송 기한은 미래의 당일 또는 익일 20시여야 합니다.");
                    var from = created.atZone(BUSINESS_ZONE).toLocalDate();
                    var through = deadline == null ? from.plusDays(1) : deadline.atZone(BUSINESS_ZONE).toLocalDate();
                    var proposal = allocation.choose(demands, candidates.find(region, products, from, through),
                            created, deadline);
                    t.preNs += System.nanoTime() - start;
                    if (proposal.allocations().stream().mapToLong(Allocation::quantity).sum()
                            == demands.stream().mapToLong(Demand::quantity).sum()) {
                        t.selected = true;
                        t.selective++;
                        trial.beforeLock.accept(proposal);
                        return t.plan = validate(region, products, demands, proposal, expires);
                    }
                }
                t.full++;
                return t.plan = super.lockAndPlan(region, products, ids, demands, created, expires, deadline);
            } finally {
                if (t.lockedAt != 0) t.verifyNs += System.nanoTime() - t.lockedAt;
            }
        }

        private Plan validate(String region, List<Long> products, List<Demand> demands, Plan proposal, Instant expires) {
            var sources = proposal.allocations().stream().map(AllocationService.Allocation::source).toList();
            var inbound = sources.stream().map(StockSource::incomingStockId).filter(Objects::nonNull).distinct().sorted().toList();
            var physical = sources.stream().map(StockSource::inventoryId).filter(Objects::nonNull).distinct().sorted().toList();
            if (!inventory.lockIncoming(inbound).equals(inbound) || !inventory.lockCandidates(physical).equals(physical))
                throw ApiException.temporary();

            var now = clock.instant();
            if (!now.isBefore(expires) || !allocation.defaultDeadlines(now).contains(proposal.deadline()))
                throw ApiException.temporary();
            var limits = proposal.allocations().stream()
                    .collect(Collectors.toMap(Allocation::source, Allocation::quantity));
            var fresh = candidates.find(region, products, now.atZone(BUSINESS_ZONE).toLocalDate(),
                    proposal.deadline().atZone(BUSINESS_ZONE).toLocalDate()).stream()
                    .filter(c -> limits.containsKey(c.source()))
                    .map(c -> limit(c, limits.get(c.source()))).toList();
            // Never extend the proposed deadline or substitute an unlocked source.
            var checked = allocation.plan(demands, fresh, now, proposal.deadline());
            if (!checked.allocations().equals(proposal.allocations())) throw ApiException.temporary();
            return checked;
        }

        // Extra stock released by another transaction must not change the proposed split.
        private Candidate limit(Candidate c, int quantity) {
            if (c.availableQuantity() <= quantity) return c;
            return new Candidate(c.inventoryId(), c.productId(), c.warehouseId(), quantity, c.capacityId(),
                    c.capacityDate(), c.availableCapacity(), c.primaryRegion(), c.distanceKm(),
                    c.estimatedMinutes(), c.incomingStockId(), c.expectedArrivalAt());
        }
    }
}
