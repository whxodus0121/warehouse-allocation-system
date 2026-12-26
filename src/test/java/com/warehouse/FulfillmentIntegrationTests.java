package com.warehouse;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

import com.warehouse.common.ApiException;
import com.warehouse.idempotency.IdempotencyService.StoredResponse;
import com.warehouse.inventory.ReallocationScheduler;
import com.warehouse.inventory.ReceiptService;
import com.warehouse.order.CancellationRequest;
import com.warehouse.order.CancellationService;
import com.warehouse.order.CreateOrderRequest;
import com.warehouse.order.CreateOrderResponse;
import com.warehouse.order.OrderService;
import com.warehouse.order.PaymentService;
import com.warehouse.shipment.ShipmentService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

@Import(ExpirationTestConfiguration.class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"server.address=127.0.0.1", "warehouse.expiration.enabled=false"})
class FulfillmentIntegrationTests {

    @Autowired JdbcClient jdbc;
    @Autowired OrderService orders;
    @Autowired PaymentService payments;
    @Autowired CancellationService cancellations;
    @Autowired ShipmentService shipments;
    @Autowired ReceiptService receipts;
    @Autowired ReallocationScheduler recovery;
    @Autowired ObjectMapper json;

    private ExpirationTestData data;
    private LocalDate tomorrow;
    private long address;

