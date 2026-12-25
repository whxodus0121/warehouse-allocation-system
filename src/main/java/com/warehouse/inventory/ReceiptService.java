package com.warehouse.inventory;

import com.warehouse.common.ApiException;
import com.warehouse.common.WriteSupport;
import com.warehouse.idempotency.IdempotencyService.StoredResponse;
import org.springframework.stereotype.Service;

@Service
public class ReceiptService {

    private final ReceiptTransaction transaction;

    public ReceiptService(ReceiptTransaction transaction) {
        this.transaction = transaction;
    }

    public StoredResponse receive(String operator, long incomingId, String key, int receivedQuantity) {
        if (receivedQuantity < 0) throw ApiException.invalid("입고 수량은 0 이상이어야 합니다.");
        String hash = WriteSupport.hash("POST\n/api/v1/incoming-stocks/" + incomingId + "/receive\n" + receivedQuantity);
        return WriteSupport.retry(() -> transaction.receive(operator, incomingId, key, hash, receivedQuantity));
    }
}
