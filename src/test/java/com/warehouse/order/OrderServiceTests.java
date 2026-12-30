package com.warehouse.order;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import com.warehouse.allocation.AllocationCandidateRepository;
import com.warehouse.allocation.AllocationService;
import com.warehouse.allocation.AllocationService.Candidate;
import com.warehouse.common.ApiException;
import com.warehouse.common.BusinessMetrics;
import com.warehouse.customer.CustomerService;
import com.warehouse.idempotency.IdempotencyService.StoredResponse;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class OrderServiceTests {

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void retryRefreshesCandidateIdsAndPreservesOnlyCustomerSpecifiedDeadline(boolean explicit) {
        var day = LocalDate.of(2030, 1, 2);
        var now = Instant.parse("2030-01-02T00:00:00Z");
        var today = Instant.parse("2030-01-02T11:00:00Z");
        var tomorrow = today.plusSeconds(86400);
        var customers = mock(CustomerService.class);
        var candidates = mock(AllocationCandidateRepository.class);
        var transaction = mock(OrderCreationTransaction.class);
        var service = new OrderService(customers, candidates, transaction, mock(BusinessMetrics.class));
        var request = new CreateOrderRequest(1L, List.of(new CreateOrderRequest.Item(1L, 10)), explicit ? today : null);
        when(customers.findOwnedAddress(1L, 1L)).thenReturn(Optional.of(
                new CustomerService.AddressSnapshot("Test", "TEST", "Test", null, "00000", "R")));
        when(candidates.findInventoryIds("R", List.of(1L))).thenReturn(List.of(2L, 1L, 2L)).thenReturn(List.of(3L));

        var allocator = new AllocationService();
        var chosen = new ArrayList<AllocationService.Plan>();
        var response = new StoredResponse(201, "{}", "/api/v1/orders/1");
        when(transaction.create(eq(1L), eq("retry"), anyString(), eq(request), anyList(), any()))
                .thenAnswer(call -> {
                    CreateOrderRequest original = call.getArgument(3);
                    List<AllocationService.Demand> demand = call.getArgument(4);
                    var rows = chosen.isEmpty()
                            ? List.of(new Candidate(1, 1, 1, 10, 1, day, 10, true, BigDecimal.TEN, 10))
                            : List.of(new Candidate(3, 1, 2, 10, 2, day.plusDays(1), 10, true, BigDecimal.ONE, 10));
                    chosen.add(allocator.choose(demand, rows, now, original.deliveryDeadline()));
                    if (chosen.size() == 1) throw ApiException.temporary();
                    return response;
                });

        assertThat(service.create(1L, "retry", request)).isEqualTo(response);
        var selections = ArgumentCaptor.forClass(OrderService.CandidateSelection.class);
        var hashes = ArgumentCaptor.forClass(String.class);
        verify(transaction, times(2)).create(eq(1L), eq("retry"), hashes.capture(), eq(request), anyList(), selections.capture());
        assertThat(selections.getAllValues()).extracting(OrderService.CandidateSelection::inventoryIds)
                .containsExactly(List.of(1L, 2L), List.of(3L));
        assertThat(hashes.getAllValues().get(0)).isEqualTo(hashes.getAllValues().get(1));
        assertThat(chosen).extracting(AllocationService.Plan::deadline).containsExactly(today, explicit ? today : tomorrow);
        assertThat(chosen.get(1).allocations()).hasSize(explicit ? 0 : 1);
        verify(candidates, never()).find(anyString(), anyList(), any(), any());
    }
}
