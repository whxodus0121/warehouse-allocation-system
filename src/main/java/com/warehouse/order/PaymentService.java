package com.warehouse.order;

import com.warehouse.common.BusinessMetrics;
import com.warehouse.common.WriteSupport;
import com.warehouse.idempotency.IdempotencyService.StoredResponse;
import org.springframework.stereotype.Service;

@Service
public class PaymentService {

    private final BusinessMetrics metrics;
    private final PaymentTransaction transaction;

    public PaymentService(PaymentTransaction transaction, BusinessMetrics metrics) {
        this.metrics = metrics;
        this.transaction = transaction;
    }

    public StoredResponse pay(long customerId, long orderId, String key) {
        String hash = WriteSupport.hash("POST\n/api/v1/orders/" + orderId + "/payments");
        return WriteSupport.retry(metrics, () -> transaction.pay(customerId, orderId, key, hash));
    }
}
