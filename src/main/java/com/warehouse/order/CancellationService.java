package com.warehouse.order;

import java.util.TreeMap;

import com.warehouse.common.ApiException;
import com.warehouse.common.BusinessMetrics;
import com.warehouse.common.WriteSupport;
import com.warehouse.idempotency.IdempotencyService.StoredResponse;
import org.springframework.stereotype.Service;

@Service
public class CancellationService {

    private final BusinessMetrics metrics;
    private final CancellationTransaction transaction;

    public CancellationService(CancellationTransaction transaction, BusinessMetrics metrics) {
        this.metrics = metrics;
        this.transaction = transaction;
    }

    public StoredResponse cancel(long customerId, long orderId, String key, CancellationRequest request) {
        var quantities = new TreeMap<Long, Integer>();
        if (request.items() == null || request.items().isEmpty()) {
            throw ApiException.invalid("취소할 주문 상품을 지정해 주세요.");
        }
        for (var item : request.items()) {
            if (item == null || item.orderItemId() == null || item.orderItemId() <= 0
                    || item.quantity() == null || item.quantity() <= 0
                    || quantities.put(item.orderItemId(), item.quantity()) != null) {
                throw ApiException.invalid("주문 상품 번호와 취소 수량을 확인해 주세요. 같은 상품을 중복 지정할 수 없습니다.");
            }
        }
        var canonical = new StringBuilder("POST\n/api/v1/orders/").append(orderId).append("/cancellations\n");
        quantities.forEach((item, quantity) -> canonical.append(item).append(':').append(quantity).append('\n'));
        String hash = WriteSupport.hash(canonical.toString());
        return WriteSupport.retry(metrics, () -> transaction.cancel(customerId, orderId, key, hash, quantities));
    }
}
