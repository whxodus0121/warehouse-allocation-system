package com.warehouse.order;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;

import com.warehouse.allocation.AllocationCandidateRepository;
import com.warehouse.allocation.AllocationService;
import com.warehouse.allocation.AllocationService.Candidate;
import com.warehouse.common.ApiException;
import com.warehouse.customer.CustomerService;
import com.warehouse.idempotency.IdempotencyService.StoredResponse;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class OrderServiceTests {

    @Test
    void retryRefreshesCandidatesButKeepsFirstImplicitDeadline() {
        var day = LocalDate.of(2030, 1, 2);
        var now = Instant.parse("2030-01-02T00:00:00Z");
        var today = Instant.parse("2030-01-02T11:00:00Z");
        var customers = mock(CustomerService.class);
        var candidates = mock(AllocationCandidateRepository.class);
        var transaction = mock(OrderCreationTransaction.class);
        var service = new OrderService(Clock.fixed(now, ZoneOffset.UTC), customers, candidates,
                new AllocationService(), transaction);
        var request = new CreateOrderRequest(1L, List.of(new CreateOrderRequest.Item(1L, 10)), null);
        when(customers.findOwnedAddress(1L, 1L)).thenReturn(Optional.of(
                new CustomerService.AddressSnapshot("Test", "TEST", "Test", null, "00000", "R")));
        when(candidates.find("R", List.of(1L), day, day.plusDays(1))).thenReturn(
                List.of(new Candidate(1, 1, 1, 10, 1, day, 10, true, BigDecimal.TEN, 10))).thenReturn(
                List.of(new Candidate(2, 1, 2, 10, 2, day.plusDays(1), 10, true, BigDecimal.ONE, 10)));
        var response = new StoredResponse(201, "{}", "/api/v1/orders/1");
        when(transaction.create(eq(1L), eq("retry"), anyString(), eq(request), anyList(), any()))
                .thenThrow(ApiException.temporary()).thenReturn(response);

        assertThat(service.create(1L, "retry", request)).isEqualTo(response);
        var previews = ArgumentCaptor.forClass(OrderService.Preview.class);
        verify(transaction, times(2)).create(eq(1L), eq("retry"), anyString(), eq(request), anyList(), previews.capture());
        assertThat(previews.getAllValues()).extracting(OrderService.Preview::deadline).containsExactly(today, today);
        assertThat(previews.getAllValues()).extracting(OrderService.Preview::inventoryIds)
                .containsExactly(List.of(1L), List.of(2L));
    }
}
