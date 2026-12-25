package com.warehouse.inventory;

import com.warehouse.auth.WarehousePrincipal;
import com.warehouse.common.ApiException;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;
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
class ReceiptController {

    private final ReceiptService receipts;

    ReceiptController(ReceiptService receipts) {
        this.receipts = receipts;
    }

    record Request(@NotNull @PositiveOrZero Integer receivedQuantity) {}

    @PostMapping(path = "/api/v1/incoming-stocks/{id}/receive",
            consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<String> receive(@AuthenticationPrincipal WarehousePrincipal principal,
            @PathVariable String id,
            @RequestHeader("Idempotency-Key") @NotBlank @Size(max = 100) String key,
            @Valid @RequestBody Request request) {
        long incomingId;
        try {
            incomingId = Long.parseLong(id);
        } catch (NumberFormatException invalid) {
            throw ApiException.invalid("입고 번호를 확인해 주세요.");
        }
        var response = receipts.receive(principal.getUsername(), incomingId, key, request.receivedQuantity());
        return ResponseEntity.status(response.status()).contentType(MediaType.APPLICATION_JSON).body(response.body());
    }
}
