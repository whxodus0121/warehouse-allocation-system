package com.warehouse;

import java.time.LocalDate;
import java.util.List;

import com.warehouse.common.ApiException;
import com.warehouse.inventory.IncomingStockRepository;
import com.warehouse.inventory.ReceiptService;
import com.warehouse.order.CreateOrderRequest;
import com.warehouse.order.CreateOrderResponse;
import com.warehouse.order.OrderExpirationTransaction;
import com.warehouse.order.OrderService;
import com.warehouse.order.PaymentService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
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
class IncomingAllocationTests {

    @Autowired JdbcClient jdbc;
    @Autowired ObjectMapper json;
    @Autowired OrderService orders;
    @Autowired PaymentService payments;
    @Autowired OrderExpirationTransaction expiration;
    @Autowired IncomingStockRepository incoming;
    @Autowired ReceiptService receipts;

    private ExpirationTestData data;
    private long address;
    private LocalDate tomorrow;

    @BeforeEach
    void setup() {
        data = new ExpirationTestData(jdbc);
        tomorrow = jdbc.sql("SELECT (clock_timestamp() AT TIME ZONE 'Asia/Seoul')::date + 1")
                .query(LocalDate.class).single();
        address = jdbc.sql("""
                INSERT INTO customer_addresses(customer_id, recipient_name, phone_number, address, postal_code, region_code)
                VALUES (?, 'Test', 'TEST', 'Test', '00000', 'TEST') RETURNING id
                """).param(data.customer).query(Long.class).single();
        jdbc.sql("""
                INSERT INTO warehouse_delivery_regions(warehouse_id,region_code,distance_km,estimated_minutes,region_type)
                VALUES (?, 'TEST', 5, 30, 'PRIMARY')
                """).param(data.warehouse).update();
        jdbc.sql("UPDATE warehouse_capacities SET capacity_date=?, allocated_capacity=0").param(tomorrow).update();
    }

    @Test
    void corruptedIncomingCounterBlocksPaymentAndExpirationUntilReconciled() {
        long id = lot(5, 10);
        long order = create(3).orderId();
        jdbc.sql("UPDATE incoming_stocks SET reserved_quantity=4").update();
        assertThat(assertThrows(ApiException.class, () -> payments.pay(data.customer, order, "pay")).code())
                .isEqualTo("INVALID_STATE");
        jdbc.sql("UPDATE orders SET created_at=clock_timestamp()-interval '11 minutes', expires_at=clock_timestamp()-interval '1 minute'").update();
        assertThrows(ApiException.class, () -> expiration.expire(order));
        assertThat(data.status(order)).isEqualTo("PENDING");
        assertThat(reserved(id)).isEqualTo(4);
        assertThat(data.allocated(data.warehouse)).isZero();
        assertThat(number("SELECT sum(quantity) FROM reservations WHERE status='HELD'")).isEqualTo(3);
        jdbc.sql("UPDATE incoming_stocks SET reserved_quantity=3").update();
        assertThat(expiration.expire(order)).isTrue();
        assertThat(reserved(id)).isZero();
    }

    @Test
    void physicalFirstThenEarliestLotsEvenWithOverlappingIdsAndOneShipment() {
        long stock = data.stock(data.warehouse, data.product, 3, 0);
        long late = lot(6, 14);
        long early = lot(4, 10);
        assertThat(stock).isEqualTo(late);
        jdbc.sql("UPDATE incoming_stocks SET status='DELAYED' WHERE id=?").param(early).update();
        var order = create(9);
        assertThat(order.paymentAvailable()).isTrue();
        assertThat(data.reserved(stock)).isEqualTo(3);
        assertThat(reserved(early)).isEqualTo(4);
        assertThat(reserved(late)).isEqualTo(2);
        assertThat(data.allocated(data.warehouse)).isZero();
        assertThat(payments.pay(data.customer, order.orderId(), "pay").status()).isEqualTo(200);
        assertThat(data.physical(stock)).isEqualTo(3);
        assertThat(data.allocated(data.warehouse)).isEqualTo(9);
        assertThat(number("SELECT count(DISTINCT shipment_id) FROM reservations WHERE status='CONFIRMED'")).isOne();
        assertThat(number("SELECT sum(quantity) FROM reservations WHERE incoming_stock_id IS NOT NULL")).isEqualTo(6);
        var before = jdbc.sql("SELECT id, created_at, priority_at, shipment_id FROM reservations ORDER BY id")
                .query().listOfRows();
        receipts.receive("operator", early, "first", 4);
        receipts.receive("operator", late, "second", 2);
        assertThat(jdbc.sql("SELECT id, created_at, priority_at, shipment_id FROM reservations ORDER BY id")
                .query().listOfRows()).isEqualTo(before);
        assertThat(number("SELECT sum(quantity) FROM reservations WHERE status='CONFIRMED' AND inventory_id IS NOT NULL"))
                .isEqualTo(9);
        assertThat(data.physical(stock)).isEqualTo(9);
        assertThat(data.reserved(stock)).isEqualTo(9);
        assertThat(data.allocated(data.warehouse)).isEqualTo(9);
    }

