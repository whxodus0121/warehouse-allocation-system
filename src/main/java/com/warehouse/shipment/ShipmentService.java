package com.warehouse.shipment;

import com.warehouse.common.BusinessMetrics;
import com.warehouse.common.WriteSupport;
import com.warehouse.idempotency.IdempotencyService.StoredResponse;
import org.springframework.stereotype.Service;

@Service
public class ShipmentService {

    private final BusinessMetrics metrics;
    private final ShipmentTransaction transaction;

    public ShipmentService(ShipmentTransaction transaction, BusinessMetrics metrics) {
        this.metrics = metrics;
        this.transaction = transaction;
    }

    public StoredResponse dispatch(String operator, long shipmentId, String key) {
        String hash = WriteSupport.hash("POST\n/api/v1/shipments/" + shipmentId + "/dispatch");
        return WriteSupport.retry(metrics, () -> transaction.update(operator, shipmentId, key, hash, Shipment.Status.SHIPPED));
    }

    public StoredResponse deliver(String operator, long shipmentId, String key) {
        String hash = WriteSupport.hash("POST\n/api/v1/shipments/" + shipmentId + "/deliver");
        return WriteSupport.retry(metrics, () -> transaction.update(operator, shipmentId, key, hash, Shipment.Status.DELIVERED));
    }
}
