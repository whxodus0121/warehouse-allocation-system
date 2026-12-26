package com.warehouse.inventory;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.ThreadLocalRandom;

import com.warehouse.allocation.AllocationCandidateRepository;
import com.warehouse.allocation.AllocationService;
import com.warehouse.allocation.AllocationService.Candidate;
import com.warehouse.allocation.PaymentPlanner;
import com.warehouse.allocation.PaymentPlanner.Part;
import com.warehouse.common.ApiException;
import com.warehouse.inventory.ReallocationRepository.Claim;
import com.warehouse.inventory.ReallocationRepository.Job;
import com.warehouse.inventory.ReallocationRepository.Order;
import com.warehouse.reservation.PaymentReservationRepository.Hold;
import com.warehouse.reservation.Reservation;
import com.warehouse.reservation.ReservationRepository;
import com.warehouse.shipment.Shipment;
import com.warehouse.shipment.ShipmentRepository;
import com.warehouse.warehouse.WarehouseCapacityRepository;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class ReallocationTransaction {

    private final ReallocationRepository jobs;
    private final AllocationCandidateRepository candidates;
    private final InventoryService inventory;
    private final WarehouseCapacityRepository capacities;
    private final PaymentPlanner planner;
    private final ReservationRepository reservations;
    private final ShipmentRepository shipments;

    @Value("${warehouse.reallocation.batch-size}") private int batchSize;
    @Value("${warehouse.reallocation.resource-delay-seconds}") private int resourceDelay;
    @Value("${warehouse.reallocation.base-delay-seconds}") private int baseDelay;
    @Value("${warehouse.reallocation.max-delay-seconds}") private int maxDelay;
    @Value("${warehouse.reallocation.max-attempts}") private int maxAttempts;

    ReallocationTransaction(ReallocationRepository jobs, AllocationCandidateRepository candidates,
            InventoryService inventory, WarehouseCapacityRepository capacities, PaymentPlanner planner,
            ReservationRepository reservations, ShipmentRepository shipments) {
        this.jobs = jobs;
        this.candidates = candidates;
        this.inventory = inventory;
        this.capacities = capacities;
        this.planner = planner;
        this.reservations = reservations;
        this.shipments = shipments;
    }

    List<Job> due(Long id) {
        return jobs.due(id, batchSize);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW, isolation = Isolation.READ_COMMITTED)
    public void recover(Job job) {
        var locked = jobs.lockOrder(job.orderId());
        if (locked.isEmpty()) return;
        var order = locked.get();
        boolean paid = "CONFIRMED".equals(order.status()) || "SHIPPING".equals(order.status());
        jobs.lockItems(job.orderId());
        var claim = jobs.claim(job, false);
        if ("CANCELLED".equals(order.status()) || "EXPIRED".equals(order.status())
                || "CANCELLED".equals(claim.status()) || "EXPIRED".equals(claim.status())) {
            if (jobs.lockJob(job)) jobs.finish(job.id(), "CANCELLED", null);
            return;
        }
        if ((!paid && !"PENDING".equals(order.status())) || !"SHORTFALL".equals(claim.status()) || !claim.valid()) {
            throw new IllegalStateException("Invalid shortfall");
        }

        var routes = lockRoutes(job, order, claim);
        if (!jobs.claim(job, true).equals(claim)) throw ApiException.temporary();
        var ready = new HashMap<Long, Long>();
        if (paid) jobs.ready(job.orderId()).forEach(row -> ready.putIfAbsent(row.capacityId(), row.id()));
        // The job is always last. A second worker must not hold it while waiting for the order.
        if (!jobs.lockJob(job)) return;

        var now = jobs.now();
        if (!paid && !now.isBefore(order.expiresAt())) {
            jobs.finish(job.id(), "CANCELLED", null);
            return;
        }
        if (!now.isBefore(order.deliveryDeadline())) {
            jobs.finish(job.id(), "FAILED", "DEADLINE_PASSED");
            return;
        }

        // The historical lot is RECEIVED, so none of its units are retained by the payment planner.
        var missing = new Hold(job.reservationId(), claim.orderItemId(), claim.productId(), null,
                claim.quantity(), claim.priorityAt(), true, 0, claim.incomingStockId());
        List<Part> parts;
        try {
            parts = planner.plan(List.of(missing), routes, now.toInstant(), order.deliveryDeadline().toInstant(),
                    ready.keySet());
        } catch (ApiException unavailable) {
            if (!"CAPACITY_UNAVAILABLE".equals(unavailable.code())) throw unavailable;
            var limit = !paid && order.expiresAt().isBefore(order.deliveryDeadline())
                    ? order.expiresAt() : order.deliveryDeadline();
            var next = now.plusSeconds(resourceDelay);
            jobs.defer(job.id(), next.isAfter(limit) ? limit : next);
            return;
        }
        inventory.verifyIncoming(parts.stream().map(p -> p.route().source()));
        for (var part : parts) {
            if (!inventory.reserve(part.route().source(), part.quantity(), job.reservationId())) {
                throw ApiException.temporary();
            }
        }
        if (paid) allocateCapacity(parts);
        jobs.transition(job.reservationId(), parts.size() == 1 ? "REALLOCATED" : "SUPERSEDED");
        for (var part : parts) {
            var route = part.route();
            Long shipmentId = paid ? ready.computeIfAbsent(route.capacityId(), id ->
                    shipments.save(new Shipment(job.orderId(), route.warehouseId(), route.capacityDate(),
                            null, null, null, Shipment.Status.READY)).getId()) : null;
            reservations.save(new Reservation(claim.orderItemId(), route.inventoryId(), route.incomingStockId(),
                    shipmentId, part.quantity(), paid ? Reservation.Status.CONFIRMED : Reservation.Status.HELD,
                    now.toInstant(), claim.priorityAt().toInstant()));
        }
        jobs.finish(job.id(), "COMPLETED", null);
    }

    private List<Candidate> lockRoutes(Job job, Order order, Claim claim) {
        var products = List.of(claim.productId());
        var start = jobs.now().atZoneSameInstant(AllocationService.BUSINESS_ZONE).toLocalDate();
        var end = order.deliveryDeadline().atZoneSameInstant(AllocationService.BUSINESS_ZONE).toLocalDate();
        var incomingIds = new TreeSet<>(candidates.findIncomingIds(order.regionCode(), products, end));
        incomingIds.add(claim.incomingStockId());
        var incoming = new HashSet<>(inventory.lockIncoming(List.copyOf(incomingIds)));
        var inventoryIds = new TreeSet<>(candidates.findInventoryIds(order.regionCode(), products));
        // Even an alternative-only plan releases the protection on this original inventory row.
        inventoryIds.add(claim.originId());
        var physical = new HashSet<>(inventory.lockCandidates(List.copyOf(inventoryIds)));
        if (!incoming.contains(claim.incomingStockId()) || !physical.contains(claim.originId())) {
            throw ApiException.temporary();
        }
        var ids = candidates.find(order.regionCode(), products, start, end, job.reservationId()).stream()
                .map(Candidate::capacityId).distinct().sorted().toList();
        var capacity = new HashSet<>(capacities.lockByIds(ids));
        var fresh = candidates.find(order.regionCode(), products, start, end, job.reservationId());
        if (fresh.stream().anyMatch(c -> !capacity.contains(c.capacityId()) || (c.incomingStockId() == null
                ? !physical.contains(c.inventoryId()) : !incoming.contains(c.incomingStockId())))) {
            throw ApiException.temporary();
        }
        return fresh;
    }

    private void allocateCapacity(List<Part> parts) {
        Map<Long, Integer> totals = new TreeMap<>();
        for (var part : parts) totals.merge(part.route().capacityId(), part.quantity(), Math::addExact);
        totals.forEach((id, quantity) -> {
            if (capacities.increaseAllocatedCapacity(id, quantity) != 1) throw ApiException.temporary();
        });
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW, isolation = Isolation.READ_COMMITTED)
    public void recordFailure(long jobId, int expectedRetryCount, boolean transientFailure) {
        boolean stop = !transientFailure || expectedRetryCount >= maxAttempts - 1;
        double delay = Math.scalb((double) baseDelay, expectedRetryCount)
                * ThreadLocalRandom.current().nextDouble(0.8, 1.2);
        jobs.failure(jobId, expectedRetryCount, transientFailure ? "DB_ERROR" : "INVALID_STATE",
                stop, Math.round(Math.min(maxDelay, delay) * 1000));
    }
}