    @BeforeEach
    void setup() {
        data = new ExpirationTestData(jdbc);
        tomorrow = jdbc.sql("SELECT (clock_timestamp() AT TIME ZONE 'Asia/Seoul')::date + 1")
                .query(LocalDate.class).single();
        address = jdbc.sql("""
                INSERT INTO customer_addresses(customer_id,recipient_name,phone_number,address,postal_code,region_code)
                VALUES (?, 'Test', 'TEST', 'Test', '00000', 'TEST') RETURNING id
                """).param(data.customer).query(Long.class).single();
        route(data.warehouse, "PRIMARY");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void partialThenFullCancellationUsesSnapshotPriceAndReplaysExactlyOnce(boolean paid) {
        long stock = data.stock(data.warehouse, data.product, 10, 0);
        jdbc.sql("UPDATE products SET unit_price=12.34").update();
        var order = order("first", 10);
        if (paid) pay(order);
        jdbc.sql("UPDATE products SET unit_price=99.99").update();

        var partial = cancel(order, "part", 3);
        var body = json.readTree(partial.body());
        assertThat(body.path("status").asString()).isEqualTo(paid ? "CONFIRMED" : "PENDING");
        assertThat(new BigDecimal(body.path("cancelledAmount").toString())).isEqualByComparingTo("37.02");
        assertThat(new BigDecimal(body.path("refundAmount").toString())).isEqualByComparingTo(paid ? "37.02" : "0");
        assertThat(cancel(order, "part", 3)).isEqualTo(partial);
        conflict(() -> cancel(order, "part", 2));
        conflict(() -> cancel(order, "excess", 8));
        assertThat(number("SELECT cancelled_quantity FROM order_items")).isEqualTo(3);
        assertThat(data.reserved(stock)).isEqualTo(7);
        assertThat(data.allocated(data.warehouse)).isEqualTo(paid ? 7 : 0);
        assertThat(number("SELECT count(DISTINCT priority_at) FROM reservations")).isOne();
        assertThat(number("SELECT sum(quantity) FROM reservations WHERE status IN ('HELD','CONFIRMED')")).isEqualTo(7);
        assertThat(number("SELECT count(*) FROM shipments WHERE status='READY'")).isEqualTo(paid ? 1 : 0);

        var full = cancel(order, "remainder", 7);
        assertThat(cancel(order, "remainder", 7)).isEqualTo(full);
        conflict(() -> cancel(order, "again", 1));
        assertThat(data.status(order.orderId())).isEqualTo("CANCELLED");
        assertThat(number("SELECT cancelled_quantity FROM order_items")).isEqualTo(10);
        assertThat(data.physical(stock)).isEqualTo(10);
        assertThat(data.reserved(stock)).isZero();
        assertThat(data.allocated(data.warehouse)).isZero();
        assertThat(number("SELECT count(*) FROM shipments WHERE status='CANCELLED'")).isEqualTo(paid ? 1 : 0);
    }

    @Test
    void cancellingOnlyUnsecuredQuantityAllowsPaymentWithoutReleasingHolds() {
        long stock = data.stock(data.warehouse, data.product, 4, 0);
        var order = order("first", 10);
        assertThat(order.paymentAvailable()).isFalse();
        long hold = number("SELECT id FROM reservations");
        cancel(order, "missing", 6);
        assertThat(data.reservationStatus(hold)).isEqualTo("HELD");
        assertThat(data.reserved(stock)).isEqualTo(4);
        pay(order);
        assertThat(data.allocated(data.warehouse)).isEqualTo(4);
        assertThat(data.reservationStatus(hold)).isEqualTo("CONFIRMED");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void mixedCancellationPreservesOnlyTheRemainingShortfallRight(boolean paid) {
        long stock = data.stock(data.warehouse, data.product, 4, 0);
        long lost = lot(data.warehouse, 4);
        long scheduled = lot(data.warehouse, 2);
        var order = order("mixed", 10);
        if (paid) pay(order);
        receive(lost, 0);
        long original = number("SELECT id FROM reservations WHERE status='SHORTFALL'");
        cancel(order, "short", 2);
        assertThat(data.reservationStatus(original)).isEqualTo("SUPERSEDED");
        assertThat(number("SELECT count(*) FROM reallocation_jobs WHERE status='CANCELLED'")).isOne();
        assertThat(number("""
                SELECT r.quantity FROM reservations r JOIN reallocation_jobs j ON j.reservation_id=r.id
                WHERE r.status='SHORTFALL' AND j.status='PENDING'
                  AND r.priority_at=(SELECT priority_at FROM reservations WHERE id=?)
                """, original)).isEqualTo(2);
        assertThat(protectedUnits(data.warehouse)).isEqualTo(2);
        assertThat(data.reserved(stock)).isEqualTo(4);
        assertThat(number("SELECT reserved_quantity FROM incoming_stocks WHERE id=?", scheduled)).isEqualTo(2);
        assertThat(data.allocated(data.warehouse)).isEqualTo(paid ? 6 : 0);

        cancel(order, "rest", 8);
        assertThat(protectedUnits(data.warehouse)).isZero();
        assertThat(number("SELECT count(*) FROM reallocation_jobs WHERE status='CANCELLED'")).isEqualTo(2);
        receive(scheduled, 2);
        recovery.runOnce();
        assertThat(data.status(order.orderId())).isEqualTo("CANCELLED");
        assertThat(data.physical(stock)).isEqualTo(6);
        assertThat(data.reserved(stock)).isZero();
        assertThat(data.allocated(data.warehouse)).isZero();
    }

    @Test
    void partialShortfallCancellationStillAllowsRecoveryOfTheRemainingClaim() {
        long stock = data.stock(data.warehouse, data.product, 0, 0);
        long incoming = lot(data.warehouse, 5);
        var order = order("first", 5);
        pay(order);
        receive(incoming, 0);
        cancel(order, "reduce", 2);
        receive(lot(data.warehouse, 3), 3);
        recovery.runOnce();
        assertThat(number("SELECT count(*) FROM reallocation_jobs WHERE status='COMPLETED'")).isOne();
        assertThat(number("SELECT count(DISTINCT priority_at) FROM reservations")).isOne();
        assertThat(number("SELECT sum(quantity) FROM reservations WHERE status='CONFIRMED'")).isEqualTo(3);
        assertThat(data.reserved(stock)).isEqualTo(3);
        assertThat(data.allocated(data.warehouse)).isEqualTo(3);
    }

    @Test
    void dispatchAndDeliveryAffectOnlyOneShipmentAndDoNotUndoConsumedCapacity() {
        long stock = data.stock(data.warehouse, data.product, 100, 0);
        var first = order("first", 10);
        pay(first);
        var second = order("second", 20);
        pay(second);
        DispatchTestData.schedule(jdbc, data.warehouse, 0);
        long shipment = ready(first, data.warehouse);
        long other = ready(second, data.warehouse);
        assertThat(data.reserved(stock)).isEqualTo(30);
        conflict(() -> shipments.deliver("operator", shipment, "early"));
        var sent = shipments.dispatch("operator", shipment, "send");
        assertThat(sent.status()).isEqualTo(200);
        assertThat(shipments.dispatch("operator", shipment, "send")).isEqualTo(sent);
        conflict(() -> shipments.dispatch("operator", shipment, "duplicate"));
        conflict(() -> shipments.dispatch("operator", other, "send"));
        conflict(() -> cancel(first, "too-late", 1));
        assertThat(data.status(first.orderId())).isEqualTo("SHIPPING");
        assertThat(data.physical(stock)).isEqualTo(90);
        assertThat(data.reserved(stock)).isEqualTo(20);
        assertThat(data.physical(stock) - data.reserved(stock)).isEqualTo(70);
        assertThat(data.allocated(data.warehouse)).isEqualTo(30);
        assertThat(number("SELECT sum(quantity) FROM reservations WHERE status='SHIPPED'")).isEqualTo(10);
        assertThat(number("SELECT count(*) FROM shipments WHERE status='SHIPPED' AND shipped_at IS NOT NULL")).isOne();

        var delivered = shipments.deliver("operator", shipment, "done");
        assertThat(delivered.status()).isEqualTo(200);
        assertThat(shipments.deliver("operator", shipment, "done")).isEqualTo(delivered);
        conflict(() -> shipments.deliver("operator", shipment, "again"));
        conflict(() -> cancel(first, "delivered", 10));
        assertThat(number("""
                SELECT count(*) FROM shipments WHERE status='DELIVERED' AND delivered_at>=shipped_at
                """)).isOne();
        assertThat(data.status(first.orderId())).isEqualTo("DELIVERED");
        assertThat(data.status(second.orderId())).isEqualTo("CONFIRMED");
        assertThat(ready(second, data.warehouse)).isEqualTo(other);
        assertThat(data.physical(stock)).isEqualTo(90);
        assertThat(data.reserved(stock)).isEqualTo(20);
        assertThat(data.allocated(data.warehouse)).isEqualTo(30);
    }

    @Test
    void mixedShipmentCannotDispatchAnyPhysicalUnitsUntilReceipt() {
        long stock = data.stock(data.warehouse, data.product, 6, 0);
        long incoming = lot(data.warehouse, 4);
        var order = order("mixed", 10);
        pay(order);
        DispatchTestData.schedule(jdbc, data.warehouse, 0);
        long shipment = ready(order, data.warehouse);
        conflict(() -> shipments.dispatch("operator", shipment, "send"));
        assertThat(data.physical(stock)).isEqualTo(6);
        assertThat(data.reserved(stock)).isEqualTo(6);
        assertThat(data.status(order.orderId())).isEqualTo("CONFIRMED");
        assertThat(ready(order, data.warehouse)).isEqualTo(shipment);
        receive(incoming, 4);
        assertThat(shipments.dispatch("operator", shipment, "send").status()).isEqualTo(200);
        assertThat(data.physical(stock)).isZero();
        assertThat(data.reserved(stock)).isZero();
        assertThat(data.allocated(data.warehouse)).isEqualTo(10);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void splitOrderFinishesOnlyAfterRemainingUnitsAreDeliveredOrCancelled(boolean cancelRest) {
        long first = data.stock(data.warehouse, data.product, 6, 0);
        long other = data.warehouse();
        route(other, "ALTERNATIVE");
        long second = data.stock(other, data.product, 4, 0);
        var order = order("split", 10);
        pay(order);
        long remaining = ready(order, other);
        dispatchAndDeliver(ready(order, data.warehouse));
        assertThat(data.status(order.orderId())).isEqualTo("SHIPPING");
        assertThat(data.physical(first)).isZero();
        assertThat(data.physical(second)).isEqualTo(4);
        assertThat(data.reserved(second)).isEqualTo(4);
        conflict(() -> cancel(order, "excess", 5));
        if (cancelRest) cancel(order, "remaining", 4);
        else dispatchAndDeliver(remaining);
        assertThat(data.status(order.orderId())).isEqualTo("DELIVERED");
        assertThat(data.physical(second)).isEqualTo(cancelRest ? 4 : 0);
        assertThat(data.reserved(second)).isZero();
        assertThat(data.allocated(data.warehouse)).isEqualTo(6);
        assertThat(data.allocated(other)).isEqualTo(cancelRest ? 0 : 4);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void shippingOrderStillOwnsMissingUnitsEvenWhenEveryExistingShipmentIsClosed(boolean cancelRest) {
        data.stock(data.warehouse, data.product, 6, 0);
        long other = data.warehouse();
        route(other, "ALTERNATIVE");
        long stock = data.stock(other, data.product, 0, 0);
        long incoming = lot(other, 4);
        var order = order("split", 10);
        pay(order);
        long first = ready(order, data.warehouse);
        DispatchTestData.schedule(jdbc, data.warehouse, 0);
        assertThat(shipments.dispatch("operator", first, "send").status()).isEqualTo(200);
        receive(incoming, 0);
        assertThat(data.allocated(other)).isZero();
        assertThat(shipments.deliver("operator", first, "done").status()).isEqualTo(200);
        assertThat(number("SELECT count(*) FROM shipments WHERE status='READY'")).isZero();
        assertThat(data.status(order.orderId())).isEqualTo("SHIPPING");
        assertThat(protectedUnits(other)).isEqualTo(4);
        receive(lot(other, 4), 4);
        assertThat(order("competing", 4).items().getFirst().reservedQuantity()).isZero();
        if (cancelRest) {
            cancel(order, "remainder", 4);
            recovery.runOnce();
            assertThat(data.allocated(other)).isZero();
            assertThat(data.physical(stock)).isEqualTo(4);
            assertThat(number("SELECT count(*) FROM reallocation_jobs WHERE status='CANCELLED'")).isOne();
        } else {
            recovery.runOnce();
            assertThat(data.status(order.orderId())).isEqualTo("SHIPPING");
            assertThat(data.allocated(other)).isEqualTo(4);
            assertThat(data.reserved(stock)).isEqualTo(4);
            assertThat(number("SELECT count(*) FROM reallocation_jobs WHERE status='COMPLETED'")).isOne();
            dispatchAndDeliver(ready(order, other));
            assertThat(data.physical(stock)).isZero();
        }
        assertThat(data.status(order.orderId())).isEqualTo("DELIVERED");
        assertThat(data.reserved(stock)).isZero();
        assertThat(protectedUnits(other)).isZero();
    }

    @Test
    void cancellingOneProductDoesNotCancelSharedShipmentOrOverstateDelivery() {
        long otherProduct = data.product();
        long kept = data.stock(data.warehouse, data.product, 4, 0);
        long removed = data.stock(data.warehouse, otherProduct, 3, 0);
        var order = create("both", List.of(new CreateOrderRequest.Item(data.product, 4),
                new CreateOrderRequest.Item(otherProduct, 3)));
        pay(order);
        long shipment = ready(order, data.warehouse);
        long otherItem = order.items().stream().filter(i -> i.productId() == otherProduct)
                .findFirst().orElseThrow().orderItemId();
        var request = new CancellationRequest(List.of(new CancellationRequest.Item(otherItem, 3)));
        assertThat(cancellations.cancel(data.customer, order.orderId(), "remove", request).status()).isEqualTo(200);
        assertThat(ready(order, data.warehouse)).isEqualTo(shipment);
        assertThat(data.allocated(data.warehouse)).isEqualTo(4);
        dispatchAndDeliver(shipment);
        assertThat(data.status(order.orderId())).isEqualTo("DELIVERED");
        assertThat(data.physical(kept)).isZero();
        assertThat(data.physical(removed)).isEqualTo(3);
        assertThat(data.reserved(removed)).isZero();
    }

    private void route(long warehouse, String type) {
        jdbc.sql("""
                INSERT INTO warehouse_delivery_regions(warehouse_id,region_code,distance_km,estimated_minutes,region_type)
                VALUES (?, 'TEST', 5, 30, ?)
                """).params(warehouse, type).update();
        jdbc.sql("UPDATE warehouse_capacities SET capacity_date=?,allocated_capacity=0 WHERE warehouse_id=?")
                .params(tomorrow, warehouse).update();
    }

    private long lot(long warehouse, int quantity) {
        return number("""
                INSERT INTO incoming_stocks(warehouse_id,product_id,expected_quantity,expected_arrival_at,status)
                VALUES (?,?,?,? AT TIME ZONE 'Asia/Seoul','SCHEDULED') RETURNING id
                """, warehouse, data.product, quantity, tomorrow.atTime(10, 0));
    }

    private void receive(long incoming, int quantity) {
        assertThat(receipts.receive("operator", incoming, "receive-" + incoming, quantity).status()).isEqualTo(200);
    }

    private long protectedUnits(long warehouse) {
        return number("SELECT protected_quantity(?,?,NULL)", warehouse, data.product);
    }

    private CreateOrderResponse order(String key, int quantity) {
        return create(key, List.of(new CreateOrderRequest.Item(data.product, quantity)));
    }

    private CreateOrderResponse create(String key, List<CreateOrderRequest.Item> items) {
        var result = orders.create(data.customer, key, new CreateOrderRequest(address, items, null));
        return json.readValue(result.body(), CreateOrderResponse.class);
    }

    private void pay(CreateOrderResponse order) {
        assertThat(payments.pay(data.customer, order.orderId(), "pay-" + order.orderId()).status()).isEqualTo(200);
    }

    private StoredResponse cancel(CreateOrderResponse order, String key, int quantity) {
        var request = new CancellationRequest(List.of(
                new CancellationRequest.Item(order.items().getFirst().orderItemId(), quantity)));
        var response = cancellations.cancel(data.customer, order.orderId(), key, request);
        assertThat(response.status()).isEqualTo(200);
        return response;
    }

    private long ready(CreateOrderResponse order, long warehouse) {
        return number("SELECT id FROM shipments WHERE order_id=? AND warehouse_id=? AND status='READY'",
                order.orderId(), warehouse);
    }

    private void dispatchAndDeliver(long shipment) {
        DispatchTestData.schedule(jdbc, number("SELECT warehouse_id FROM shipments WHERE id=?", shipment), 0);
        assertThat(shipments.dispatch("operator", shipment, "send-" + shipment).status()).isEqualTo(200);
        assertThat(shipments.deliver("operator", shipment, "done-" + shipment).status()).isEqualTo(200);
    }

    private void conflict(Runnable request) {
        assertThat(assertThrows(ApiException.class, request::run).status().value()).isEqualTo(409);
    }

    private long number(String sql, Object... args) {
        return jdbc.sql(sql).params(args).query(Long.class).single();
    }
}
