package com.warehouse.inventory;

import com.warehouse.common.ApiException;
import com.warehouse.common.BusinessMetrics;
import com.warehouse.common.WriteSupport;
import com.warehouse.idempotency.IdempotencyService.StoredResponse;
import com.warehouse.order.OrderExpirationTransaction;
import org.springframework.stereotype.Service;

@Service
public class ReceiptService {

    private final BusinessMetrics metrics;
    private final ReceiptTransaction transaction;
    private final OrderExpirationTransaction expiration;

    public ReceiptService(ReceiptTransaction transaction, OrderExpirationTransaction expiration, BusinessMetrics metrics) {
        this.metrics = metrics;
        this.transaction = transaction;
        this.expiration = expiration;
    }

    public StoredResponse receive(String operator, long incomingId, String key, int receivedQuantity) {
        if (receivedQuantity < 0) throw ApiException.invalid("입고 수량은 0 이상이어야 합니다.");
        String hash = WriteSupport.hash("POST\n/api/v1/incoming-stocks/" + incomingId + "/receive\n" + receivedQuantity);
        return WriteSupport.retry(metrics, () -> {
            try {
                return transaction.receive(operator, incomingId, key, hash, receivedQuantity);
            } catch (ReceiptTransaction.ExpiredOrders expired) {
                // Release all receipt locks first. Expiry may need other lots or earlier inventory IDs.
                expired.ids.forEach(expiration::expire);
                throw ApiException.temporary();
            }
        });
    }
}
