package com.warehouse.shipment;

import com.warehouse.auth.WarehousePrincipal;
import com.warehouse.common.ApiException;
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
class ShipmentController {

    private final ShipmentService shipments;

    ShipmentController(ShipmentService shipments) {
        this.shipments = shipments;
    }

    @PostMapping(path = "/api/v1/shipments/{id}/{action:dispatch|deliver}", produces = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<String> update(@AuthenticationPrincipal WarehousePrincipal principal,
            @PathVariable String id, @PathVariable String action,
            @RequestHeader("Idempotency-Key") @NotBlank @Size(max = 100) String key,
            @RequestBody(required = false) byte[] body) {
        if (body != null && body.length > 0) throw ApiException.invalid("출고·배송 완료 요청은 본문을 받지 않습니다.");
        long shipmentId;
        try {
            shipmentId = Long.parseLong(id);
        } catch (NumberFormatException invalid) {
            throw ApiException.invalid("배송 번호를 확인해 주세요.");
        }
        var response = "dispatch".equals(action)
                ? shipments.dispatch(principal.getUsername(), shipmentId, key)
                : shipments.deliver(principal.getUsername(), shipmentId, key);
        return ResponseEntity.status(response.status()).contentType(MediaType.APPLICATION_JSON).body(response.body());
    }
}
