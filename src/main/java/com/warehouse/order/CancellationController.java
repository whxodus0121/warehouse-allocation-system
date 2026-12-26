package com.warehouse.order;

import com.warehouse.auth.WarehousePrincipal;
import com.warehouse.common.ApiException;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

@RestController
class CancellationController {

    private final CancellationService cancellations;

    CancellationController(CancellationService cancellations) {
        this.cancellations = cancellations;
    }

    @PostMapping(path = "/api/v1/orders/{orderId}/cancellations", consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<String> cancel(@AuthenticationPrincipal WarehousePrincipal principal,
            @PathVariable String orderId,
            @RequestHeader("Idempotency-Key") @NotBlank @Size(max = 100) String key,
            @Valid @RequestBody CancellationRequest request) {
        long id;
        try {
            id = Long.parseLong(orderId);
        } catch (NumberFormatException invalid) {
            throw ApiException.invalid("주문 번호를 확인해 주세요.");
        }
        var response = cancellations.cancel(principal.requireCustomerId(), id, key, request);
        return ResponseEntity.status(response.status()).contentType(MediaType.APPLICATION_JSON).body(response.body());
    }
}
