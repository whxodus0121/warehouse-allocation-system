package com.warehouse.order;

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
class PaymentController {

    private final PaymentService payments;

    PaymentController(PaymentService payments) {
        this.payments = payments;
    }

    @PostMapping(path = "/api/v1/orders/{orderId}/payments", produces = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<String> pay(@AuthenticationPrincipal WarehousePrincipal principal,
            @PathVariable String orderId,
            @RequestHeader("Idempotency-Key") @NotBlank @Size(max = 100) String key,
            @RequestBody(required = false) byte[] body) {
        if (body != null && body.length > 0) throw ApiException.invalid("결제 요청 본문은 지원하지 않습니다.");
        long id;
        try {
            id = Long.parseLong(orderId);
        } catch (NumberFormatException invalid) {
            throw ApiException.invalid("주문 번호를 확인해 주세요.");
        }
        var response = payments.pay(principal.requireCustomerId(), id, key);
        return ResponseEntity.status(response.status()).contentType(MediaType.APPLICATION_JSON).body(response.body());
    }
}