    @Test
    void closedUndatedPastAndLateLotsAreUnavailable() {
        long expired = lot(3, 10);
        jdbc.sql("UPDATE incoming_stocks SET expected_arrival_at=clock_timestamp()-interval '1 minute' WHERE id=?")
                .param(expired).update();
        jdbc.sql("UPDATE incoming_stocks SET status='CANCELLED' WHERE id=?").param(lot(3, 10)).update();
        jdbc.sql("UPDATE incoming_stocks SET status='DELAYED', expected_arrival_at=NULL WHERE id=?")
                .param(lot(3, 10)).update();
        receipts.receive("operator", lot(3, 10), "empty", 0);
        lot(3, 17);
        assertThat(incoming.increaseReservedQuantity(expired, 1)).isZero();
        assertThat(create(1).items().getFirst().shortageQuantity()).isOne();
        assertThat(number("SELECT sum(reserved_quantity) FROM incoming_stocks")).isZero();
    }

    @Test
    void paymentRejectsDelayedHoldThenCanReplaceItFromTwoLotsSharingCapacity() {
        long original = lot(5, 10);
        var order = create(5);
        assertThat(order.paymentAvailable()).isTrue();
        jdbc.sql("UPDATE incoming_stocks SET status='DELAYED', expected_arrival_at=expected_arrival_at+interval '1 day'")
                .update();
        assertThat(assertThrows(ApiException.class, () -> payments.pay(data.customer, order.orderId(), "pay"))
                .code()).isEqualTo("CAPACITY_UNAVAILABLE");
        assertThat(reserved(original)).isEqualTo(5);
        assertThat(data.allocated(data.warehouse)).isZero();
        long first = lot(3, 11);
        long second = lot(2, 12);
        assertThat(payments.pay(data.customer, order.orderId(), "pay").status()).isEqualTo(200);
        assertThat(reserved(original)).isZero();
        assertThat(reserved(first)).isEqualTo(3);
        assertThat(reserved(second)).isEqualTo(2);
        assertThat(number("SELECT count(DISTINCT priority_at) FROM reservations")).isOne();
        assertThat(number("SELECT count(*) FROM reservations WHERE status='SUPERSEDED'")).isOne();
        assertThat(number("SELECT count(*) FROM shipments")).isOne();
        assertThat(data.allocated(data.warehouse)).isEqualTo(5);
    }

    @Test
    void paymentMovesFromPhysicalToIncomingWithoutReducingPhysicalQuantity() {
        long stock = data.stock(data.warehouse, data.product, 5, 0);
        long next = lot(5, 10);
        var order = create(5);
        assertThat(data.reserved(stock)).isEqualTo(5);
        assertThat(reserved(next)).isZero();
        // Another center can serve the order after the original route closes.
        long other = data.warehouse();
        jdbc.sql("UPDATE warehouse_delivery_regions SET warehouse_id=?").param(other).update();
        jdbc.sql("UPDATE incoming_stocks SET warehouse_id=? WHERE id=?").params(other, next).update();
        jdbc.sql("UPDATE warehouse_capacities SET capacity_date=?, allocated_capacity=0 WHERE warehouse_id=?")
                .params(tomorrow, other).update();
        assertThat(payments.pay(data.customer, order.orderId(), "pay").status()).isEqualTo(200);
        assertThat(reserved(next)).isEqualTo(5);
        assertThat(data.reserved(stock)).isZero();
        assertThat(data.physical(stock)).isEqualTo(5);
        assertThat(data.allocated(other)).isEqualTo(5);
    }

    @Test
    void expiredMixedOrderReleasesEachSourceOnceEvenIfArrivalHasPassed() {
        long stock = data.stock(data.warehouse, data.product, 2, 0);
        long lot = lot(5, 10);
        var order = create(6);
        assertThat(reserved(lot)).isEqualTo(4);
        jdbc.sql("UPDATE incoming_stocks SET expected_arrival_at=clock_timestamp()-interval '1 minute'").update();
        jdbc.sql("UPDATE orders SET created_at=clock_timestamp()-interval '11 minutes', expires_at=clock_timestamp()-interval '1 minute'").update();
        assertThat(expiration.expire(order.orderId())).isTrue();
        assertThat(expiration.expire(order.orderId())).isFalse();
        assertThat(data.reserved(stock)).isZero();
        assertThat(data.physical(stock)).isEqualTo(2);
        assertThat(reserved(lot)).isZero();
        assertThat(number("SELECT sum(quantity) FROM reservations WHERE status='EXPIRED'")).isEqualTo(6);
    }

    private long lot(int quantity, int hour) {
        return jdbc.sql("""
                INSERT INTO incoming_stocks(warehouse_id,product_id,expected_quantity,expected_arrival_at,status)
                VALUES (?, ?, ?, ? AT TIME ZONE 'Asia/Seoul', 'SCHEDULED') RETURNING id
                """).params(data.warehouse, data.product, quantity, tomorrow.atTime(hour, 0)).query(Long.class).single();
    }

    private CreateOrderResponse create(int quantity) {
        var request = new CreateOrderRequest(address, List.of(new CreateOrderRequest.Item(data.product, quantity)), null);
        return json.readValue(orders.create(data.customer, "new", request).body(), CreateOrderResponse.class);
    }

    private int reserved(long id) {
        return incoming.findById(id).orElseThrow().reservedQuantity();
    }

    private int number(String query) {
        return jdbc.sql(query).query(Integer.class).single();
    }
}
